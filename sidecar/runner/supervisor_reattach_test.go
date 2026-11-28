package runner

import (
	"context"
	"errors"
	"kratis-connector/acp"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

// launchMockScript runs a mock agent that answers the handshake from a supplied
// shell body and then idles, returning the launch result.
func launchMockScript(t *testing.T, body string, resumeSessionID string) (LaunchResult, *mockEventSink) {
	t.Helper()
	tempDir := t.TempDir()
	scriptPath := tempDir + "/agent.sh"
	if err := writeScript(scriptPath, "#!/bin/bash\n"+body+"\nsleep 30\n"); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	terminals := acp.NewTerminalManager(tempDir)
	sup := NewAgentSupervisor(tempDir, terminals, sink)
	SetTestTimeouts(sup)
	sup.SetResumeSessionID(resumeSessionID)

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "/bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	result, err := sup.Launch(cmd)
	if err != nil {
		t.Fatalf("Launch failed: %v", err)
	}
	t.Cleanup(func() { _, _ = sup.Terminate() })
	return *result, sink
}

const initWithResume = `read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"serverInfo":{"name":"ra","version":"1"},"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"resume":{}}}},"id":1}'`

const initWithLoad = `read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"serverInfo":{"name":"ra","version":"1"},"agentCapabilities":{"loadSession":true}},"id":1}'`

const initNoReattach = `read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"serverInfo":{"name":"ra","version":"1"},"agentCapabilities":{}},"id":1}'`

func TestLaunchResumesWhenResumeSupported(t *testing.T) {
	body := initWithResume + `
read -r line
echo '{"jsonrpc":"2.0","result":{},"id":2}'`

	result, _ := launchMockScript(t, body, "stored-session")
	if !result.Resumed {
		t.Error("expected Resumed=true for session/resume")
	}
	if result.Session.SessionID != "stored-session" {
		t.Errorf("expected stored session id, got %q", result.Session.SessionID)
	}
}

func TestLaunchLoadsWhenOnlyLoadSessionSupported(t *testing.T) {
	body := initWithLoad + `
read -r line
echo '{"jsonrpc":"2.0","result":{},"id":2}'`

	result, sink := launchMockScript(t, body, "stored-session")
	if !result.Resumed {
		t.Error("expected Resumed=true for session/load")
	}
	if result.Session.SessionID != "stored-session" {
		t.Errorf("expected stored session id, got %q", result.Session.SessionID)
	}
	sink.mu.Lock()
	defer sink.mu.Unlock()
	joined := strings.Join(sink.outputLines, "\n")
	if !strings.Contains(joined, "session/load") {
		t.Error("expected session/load path in output")
	}
}

func TestLaunchFallsBackToNewWhenResumeFails(t *testing.T) {
	body := initWithResume + `
read -r line
echo '{"jsonrpc":"2.0","error":{"code":-32000,"message":"unknown session"},"id":2}'
read -r line
echo '{"jsonrpc":"2.0","result":{"sessionId":"fresh-session"},"id":3}'`

	result, _ := launchMockScript(t, body, "stored-session")
	if result.Resumed {
		t.Error("expected Resumed=false after a failed re-attach")
	}
	if result.Session.SessionID != "fresh-session" {
		t.Errorf("expected fresh session id, got %q", result.Session.SessionID)
	}
}

func TestLaunchCreatesNewWhenNoStoredSession(t *testing.T) {
	body := initWithResume + `
read -r line
echo '{"jsonrpc":"2.0","result":{"sessionId":"new-session"},"id":2}'`

	result, _ := launchMockScript(t, body, "")
	if result.Resumed {
		t.Error("expected Resumed=false without a stored session")
	}
	if result.Session.SessionID != "new-session" {
		t.Errorf("expected new session id, got %q", result.Session.SessionID)
	}
}

func TestLaunchCreatesNewWhenReattachUnsupported(t *testing.T) {
	body := initNoReattach + `
read -r line
echo '{"jsonrpc":"2.0","result":{"sessionId":"new-session"},"id":2}'`

	result, _ := launchMockScript(t, body, "stored-session")
	if result.Resumed {
		t.Error("expected Resumed=false when the agent supports no re-attach")
	}
	if result.Session.SessionID != "new-session" {
		t.Errorf("expected new session id, got %q", result.Session.SessionID)
	}
}

// TestLaunchKeepsMetadataUpdatesOnFreshSession: a fresh session must not arm
// replay suppression, so agent metadata sent right after session/new is
// captured instead of dropped.
func TestLaunchKeepsMetadataUpdatesOnFreshSession(t *testing.T) {
	tempDir := t.TempDir()
	scriptPath := tempDir + "/agent.sh"
	body := initNoReattach + `
read -r line
echo '{"jsonrpc":"2.0","result":{"sessionId":"new-session"},"id":2}'
echo '{"jsonrpc":"2.0","method":"session/update","params":{"update":{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"review"}]}}}'
sleep 30
`
	if err := writeScript(scriptPath, "#!/bin/bash\n"+body+"\n"); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	terminals := acp.NewTerminalManager(tempDir)
	sup := NewAgentSupervisor(tempDir, terminals, sink)
	SetTestTimeouts(sup)

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "/bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	if _, err := sup.Launch(cmd); err != nil {
		t.Fatalf("Launch failed: %v", err)
	}
	t.Cleanup(func() { _, _ = sup.Terminate() })

	deadline := time.Now().Add(2 * time.Second)
	for {
		if metadata := sup.handler.SessionMetadata(); len(metadata["available_commands_update"]) == 1 {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf(
				"available_commands_update must be captured on a fresh session, got %+v",
				sup.handler.SessionMetadata())
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// TestLaunchSuppressesAsyncHistoryReplayUntilWireQuiet: a transcript replay
// arriving after the session/load response (Gemini CLI streams its history
// asynchronously) must stay suppressed until the wire goes quiet, and live
// traffic must flow afterwards.
func TestLaunchSuppressesAsyncHistoryReplayUntilWireQuiet(t *testing.T) {
	originalQuiet := attachReplayQuietWindow
	attachReplayQuietWindow = 150 * time.Millisecond
	t.Cleanup(func() { attachReplayQuietWindow = originalQuiet })

	tempDir := t.TempDir()
	scriptPath := tempDir + "/agent.sh"
	body := initWithLoad + `
read -r line
echo '{"jsonrpc":"2.0","result":{},"id":2}'
echo '{"jsonrpc":"2.0","method":"session/update","params":{"update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"replayed history"}}}}'
read -r line
echo '{"jsonrpc":"2.0","result":{"stopReason":"end_turn"},"id":3}'
echo '{"jsonrpc":"2.0","method":"session/update","params":{"update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"live turn text"}}}}'
sleep 30
`
	if err := writeScript(scriptPath, "#!/bin/bash\n"+body+"\n"); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	terminals := acp.NewTerminalManager(tempDir)
	sup := NewAgentSupervisor(tempDir, terminals, sink)
	SetTestTimeouts(sup)
	sup.SetResumeSessionID("stored-session")

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "/bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	// Launch returns only after the replay drained and the wire went quiet.
	if _, err := sup.Launch(cmd); err != nil {
		t.Fatalf("Launch failed: %v", err)
	}
	t.Cleanup(func() { _, _ = sup.Terminate() })

	sink.mu.Lock()
	relayed := len(sink.activities)
	sink.mu.Unlock()
	if relayed != 0 {
		t.Fatalf("async history replay must stay suppressed until the wire goes quiet, got activities: %+v", sink.activities)
	}

	if _, err := sup.Prompt("task", ""); err != nil {
		t.Fatalf("Prompt failed: %v", err)
	}

	// Live traffic after the attach window flows again.
	deadline := time.Now().Add(5 * time.Second)
	for {
		sink.mu.Lock()
		live := false
		for _, a := range sink.activities {
			if a.Description == "live turn text" {
				live = true
			}
		}
		sink.mu.Unlock()
		if live {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("expected the live turn text to be relayed after the prompt, got activities: %+v", sink.activities)
		}
		time.Sleep(10 * time.Millisecond)
	}

	sink.mu.Lock()
	defer sink.mu.Unlock()
	for _, a := range sink.activities {
		if strings.Contains(a.Description, "replayed history") {
			t.Errorf("replayed history leaked into activities: %+v", a)
		}
	}
}

// TestLaunchSessionLoadExtendsWhileWireActive verifies that a slow session/load
// that streams replay notifications longer than SessionLoadIdleTimeout is NOT
// timed out while wire traffic keeps arriving, and suppresses all replay.
func TestLaunchSessionLoadExtendsWhileWireActive(t *testing.T) {
	originalQuiet := attachReplayQuietWindow
	attachReplayQuietWindow = 100 * time.Millisecond
	t.Cleanup(func() { attachReplayQuietWindow = originalQuiet })

	tempDir := t.TempDir()
	scriptPath := tempDir + "/agent.sh"
	body := `#!/bin/bash
read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true},"agentInfo":{"name":"gemini-cli","version":"0.71.1"}},"id":1}'
read -r line
for i in $(seq 1 9); do
  sleep 0.08
  echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"stored-session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"replayed chunk"}}}}'
done
echo '{"jsonrpc":"2.0","result":{},"id":2}'
sleep 30
`
	if err := writeScript(scriptPath, body); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	sup := NewAgentSupervisor(tempDir, acp.NewTerminalManager(tempDir), sink)
	SetTestTimeouts(sup)
	sup.Timeouts.SessionLoadIdleTimeout = 250 * time.Millisecond
	sup.SetResumeSessionID("stored-session")

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "/bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	result, err := sup.Launch(cmd)
	if err != nil {
		t.Fatalf("Launch should succeed while session/load streams updates past idle timeout, got: %v", err)
	}
	t.Cleanup(func() { _, _ = sup.Terminate() })

	if !result.Resumed {
		t.Error("expected Resumed=true")
	}
	if result.Session.SessionID != "stored-session" {
		t.Errorf("expected SessionID 'stored-session', got %q", result.Session.SessionID)
	}

	sink.mu.Lock()
	defer sink.mu.Unlock()
	for _, a := range sink.activities {
		if strings.Contains(a.Description, "replayed chunk") {
			t.Errorf("replayed chunk leaked into activities: %+v", a)
		}
	}
}

// TestLaunchSessionLoadExtendsWhileProcessActive verifies that a session/load
// that emits zero stdout while parsing/resuming longer than SessionLoadIdleTimeout
// stays alive as long as the agent process group shows CPU/IO progress.
func TestLaunchSessionLoadExtendsWhileProcessActive(t *testing.T) {
	originalQuiet := attachReplayQuietWindow
	attachReplayQuietWindow = 80 * time.Millisecond
	t.Cleanup(func() { attachReplayQuietWindow = originalQuiet })

	tempDir := t.TempDir()
	scriptPath := tempDir + "/agent.sh"
	body := `#!/bin/bash
read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true},"agentInfo":{"name":"gemini-cli","version":"0.71.1"}},"id":1}'
read -r line
sleep 0.7
echo '{"jsonrpc":"2.0","result":{},"id":2}'
sleep 30
`
	if err := writeScript(scriptPath, body); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	sup := NewAgentSupervisor(tempDir, acp.NewTerminalManager(tempDir), sink)
	SetTestTimeouts(sup)
	sup.Timeouts.SessionLoadIdleTimeout = 250 * time.Millisecond
	sup.SetResumeSessionID("stored-session")

	var ticks atomic.Uint64
	sup.processActivityProbe = func(pgid int) (processActivitySample, bool) {
		if pgid <= 0 {
			return processActivitySample{}, false
		}
		return processActivitySample{cpuTicks: ticks.Add(10)}, true
	}

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "/bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	result, err := sup.Launch(cmd)
	if err != nil {
		t.Fatalf("Launch should succeed while process activity advances past idle timeout, got: %v", err)
	}
	t.Cleanup(func() { _, _ = sup.Terminate() })

	if !result.Resumed {
		t.Error("expected Resumed=true")
	}
	if result.Session.SessionID != "stored-session" {
		t.Errorf("expected SessionID 'stored-session', got %q", result.Session.SessionID)
	}
}

// TestLaunchSessionLoadAbortsWhenIdleAndDoesNotReuseProcess verifies that a
// stalled session/load (zero wire and zero process activity) aborts with
// ErrReattachAborted, terminates the wedged process, and never sends
// session/new to the tainted process.
func TestLaunchSessionLoadAbortsWhenIdleAndDoesNotReuseProcess(t *testing.T) {
	tempDir := t.TempDir()
	newCalledFile := filepath.Join(tempDir, "session_new_called")
	scriptPath := tempDir + "/agent.sh"
	body := `#!/bin/bash
read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true},"agentInfo":{"name":"gemini-cli","version":"0.71.1"}},"id":1}'
read -r line
if read -r -t 2 next_line; then
  touch "` + newCalledFile + `"
fi
sleep 30
`
	if err := writeScript(scriptPath, body); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	sup := NewAgentSupervisor(tempDir, acp.NewTerminalManager(tempDir), sink)
	SetTestTimeouts(sup)
	sup.Timeouts.SessionLoadIdleTimeout = 250 * time.Millisecond
	sup.SetResumeSessionID("stored-session")
	sup.processActivityProbe = func(int) (processActivitySample, bool) {
		return processActivitySample{cpuTicks: 42, ioBytes: 100}, true
	}

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "/bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	_, err := sup.Launch(cmd)
	if !errors.Is(err, ErrReattachAborted) {
		t.Fatalf("expected ErrReattachAborted, got %v", err)
	}
	if _, statErr := os.Stat(newCalledFile); statErr == nil {
		t.Fatal("session/new must NOT be sent to a process after session/load stalled")
	}

	sink.mu.Lock()
	completeCalls := len(sink.completions)
	sink.mu.Unlock()
	if completeCalls != 0 {
		t.Errorf("expected no premature env.complete on aborted reattach, got %d", completeCalls)
	}
}

// TestLaunchSessionLoadAbortsImmediatelyOnProcessExit verifies that if the
// agent exits mid-session/load, Launch fails promptly with ErrReattachAborted
// without waiting for SessionLoadIdleTimeout or emitting premature env.complete.
func TestLaunchSessionLoadAbortsImmediatelyOnProcessExit(t *testing.T) {
	tempDir := t.TempDir()
	scriptPath := tempDir + "/agent.sh"
	body := `#!/bin/bash
read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true},"agentInfo":{"name":"gemini-cli","version":"0.71.1"}},"id":1}'
read -r line
exit 1
`
	if err := writeScript(scriptPath, body); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	sup := NewAgentSupervisor(tempDir, acp.NewTerminalManager(tempDir), sink)
	SetTestTimeouts(sup)
	sup.Timeouts.SessionLoadIdleTimeout = 5 * time.Second
	sup.SetResumeSessionID("stored-session")

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "/bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	start := time.Now()
	_, err := sup.Launch(cmd)
	elapsed := time.Since(start)
	if !errors.Is(err, ErrReattachAborted) {
		t.Fatalf("expected ErrReattachAborted, got %v", err)
	}
	if elapsed >= 2*time.Second {
		t.Errorf("expected prompt exit abort without waiting for idle timeout, took %v", elapsed)
	}

	sink.mu.Lock()
	completeCalls := len(sink.completions)
	sink.mu.Unlock()
	if completeCalls != 0 {
		t.Errorf("expected no premature env.complete on aborted reattach, got %d", completeCalls)
	}
}

// TestLaunchSessionLoadAbortsWhenRootExitsWithDescendantHoldingStdout verifies
// that if the root agent process exits while a same-pgid descendant keeps stdout
// open and continues emitting activity, sendReattachRequest observes root death
// and aborts promptly instead of waiting indefinitely.
func TestLaunchSessionLoadAbortsWhenRootExitsWithDescendantHoldingStdout(t *testing.T) {
	tempDir := t.TempDir()
	scriptPath := tempDir + "/agent.sh"
	body := `#!/bin/bash
read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true},"agentInfo":{"name":"gemini-cli","version":"0.71.1"}},"id":1}'
read -r line
(
  for i in $(seq 1 50); do
    sleep 0.1
    echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"stored-session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"orphan"}}}}'
  done
) &
exit 0
`
	if err := writeScript(scriptPath, body); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	sup := NewAgentSupervisor(tempDir, acp.NewTerminalManager(tempDir), sink)
	SetTestTimeouts(sup)
	sup.Timeouts.SessionLoadIdleTimeout = 5 * time.Second
	sup.SetResumeSessionID("stored-session")

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "exec /bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	start := time.Now()
	_, err := sup.Launch(cmd)
	elapsed := time.Since(start)
	if !errors.Is(err, ErrReattachAborted) {
		t.Fatalf("expected ErrReattachAborted, got %v", err)
	}
	if elapsed >= 3*time.Second {
		t.Errorf("expected prompt abort when root exits despite descendant holding stdout open, took %v", elapsed)
	}

	sink.mu.Lock()
	completeCalls := len(sink.completions)
	sink.mu.Unlock()
	if completeCalls != 0 {
		t.Errorf("expected no premature env.complete on aborted reattach, got %d", completeCalls)
	}
}

// TestLaunchAwaitAttachSettledRespectsSettleCap verifies that an agent emitting
// updates faster than attachReplayQuietWindow after session/load responds
// hits attachReplaySettleCap instead of blocking Launch forever.
func TestLaunchAwaitAttachSettledRespectsSettleCap(t *testing.T) {
	originalQuiet := attachReplayQuietWindow
	originalCap := attachReplaySettleCap
	attachReplayQuietWindow = 200 * time.Millisecond
	attachReplaySettleCap = 300 * time.Millisecond
	t.Cleanup(func() {
		attachReplayQuietWindow = originalQuiet
		attachReplaySettleCap = originalCap
	})

	tempDir := t.TempDir()
	scriptPath := tempDir + "/agent.sh"
	body := `#!/bin/bash
read -r line
echo '{"jsonrpc":"2.0","result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true},"agentInfo":{"name":"chatty","version":"1.0"}},"id":1}'
read -r line
echo '{"jsonrpc":"2.0","result":{},"id":2}'
for i in $(seq 1 20); do
  sleep 0.05
  echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"stored-session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"chatty"}}}}'
done
sleep 30
`
	if err := writeScript(scriptPath, body); err != nil {
		t.Fatalf("failed to write script: %v", err)
	}

	sink := &mockEventSink{
		permCancelChan: make(chan struct{}),
		permResponse:   make(chan bool, 1),
	}
	sup := NewAgentSupervisor(tempDir, acp.NewTerminalManager(tempDir), sink)
	SetTestTimeouts(sup)
	sup.SetResumeSessionID("stored-session")

	cmd := exec.CommandContext(context.Background(), "sh", "-c", "/bin/bash "+scriptPath)
	cmd.Dir = tempDir
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	start := time.Now()
	result, err := sup.Launch(cmd)
	elapsed := time.Since(start)
	if err != nil {
		t.Fatalf("Launch failed: %v", err)
	}
	t.Cleanup(func() { _, _ = sup.Terminate() })

	if !result.Resumed {
		t.Error("expected Resumed=true")
	}
	if elapsed >= 2*time.Second {
		t.Errorf("expected Launch to return around settle cap (~300ms), took %v", elapsed)
	}
}

func TestParseProcStatAndIO(t *testing.T) {
	statLine := "12345 (node (worker 1)) S 12300 12300 12300 0 -1 4194304 10 0 0 0 150 25 30 5 20 0 1 0 1000 0 0 0 0"
	state, pgrp, ticks, ok := parseProcStat(statLine)
	if !ok {
		t.Fatal("expected parseProcStat to succeed")
	}
	if state != 'S' {
		t.Errorf("expected state 'S', got %q", state)
	}
	if pgrp != 12300 {
		t.Errorf("expected pgrp 12300, got %d", pgrp)
	}
	if ticks != 210 {
		t.Errorf("expected 150+25+30+5=210 ticks, got %d", ticks)
	}

	ioContent := "rchar: 4096\nwchar: 1024\nsyscr: 5\nread_bytes: 0\n"
	if got := parseProcIO(ioContent); got != 5120 {
		t.Errorf("expected 5120 io bytes, got %d", got)
	}
}
