package rpc

import (
	"os"
	"regexp"
	"strconv"
	"testing"
)

// The ACTIVE_TASK contract strings must stay byte-identical across the control
// plane renderer and the sidecar splice handlers. This test parses the Java
// constants so drift fails the Go build here, and
// ActiveTaskPromptTest.activeTaskContract_constantsMatchTheSidecarByteForByte
// does the reverse in Java.
func TestActiveTaskContract_matchesJavaConstants(t *testing.T) {
	candidates := []string{
		"../../control-plane/src/main/java/com/kratisai/controlplane/service/ActiveTaskPrompt.java",
		"../control-plane/src/main/java/com/kratisai/controlplane/service/ActiveTaskPrompt.java",
	}
	var source []byte
	var err error
	for _, path := range candidates {
		source, err = os.ReadFile(path)
		if err == nil {
			break
		}
	}
	if err != nil {
		t.Fatalf("Cannot read the Java contract: %v", err)
	}
	text := string(source)

	getString := func(field string) string {
		pattern := regexp.MustCompile(`String\s+` + field + `\s*=\s*"([^"]*)"`)
		match := pattern.FindStringSubmatch(text)
		if match == nil {
			t.Fatalf("Java constant %s not found in ActiveTaskPrompt.java", field)
		}
		return match[1]
	}
	getInt := func(field string) string {
		pattern := regexp.MustCompile(`int\s+` + field + `\s*=\s*(\d+)`)
		match := pattern.FindStringSubmatch(text)
		if match == nil {
			t.Fatalf("Java constant %s not found in ActiveTaskPrompt.java", field)
		}
		return match[1]
	}

	cases := []struct {
		javaField string
		goValue   string
	}{
		{"TASK_MARKER_PREFIX", activeTaskTaskMarkerPrefix},
		{"GUIDANCE_HEADING", activeTaskGuidanceHeading},
		{"SKILLS_SECTION_HEADING", activeTaskSkillsHeading},
		{"SKILLS_START_MARKER", activeTaskSkillsStartMarker},
		{"SKILLS_END_MARKER", activeTaskSkillsEndMarker},
		{"GUIDANCE_PLACEHOLDER", noneYetPlaceholder},
		{"AGENT_SCRATCH_HEADING", activeTaskAgentScratchHeading},
		{"GUIDANCE_SENTINEL_PREFIX", guidanceSentinelPrefix},
		{"GUIDANCE_DIR", activeTaskGuidanceDir},
		{"INLINE_PROMPT_LIMIT", strconv.Itoa(activeTaskInlinePromptLimit)},
		{"HEAD_CHARS", strconv.Itoa(activeTaskHeadChars)},
	}
	for _, tc := range cases {
		var javaValue string
		if tc.javaField == "INLINE_PROMPT_LIMIT" || tc.javaField == "HEAD_CHARS" {
			javaValue = getInt(tc.javaField)
		} else {
			javaValue = getString(tc.javaField)
		}
		if javaValue != tc.goValue {
			t.Errorf("Contract drift on %s: java=%q sidecar=%q", tc.javaField, javaValue, tc.goValue)
		}
	}
}
