package rpc

import (
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"testing"
)

// seedTaskDoc writes the exact skeleton the control plane ships on first launch.
func seedTaskDoc(t *testing.T, workspace string) string {
	t.Helper()
	platformDir := filepath.Join(workspace, ".kratis")
	if err := os.MkdirAll(platformDir, 0o750); err != nil {
		t.Fatalf("failed to create platform dir: %v", err)
	}
	doc := "" +
		"## USER TASK (platform, immutable)\n\n" +
		"canvas\n\n" +
		"## Guidance updates (newest last)\n\n" +
		noneYetPlaceholder + "\n\n" +
		activeTaskSkillsHeading + "\n\n" +
		activeTaskSkillsStartMarker + "\n" +
		noneYetPlaceholder + "\n" +
		activeTaskSkillsEndMarker + "\n\n" +
		activeTaskAgentScratchHeading + "\n\n" +
		"agent scratch\n"
	path := filepath.Join(platformDir, "ACTIVE_TASK.md")
	if err := os.WriteFile(path, []byte(doc), 0o640); err != nil { //nolint:gosec // G306: test fixture
		t.Fatalf("failed to seed task doc: %v", err)
	}
	return path
}

func readTaskDoc(t *testing.T, path string) string {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("failed to read task doc: %v", err)
	}
	return string(data)
}

func TestLogSteer_firstEntryReplacesGuidancePlaceholderBeforeSkillsSection(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	c.logSteer("first guidance")

	doc := readTaskDoc(t, docPath)
	marker := "- " + guidanceSentinelPrefix + guidanceID("first guidance") + " "
	entryAt := strings.Index(doc, marker)
	if entryAt < 0 {
		t.Fatalf("expected the guidance entry in the doc, got:\n%s", doc)
	}
	guidanceHeading := strings.Index(doc, "## Guidance updates (newest last)")
	skillsHeading := strings.LastIndex(doc, activeTaskSkillsHeading)
	if entryAt < guidanceHeading || entryAt > skillsHeading {
		t.Fatalf("entry must sit inside the guidance section, between headings %d and %d, got offset %d:\n%s",
			guidanceHeading, skillsHeading, entryAt, doc)
	}
	if strings.Count(doc, noneYetPlaceholder) != 1 {
		t.Fatalf("the guidance placeholder must be replaced while the skills one stays, got:\n%s", doc)
	}
	remaining := strings.Index(doc, noneYetPlaceholder)
	if remaining < skillsHeading {
		t.Fatalf("the surviving placeholder must be the skills one, got:\n%s", doc)
	}
	entryEnd := strings.Index(doc[entryAt:], "\n") + entryAt
	line := doc[entryAt:entryEnd]
	if !strings.Contains(line, "first guidance") {
		t.Fatalf("entry must carry the full prompt text, got %q", line)
	}
	timestampPattern := `^- kratis-guidance:[0-9a-f]{12} \d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ .+$`
	if !regexp.MustCompile(timestampPattern).MatchString(line) {
		t.Fatalf("entry must carry an RFC3339 UTC timestamp, got %q", line)
	}
}

func TestLogSteer_laterEntriesStackAboveTheSkillsHeading(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	c.logSteer("first")
	c.logSteer("second")
	c.logSteer("third")

	doc := readTaskDoc(t, docPath)
	first := orderIndex(t, doc, "first")
	second := orderIndex(t, doc, "second")
	third := orderIndex(t, doc, "third")
	if first < 0 || second < 0 || third < 0 || first >= second || second >= third {
		t.Fatalf("entries must stack newest last, got:\n%s", doc)
	}
	skillsHeading := strings.LastIndex(doc, activeTaskSkillsHeading)
	if third > skillsHeading {
		t.Fatalf("no entry may land after the skills heading, got:\n%s", doc)
	}
	// The newest entry sits directly above the skills section heading.
	entryEnd := strings.Index(doc[third:], "\n") + third
	if tail := doc[entryEnd+1 : skillsHeading]; strings.TrimSpace(tail) != "" {
		t.Fatalf("newest entry must be the last line before the skills heading, saw %q", tail)
	}
}

func TestLogSteer_idempotentByContent(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	c.logSteer("steer one")
	c.logSteer("steer one")

	doc := readTaskDoc(t, docPath)
	id := guidanceID("steer one")
	if strings.Count(doc, guidanceSentinelPrefix+id+" ") != 1 {
		t.Fatalf("the same guidance re-delivered must produce one entry, got:\n%s", doc)
	}

	c.logSteer("steer two")
	doc = readTaskDoc(t, docPath)
	first := orderIndex(t, doc, "steer one")
	second := orderIndex(t, doc, "steer two")
	if first < 0 || second < 0 || first > second {
		t.Fatalf("two prompts must produce two entries, newest last, got:\n%s", doc)
	}
	// Both entries must live in the guidance section, before the skills section.
	skillsHeading := strings.LastIndex(doc, activeTaskSkillsHeading)
	if first > skillsHeading || second > skillsHeading {
		t.Fatalf("entries must stay before the skills section, got:\n%s", doc)
	}
}

func TestLogSteer_atLimitLogsFullTextInlineWithoutSidecarFile(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}
	// Exactly 512 runes: 500 from the repeat plus the 12-rune folded tail, so a
	// `>` boundary regression to >= fails here while 513 rotates to pointer mode.
	multiLine := strings.Repeat("ab\ncd", 100) + "zz\nlast line"
	if len([]rune(multiLine)) != activeTaskInlinePromptLimit {
		t.Fatalf("test prompt must be exactly %d runes, got %d", activeTaskInlinePromptLimit, len([]rune(multiLine)))
	}

	c.logSteer(multiLine)

	doc := readTaskDoc(t, docPath)
	for _, phrase := range []string{"ab⏎cd", "⏎last line"} {
		if !strings.Contains(doc, phrase) {
			t.Fatalf("full text must appear inline with ⏎ line breaks, missing %q in:\n%s", phrase, doc)
		}
	}
	if _, err := os.Stat(filepath.Join(workspace, filepath.FromSlash(activeTaskGuidanceDir), guidanceID(multiLine)+".md")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("no sidecar file must exist below the limit, got err: %v", err)
	}
}

func TestLogSteer_overLimitWritesPointerHeadAndSidecarFile(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}
	head := strings.Repeat("y", activeTaskHeadChars)
	longPrompt := head + strings.Repeat("y", 313) + " TAIL-END full payload remainder"

	c.logSteer(longPrompt)

	doc := readTaskDoc(t, docPath)
	entryLine := entryLineFor(t, doc, guidanceID(longPrompt))
	if !strings.Contains(entryLine, " — see more: "+activeTaskGuidanceDir+guidanceID(longPrompt)+".md") {
		t.Fatalf("expected a see-more pointer, got: %q", entryLine)
	}
	if !strings.Contains(entryLine, head+"…") {
		t.Fatalf("expected a %d-char head, got: %q", activeTaskHeadChars, entryLine)
	}
	if strings.Contains(entryLine, "TAIL-END full payload remainder") {
		t.Fatalf("the tail must live only in the sidecar file, doc entry: %q", entryLine)
	}
	sidecarPath := filepath.Join(workspace, filepath.FromSlash(activeTaskGuidanceDir), guidanceID(longPrompt)+".md")
	data, err := os.ReadFile(sidecarPath)
	if err != nil {
		t.Fatalf("sidecar file must exist: %v", err)
	}
	text := string(data)
	prefix := text
	if len(prefix) > 40 {
		prefix = prefix[:40]
	}
	if !strings.HasPrefix(text, "# Steering guidance "+guidanceID(longPrompt)+" (20") {
		t.Fatalf("sidecar file must start with the record header, got %q", prefix)
	}
	if !strings.Contains(text, longPrompt) {
		t.Fatalf("sidecar file must carry the verbatim full text, got:\n%s", text)
	}
}

func TestLogSteer_boundaryAt513SwitchesToPointerMode(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	longPrompt := strings.Repeat("z", 513)
	c.logSteer(longPrompt)

	entryLine := entryLineFor(t, readTaskDoc(t, docPath), guidanceID(longPrompt))
	if !strings.Contains(entryLine, " — see more: "+activeTaskGuidanceDir+guidanceID(longPrompt)+".md") {
		t.Fatalf("513 chars must switch to pointer mode, got: %q", entryLine)
	}
	data, err := os.ReadFile(filepath.Join(workspace, filepath.FromSlash(activeTaskGuidanceDir), guidanceID(longPrompt)+".md"))
	if err != nil {
		t.Fatalf("sidecar file must exist: %v", err)
	}
	if !strings.Contains(string(data), strings.Repeat("z", 513)) {
		t.Fatal("sidecar file must reproduce the verbatim full text")
	}
}

func TestApplySkills_replacesPlaceholderWithRenderedTable(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	err := c.applySkills([]ApplySkill{
		{Name: "alpha-skill", Description: "First | skill", RelativeDocsPath: "/ws/.kratis/skills/alpha-skill/SKILL.md"},
		{Name: "beta-skill", Description: "Second", RelativeDocsPath: "/ws/.kratis/skills/beta-skill/SKILL.md"},
	})
	if err != nil {
		t.Fatalf("applySkills failed: %v", err)
	}

	doc := readTaskDoc(t, docPath)
	if !strings.Contains(doc, "| Skill Name | Path | When to Use |") {
		t.Fatalf("table header missing:\n%s", doc)
	}
	if !strings.Contains(doc, "| alpha-skill | `/ws/.kratis/skills/alpha-skill/SKILL.md` | First \\| skill |") {
		t.Fatalf("pipes in skill text must be escaped, got:\n%s", doc)
	}
	if strings.Count(doc, noneYetPlaceholder) != 1 {
		t.Fatalf("the skills placeholder must be replaced while the guidance one stays, got:\n%s", doc)
	}
	if strings.Count(doc, activeTaskSkillsStartMarker) != 1 || strings.Count(doc, activeTaskSkillsEndMarker) != 1 {
		t.Fatalf("markers must survive exactly once each:\n%s", doc)
	}
	if !strings.Contains(doc, activeTaskAgentScratchHeading+"\n\nagent scratch") {
		t.Fatalf("agent scratch must be untouched after the first apply, got:\n%s", doc)
	}
	if !strings.Contains(doc, "Repository skills checked into this repository") {
		t.Fatalf("the repository-skills trailer must be rendered, got:\n%s", doc)
	}
}

func TestApplySkills_emptyCatalogRendersNoneRow(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	if err := c.applySkills(nil); err != nil {
		t.Fatalf("applySkills failed: %v", err)
	}
	if !strings.Contains(readTaskDoc(t, docPath), "| _None_ | | |") {
		t.Fatal("an empty catalog must render the _None_ row")
	}
}

func TestApplySkills_secondCallReplacesOnlyTheMarkedBlock(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	if err := c.applySkills([]ApplySkill{{Name: "alpha-skill", Description: "First", RelativeDocsPath: "a"}}); err != nil {
		t.Fatalf("first apply failed: %v", err)
	}

	// Simulate an agent editing its scratch region, then a relaunch with a new catalog.
	before := readTaskDoc(t, docPath)
	annotated := strings.Replace(before, "agent scratch", "agent scratch — edited", 1)
	if err := os.WriteFile(docPath, []byte(annotated), 0o640); err != nil { //nolint:gosec // G306: test fixture
		t.Fatalf("failed to simulate agent edit: %v", err)
	}

	if err := c.applySkills([]ApplySkill{
		{Name: "gamma-skill", Description: "Third", RelativeDocsPath: "g"},
	}); err != nil {
		t.Fatalf("second apply failed: %v", err)
	}

	after := readTaskDoc(t, docPath)
	if !strings.Contains(after, "agent scratch — edited") {
		t.Fatal("agent scratch edits must survive apply_skills")
	}
	if strings.Contains(after, "alpha-skill") {
		t.Fatalf("stale table rows must be replaced, got:\n%s", after)
	}
	if !strings.Contains(after, "| gamma-skill | `g` | Third |") {
		t.Fatalf("new catalog must render, got:\n%s", after)
	}
	if strings.Count(after, activeTaskSkillsStartMarker) != 1 ||
		strings.Count(after, activeTaskSkillsEndMarker) != 1 {
		t.Fatalf("markers must survive exactly once each:\n%s", after)
	}
}

func TestApplySkills_missingMarkersErrors(t *testing.T) {
	workspace := t.TempDir()
	platformDir := filepath.Join(workspace, ".kratis")
	if err := os.MkdirAll(platformDir, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	path := filepath.Join(platformDir, "ACTIVE_TASK.md")
	if err := os.WriteFile(
		path,
		[]byte("<!-- kratis:task:legacy -->\n\n## Guidance updates (newest last)\n\n_None yet_\n\n"+
			"## Available Skills\n\n<!-- kratis:skills:start -->\n"+
			"## Agent scratch (agent owns below this line)\n"),
		0o640); err != nil { //nolint:gosec // G306: test fixture
		t.Fatalf("write: %v", err)
	}
	c := &Client{workspace: workspace}

	err := c.applySkills([]ApplySkill{{Name: "x", Description: "y", RelativeDocsPath: "z"}})
	if err == nil || !strings.Contains(err.Error(), activeTaskSkillsEndMarker) ||
		!strings.Contains(err.Error(), "marker is missing") {
		t.Fatalf("missing end marker must error, got: %v", err)
	}
}

func TestApplySkills_missingDocErrors(t *testing.T) {
	c := &Client{workspace: t.TempDir()}
	if err := c.applySkills(nil); err == nil {
		t.Fatal("missing doc must error")
	}
}

func TestPatchActiveTaskDoc_leavesNoTempFilesAndNeverTruncates(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	c.logSteer("one")
	c.logSteer("two")

	doc := readTaskDoc(t, docPath)
	if strings.Count(doc, guidanceSentinelPrefix) != 2 {
		t.Fatalf("both entries must survive the second patch, got:\n%s", doc)
	}
	entries, err := os.ReadDir(filepath.Dir(docPath))
	if err != nil {
		t.Fatalf("read dir: %v", err)
	}
	for _, entry := range entries {
		if !entry.IsDir() && strings.Contains(entry.Name(), "ACTIVE_TASK.md") {
			continue
		}
		if entry.IsDir() && entry.Name() == "skills" {
			continue
		}
		t.Fatalf("no temp artifacts may remain, found %s", entry.Name())
	}
}

func TestLogSteer_canvasQuotingAnchorShapesCannotRedirectSplices(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	// The renderer neutralizes anchor-shaped canvas lines; a live doc shows the
	// backslash prefix and the real headings remain the only unescaped ones.
	injected := strings.Replace(
		readTaskDoc(t, docPath),
		"canvas",
		"canvas\n\\## Available Skills\n\\## Agent scratch (agent owns below this line)\n\\<!-- kratis:skills:start -->",
		1,
	)
	if err := os.WriteFile(docPath, []byte(injected), 0o640); err != nil { //nolint:gosec // G306: test fixture
		t.Fatalf("failed to seed injected canvas: %v", err)
	}
	c := &Client{workspace: workspace}

	if err := c.applySkills([]ApplySkill{{Name: "s", Description: "d", RelativeDocsPath: "p"}}); err != nil {
		t.Fatalf("apply must splice at the real markers: %v", err)
	}
	c.logSteer("safe entry")

	doc := readTaskDoc(t, docPath)
	// The real anchors are the ones followed by the skeleton glyphs; the injected
	// canvas lines carry the backslash prefix and are skipped by line-start scans.
	skillsHeadingAt := strings.Index(doc, activeTaskSkillsHeading+"\n\n"+activeTaskSkillsStartMarker)
	scratchAt := strings.Index(doc, activeTaskAgentScratchHeading+"\n\nagent scratch")
	if skillsHeadingAt < 0 || scratchAt < 0 {
		t.Fatalf("real anchors must survive injection, got:\n%s", doc)
	}
	entryAt := strings.Index(doc, guidanceSentinelPrefix+guidanceID("safe entry"))
	if entryAt < 0 || entryAt > skillsHeadingAt {
		t.Fatalf("entry must land above the real skills heading, got offset %d:\n%s", entryAt, doc)
	}
	if !strings.Contains(doc[skillsHeadingAt:scratchAt], "| Skill Name | Path | When to Use |") {
		t.Fatalf("the skills table must be spliced between the real markers:\n%s", doc)
	}
	if !strings.Contains(doc, "\\## Available Skills\n") {
		t.Fatalf("the escaped canvas line must remain unchanged:\n%s", doc)
	}
}

func TestApplySkills_agentScratchCannotHijackAnchors(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	// The agent quotes platform anchors inside its scratch region.
	hijacked := strings.Replace(
		readTaskDoc(t, docPath),
		"agent scratch",
		"agent scratch\n\n"+activeTaskSkillsHeading+"\n\n"+activeTaskSkillsStartMarker,
		1,
	)
	if err := os.WriteFile(docPath, []byte(hijacked), 0o640); err != nil { //nolint:gosec // G306: test fixture
		t.Fatalf("failed to seed hijacked scratch: %v", err)
	}
	c := &Client{workspace: workspace}

	if err := c.applySkills([]ApplySkill{{Name: "s", Description: "d", RelativeDocsPath: "p"}}); err != nil {
		t.Fatalf("apply must succeed via the platform-owned markers: %v", err)
	}
	c.logSteer("safe entry")

	doc := readTaskDoc(t, docPath)
	platformEnd := strings.Index(doc, activeTaskAgentScratchHeading)
	if platformEnd < 0 {
		t.Fatalf("agent scratch heading must survive, got:\n%s", doc)
	}
	scratch := doc[platformEnd:]
	if !strings.Contains(scratch, activeTaskSkillsHeading) ||
		!strings.Contains(scratch, activeTaskSkillsStartMarker) {
		t.Fatalf("agent scratch must remain byte-identical, got:\n%s", scratch)
	}
	entryAt := strings.Index(doc, guidanceSentinelPrefix+guidanceID("safe entry"))
	if entryAt < 0 || entryAt > platformEnd {
		t.Fatalf("entry must land in the platform region, got offset %d:\n%s", entryAt, doc)
	}
	if !strings.Contains(doc[:platformEnd], "| Skill Name | Path | When to Use |") {
		t.Fatal("the platform skills table must be spliced")
	}
}

func TestActiveTaskDoc_concurrentSteersAndAppliesConverge(t *testing.T) {
	workspace := t.TempDir()
	docPath := seedTaskDoc(t, workspace)
	c := &Client{workspace: workspace}

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		prompt := "steer " + strconv.Itoa(i%4)
		wg.Add(1)
		go func() {
			defer wg.Done()
			c.logSteer(prompt)
		}()
		wg.Add(1)
		go func() {
			defer wg.Done()
			_ = c.applySkills([]ApplySkill{{Name: "s" + strconv.Itoa(i%3), Description: "desc", RelativeDocsPath: "p" + strconv.Itoa(i)}})
		}()
	}
	wg.Wait()

	if err := c.applySkills([]ApplySkill{{Name: "s", Description: "d", RelativeDocsPath: "p"}}); err != nil {
		t.Fatalf("final apply failed: %v", err)
	}

	doc := readTaskDoc(t, docPath)
	for i := 0; i < 4; i++ {
		prompt := "steer " + strconv.Itoa(i)
		at := strings.Index(doc, guidanceSentinelPrefix+guidanceID(prompt))
		if at < 0 {
			t.Fatalf("entry for %q must survive concurrent patches:\n%s", prompt, doc)
		}
	}
	if strings.Count(doc, activeTaskSkillsStartMarker) != 1 ||
		strings.Count(doc, activeTaskSkillsEndMarker) != 1 {
		t.Fatalf("markers must survive exactly once each after concurrency:\n%s", doc)
	}
	if strings.Count(doc, "| Skill Name | Path | When to Use |") != 1 {
		t.Fatalf("the rendered table must appear exactly once:\n%s", doc)
	}
}

func TestGuidanceEntry_newlinesCollapseToBreakMarker(t *testing.T) {
	entry := guidanceEntry(guidanceID("prompt\nbody"), "2026-01-01T00:00:00Z", "first\nsecond\n\r\nend")
	if strings.Contains(entry, "\n") {
		t.Fatalf("entry must stay on one line, got %q", entry)
	}
	if !strings.Contains(entry, "first⏎second⏎⏎end") {
		t.Fatalf("newline styles must collapse to ⏎, got %q", entry)
	}
}

func TestGuidanceID_stableAndContentKeyed(t *testing.T) {
	samePrompt := "same"
	first := guidanceID(samePrompt)
	if first != guidanceID(samePrompt) {
		t.Fatal("the same content must derive the same id")
	}
	if first == guidanceID(samePrompt+" ") {
		t.Fatal("differing content must derive differing ids")
	}
}

// orderIndex locates the guidance entry line for one steering prompt.
func orderIndex(t *testing.T, doc string, taskPrompt string) int {
	t.Helper()
	return strings.Index(doc, guidanceSentinelPrefix+guidanceID(taskPrompt)+" ")
}

// entryLineFor extracts the guidance list line for one entry id.
func entryLineFor(t *testing.T, doc string, entryID string) string {
	t.Helper()
	start := strings.Index(doc, "- "+guidanceSentinelPrefix+entryID+" ")
	if start < 0 {
		t.Fatalf("expected a guidance entry for %s, got:\n%s", entryID, doc)
	}
	end := strings.Index(doc[start:], "\n")
	return doc[start : start+end]
}
