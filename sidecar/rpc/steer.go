package rpc

import (
	"fmt"
	"log"
)

// steeringPrefix frames every steering turn; carried over unchanged from the
// acp_prompt steering branch this handler replaces.
const steeringPrefix = "[User provided additional information. Please consider this alongside all previous prompts]\n\n"

// ExecuteSteer logs the guidance entry in ACTIVE_TASK.md and delivers the prompt
// through the supervisor's steering path, which interrupts any in-flight turn and
// queues this one as a follow-up. Acknowledged immediately like a prompt dispatch,
// because the terminal outcome still arrives via env.acp_prompt_complete.
func (c *Client) ExecuteSteer(params SteerParams, reqID interface{}) {
	executionID := params.ExecutionID
	if executionID != "" {
		c.mu.Lock()
		c.currentExecutionID = executionID
		// A new chain supersedes any stored completion from a finished one; the
		// new chain reports its own.
		c.pendingPromptComplete = nil
		c.mu.Unlock()
	} else {
		c.mu.Lock()
		executionID = c.currentExecutionID
		c.mu.Unlock()
	}

	// Log first so a retry after a failed delivery converges without a duplicate entry.
	c.logSteer(params.TaskPrompt)

	sup := c.currentSupervisor()
	if sup == nil || sup.Session() == nil {
		c.sendSuccessResponse(reqID, SteerResult{
			Status: PromptFailed,
			Error:  "no active ACP session found",
		})
		return
	}
	// Capture the session once: AgentSupervisor.Session turns nil when the agent
	// process exits during the steer, and re-dereferencing it after the turn
	// would nil-panic off the handler goroutine.
	session := sup.Session()

	c.SendOutput(fmt.Sprintf("[ACP] Steering session (task length: %d chars)", len(params.TaskPrompt)), "stdout")
	c.sendSuccessResponse(reqID, SteerResult{Status: PromptAccepted})

	steerPrompt := steeringPrefix + params.TaskPrompt
	result, err := sup.Steer(steerPrompt)

	c.finishPromptTurn(sup, session.SessionID, executionID, false, result, err)
}

// ExecuteApplySkills replaces the skills block in ACTIVE_TASK.md with the catalog
// the control plane resolved. A failed splice is a failed result, not a crash.
func (c *Client) ExecuteApplySkills(params ApplySkillsParams, reqID interface{}) {
	if params.ExecutionID != "" {
		c.mu.Lock()
		c.currentExecutionID = params.ExecutionID
		c.mu.Unlock()
	}
	if err := c.applySkills(params.Skills); err != nil {
		log.Printf("[ACP] ApplySkills failed for execution %s: %v", params.ExecutionID, err)
		c.sendSuccessResponse(reqID, ApplySkillsResult{
			Status: ApplySkillsFailed,
			Error:  err.Error(),
		})
		return
	}
	c.sendSuccessResponse(reqID, ApplySkillsResult{Status: ApplySkillsApplied})
}
