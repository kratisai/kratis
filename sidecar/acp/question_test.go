package acp

import (
	"encoding/json"
	"testing"
)

func questionUpdate(sessionUpdate, status string, rawInput string) map[string]interface{} {
	update := map[string]interface{}{
		"sessionUpdate": sessionUpdate,
		"kind":          "other",
		"title":         "question",
		"toolCallId":    "call-question-1",
		"status":        status,
		"locations":     []interface{}{},
	}
	if rawInput != "" {
		update["rawInput"] = json.RawMessage(rawInput)
	}
	return map[string]interface{}{"update": update}
}

func handleQuestionSessionUpdate(t *testing.T, h *Handler, sessionUpdate, status, rawInput string) {
	t.Helper()
	h.handleSessionUpdate(questionUpdate(sessionUpdate, status, rawInput))
}

const questionPayload = `{"questions":[{"question":"How should I proceed?","header":"Thread resolution","options":[{"label":"Replies only","description":"Post a reply to each thread"},{"label":"Stop here"}]}]}`

func TestParseQuestionTool_SignatureVariants(t *testing.T) {
	full := parseQuestionTool(map[string]any{
		"questions": []any{
			map[string]any{
				"question": "How should I proceed?",
				"header":   "Thread resolution",
				"options": []any{
					map[string]any{"label": "Replies only", "description": "Post a reply to each thread"},
					map[string]any{"label": "Stop here"},
				},
			},
		},
	})
	if full == nil {
		t.Fatal("expected question entries from full payload")
	}
	if len(full) != 1 {
		t.Fatalf("expected one entry, got %d", len(full))
	}
	entry := full[0]
	if entry.Question != "How should I proceed?" || entry.Header != "Thread resolution" {
		t.Errorf("unexpected entry %+v", entry)
	}
	if len(entry.Options) != 2 || entry.Options[0].Label != "Replies only" || entry.Options[0].Description != "Post a reply to each thread" {
		t.Errorf("unexpected options %+v", entry.Options)
	}

	if parseQuestionTool(map[string]any{}) != nil {
		t.Error("empty rawInput is not a question payload")
	}
	if parseQuestionTool(map[string]any{"questions": []any{}}) != nil {
		t.Error("empty questions array is not a question payload")
	}
	if parseQuestionTool(map[string]any{"questions": []any{map[string]any{"question": "  "}}}) != nil {
		t.Error("blank question text is not a question payload")
	}
	if parseQuestionTool(map[string]any{
		"questions": []any{map[string]any{"question": "ok", "options": []any{map[string]any{}}}},
	}) != nil {
		t.Error("option without a label is not translatable")
	}
	if parseQuestionTool(map[string]any{
		"questions": []any{map[string]any{"question": "ok", "options": "not-an-array"}},
	}) != nil {
		t.Error("non-array options must reject the payload")
	}
}

func TestQuestionToolCall_TranslatesToHitlQuestion(t *testing.T) {
	sink := &mockEventSink{cancelChan: make(chan struct{})}
	h := NewHandler(sink, nil, "")

	// Pending announcement carries no signature: no activity, no terminal noise.
	handleQuestionSessionUpdate(t, h, "tool_call", "pending", "")
	if len(sink.activities) != 0 || len(sink.questions) != 0 {
		t.Fatalf("pending call must stay silent, got %d activities %d questions", len(sink.activities), len(sink.questions))
	}

	// in_progress delivers the payload: question, [Question] line, no command row.
	handleQuestionSessionUpdate(t, h, "tool_call_update", "in_progress", questionPayload)
	if len(sink.questions) != 1 {
		t.Fatalf("expected one question delivery, got %d", len(sink.questions))
	}
	delivered := sink.questions[0]
	if delivered.actionID != "call-question-1" {
		t.Errorf("unexpected actionID %q", delivered.actionID)
	}
	if delivered.message != "How should I proceed?" {
		t.Errorf("unexpected message %q", delivered.message)
	}
	if delivered.form[HarnessQuestionFormMarker] != true {
		t.Error("expected the x-kratis-harness-question marker on the form")
	}
	if len(delivered.questions) != 1 {
		t.Fatalf("expected one normalized question, got %d", len(delivered.questions))
	}
	q := delivered.questions[0]
	if q.ID != "q1" || q.Title != "Thread resolution" || q.Description != "How should I proceed?" {
		t.Errorf("unexpected normalized question %+v", q)
	}
	if len(q.Options) != 2 || q.Options[0].ID != "o1" || q.Options[0].Label != "Replies only" {
		t.Errorf("unexpected normalized options %+v", q.Options)
	}
	if len(sink.activities) != 0 {
		t.Errorf("command shell must stay suppressed, got %d activities", len(sink.activities))
	}
	found := false
	for _, o := range sink.outputs {
		if o.line == "[Question] How should I proceed?" && o.stream == "stdout" {
			found = true
		}
	}
	if !found {
		t.Error("expected [Question] terminal line")
	}

	// Duplicate in_progress update: still one delivery.
	handleQuestionSessionUpdate(t, h, "tool_call_update", "in_progress", questionPayload)
	if len(sink.questions) != 1 {
		t.Fatalf("latch must prevent duplicate delivery, got %d", len(sink.questions))
	}

	// Terminal update: output reaches the terminal relay, no activity row.
	handleQuestionSessionUpdate(t, h, "tool_call_update", "completed", questionPayload)
	if len(sink.activities) != 0 {
		t.Errorf("terminal question must not emit an activity row, got %d", len(sink.activities))
	}
}

func TestQuestionToolCall_TerminalWithoutSignatureEmitsPlainRow(t *testing.T) {
	sink := &mockEventSink{cancelChan: make(chan struct{})}
	h := NewHandler(sink, nil, "")

	handleQuestionSessionUpdate(t, h, "tool_call", "pending", "")
	handleQuestionSessionUpdate(t, h, "tool_call_update", "completed", `{}`)
	if len(sink.questions) != 0 {
		t.Error("no question expected without a signature")
	}
	if len(sink.activities) != 1 {
		t.Fatalf("expected the deferred shell to emit at terminal status, got %d", len(sink.activities))
	}
	act := sink.activities[0]
	if act.activityType != ActivityTypeCommand || act.description != "question" || act.actionID != "call-question-1" {
		t.Errorf("unexpected shell row %+v", act)
	}
}

func TestQuestionGate_LeavesOtherToolCallsAlone(t *testing.T) {
	sink := &mockEventSink{cancelChan: make(chan struct{})}
	h := NewHandler(sink, nil, "")

	h.handleSessionUpdate(commandUpdate("tool_call", "pending"))
	h.handleSessionUpdate(commandUpdate("tool_call_update", "in_progress"))
	if len(sink.questions) != 0 {
		t.Error("goal_report must not be translated")
	}
	if len(sink.activities) != 2 {
		t.Errorf("expected normal command rows, got %d", len(sink.activities))
	}
}

func TestQuestionToolCall_MultiQuestionPayload(t *testing.T) {
	sink := &mockEventSink{cancelChan: make(chan struct{})}
	h := NewHandler(sink, nil, "")

	handleQuestionSessionUpdate(t, h, "tool_call_update", "in_progress", `{"questions":[
		{"question":"Resolve threads?","header":"Resolution","options":[{"label":"Resolve all"}]},
		{"question":"Post a summary comment?","options":[{"label":"Post it"},{"label":"Skip"}]}
	]}`)
	if len(sink.questions) != 1 {
		t.Fatalf("expected one delivery, got %d", len(sink.questions))
	}
	delivered := sink.questions[0]
	if delivered.message != "Resolve threads?\n\nPost a summary comment?" {
		t.Errorf("unexpected joined message %q", delivered.message)
	}
	if len(delivered.questions) != 2 {
		t.Fatalf("expected two normalized questions, got %d", len(delivered.questions))
	}
	second := delivered.questions[1]
	if second.ID != "q2" || second.Title != "Post a summary comment?" || second.Description != "" {
		t.Errorf("headerless question must fall back to the question text: %+v", second)
	}
}

func TestQuestionSuspect_MatchesOnlyQuestionTitle(t *testing.T) {
	if !isQuestionToolSuspect("other", "question") {
		t.Error("expected title match")
	}
	if !isQuestionToolSuspect("other", " Question ") {
		t.Error("expected case/space-insensitive title match")
	}
	if isQuestionToolSuspect("other", "suggest") {
		t.Error("suggest belongs to the suggestion gate")
	}
	if isQuestionToolSuspect("execute", "question") {
		t.Error("execute kinds are not question tool calls")
	}
}

func TestQuestionToolCall_SurfacesMultipleLimitationAndSuppressesTerminalRegression(t *testing.T) {
	sink := &mockEventSink{cancelChan: make(chan struct{})}
	h := NewHandler(sink, nil, "")

	payload := `{"questions":[{"question":"Pick targets","multiple":true,"options":[{"label":"A"},{"label":"B"}]}]}`
	handleQuestionSessionUpdate(t, h, "tool_call_update", "in_progress", payload)
	if len(sink.questions) != 1 || sink.questions[0].questions[0].Description == "" {
		t.Fatalf("expected multiple-choice hint in description, got %+v", sink.questions)
	}

	outputsBefore := len(sink.outputs)
	completedUpdate := questionUpdate("tool_call_update", "completed", payload)
	completedUpdate["update"].(map[string]interface{})["rawOutput"] = "User answered"
	h.handleSessionUpdate(completedUpdate)
	outputsAfterComplete := len(sink.outputs)
	if outputsAfterComplete <= outputsBefore {
		t.Fatalf("expected terminal relay on completed")
	}

	// Out-of-order late in_progress followed by duplicate completed must not regress status or re-emit.
	handleQuestionSessionUpdate(t, h, "tool_call_update", "in_progress", payload)
	h.mu.Lock()
	statusAfterLateInProgress := h.toolCalls["call-question-1"].Status
	h.mu.Unlock()
	if statusAfterLateInProgress != ActivityCompleted {
		t.Errorf("status regressed to %q after completed", statusAfterLateInProgress)
	}
	h.handleSessionUpdate(completedUpdate)
	if len(sink.outputs) != outputsAfterComplete {
		t.Errorf("terminal relay must not re-emit after status regression, got %d -> %d outputs",
			outputsAfterComplete, len(sink.outputs))
	}
}
