package rpc

import (
	"context"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"

	"kratis-connector/runner"
)

// volatileSocketEnvVars are per-process socket variables that must never
// persist in the shared env file: each sidecar restart generates fresh paths.
var volatileSocketEnvVars = []string{CliSocketEnvVar, ShareSocketEnvVar, PrSocketEnvVar, SkillSocketEnvVar}

// volatileSocketEnvPattern matches the export/declare line for any volatile socket variable
// without matching unrelated exported variables whose values happen to mention the name.
const volatileSocketEnvPattern = `^(declare -x |export )?KRATIS_(CLI|SHARE|PR|SKILL)_SOCKET=`

func persistEnvWriteSnippet(path string) string {
	return fmt.Sprintf("{ export -p | grep -vE '%s' || true; } > %s", volatileSocketEnvPattern, path)
}

// volatileSocketUnsetRestore returns shell that drops any volatile socket
// variables inherited from a stale env file and re-exports the current values.
func volatileSocketUnsetRestore(env []string) string {
	restore := make([]string, 0, len(volatileSocketEnvVars))
	for _, name := range volatileSocketEnvVars {
		for _, entry := range env {
			if strings.HasPrefix(entry, name+"=") {
				restore = append(restore, name+"="+shellSingleQuote(strings.TrimPrefix(entry, name+"=")))
				break
			}
		}
	}
	snippet := "unset " + strings.Join(volatileSocketEnvVars, " ")
	if len(restore) > 0 {
		snippet += " && export " + strings.Join(restore, " ")
	}
	return snippet
}

func writeAtomicFile(path string, contents []byte, mode os.FileMode) error {
	tmp, err := os.CreateTemp(filepath.Dir(path), ".kratis-cli-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	if _, err := tmp.Write(contents); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Chmod(mode); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpName)
		return err
	}
	if err := os.Rename(tmpName, path); err != nil {
		_ = os.Remove(tmpName)
		return err
	}
	return nil
}

// ExecuteExec runs a shell command in the workspace, streams output via env.output,
// and returns exit code. When PersistEnv is true, a persisted environment file
// (stored outside the git workspace) is sourced before and rewritten after the
// command so subsequent steps inherit exports.
func (c *Client) ExecuteExec(params ExecParams, reqID interface{}) {
	if params.Command == "" {
		c.sendSuccessResponse(reqID, ExecResult{
			Status:   ExecFailed,
			ExitCode: 1,
			Error:    "command is required",
		})
		return
	}

	execID := params.ExecutionID
	if execID != "" {
		c.mu.Lock()
		c.currentExecutionID = execID
		c.mu.Unlock()
	} else {
		c.mu.Lock()
		execID = c.currentExecutionID
		c.mu.Unlock()
	}

	execEnv := c.prepareAgentEnv()

	envFile := c.envFilePath()
	workspace := c.resolveWorkspace()

	cmdStr := params.Command
	if params.PersistEnv {
		// Create env file once; subsequent execs source and rewrite it
		if _, err := os.Stat(envFile); os.IsNotExist(err) {
			initEnvCmd := fmt.Sprintf("mkdir -p %s && %s", filepath.Dir(envFile), persistEnvWriteSnippet(envFile))
			c.mu.Lock()
			c.executor.Dir = workspace
			c.executor.Env = execEnv
			c.mu.Unlock()
			_, _ = c.executor.Execute(context.Background(), initEnvCmd, nil)
		}

		cmdStr = fmt.Sprintf(
			"set -a && . %s 2>/dev/null; set +a && %s && %s && set -a && %s; set +a",
			envFile, volatileSocketUnsetRestore(execEnv), params.Command, persistEnvWriteSnippet(envFile),
		)
	}

	outputCallback := func(ol runner.OutputLine) {
		log.Printf("[Exec] [%s] %s", ol.Stream, ol.Line)
		c.appendTerminalLog(ol.Stream, ol.Line)
		_ = c.sendNotification("env.output", OutputParams{
			Line:        ol.Line,
			Stream:      OutputStream(ol.Stream),
			ExecutionID: execID,
		})
	}

	c.mu.Lock()
	c.executor.Dir = workspace
	c.executor.Env = execEnv
	c.mu.Unlock()

	exitCode, err := c.executor.Execute(context.Background(), cmdStr, outputCallback)

	var errStr string
	if err != nil {
		errStr = err.Error()
	}

	status := ExecCompleted
	if err != nil || exitCode != 0 {
		status = ExecFailed
	}

	c.TriggerDiffCheck()

	c.sendSuccessResponse(reqID, ExecResult{
		Status:   status,
		ExitCode: exitCode,
		Error:    errStr,
	})
}
