package rpc

import (
	"fmt"
	"math"
	"sort"
	"strconv"
	"strings"

	"kratis-connector/acp"
)

const customOptionID = "custom"
const customOptionLabel = "Other (type your own answer)"

// translateConsultQuestions normalizes kratis-pr consult questions into the common
// Kratis Question slice, ensuring each question has a custom free-text option
// and each reply option carries a resolved HitlReplyTarget.
func translateConsultQuestions(req PrRequest) ([]Question, error) {
	if len(req.Questions) == 0 {
		return nil, fmt.Errorf("consult requires at least one question")
	}
	out := make([]Question, 0, len(req.Questions))
	questionIDs := make(map[string]bool, len(req.Questions))
	for _, q := range req.Questions {
		qID := strings.TrimSpace(q.ID)
		qTitle := strings.TrimSpace(q.Title)
		if qID == "" || qTitle == "" || len(q.Options) == 0 {
			return nil, fmt.Errorf("each form question needs an id, title, and at least one option")
		}
		if questionIDs[qID] {
			return nil, fmt.Errorf("duplicate question id %q", qID)
		}
		questionIDs[qID] = true
		required := q.Required
		hasCustom := false
		optionIDs := make(map[string]bool, len(q.Options)+1)
		opts := make([]QuestionOption, 0, len(q.Options)+1)
		for _, opt := range q.Options {
			optID := strings.TrimSpace(opt.ID)
			optLabel := strings.TrimSpace(opt.Label)
			if optID == "" || optLabel == "" {
				return nil, fmt.Errorf("each form option needs an id and label")
			}
			if optionIDs[optID] {
				return nil, fmt.Errorf("question %q has duplicate option id %q", qID, optID)
			}
			optionIDs[optID] = true
			kind := resolveConsultOptionKind(opt)
			if kind == QuestionOptionCustom {
				if hasCustom {
					return nil, fmt.Errorf("question %q has multiple custom options", qID)
				}
				hasCustom = true
			}
			var reply *HitlReplyTarget
			if kind == QuestionOptionReply {
				resolvedReply, err := resolveConsultReplyTarget(opt, q, req)
				if err != nil {
					return nil, fmt.Errorf("question %q option %q: %w", qID, optID, err)
				}
				reply = resolvedReply
			}
			opts = append(opts, QuestionOption{
				ID:          optID,
				Label:       optLabel,
				Description: strings.TrimSpace(opt.Description),
				Kind:        kind,
				Reply:       reply,
			})
		}
		if !hasCustom {
			appendCustomOption(&opts, optionIDs)
		}
		out = append(out, Question{
			ID:          qID,
			Title:       qTitle,
			Description: strings.TrimSpace(q.Description),
			Required:    &required,
			Options:     opts,
		})
	}
	return out, nil
}

func resolveConsultOptionKind(opt PrOption) QuestionOptionKind {
	switch strings.ToLower(strings.TrimSpace(opt.Kind)) {
	case string(QuestionOptionReply):
		return QuestionOptionReply
	case string(QuestionOptionCustom):
		return QuestionOptionCustom
	case string(QuestionOptionDecision):
		return QuestionOptionDecision
	}
	if strings.EqualFold(strings.TrimSpace(opt.Action), "post_reply") || opt.Reply != nil {
		return QuestionOptionReply
	}
	return QuestionOptionDecision
}

func appendCustomOption(opts *[]QuestionOption, used map[string]bool) {
	id := customOptionID
	for suffix := 2; used[id]; suffix++ {
		id = fmt.Sprintf("%s-%d", customOptionID, suffix)
	}
	used[id] = true
	*opts = append(*opts, QuestionOption{
		ID:    id,
		Label: customOptionLabel,
		Kind:  QuestionOptionCustom,
	})
}

func resolveConsultReplyTarget(opt PrOption, q PrQuestion, req PrRequest) (*HitlReplyTarget, error) {
	target := &HitlReplyTarget{}
	if opt.Reply != nil {
		*target = *opt.Reply
	}
	if target.PrNumber == nil {
		if q.ReplyTarget != nil && q.ReplyTarget.PrNumber != nil {
			v := *q.ReplyTarget.PrNumber
			target.PrNumber = &v
		} else if req.PrNumber != nil {
			v := int64(*req.PrNumber)
			target.PrNumber = &v
		}
	}
	if target.ThreadID == "" {
		if q.ReplyTarget != nil && q.ReplyTarget.ThreadID != "" {
			target.ThreadID = q.ReplyTarget.ThreadID
		} else {
			target.ThreadID = req.ThreadID
		}
	}
	if target.CommentID == "" {
		if q.ReplyTarget != nil && q.ReplyTarget.CommentID != "" {
			target.CommentID = q.ReplyTarget.CommentID
		} else {
			target.CommentID = req.CommentID
		}
	}
	if !target.GeneralComment {
		if q.ReplyTarget != nil && q.ReplyTarget.GeneralComment {
			target.GeneralComment = true
		} else {
			target.GeneralComment = req.General
		}
	}
	if strings.TrimSpace(target.Body) == "" {
		if strings.TrimSpace(opt.Body) != "" {
			target.Body = opt.Body
		} else {
			target.Body = req.Body
		}
	}
	if strings.TrimSpace(target.Body) == "" {
		return nil, fmt.Errorf("reply option requires a reply body")
	}
	if !target.GeneralComment && strings.TrimSpace(target.ThreadID) == "" && strings.TrimSpace(target.CommentID) == "" {
		return nil, fmt.Errorf("reply option requires threadId, commentId, or generalComment=true")
	}
	return target, nil
}

// translateAcpElicitation converts an ACP requestedSchema into Kratis Question entries
// when all schema fields map cleanly to radio choices / custom text inputs.
// Returns (questions, propTypes, true) on success, or (nil, nil, false) when the schema
// requires the generic JSON Schema fallback.
//
// Every Kratis Question source guarantees a custom free-text option, and the UI relies on
// that invariant to hide the redundant "Message to agent" field. Widening translation
// coverage is therefore the path to a universally hidden field; synthesizing per-property
// options for raw JSON Schemas is not, because it would break ACP response conformance.
func translateAcpElicitation(schema map[string]any) ([]Question, map[string]string, bool) {
	if len(schema) == 0 {
		return nil, nil, false
	}
	rawProps, ok := schema["properties"].(map[string]any)
	if !ok || len(rawProps) == 0 {
		return nil, nil, false
	}
	requiredSet := map[string]bool{}
	if reqSlice, ok := schema["required"].([]any); ok {
		for _, r := range reqSlice {
			if name, ok := r.(string); ok {
				requiredSet[name] = true
			}
		}
	}
	keys := make([]string, 0, len(rawProps))
	for k := range rawProps {
		keys = append(keys, k)
	}
	sort.Strings(keys)

	questions := make([]Question, 0, len(keys))
	propTypes := make(map[string]string, len(keys))
	for _, key := range keys {
		propMap, ok := rawProps[key].(map[string]any)
		if !ok {
			return nil, nil, false
		}
		propType := schemaTypeName(propMap["type"])
		title, _ := propMap["title"].(string)
		if strings.TrimSpace(title) == "" {
			title = key
		}
		desc, _ := propMap["description"].(string)
		req := requiredSet[key]
		propTypes[key] = propType

		opts, translatable := acpPropertyOptions(propMap, propType)
		if !translatable {
			return nil, nil, false
		}
		questions = append(questions, Question{
			ID:          key,
			Title:       title,
			Description: desc,
			Required:    &req,
			Options:     opts,
		})
	}
	return questions, propTypes, true
}

func extractChoiceOptions(choices []any) ([]QuestionOption, bool) {
	opts := make([]QuestionOption, 0, len(choices)+1)
	optionIDs := make(map[string]bool, len(choices)+1)
	for _, raw := range choices {
		m, ok := raw.(map[string]any)
		if !ok {
			return nil, false
		}
		val, scalar := scalarOptionID(m["const"])
		if !scalar {
			return nil, false
		}
		if optionIDs[val] {
			continue
		}
		optionIDs[val] = true
		label, _ := m["title"].(string)
		if strings.TrimSpace(label) == "" {
			label = val
		}
		desc, _ := m["description"].(string)
		opts = append(opts, QuestionOption{
			ID:          val,
			Label:       label,
			Description: desc,
			Kind:        QuestionOptionDecision,
		})
	}
	if len(opts) == 0 {
		return nil, false
	}
	appendCustomOption(&opts, optionIDs)
	return opts, true
}

func schemaTypeName(value any) string {
	if value, ok := value.(string); ok {
		return value
	}
	if list, ok := value.([]any); ok {
		for _, item := range list {
			if name, ok := item.(string); ok && name != "null" {
				return name
			}
		}
	}
	return ""
}

func scalarOptionID(value any) (string, bool) {
	switch value := value.(type) {
	case string:
		return value, value != ""
	case bool:
		return strconv.FormatBool(value), true
	case float64:
		return strconv.FormatFloat(value, 'f', -1, 64), true
	case float32:
		return strconv.FormatFloat(float64(value), 'f', -1, 32), true
	case int, int8, int16, int32, int64:
		return fmt.Sprint(value), true
	case uint, uint8, uint16, uint32, uint64:
		return fmt.Sprint(value), true
	default:
		return "", false
	}
}

func acpPropertyOptions(prop map[string]any, propType string) ([]QuestionOption, bool) {
	if oneOf, ok := prop["oneOf"].([]any); ok && len(oneOf) > 0 {
		return extractChoiceOptions(oneOf)
	}
	if anyOf, ok := prop["anyOf"].([]any); ok && len(anyOf) > 0 {
		return extractChoiceOptions(anyOf)
	}
	if enumVals, ok := prop["enum"].([]any); ok && len(enumVals) > 0 {
		opts := make([]QuestionOption, 0, len(enumVals)+1)
		optionIDs := make(map[string]bool, len(enumVals)+1)
		for _, v := range enumVals {
			val, scalar := scalarOptionID(v)
			if !scalar {
				return nil, false
			}
			if optionIDs[val] {
				continue
			}
			optionIDs[val] = true
			opts = append(opts, QuestionOption{ID: val, Label: val, Kind: QuestionOptionDecision})
		}
		if len(opts) > 0 {
			appendCustomOption(&opts, optionIDs)
			return opts, true
		}
		return nil, false
	}
	switch propType {
	case "boolean":
		optionIDs := map[string]bool{"true": true, "false": true}
		opts := []QuestionOption{
			{ID: "true", Label: "Yes", Kind: QuestionOptionDecision},
			{ID: "false", Label: "No", Kind: QuestionOptionDecision},
		}
		appendCustomOption(&opts, optionIDs)
		return opts, true
	case "string", "integer", "number", "":
		return []QuestionOption{
			{ID: customOptionID, Label: "Type your answer", Kind: QuestionOptionCustom},
		}, true
	default:
		return nil, false
	}
}

// translateHitlContentToAcp converts the unified Kratis HitlActivityResult.Content
// (either `{answers: {qId: {optionId, kind, text}}}` or flat `{qId: value}`)
// back into the flat scalar map expected by ACP elicitation/create.
func translateHitlContentToAcp(
	questions []Question,
	propTypes map[string]string,
	content map[string]any,
) (map[string]any, error) {
	if len(questions) == 0 {
		return content, nil
	}
	var rawAnswers map[string]any
	if len(content) > 0 {
		var hasAnswers bool
		rawAnswers, hasAnswers = content["answers"].(map[string]any)
		if !hasAnswers {
			return content, nil
		}
	}
	out := make(map[string]any, len(rawAnswers))
	for _, q := range questions {
		entry, ok := rawAnswers[q.ID].(map[string]any)
		if !ok {
			if raw, exists := rawAnswers[q.ID]; exists {
				out[q.ID] = raw
				continue
			}
			continue
		}
		kind, _ := entry["kind"].(string)
		optID, _ := entry["optionId"].(string)
		text, _ := entry["text"].(string)
		var rawScalar string
		if kind == string(QuestionOptionCustom) || (optID != "" && isCustomOption(q.Options, optID)) {
			rawScalar = text
		} else {
			rawScalar = optID
		}
		if rawScalar == "" {
			if q.Required != nil && *q.Required {
				return nil, fmt.Errorf("required answer %q is empty", q.ID)
			}
			continue
		}
		coerced, valid := coerceAcpValue(rawScalar, propTypes[q.ID])
		if !valid {
			return nil, fmt.Errorf("answer %q does not match type %q", q.ID, propTypes[q.ID])
		}
		out[q.ID] = coerced
	}
	for _, q := range questions {
		if q.Required != nil && *q.Required {
			if _, ok := out[q.ID]; !ok {
				return nil, fmt.Errorf("required answer %q is missing", q.ID)
			}
		}
	}
	return out, nil
}

func isCustomOption(options []QuestionOption, id string) bool {
	for _, option := range options {
		if option.ID == id {
			return option.Kind == QuestionOptionCustom
		}
	}
	return false
}

func coerceAcpValue(raw string, propType string) (any, bool) {
	switch propType {
	case "boolean":
		if strings.EqualFold(raw, "true") {
			return true, true
		}
		if strings.EqualFold(raw, "false") {
			return false, true
		}
	case "integer":
		if !strings.ContainsAny(raw, ".eE") {
			if parsed, err := strconv.ParseInt(raw, 10, 64); err == nil {
				return parsed, true
			}
		} else if f, err := strconv.ParseFloat(raw, 64); err == nil &&
			!math.IsNaN(f) && !math.IsInf(f, 0) && math.Trunc(f) == f &&
			f >= -9223372036854775808 && f < 9223372036854775808 {
			return int64(f), true
		}
	case "number":
		if parsed, err := strconv.ParseFloat(raw, 64); err == nil && !math.IsNaN(parsed) && !math.IsInf(parsed, 0) {
			return parsed, true
		}
	default:
		return raw, true
	}
	return nil, false
}

// translateNativeQuestions maps a harness question tool payload (Kilo's
// `question`) into the unified Kratis Question slice, appending the custom
// free-text option like kratis-pr consult forms so the user can always type
// their own answer.
func translateNativeQuestions(entries []acp.QuestionEntry) []Question {
	out := make([]Question, 0, len(entries))
	for _, entry := range entries {
		opts := make([]QuestionOption, 0, len(entry.Options)+1)
		for _, opt := range entry.Options {
			opts = append(opts, QuestionOption{
				ID:          opt.ID,
				Label:       opt.Label,
				Description: opt.Description,
				Kind:        QuestionOptionDecision,
			})
		}
		opts = append(opts, QuestionOption{
			ID:    customOptionID,
			Label: customOptionLabel,
			Kind:  QuestionOptionCustom,
		})
		required := true
		out = append(out, Question{
			ID:          entry.ID,
			Title:       entry.Title,
			Description: entry.Description,
			Required:    &required,
			Options:     opts,
		})
	}
	return out
}

// translateSuggestionQuestions translates an ACP suggestion request into Kratis Question entries
// while keeping the x-kratis-suggestion marker in Form for control-plane async steering detection.
func translateSuggestionQuestions(req acp.SuggestionRequest) []Question {
	opts := make([]QuestionOption, 0, 4)
	if props, ok := req.Form["properties"].(map[string]any); ok {
		if followUp, ok := props["followUp"].(map[string]any); ok {
			if oneOf, ok := followUp["oneOf"].([]map[string]any); ok {
				seen := make(map[string]bool, len(oneOf))
				for _, opt := range oneOf {
					val, scalar := scalarOptionID(opt["const"])
					if !scalar || seen[val] {
						continue
					}
					seen[val] = true
					label, _ := opt["title"].(string)
					if strings.TrimSpace(label) == "" {
						label = val
					}
					desc, _ := opt["description"].(string)
					opts = append(opts, QuestionOption{
						ID:          val,
						Label:       label,
						Description: desc,
						Kind:        QuestionOptionDecision,
					})
				}
			} else if oneOfAny, ok := followUp["oneOf"].([]any); ok {
				for _, raw := range oneOfAny {
					opt, ok := raw.(map[string]any)
					if !ok {
						continue
					}
					val := fmt.Sprint(opt["const"])
					if opt["const"] == nil || val == "" {
						continue
					}
					label, _ := opt["title"].(string)
					if strings.TrimSpace(label) == "" {
						label = val
					}
					desc, _ := opt["description"].(string)
					opts = append(opts, QuestionOption{
						ID:          val,
						Label:       label,
						Description: desc,
						Kind:        QuestionOptionDecision,
					})
				}
			}
		}
	}
	used := make(map[string]bool, len(opts)+1)
	for _, opt := range opts {
		used[opt.ID] = true
	}
	id := customOptionID
	for suffix := 2; used[id]; suffix++ {
		id = fmt.Sprintf("%s-%d", customOptionID, suffix)
	}
	opts = append(opts, QuestionOption{
		ID:    id,
		Label: "Or give an alternative direction",
		Kind:  QuestionOptionCustom,
	})
	required := true
	title := strings.TrimSpace(req.Message)
	if title == "" {
		title = "Choose a follow-up"
	}
	return []Question{{
		ID:       "followUp",
		Title:    title,
		Required: &required,
		Options:  opts,
	}}
}
