package rpc

import (
	"encoding/json"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"kratis-connector/acp"
)

func TestTranslateAcpElicitation_OneOfAndScalarRoundTrip(t *testing.T) {
	schema := map[string]any{
		"type":     "object",
		"required": []any{"approach", "retries"},
		"properties": map[string]any{
			"approach": map[string]any{
				"type":        "string",
				"title":       "Fix approach",
				"description": "How to handle nil inputs",
				"oneOf": []any{
					map[string]any{"const": "guard", "title": "Add guard", "description": "Throw early"},
					map[string]any{"const": "skip", "title": "Skip"},
				},
			},
			"retries": map[string]any{
				"type":  "integer",
				"title": "Retry count",
			},
		},
	}

	questions, propTypes, ok := translateAcpElicitation(schema)
	if !ok {
		t.Fatal("expected schema to translate to Kratis questions")
	}
	if len(questions) != 2 {
		t.Fatalf("expected 2 questions, got %d", len(questions))
	}
	if questions[0].ID != "approach" || len(questions[0].Options) != 3 || questions[0].Options[2].Kind != QuestionOptionCustom {
		t.Fatalf("unexpected approach question: %+v", questions[0])
	}
	if questions[1].ID != "retries" || len(questions[1].Options) != 1 || questions[1].Options[0].Kind != QuestionOptionCustom {
		t.Fatalf("unexpected retries question: %+v", questions[1])
	}

	resolved := map[string]any{
		"answers": map[string]any{
			"approach": map[string]any{"optionId": "custom", "kind": "custom", "text": "Use Optional"},
			"retries":  map[string]any{"optionId": "custom", "kind": "custom", "text": "3"},
		},
		"feedback": "Please keep it minimal",
	}
	acpContent, err := translateHitlContentToAcp(questions, propTypes, resolved)
	if err != nil {
		t.Fatalf("translateHitlContentToAcp: %v", err)
	}
	if acpContent["approach"] != "Use Optional" {
		t.Errorf("approach = %v, want 'Use Optional'", acpContent["approach"])
	}
	if acpContent["retries"] != int64(3) {
		t.Errorf("retries = %T(%v), want int64(3)", acpContent["retries"], acpContent["retries"])
	}
}

func TestCreateElicitation_TranslatesToQuestionsAndMapsAnswerBack(t *testing.T) {
	var captured HitlActivityParams
	srv := newTestServer(t, func(conn *websocket.Conn) {
		defer func() { _ = conn.Close() }()
		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				return
			}
			var req JsonRpcRequest
			if json.Unmarshal(msg, &req) != nil {
				continue
			}
			ackDiffSync(conn, req)
			if req.Method == "env.hitl_activity" {
				rawParams, _ := json.Marshal(req.Params)
				_ = json.Unmarshal(rawParams, &captured)
				raw, _ := json.Marshal(HitlActivityResult{
					Response: HitlAnswered,
					Content: map[string]any{
						"answers": map[string]any{
							"target": map[string]any{"optionId": "staging", "kind": "decision"},
						},
					},
				})
				_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: raw, ID: req.ID})
			}
		}
	})

	c := connectClient(t, wsURL(srv), "tok")
	defer c.Close()
	go c.readLoop(make(chan error, 1))

	res, err := c.CreateElicitation(acp.ElicitationRequest{
		ElicitationID: "el-2",
		Message:       "Pick environment",
		Mode:          "form",
		RequestedSchema: map[string]any{
			"type": "object",
			"properties": map[string]any{
				"target": map[string]any{
					"type": "string",
					"enum": []any{"staging", "prod"},
				},
			},
		},
	})
	if err != nil {
		t.Fatalf("CreateElicitation failed: %v", err)
	}
	if len(captured.Questions) != 1 || len(captured.Questions[0].Options) != 3 {
		t.Fatalf("expected translated question with custom option, got %+v", captured.Questions)
	}
	if res.Action != "accept" || res.Content["target"] != "staging" {
		t.Fatalf("unexpected ACP result: %+v", res)
	}
}

func TestDeliverSuggestion_IncludesQuestionsWithCustomOption(t *testing.T) {
	received := make(chan HitlActivityParams, 1)
	srv := newTestServer(t, func(conn *websocket.Conn) {
		defer func() { _ = conn.Close() }()
		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				return
			}
			var req JsonRpcRequest
			if json.Unmarshal(msg, &req) != nil || req.Method != "env.hitl_activity" {
				continue
			}
			raw, _ := json.Marshal(req.Params)
			var params HitlActivityParams
			_ = json.Unmarshal(raw, &params)
			received <- params
			_ = conn.WriteJSON(JsonRpcRequest{
				JsonRPC: "2.0",
				Method:  "env.hitl_resolved",
				Params:  HitlResolvedParams{ActionID: params.ActionID, Response: HitlCancelled},
			})
		}
	})

	c := connectClient(t, wsURL(srv), "tok")
	defer c.Close()
	go c.readLoop(make(chan error, 1))
	c.mu.Lock()
	c.currentExecutionID = "exec-1"
	c.mu.Unlock()

	c.DeliverSuggestion(acp.SuggestionRequest{
		ActionID: "sug-1",
		Message:  "Next?",
		Form: map[string]any{
			"x-kratis-suggestion": true,
			"properties": map[string]any{
				"followUp": map[string]any{
					"oneOf": []map[string]any{
						{"const": "run tests", "title": "Run tests"},
					},
				},
			},
		},
	})

	params := <-received
	if len(params.Questions) != 1 || len(params.Questions[0].Options) != 2 {
		t.Fatalf("expected 1 suggestion question with 2 options (1 decision + 1 custom), got %+v", params.Questions)
	}
	if params.Questions[0].Options[1].Kind != QuestionOptionCustom {
		t.Errorf("expected custom option, got %+v", params.Questions[0].Options[1])
	}
	if params.Questions[0].Required == nil || !*params.Questions[0].Required {
		t.Errorf("expected suggestion question to require an explicit choice or custom direction")
	}
}

func TestTranslateAcpElicitation_SupportsAnyOf(t *testing.T) {
	schema := map[string]any{
		"type":     "object",
		"required": []any{"strategy"},
		"properties": map[string]any{
			"strategy": map[string]any{
				"type":  "string",
				"title": "Strategy",
				"anyOf": []any{
					map[string]any{"const": "fast", "title": "Fast"},
					map[string]any{"const": "safe", "title": "Safe"},
				},
			},
		},
	}

	questions, _, ok := translateAcpElicitation(schema)
	if !ok || len(questions) != 1 || len(questions[0].Options) != 3 {
		t.Fatalf("expected anyOf to translate to 2 decision options + custom, got ok=%v questions=%+v", ok, questions)
	}
	if questions[0].Options[0].ID != "fast" || questions[0].Options[1].ID != "safe" {
		t.Errorf("unexpected options: %+v", questions[0].Options)
	}
}

func TestTranslateNativeQuestions_NormalizesHarnessPayload(t *testing.T) {
	questions := translateNativeQuestions([]acp.QuestionEntry{
		{
			ID:          "q1",
			Title:       "Thread resolution",
			Description: "How should I proceed?",
			Options: []acp.QuestionEntryOption{
				{ID: "o1", Label: "Replies only", Description: "Post a reply to each thread"},
				{ID: "o2", Label: "Stop here"},
			},
		},
	})
	if len(questions) != 1 {
		t.Fatalf("expected one question, got %d", len(questions))
	}
	q := questions[0]
	if q.ID != "q1" || q.Title != "Thread resolution" || q.Description != "How should I proceed?" {
		t.Errorf("unexpected question %+v", q)
	}
	if q.Required == nil || !*q.Required {
		t.Error("harness questions are required by default")
	}
	if len(q.Options) != 3 {
		t.Fatalf("expected decision options plus the custom option, got %d", len(q.Options))
	}
	if q.Options[0].Kind != QuestionOptionDecision || q.Options[0].Label != "Replies only" {
		t.Errorf("unexpected first option %+v", q.Options[0])
	}
	if q.Options[2].Kind != QuestionOptionCustom || q.Options[2].ID != customOptionID {
		t.Errorf("expected a trailing custom option, got %+v", q.Options[2])
	}
}

func TestDeliverQuestion_FireAndForgetStructuredQuestion(t *testing.T) {
	received := make(chan HitlActivityParams, 1)
	srv := newTestServer(t, func(conn *websocket.Conn) {
		defer func() { _ = conn.Close() }()
		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				return
			}
			var req JsonRpcRequest
			if err := json.Unmarshal(msg, &req); err != nil {
				continue
			}
			if req.Method != "env.hitl_activity" {
				continue
			}
			raw, _ := json.Marshal(req.Params)
			var params HitlActivityParams
			_ = json.Unmarshal(raw, &params)
			received <- params
			// Deferred question: the control plane answers asynchronously via
			// env.hitl_resolved and sends no RPC result frame for the request.
			_ = conn.WriteJSON(JsonRpcRequest{
				JsonRPC: "2.0",
				Method:  "env.hitl_resolved",
				Params: HitlResolvedParams{
					ActionID: params.ActionID,
					Response: HitlAnswered,
					Content:  map[string]any{"answers": map[string]any{}},
				},
			})
		}
	})

	c := connectClient(t, wsURL(srv), "tok")
	defer c.Close()
	errChan := make(chan error, 1)
	go c.readLoop(errChan)
	c.mu.Lock()
	c.currentExecutionID = "exec-1"
	c.mu.Unlock()

	c.DeliverQuestion(acp.QuestionRequest{
		ActionID: "call-question-9",
		Message:  "How should I proceed?",
		Form:     map[string]any{"type": "object", acp.HarnessQuestionFormMarker: true},
		Questions: []acp.QuestionEntry{{
			ID:          "q1",
			Title:       "Thread resolution",
			Description: "How should I proceed?",
			Options: []acp.QuestionEntryOption{
				{ID: "o1", Label: "Replies only", Description: "Post a reply to each thread"},
			},
		}},
	})

	select {
	case params := <-received:
		if params.Kind != HitlQuestion {
			t.Errorf("expected kind=question, got %q", params.Kind)
		}
		if params.ActionID != "call-question-9" {
			t.Errorf("expected the toolCallId as actionId, got %q", params.ActionID)
		}
		if params.ExecutionID != "exec-1" {
			t.Errorf("expected execution id baked in, got %q", params.ExecutionID)
		}
		if params.Form[acp.HarnessQuestionFormMarker] != true {
			t.Error("expected the x-kratis-harness-question marker on the form")
		}
		if len(params.Questions) != 1 {
			t.Fatalf("expected one structured question, got %d", len(params.Questions))
		}
		wire := params.Questions[0]
		if wire.ID != "q1" || wire.Title != "Thread resolution" {
			t.Errorf("unexpected wire question %+v", wire)
		}
		if len(wire.Options) != 2 {
			t.Fatalf("expected decision + custom options, got %d", len(wire.Options))
		}
		if wire.Options[0].Label != "Replies only" || wire.Options[0].Kind != QuestionOptionDecision {
			t.Errorf("unexpected first wire option %+v", wire.Options[0])
		}
		if wire.Options[1].Kind != QuestionOptionCustom {
			t.Errorf("expected trailing custom option, got %+v", wire.Options[1])
		}
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for env.hitl_activity")
	}
	deadline := time.Now().Add(5 * time.Second)
	for {
		c.mu.Lock()
		drained := len(c.pendingHitl) == 0
		c.mu.Unlock()
		if drained {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("question waiter was never drained after resolution")
		}
		time.Sleep(50 * time.Millisecond)
	}
}

func TestTranslateAcpElicitation_MixedConstAndEnumFallBackToRawForm(t *testing.T) {
	mixedOneOf := map[string]any{
		"type": "object",
		"properties": map[string]any{
			"mode": map[string]any{
				"type": "string",
				"oneOf": []any{
					map[string]any{"const": "fast", "title": "Fast"},
					map[string]any{"const": map[string]any{"nested": true}, "title": "Nested"},
				},
			},
		},
	}
	if _, _, ok := translateAcpElicitation(mixedOneOf); ok {
		t.Error("expected mixed scalar/object oneOf to fall back to raw form")
	}

	mixedEnum := map[string]any{
		"type": "object",
		"properties": map[string]any{
			"mode": map[string]any{
				"type": "string",
				"enum": []any{"fast", map[string]any{"nested": true}},
			},
		},
	}
	if _, _, ok := translateAcpElicitation(mixedEnum); ok {
		t.Error("expected mixed enum to fall back to raw form")
	}
}

func TestTranslateHitlContentToAcp_EdgeCases(t *testing.T) {
	schema := map[string]any{
		"type":     "object",
		"required": []any{"choice", "count"},
		"properties": map[string]any{
			"choice": map[string]any{
				"type": "string",
				"enum": []any{"keep", "custom"},
			},
			"count": map[string]any{
				"type": "integer",
			},
		},
	}
	questions, propTypes, ok := translateAcpElicitation(schema)
	if !ok {
		t.Fatal("expected schema to translate")
	}
	if questions[0].Options[2].ID != "custom-2" || questions[0].Options[1].Kind != QuestionOptionDecision {
		t.Fatalf("expected deduplicated custom-2 option, got %+v", questions[0].Options)
	}

	// Empty content must still enforce required answers.
	if _, err := translateHitlContentToAcp(questions, propTypes, map[string]any{}); err == nil {
		t.Error("expected error when empty content omits required questions")
	}

	// Literal const "custom" decision + integral float string "3.0" / scientific "1e2".
	out, err := translateHitlContentToAcp(questions, propTypes, map[string]any{
		"answers": map[string]any{
			"choice": map[string]any{"optionId": "custom", "kind": "decision"},
			"count":  map[string]any{"optionId": "custom", "kind": "custom", "text": "3.0"},
		},
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if out["choice"] != "custom" {
		t.Errorf("choice = %v, want literal 'custom'", out["choice"])
	}
	if out["count"] != int64(3) {
		t.Errorf("count = %T(%v), want int64(3)", out["count"], out["count"])
	}

	if v, valid := coerceAcpValue("1e2", "integer"); !valid || v != int64(100) {
		t.Errorf("1e2 coercion = (%T:%v, %v), want int64(100)", v, v, valid)
	}
	if _, valid := coerceAcpValue("3.5", "integer"); valid {
		t.Error("non-integral float 3.5 must fail integer coercion")
	}
}
