package runner

import (
	"context"
	"errors"
	"fmt"
	"kratis-connector/acp"
	"log"
	"os"
	"os/exec"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

type AgentState int

const (
	StateUninitialized AgentState = iota
	StateInitializing
	StateReady
	StateSessionCreating
	StateSessionActive
	StatePrompting
	StateCancelling
	StateTerminating
	StateTerminated
	StateFailed
)

const (
	DefaultCancelDelay         = 1 * time.Second
	DefaultExitWait            = 1 * time.Second
	DefaultSigkillWait         = 3 * time.Second
	DefaultDrainWait           = 3 * time.Second
	DefaultRequestTimeout      = 15 * time.Second
	DefaultInitializeTimeout   = 60 * time.Second
	DefaultSessionLoadIdleWait = 30 * time.Second
)

// ErrReattachAborted indicates a session/load or session/resume attempt
// stalled or lost the agent process before completing. The tainted agent
// process has been terminated so callers can safely start a fresh process.
var ErrReattachAborted = errors.New("session re-attach aborted")

// A re-attach may replay the stored transcript as session/update notifications,
// and some agents (Gemini CLI) stream that replay asynchronously, outliving the
// session/load response. Suppression is held from attach until the wire goes
// quiet.
var (
	// A replay drains as one tight burst, so a quiet wire marks its end.
	// Overridable for tests.
	attachReplayQuietWindow = 1 * time.Second
	// Bounds pathological drains so a chatty agent emitting updates faster
	// than attachReplayQuietWindow cannot block Launch forever.
	attachReplaySettleCap = 2 * time.Minute
)

type SupervisorTimeouts struct {
	CancelDelay            time.Duration
	ExitWait               time.Duration
	SigkillWait            time.Duration
	DrainWait              time.Duration
	RequestTimeout         time.Duration
	InitializeTimeout      time.Duration
	SessionLoadIdleTimeout time.Duration
}

func DefaultSupervisorTimeouts() SupervisorTimeouts {
	return SupervisorTimeouts{
		CancelDelay:            DefaultCancelDelay,
		ExitWait:               DefaultExitWait,
		SigkillWait:            DefaultSigkillWait,
		DrainWait:              DefaultDrainWait,
		RequestTimeout:         DefaultRequestTimeout,
		InitializeTimeout:      DefaultInitializeTimeout,
		SessionLoadIdleTimeout: DefaultSessionLoadIdleWait,
	}
}

func (s AgentState) String() string {
	switch s {
	case StateUninitialized:
		return "Uninitialized"
	case StateInitializing:
		return "Initializing"
	case StateReady:
		return "Ready"
	case StateSessionCreating:
		return "SessionCreating"
	case StateSessionActive:
		return "SessionActive"
	case StatePrompting:
		return "Prompting"
	case StateCancelling:
		return "Cancelling"
	case StateTerminating:
		return "Terminating"
	case StateTerminated:
		return "Terminated"
	case StateFailed:
		return "Failed"
	default:
		return "Unknown"
	}
}

type AgentSupervisor struct {
	state     AgentState
	stateLock sync.RWMutex

	cmd        *exec.Cmd
	session    *acp.AcpSession
	transport  *acp.AcpTransport
	handler    *acp.Handler
	terminals  *acp.TerminalManager
	workspace  string
	eventSink  EventSink
	permCancel context.CancelFunc
	permCtx    context.Context
	permLock   sync.Mutex
	debug      bool
	lastLaunch *LaunchResult
	// resumeSessionID, when non-empty, makes the next Launch re-attach to a
	// stored ACP session (session/resume or session/load) instead of session/new.
	resumeSessionID string

	promptMu       sync.Mutex
	queuedPrompts  []queuedPrompt
	promptInFlight bool

	exitDone         chan struct{}
	exitHandledDone  chan struct{}
	exitErr          error
	terminating      atomic.Bool
	reattachInFlight atomic.Bool
	completeOnce     sync.Once

	agentLogPaths        []string
	logTailer            *AgentLogTailer
	processActivityProbe func(pgid int) (processActivitySample, bool)

	Timeouts SupervisorTimeouts
}

type EventSink interface {
	SendOutput(line string, stream string)
	SendActivity(activity acp.Activity)
	MarkAgentActivity()
	SendComplete(info CompletionInfo)
	RequestPermission(req acp.PermissionRequest) (selectedOptionID string, err error)
	CreateElicitation(req acp.ElicitationRequest) (acp.ElicitationResult, error)
	DeliverSuggestion(req acp.SuggestionRequest)
	DeliverQuestion(req acp.QuestionRequest)
	PermissionCancelChan() <-chan struct{}
	CancelPendingHitl()
}

func NewAgentSupervisor(workspace string, terminals *acp.TerminalManager, eventSink EventSink) *AgentSupervisor {
	ctx, cancel := context.WithCancel(context.Background())
	return &AgentSupervisor{
		state:                StateUninitialized,
		terminals:            terminals,
		workspace:            workspace,
		eventSink:            eventSink,
		permCtx:              ctx,
		permCancel:           cancel,
		processActivityProbe: sampleProcessGroupActivity,
		Timeouts:             DefaultSupervisorTimeouts(),
	}
}

func (s *AgentSupervisor) State() AgentState {
	s.stateLock.RLock()
	defer s.stateLock.RUnlock()
	return s.state
}

func (s *AgentSupervisor) setState(newState AgentState) {
	s.stateLock.Lock()
	defer s.stateLock.Unlock()
	oldState := s.state
	s.state = newState
	log.Printf("[Supervisor] State transition: %s -> %s", oldState, newState)
}

func (s *AgentSupervisor) Session() *acp.AcpSession {
	s.stateLock.RLock()
	defer s.stateLock.RUnlock()
	return s.session
}

// IsSessionAlive reports whether the supervisor holds an active ACP session
// whose agent process and stdout transport are still open. Checking StdoutDone
// closes the window between process exit / stdout EOF and watchExit clearing
// s.session after DrainWait.
func (s *AgentSupervisor) IsSessionAlive() bool {
	if s.terminating.Load() {
		return false
	}
	s.stateLock.RLock()
	session := s.session
	transport := s.transport
	state := s.state
	exitDone := s.exitDone
	s.stateLock.RUnlock()
	if session == nil || transport == nil || state == StateTerminated || state == StateFailed {
		return false
	}
	select {
	case <-transport.StdoutDone():
		return false
	default:
	}
	if exitDone != nil {
		select {
		case <-exitDone:
			return false
		default:
		}
	}
	return true
}

func (s *AgentSupervisor) StartProcess(cmd *exec.Cmd) error {
	s.stateLock.Lock()
	if s.state != StateUninitialized {
		s.stateLock.Unlock()
		return fmt.Errorf("cannot start process in state %s", s.state)
	}
	s.state = StateInitializing
	s.stateLock.Unlock()

	s.cmd = cmd
	s.exitDone = make(chan struct{})
	s.exitHandledDone = make(chan struct{})

	if err := cmd.Start(); err != nil {
		s.setState(StateFailed)
		return fmt.Errorf("failed to start process: %w", err)
	}

	// Transition to Ready after process starts successfully
	s.setState(StateReady)

	go s.watchExit()
	return nil
}

// waitForEarlyExit waits briefly for watchExit() to reap the process so an
// initialize failure can report the actual exit error instead of only a pipe error.
func (s *AgentSupervisor) waitForEarlyExit(timeout time.Duration) error {
	s.stateLock.RLock()
	exitDone := s.exitDone
	s.stateLock.RUnlock()
	if exitDone == nil {
		return nil
	}
	select {
	case <-exitDone:
		return s.exitErr
	case <-time.After(timeout):
		return nil
	}
}

func (s *AgentSupervisor) watchExit() {
	s.stateLock.RLock()
	cmd := s.cmd
	transport := s.transport
	s.stateLock.RUnlock()

	// Drain stdout/stderr before reaping with cmd.Wait(): Wait closes the
	// pipes, which would truncate any buffered output the transport reader
	// has not consumed yet (e.g. a session/new response written just before
	// the agent exits).
	if transport != nil {
		select {
		case <-transport.StdoutDone():
		case <-time.After(s.Timeouts.DrainWait):
		}
		select {
		case <-transport.StderrDone():
		case <-time.After(s.Timeouts.DrainWait):
		}
	}

	s.exitErr = cmd.Wait()
	close(s.exitDone)

	// Final tailer pass runs before any completion event so the agent's last
	// log entries precede env.complete in the output stream.
	s.stateLock.RLock()
	tailer := s.logTailer
	s.logTailer = nil
	s.stateLock.RUnlock()
	tailer.Stop()

	if !s.terminating.Load() && !s.reattachInFlight.Load() {
		if transport != nil {
			_ = transport.Close()
		}
		exitCode := 0
		if s.exitErr != nil {
			var exitError *exec.ExitError
			if errors.As(s.exitErr, &exitError) {
				exitCode = exitError.ExitCode()
			} else {
				exitCode = -1
			}
		}

		s.stateLock.Lock()
		s.session = nil
		s.stateLock.Unlock()

		s.completeOnce.Do(func() {
			if s.eventSink != nil {
				reason := fmt.Sprintf("agent process exited unexpectedly (exit code %d)", exitCode)
				s.eventSink.SendComplete(CompletionInfo{ExitCode: exitCode, Reason: reason})
			}
		})
	}

	s.setState(StateTerminated)
	close(s.exitHandledDone)
}

func (s *AgentSupervisor) setTransport(transport *acp.AcpTransport) {
	s.stateLock.Lock()
	defer s.stateLock.Unlock()
	s.transport = transport
}

func (s *AgentSupervisor) setSession(session *acp.AcpSession) {
	s.setState(StateSessionActive)
	s.stateLock.Lock()
	defer s.stateLock.Unlock()
	s.session = session
}

func (s *AgentSupervisor) SendOutput(line string, stream string) {
	s.eventSink.SendOutput(line, stream)
}

func (s *AgentSupervisor) SendActivity(activity acp.Activity) {
	s.eventSink.SendActivity(activity)
}

func (s *AgentSupervisor) MarkAgentActivity() {
	s.eventSink.MarkAgentActivity()
}

// SetDebug controls whether the ACP handler relays sidecar-internal
// diagnostics into env.output.
func (s *AgentSupervisor) SetDebug(debug bool) {
	s.debug = debug
}

// SetAgentLogFiles declares the agent diagnostic files the supervisor tails
// into the agent output stream for the lifetime of the next launched agent.
// Must be called before Launch.
func (s *AgentSupervisor) SetAgentLogFiles(paths []string) {
	s.stateLock.Lock()
	defer s.stateLock.Unlock()
	s.agentLogPaths = paths
}

// SetResumeSessionID asks the next Launch to re-attach to a stored session id
// rather than creating a new one. Must be called before Launch.
func (s *AgentSupervisor) SetResumeSessionID(sessionID string) {
	s.resumeSessionID = sessionID
}

func (s *AgentSupervisor) RequestPermission(req acp.PermissionRequest) (string, error) {
	return s.eventSink.RequestPermission(req)
}

func (s *AgentSupervisor) CreateElicitation(req acp.ElicitationRequest) (acp.ElicitationResult, error) {
	return s.eventSink.CreateElicitation(req)
}

func (s *AgentSupervisor) PermissionCancelChan() <-chan struct{} {
	return s.eventSink.PermissionCancelChan()
}

func (s *AgentSupervisor) CancelPermissions() {
	s.permLock.Lock()
	s.permCancel()
	s.permCtx, s.permCancel = context.WithCancel(context.Background())
	s.permLock.Unlock()
	// Also cancel the client's pending HITL requests
	if s.eventSink != nil {
		s.eventSink.CancelPendingHitl()
	}
}

func (s *AgentSupervisor) PermCtx() context.Context {
	return s.permCtx
}

// Terminate terminates the agent process and reports the terminal env.complete.
func (s *AgentSupervisor) Terminate() (int, error) {
	return s.terminate(true)
}

// TerminateQuietly tears the agent down without reporting env.complete: used
// when the supervisor is being replaced (session relaunch), not ended.
func (s *AgentSupervisor) TerminateQuietly() (int, error) {
	return s.terminate(false)
}

func (s *AgentSupervisor) terminate(emitComplete bool) (int, error) {
	s.stateLock.RLock()
	cmd := s.cmd
	transport := s.transport
	currentState := s.state
	s.stateLock.RUnlock()

	if cmd == nil || cmd.Process == nil {
		return 0, fmt.Errorf("no process to terminate")
	}

	s.terminating.Store(true)

	if currentState == StatePrompting || currentState == StateSessionActive {
		s.setState(StateCancelling)
	}

	s.CancelPermissions()

	s.stateLock.RLock()
	session := s.session
	s.stateLock.RUnlock()

	if session != nil && session.SessionID != "" && transport != nil {
		cancelNotif := map[string]interface{}{
			"jsonrpc": "2.0",
			"method":  "session/cancel",
			"params": map[string]interface{}{
				"sessionId": session.SessionID,
			},
		}
		_ = transport.WriteResponse(cancelNotif)
		time.Sleep(s.Timeouts.CancelDelay)
	}

	s.setState(StateTerminating)

	// The ACP session is deliberately left open: the agent persists it under the
	// sandbox's own filesystem, so a later relaunch can session/resume or
	// session/load it. session/close is never sent because the sandbox owns the
	// session's lifetime (it is discarded only when the sandbox itself is).
	if transport != nil {
		if err := transport.Close(); err != nil {
			log.Printf("[Supervisor] Failed to close transport: %v", err)
		}
	}

	select {
	case <-s.exitDone:
	case <-time.After(s.Timeouts.ExitWait):
		if err := syscall.Kill(-cmd.Process.Pid, syscall.SIGTERM); err != nil && err != syscall.ESRCH {
			return 0, fmt.Errorf("failed to terminate process group: %w", err)
		}
		select {
		case <-s.exitDone:
		case <-time.After(s.Timeouts.SigkillWait):
			if err := syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL); err != nil && err != syscall.ESRCH {
				return 0, fmt.Errorf("failed to kill process group: %w", err)
			}
			<-s.exitDone
		}
	}
	<-s.exitHandledDone

	// Wait for stdout/stderr readers to finish
	if transport != nil {
		select {
		case <-transport.StdoutDone():
		case <-time.After(s.Timeouts.DrainWait):
		}
		select {
		case <-transport.StderrDone():
		case <-time.After(s.Timeouts.DrainWait):
		}
	}

	exitCode := 0
	if s.exitErr != nil {
		var exitError *exec.ExitError
		if errors.As(s.exitErr, &exitError) {
			if status, ok := exitError.Sys().(syscall.WaitStatus); ok {
				if status.Signaled() {
					// Process was killed by a signal, exit code is 128 + signal number
					exitCode = 128 + int(status.Signal())
				} else {
					exitCode = status.ExitStatus()
				}
			} else {
				exitCode = exitError.ExitCode()
			}
		} else {
			exitCode = -1
		}
	}

	s.stateLock.Lock()
	s.session = nil
	s.stateLock.Unlock()

	if emitComplete {
		s.completeOnce.Do(func() {
			if s.eventSink != nil {
				reason := "agent terminated by user request"
				s.eventSink.SendComplete(CompletionInfo{ExitCode: exitCode, Reason: reason, Terminated: true})
			}
		})
	}

	if s.terminals != nil {
		s.terminals.ReleaseAll()
	}

	return exitCode, nil
}

func (s *AgentSupervisor) Terminals() *acp.TerminalManager {
	return s.terminals
}

func (s *AgentSupervisor) ReleaseTerminals() {
	if s.terminals != nil {
		s.terminals.ReleaseAll()
	}
}

func (s *AgentSupervisor) SetStatePrompting() error {
	s.stateLock.Lock()
	defer s.stateLock.Unlock()
	if s.state != StateSessionActive {
		return fmt.Errorf("cannot transition to Prompting from state %s", s.state)
	}
	oldState := s.state
	s.state = StatePrompting
	log.Printf("[Supervisor] State transition: %s -> %s", oldState, StatePrompting)
	return nil
}

func (s *AgentSupervisor) SetStateSessionActive() error {
	s.stateLock.Lock()
	defer s.stateLock.Unlock()
	if s.state != StatePrompting {
		return fmt.Errorf("cannot transition to SessionActive from state %s", s.state)
	}
	oldState := s.state
	s.state = StateSessionActive
	log.Printf("[Supervisor] State transition: %s -> %s", oldState, StateSessionActive)
	return nil
}

func (s *AgentSupervisor) SetStateCancelling() error {
	s.stateLock.Lock()
	defer s.stateLock.Unlock()
	if s.state != StatePrompting {
		return fmt.Errorf("cannot transition to Cancelling from state %s", s.state)
	}
	oldState := s.state
	s.state = StateCancelling
	log.Printf("[Supervisor] State transition: %s -> %s", oldState, StateCancelling)
	return nil
}

type LaunchResult struct {
	Session      *acp.AcpSession
	AgentName    string
	AgentVersion string
	// Resumed is true when this launch re-attached to a stored session rather
	// than creating a new one, so the caller can suppress task re-dispatch.
	Resumed bool
}

func (s *AgentSupervisor) Launch(cmd *exec.Cmd) (*LaunchResult, error) {
	// Use an explicit os.Pipe instead of cmd.StdinPipe() so cmd.Wait() in
	// watchExit() does not close the write end while the transport is still
	// sending the initialize request.
	stdinRead, stdin, err := os.Pipe()
	if err != nil {
		return nil, fmt.Errorf("failed to create stdin pipe: %w", err)
	}
	cmd.Stdin = stdinRead
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdinRead.Close()
		_ = stdin.Close()
		return nil, fmt.Errorf("failed to create stdout pipe: %w", err)
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		_ = stdinRead.Close()
		_ = stdin.Close()
		return nil, fmt.Errorf("failed to create stderr pipe: %w", err)
	}

	handler := acp.NewHandler(s.eventSink, s.terminals, s.workspace)
	handler.SetDebug(s.debug)
	s.handler = handler

	transport := acp.NewAcpTransport(
		stdin, stdout, stderr,
		nil,
		handler.OutputHandler(),
	)
	s.transport = transport

	transport.SetOnNotification(handler.NotificationHandler(transport))

	if err := s.StartProcess(cmd); err != nil {
		_ = stdinRead.Close()
		_ = stdin.Close()
		return nil, err
	}
	_ = stdinRead.Close()

	s.stateLock.RLock()
	logPaths := s.agentLogPaths
	s.stateLock.RUnlock()
	if len(logPaths) > 0 {
		tailer := StartAgentLogTailing(s.eventSink, logPaths)
		s.stateLock.Lock()
		s.logTailer = tailer
		s.stateLock.Unlock()
	}

	transport.Start()

	s.setState(StateSessionCreating)

	s.eventSink.SendOutput("[ACP] Starting ACP handshake...", "stdout")
	s.eventSink.SendOutput("[ACP] Sending initialize request...", "stdout")

	initReq := acp.NewInitializeRequest()
	resp, err := transport.SendRequest("initialize", initReq, s.Timeouts.InitializeTimeout)
	if err != nil {
		if exitErr := s.waitForEarlyExit(250 * time.Millisecond); exitErr != nil {
			wrapped := fmt.Errorf("ACP initialize failed (process exited: %w): %w", exitErr, err)
			s.cleanupFailedLaunch(wrapped.Error())
			return nil, wrapped
		}
		wrapped := fmt.Errorf("ACP initialize failed: %w", err)
		s.cleanupFailedLaunch(wrapped.Error())
		return nil, wrapped
	}
	if resp["error"] != nil {
		s.cleanupFailedLaunch(fmt.Sprintf("ACP initialize error: %v", resp["error"]))
		return nil, fmt.Errorf("ACP initialize error: %v", resp["error"])
	}

	initResp, agentName, agentVersion, err := acp.ParseInitializeResponse(resp)
	if err != nil {
		s.cleanupFailedLaunch(fmt.Sprintf("Failed to parse initialize response: %v", err))
		return nil, fmt.Errorf("failed to parse initialize response: %w", err)
	}

	agreedVersion, err := acp.NegotiateVersion(acp.AcpProtocolVersion, initResp.ProtocolVersion)
	if err != nil {
		s.cleanupFailedLaunch(err.Error())
		return nil, err
	}

	s.eventSink.SendOutput(fmt.Sprintf("[ACP] Initialize successful (protocol v%d)", agreedVersion), "stdout")

	if agentName != "" {
		titleStr := ""
		if initResp.AgentInfo.Title != "" {
			titleStr = fmt.Sprintf(" (%s)", initResp.AgentInfo.Title)
		}
		s.eventSink.SendOutput(fmt.Sprintf("[ACP] Connected to %s%s v%s", agentName, titleStr, agentVersion), "stdout")
	}

	sessionID, resumed, err := s.establishSession(transport, initResp)
	if err != nil {
		return nil, err
	}

	session := &acp.AcpSession{
		SessionID:         sessionID,
		AgentName:         agentName,
		AgentVersion:      agentVersion,
		ProtocolVersion:   agreedVersion,
		AgentTitle:        initResp.AgentInfo.Title,
		AgentCapabilities: initResp.AgentCapabilities,
		AuthMethods:       initResp.AuthMethods,
		Transport:         transport,
	}

	s.stateLock.Lock()
	s.session = session
	s.state = StateSessionActive
	s.stateLock.Unlock()
	log.Printf("[Supervisor] State transition: %s -> %s", StateSessionCreating, StateSessionActive)

	select {
	case <-s.exitDone:
		s.stateLock.Lock()
		s.session = nil
		s.stateLock.Unlock()
		log.Printf("[Supervisor] Process exited during handshake, cleared session")
	default:
	}

	result := &LaunchResult{
		Session:      session,
		AgentName:    agentName,
		AgentVersion: agentVersion,
		Resumed:      resumed,
	}
	s.stateLock.Lock()
	s.lastLaunch = result
	s.stateLock.Unlock()
	return result, nil
}

// establishSession re-attaches to the stored session when one was requested and
// the agent supports it, otherwise creates a new session. session/resume is
// preferred over session/load because it does not replay history (Kratis already
// owns the transcript). A clean JSON-RPC error falls back to session/new on the
// same process; a stall or unexpected exit aborts and terminates the process so
// an orphaned session/load can never leak delayed replay into a fresh session.
//
// Only a re-attach can replay history: suppression is armed for the whole
// re-attach (fallback included) and held until the replay wire goes quiet
// (awaitAttachSettled), so the first live session/prompt cannot race it. A
// fresh session stays unsuppressed so agent metadata sent during attach is
// still captured.
func (s *AgentSupervisor) establishSession(
	transport *acp.AcpTransport,
	initResp acp.AcpInitializeResponse,
) (string, bool, error) {
	if s.resumeSessionID == "" {
		return s.newSession(transport)
	}
	if s.handler != nil {
		s.handler.SetSuppressSessionUpdates(true)
	}
	s.reattachInFlight.Store(true)
	sessionID, err := s.resumeSession(transport, initResp)
	if err != nil {
		if errors.Is(err, ErrReattachAborted) {
			s.eventSink.SendOutput(
				fmt.Sprintf("[ACP] Session re-attach aborted (%v); terminating agent process", err), "stderr")
			_, _ = s.TerminateQuietly()
			s.reattachInFlight.Store(false)
			return "", false, err
		}
		s.reattachInFlight.Store(false)
		s.eventSink.SendOutput(
			fmt.Sprintf("[ACP] Session re-attach failed (%v); creating a new session", err), "stderr")
		freshID, freshResumed, freshErr := s.newSession(transport)
		if freshErr == nil {
			s.awaitAttachSettled(transport)
		}
		return freshID, freshResumed, freshErr
	}
	s.reattachInFlight.Store(false)
	s.awaitAttachSettled(transport)
	return sessionID, true, nil
}

// awaitAttachSettled holds attach suppression until the update wire goes quiet
// (or the agent exits / settle cap is reached), then opens it. Running inside
// Launch keeps the boundary synchronous: the control plane's first
// session/prompt cannot race an asynchronous replay.
func (s *AgentSupervisor) awaitAttachSettled(transport *acp.AcpTransport) {
	if s.handler == nil {
		return
	}
	settled := time.Now()
	for !s.handler.AttachReplayDrained(settled, attachReplayQuietWindow) {
		if s.terminating.Load() {
			break
		}
		if time.Since(settled) >= attachReplaySettleCap {
			s.eventSink.SendOutput(
				"[ACP] Attach replay suppression hit its settle cap; clearing for live traffic", "stderr")
			break
		}
		if transport != nil {
			select {
			case <-transport.StdoutDone():
				s.handler.SetSuppressSessionUpdates(false)
				return
			default:
			}
		}
		time.Sleep(25 * time.Millisecond)
	}
	s.handler.SetSuppressSessionUpdates(false)
}

func (s *AgentSupervisor) resumeSession(transport *acp.AcpTransport, initResp acp.AcpInitializeResponse) (string, error) {
	switch {
	case initResp.AgentCapabilities.SupportsResume():
		s.eventSink.SendOutput(
			fmt.Sprintf("[ACP] Resuming stored session %s (session/resume)", s.resumeSessionID), "stdout")
		resp, err := s.sendReattachRequest(transport, "session/resume", acp.AcpSessionResumeRequest{
			SessionID: s.resumeSessionID,
			Cwd:       s.workspace,
		})
		if err != nil {
			return "", err
		}
		if resp["error"] != nil {
			return "", fmt.Errorf("session/resume error: %v", resp["error"])
		}
		return s.resumeSessionID, nil
	case initResp.AgentCapabilities.LoadSession:
		s.eventSink.SendOutput(
			fmt.Sprintf("[ACP] Loading stored session %s (session/load)", s.resumeSessionID), "stdout")
		resp, err := s.sendReattachRequest(transport, "session/load", acp.AcpSessionLoadRequest{
			SessionID:  s.resumeSessionID,
			Cwd:        s.workspace,
			McpServers: []interface{}{},
		})
		if err != nil {
			return "", err
		}
		if resp["error"] != nil {
			return "", fmt.Errorf("session/load error: %v", resp["error"])
		}
		return s.resumeSessionID, nil
	default:
		return "", fmt.Errorf("agent advertises neither session/resume nor session/load")
	}
}

type reattachRequestResult struct {
	resp map[string]interface{}
	err  error
}

// sendReattachRequest waits for session/load or session/resume without a fixed
// wall-clock deadline while the agent is actively loading: any wire output or
// process-group CPU/I/O progress resets the idle-stall timer. Only genuine
// inactivity for SessionLoadIdleTimeout (or process exit) aborts the request.
func (s *AgentSupervisor) sendReattachRequest(
	transport *acp.AcpTransport,
	method string,
	params interface{},
) (map[string]interface{}, error) {
	idleTimeout := s.Timeouts.SessionLoadIdleTimeout
	if idleTimeout <= 0 {
		idleTimeout = DefaultSessionLoadIdleWait
	}
	pollInterval := idleTimeout / 4
	if pollInterval > 250*time.Millisecond {
		pollInterval = 250 * time.Millisecond
	}
	if pollInterval < 10*time.Millisecond {
		pollInterval = 10 * time.Millisecond
	}

	probe := s.processActivityProbe
	if probe == nil {
		probe = sampleProcessGroupActivity
	}
	pgid := s.PID()
	s.stateLock.RLock()
	exitDone := s.exitDone
	s.stateLock.RUnlock()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	done := make(chan reattachRequestResult, 1)
	go func() {
		resp, err := transport.SendRequestContext(ctx, method, params)
		done <- reattachRequestResult{resp: resp, err: err}
	}()

	lastActive := time.Now()
	lastWire := transport.LastActivityTime()
	lastProc, hasProcBaseline := probe(pgid)

	ticker := time.NewTicker(pollInterval)
	defer ticker.Stop()

	for {
		select {
		case res := <-done:
			if res.err != nil {
				return nil, fmt.Errorf("%w: %w", ErrReattachAborted, res.err)
			}
			return res.resp, nil
		case <-exitDone:
			log.Printf("[ACP] %s aborted: agent process %d exited", method, pgid)
			cancel()
			res := <-done
			if res.err != nil {
				return nil, fmt.Errorf("%w: %w", ErrReattachAborted, res.err)
			}
			return res.resp, nil
		case <-ticker.C:
			if s.terminating.Load() {
				cancel()
				res := <-done
				if res.err != nil {
					return nil, fmt.Errorf("%w: %w", ErrReattachAborted, res.err)
				}
				return res.resp, nil
			}
			if wireAt := transport.LastActivityTime(); wireAt.After(lastWire) {
				lastWire = wireAt
				lastActive = time.Now()
			}
			if procSample, ok := probe(pgid); ok {
				if procSample.rootExited {
					log.Printf("[ACP] %s aborted: agent process %d exited", method, pgid)
					cancel()
					res := <-done
					if res.err != nil {
						return nil, fmt.Errorf("%w: %w", ErrReattachAborted, res.err)
					}
					return res.resp, nil
				}
				if !hasProcBaseline {
					lastProc = procSample
					hasProcBaseline = true
				} else if procSample.advancedFrom(lastProc) {
					lastProc = procSample
					lastActive = time.Now()
				}
			}
			if time.Since(lastActive) >= idleTimeout {
				log.Printf("[ACP] %s stalled: no wire or process activity for %v", method, idleTimeout)
				cancel()
				res := <-done
				if res.err != nil {
					return nil, fmt.Errorf("%w: %w", ErrReattachAborted, res.err)
				}
				return res.resp, nil
			}
		}
	}
}

func (s *AgentSupervisor) newSession(transport *acp.AcpTransport) (string, bool, error) {
	s.eventSink.SendOutput("[ACP] Sending session/new request...", "stdout")

	resp, err := transport.SendRequest("session/new", acp.AcpSessionNewRequest{
		Cwd:        s.workspace,
		McpServers: []interface{}{},
	}, s.Timeouts.InitializeTimeout)
	if err != nil {
		s.cleanupFailedLaunch(fmt.Sprintf("ACP session/new failed: %v", err))
		return "", false, fmt.Errorf("ACP session/new failed: %w", err)
	}
	if resp["error"] != nil {
		s.cleanupFailedLaunch(fmt.Sprintf("ACP session/new error: %v", resp["error"]))
		return "", false, fmt.Errorf("ACP session/new error: %v", resp["error"])
	}

	s.eventSink.SendOutput("[ACP] session/new successful", "stdout")
	log.Printf("[ACP][TIMING] session/new completed at %v", time.Now())

	var sessionID string
	if result, ok := resp["result"].(map[string]interface{}); ok {
		if sID, ok := result["sessionId"].(string); ok {
			sessionID = sID
		}
	}
	return sessionID, false, nil
}

// LastLaunchResult returns the handshake result of the most recent successful
// Launch (session id, agent name/version) for this supervisor.
func (s *AgentSupervisor) LastLaunchResult() LaunchResult {
	s.stateLock.RLock()
	defer s.stateLock.RUnlock()
	if s.lastLaunch != nil {
		return *s.lastLaunch
	}
	return LaunchResult{}
}

// PID returns the launched agent process id, or 0 before a successful start.
func (s *AgentSupervisor) PID() int {
	s.stateLock.RLock()
	defer s.stateLock.RUnlock()
	if s.cmd != nil && s.cmd.Process != nil {
		return s.cmd.Process.Pid
	}
	return 0
}

// CleanupFailedLaunch tears down a half-initialized launch and reports it as an
// unexpected process exit so the control plane can record the error and retry.
func (s *AgentSupervisor) CleanupFailedLaunch(errMsg string) {
	s.cleanupFailedLaunch(errMsg)
}

func (s *AgentSupervisor) cleanupFailedLaunch(errMsg string) {
	if s.eventSink != nil {
		s.eventSink.SendOutput(fmt.Sprintf("[ACP] Launch failed: %s — terminating agent", errMsg), "stderr")
	}
	_, _ = s.TerminateQuietly()
	s.completeOnce.Do(func() {
		if s.eventSink != nil {
			s.eventSink.SendComplete(CompletionInfo{
				ExitCode: -1,
				Reason:   fmt.Sprintf("ACP agent launch failed: %s", errMsg),
			})
		}
	})
}

type queuedPrompt struct {
	prompt     string
	isSteering bool
}

type PromptResult struct {
	StopReason string
	Error      error
	ErrMessage string
}

// Prompt sends a session/prompt turn. A prompt arriving while another turn is
// already in flight is queued and delivered as a follow-up turn once the current
// turn completes.
func (s *AgentSupervisor) Prompt(taskPrompt string) (*PromptResult, error) {
	return s.submitPrompt(taskPrompt, false)
}

// Steer interrupts the in-flight turn (via session/cancel) and queues the
// steering prompt to be delivered as a follow-up session/prompt turn. If no
// turn is in flight, the steering prompt is sent directly.
func (s *AgentSupervisor) Steer(taskPrompt string) (*PromptResult, error) {
	return s.submitPrompt(taskPrompt, true)
}

func (s *AgentSupervisor) submitPrompt(taskPrompt string, isSteering bool) (*PromptResult, error) {
	session := s.Session()
	if session == nil {
		return nil, fmt.Errorf("no active session")
	}

	s.promptMu.Lock()
	if s.promptInFlight {
		s.queuedPrompts = append(s.queuedPrompts, queuedPrompt{
			prompt:     taskPrompt,
			isSteering: isSteering,
		})
		s.promptMu.Unlock()
		if isSteering {
			// Interrupt the active turn so the steering is delivered promptly
			// rather than after the current turn completes naturally.
			if err := s.cancelSession(session, "user_interrupted"); err != nil {
				log.Printf("[Supervisor] Warning: failed to cancel in-flight turn for steering: %v", err)
			}
		}
		return &PromptResult{}, nil
	}
	s.promptInFlight = true
	s.promptMu.Unlock()

	result, err := s.runPromptTurn(session, taskPrompt, isSteering)

	for {
		s.promptMu.Lock()
		if len(s.queuedPrompts) == 0 {
			s.promptInFlight = false
			s.promptMu.Unlock()
			break
		}
		next := s.queuedPrompts[0]
		s.queuedPrompts = s.queuedPrompts[1:]
		s.promptMu.Unlock()

		turnResult, turnErr := s.runPromptTurn(session, next.prompt, next.isSteering)
		switch {
		case turnErr != nil:
			log.Printf("[Supervisor] Warning: queued steering prompt failed: %v", turnErr)
		case turnResult != nil && turnResult.Error != nil:
			log.Printf("[Supervisor] Warning: queued steering prompt failed: %v", turnResult.Error)
		case turnResult != nil:
			// Track the final follow-up turn's stop reason so the caller reports
			// the true terminal state (e.g. end_turn) rather than the interrupted
			// turn's cancelled marker.
			result = turnResult
		}
	}

	return result, err
}

// cancelSession sends a session/cancel notification to interrupt the active turn.
// The reason is a non-standard extension tolerated by agents that surface it;
// the notification remains a valid cancel even when the agent ignores the field.
func (s *AgentSupervisor) cancelSession(session *acp.AcpSession, reason string) error {
	transport := s.transport
	if session == nil || session.SessionID == "" || transport == nil {
		return fmt.Errorf("no active session to cancel")
	}

	params := map[string]interface{}{
		"sessionId": session.SessionID,
	}
	if reason != "" {
		params["reason"] = reason
	}
	cancelNotif := map[string]interface{}{
		"jsonrpc": "2.0",
		"method":  "session/cancel",
		"params":  params,
	}
	return transport.WriteResponse(cancelNotif)
}

func (s *AgentSupervisor) runPromptTurn(
	session *acp.AcpSession, taskPrompt string, isSteering bool) (*PromptResult, error) {
	if err := s.SetStatePrompting(); err != nil {
		return nil, err
	}

	if isSteering && s.eventSink != nil {
		actionID := fmt.Sprintf("steering-ack-%d", time.Now().UnixNano())
		s.eventSink.SendActivity(acp.Activity{
			ActivityType: acp.ActivityTypeMessage,
			Description:  "Received updated guidance.  Working on it",
			ActionID:     actionID,
			Status:       acp.ActivityCompleted,
			Detail: acp.ActivityDetail{
				Role:      "assistant",
				MessageID: actionID,
			},
		})
	}

	promptBlocks := []interface{}{
		map[string]interface{}{
			"type": "text",
			"text": taskPrompt,
		},
	}

	promptReq := acp.AcpSessionPromptRequest{
		SessionID: session.SessionID,
		Prompt:    promptBlocks,
	}

	// session/prompt has no fixed deadline: the agent may legitimately work for
	// an arbitrarily long time (tool calls, multi-turn LLM loops, etc.) and reports
	// progress via session/update notifications rather than by responding quickly.
	// We only fail if the agent process itself dies (stdout closes) before responding.
	resp, err := session.Transport.SendRequestUntilClosed("session/prompt", promptReq)

	if setErr := s.SetStateSessionActive(); setErr != nil {
		log.Printf("[Supervisor] Warning: failed to set state to SessionActive: %v", setErr)
	}

	if s.handler != nil {
		s.handler.CloseChunkRun("prompt turn ended")
	}

	if err != nil {
		return &PromptResult{Error: fmt.Errorf("ACP session/prompt failed: %w", err)}, nil
	}

	if errObj, ok := resp["error"].(map[string]interface{}); ok {
		result := &PromptResult{Error: fmt.Errorf("ACP session/prompt error: %v", errObj)}
		if msg, ok := errObj["message"].(string); ok {
			result.ErrMessage = msg
			result.Error = fmt.Errorf("ACP session/prompt error: %s", msg)
		}
		return result, nil
	}

	var stopReason string
	if result, ok := resp["result"].(map[string]interface{}); ok {
		if sr, ok := result["stopReason"].(string); ok {
			stopReason = sr
		}
	}

	return &PromptResult{StopReason: stopReason}, nil
}
