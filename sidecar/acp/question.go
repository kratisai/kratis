package acp

import (
	"fmt"
	"strings"
)

// Harness question tool calls (Kilo's `question`) pause the agent's turn for a
// human decision. ACP gives the client no channel to return a tool result, so
// Kratis translates the payload into an ordinary HITL question and lets the
// control plane steer the resolution back as a new turn — the same contract the
// `suggest` translation follows (see suggestion.go). The Form carries
// HarnessQuestionFormMarker so the control plane distinguishes these payloads
// from suggestion forms and steers with the actual answers.

// HarnessQuestionFormMarker flags the sidecar-authored form for a harness
// question tool call so the control plane steers with the answer digest.
const HarnessQuestionFormMarker = "x-kratis-harness-question"

// QuestionToolOption is one selectable choice inside a harness question.
type QuestionToolOption struct {
	Label       string
	Description string
}

// QuestionToolEntry is one question from a harness question payload.
type QuestionToolEntry struct {
	Question string
	Header   string
	Options  []QuestionToolOption
	Multiple bool
}

// QuestionEntryOption is the normalized option shape consumed by the rpc layer,
// which maps it onto the wire Question protocol type.
type QuestionEntryOption struct {
	ID          string
	Label       string
	Description string
}

// QuestionEntry is the harness-agnostic normalized question shape consumed by
// the rpc layer.
type QuestionEntry struct {
	ID          string
	Title       string
	Description string
	Options     []QuestionEntryOption
}

// QuestionRequest is the question-tool payload forwarded to the control plane.
// ActionID is the ACP toolCallId, so resolution and any later tool_call
// lifecycle share one correlation id.
type QuestionRequest struct {
	ActionID  string
	Message   string
	Form      map[string]any
	Questions []QuestionEntry
}

// isQuestionToolSuspect gates kind-"other" tool calls titled "question" through
// the harness question translation before any command activity is emitted.
func isQuestionToolSuspect(kind, title string) bool {
	return kind == string(KindOther) && strings.EqualFold(strings.TrimSpace(title), "question")
}

// parseQuestionTool recognizes the Kilo question tool wire payload:
// {questions: [{question, header, options: [{label, description}], multiple}]}.
// nil when the accumulated rawInput carries no translatable question payload
// (Kilo announces the call with an empty rawInput and delivers the payload on
// the in_progress update).
func parseQuestionTool(rawInput map[string]any) []QuestionToolEntry {
	entries, ok := rawInput["questions"].([]any)
	if !ok || len(entries) == 0 {
		return nil
	}
	out := make([]QuestionToolEntry, 0, len(entries))
	for _, raw := range entries {
		entry, ok := raw.(map[string]any)
		if !ok {
			return nil
		}
		question, _ := entry["question"].(string)
		if strings.TrimSpace(question) == "" {
			return nil
		}
		header, _ := entry["header"].(string)
		multiple, _ := entry["multiple"].(bool)
		rawOptions, ok := entry["options"].([]any)
		if !ok {
			return nil
		}
		options := make([]QuestionToolOption, 0, len(rawOptions))
		for _, rawOption := range rawOptions {
			option, ok := rawOption.(map[string]any)
			if !ok {
				return nil
			}
			label, _ := option["label"].(string)
			if strings.TrimSpace(label) == "" {
				return nil
			}
			description, _ := option["description"].(string)
			options = append(options, QuestionToolOption{
				Label:       strings.TrimSpace(label),
				Description: strings.TrimSpace(description),
			})
		}
		out = append(out, QuestionToolEntry{
			Question: strings.TrimSpace(question),
			Header:   strings.TrimSpace(header),
			Options:  options,
			Multiple: multiple,
		})
	}
	return out
}

// questionMessage renders the control-plane message shown above the form.
func questionMessage(entries []QuestionToolEntry) string {
	texts := make([]string, 0, len(entries))
	for _, entry := range entries {
		texts = append(texts, entry.Question)
	}
	return strings.Join(texts, "\n\n")
}

// questionEntries normalizes the payload into structured questions with
// deterministic ids, mirroring the control-plane's zod contract: each question
// needs a unique id, a title, and at least one option.
func questionEntries(entries []QuestionToolEntry) []QuestionEntry {
	out := make([]QuestionEntry, 0, len(entries))
	for i, entry := range entries {
		title := entry.Header
		description := ""
		if title == "" {
			title = entry.Question
		} else {
			description = entry.Question
		}
		if entry.Multiple {
			note := "Multiple choices allowed in original prompt — pick one or list several in Other."
			if description == "" {
				description = note
			} else {
				description += " (" + note + ")"
			}
		}
		options := make([]QuestionEntryOption, 0, len(entry.Options)+1)
		for j, option := range entry.Options {
			options = append(options, QuestionEntryOption{
				ID:          fmt.Sprintf("o%d", j+1),
				Label:       option.Label,
				Description: option.Description,
			})
		}
		out = append(out, QuestionEntry{
			ID:          fmt.Sprintf("q%d", i+1),
			Title:       title,
			Description: description,
			Options:     options,
		})
	}
	return out
}

// questionFormSchema renders the marker form. The structured answers themselves
// travel in the Questions contract; the marker only tells the control plane to
// steer with the answer digest instead of the suggestion follow-up contract.
func questionFormSchema() map[string]any {
	return map[string]any{
		"type":                    "object",
		HarnessQuestionFormMarker: true,
	}
}
