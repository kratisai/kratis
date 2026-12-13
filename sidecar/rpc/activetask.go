package rpc

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

// activeTaskDocMu serializes every ACTIVE_TASK read-modify-write. Each request
// runs on its own goroutine, and steering logging and skills splicing would
// otherwise interleave read/splice/rename cycles where last-writer-wins erases
// a patch the control plane already saw acknowledged.
var activeTaskDocMu sync.Mutex

// activeTaskDocPath resolves the path the ACP agent reads its task from.
func (c *Client) activeTaskDocPath() string {
	return filepath.Join(c.resolveWorkspace(), ".kratis", "ACTIVE_TASK.md")
}

// logSteer records the guidance entry for one steering prompt in ACTIVE_TASK.md.
// The entry key is a content hash of the prompt with no wire identifier: control-
// plane retries and redeliveries of the same guidance are no-ops, and only the
// delivery repeats, never the log. Logging is best effort: any file error is
// reported on stderr only, so delivery never depends on the doc write; a delivery
// that was logged but never dispatched fails forward and the retry both re-dispatches
// and still skips the duplicate entry.
func (c *Client) logSteer(taskPrompt string) {
	entryID := guidanceID(taskPrompt)
	activeTaskDocMu.Lock()
	defer activeTaskDocMu.Unlock()

	docPath := c.activeTaskDocPath()
	content, err := os.ReadFile(docPath) // #nosec G304 -- doc path derives from the connector's own sandbox workspace
	if err != nil {
		log.Printf("[STEER] skipped logging guidance %s: read %s: %v", entryID, docPath, err)
		return
	}
	if strings.Contains(string(content), guidanceSentinelPrefix+entryID) {
		return
	}
	timestamp := time.Now().UTC().Format(time.RFC3339)
	if utf8.RuneCountInString(taskPrompt) > activeTaskInlinePromptLimit {
		guidancePath := filepath.Join(c.resolveWorkspace(), filepath.FromSlash(activeTaskGuidanceDir))
		filePath := filepath.Join(guidancePath, entryID+".md")
		body := fmt.Sprintf("# Steering guidance %s (%s)\n\n%s", entryID, timestamp, taskPrompt)
		if err := os.MkdirAll(guidancePath, 0o750); err != nil {
			log.Printf("[STEER] skipped logging guidance %s: mkdir %s: %v", entryID, guidancePath, err)
			return
		}
		if err := writeAtomicFile(filePath, []byte(body), 0o640); err != nil {
			log.Printf("[STEER] skipped logging guidance %s: write sidecar file %s: %v", entryID, filePath, err)
			return
		}
	}
	entry := guidanceEntry(entryID, timestamp, taskPrompt)
	if err := patchActiveTaskDoc(docPath, func(doc string) (string, error) {
		return insertGuidanceEntry(doc, entry)
	}); err != nil {
		log.Printf("[STEER] skipped logging guidance %s: %v", entryID, err)
	}
}

// guidanceID derives the content-keyed identifier (12 hex chars of the SHA-256 of
// the full prompt) used for the doc sentinel, the see-more pointer, and the
// sidecar file name. It is stable across retries and restarts, so the same
// guidance only ever logs an entry once.
func guidanceID(taskPrompt string) string {
	sum := sha256.Sum256([]byte(taskPrompt))
	return hex.EncodeToString(sum[:])[:12]
}

// guidanceEntry renders the markdown list line for one steering prompt: full
// text inline up to the limit, then a head plus a pointer to the sidecar file.
func guidanceEntry(promptID, timestamp, taskPrompt string) string {
	head := taskPrompt
	if utf8.RuneCountInString(taskPrompt) > activeTaskInlinePromptLimit {
		runes := []rune(taskPrompt)
		head = string(runes[:activeTaskHeadChars]) + "…" +
			fmt.Sprintf(" — see more: %s%s.md", activeTaskGuidanceDir, promptID)
	}
	return fmt.Sprintf("- %s%s %s %s",
		guidanceSentinelPrefix, promptID, timestamp, collapseLine(head))
}

// collapseLine folds any newline style into the visible break marker so a
// steering prompt stays a single markdown list line.
func collapseLine(value string) string {
	value = strings.ReplaceAll(value, "\r\n", "⏎")
	value = strings.ReplaceAll(value, "\n", "⏎")
	value = strings.ReplaceAll(value, "\r", "⏎")
	return value
}

// activeTaskAnchors carries the line-anchored splice positions resolved for one
// document. All offsets are byte starts of whole lines.
type activeTaskAnchors struct {
	guidanceHeading int // "## Guidance updates (newest last)" line
	skillsHeading   int // "## Available Skills" line
	skillsStart     int // start marker line
	skillsEnd       int // end marker line
	scratchHeading  int // agent-scratch heading line (platform region ends here)
}

// resolveActiveTaskAnchors walks the document in order with line-start matching
// and composite shape validation, so embedded free text can never redirect or
// wedge a splice:
//   - the canvas precedes the guidance heading and is sanitized by the renderer
//     (anchor-shaped lines are backslash-escaped), and steering entries and
//     table rows are single lines, so mid-line contract quotes are inert;
//   - the guidance heading's next non-empty line is the placeholder or a guidance
//     entry (the skeleton shape), rejecting plain heading copies;
//   - the skills heading's next non-empty line is the start marker, pairing the
//     heading with the actual marker block instead of with any quoted heading;
//   - each later anchor must follow the previous one, so quoted marker or
//     heading copies inside earlier regions and inside the agent scratch are
//     never reached.
func resolveActiveTaskAnchors(content string) (activeTaskAnchors, error) {
	var anchors activeTaskAnchors

	guidance, err := firstValidHeading(content, activeTaskGuidanceHeading, func(from int) bool {
		line := nextNonEmptyLine(content, from)
		if line < 0 {
			return false
		}
		trimmed := strings.TrimRight(content[line:nextLineEnd(content, line)], " \t\r")
		return trimmed == noneYetPlaceholder ||
			strings.HasPrefix(strings.TrimLeft(trimmed, " "), "- "+guidanceSentinelPrefix)
	})
	if err != nil {
		return anchors, err
	}
	anchors.guidanceHeading = guidance

	bodyStart := nextLineEnd(content, guidance) + 1
	skills, err := firstValidHeading(content, activeTaskSkillsHeading, func(from int) bool {
		line := nextNonEmptyLine(content, from)
		if line < 0 {
			return false
		}
		trimmed := strings.TrimRight(content[line:nextLineEnd(content, line)], " \t\r")
		return trimmed == activeTaskSkillsStartMarker
	})
	if err != nil {
		return anchors, fmt.Errorf("searching from the guidance section: %w", err)
	}
	if skills < bodyStart {
		return anchors, fmt.Errorf("%s heading precedes the guidance section", activeTaskSkillsHeading)
	}
	anchors.skillsHeading = skills

	start := lineStartAt(content, activeTaskSkillsStartMarker, skills)
	if start < 0 {
		return anchors, fmt.Errorf("%s marker is missing", activeTaskSkillsStartMarker)
	}
	anchors.skillsStart = start

	end := lineStartAt(content, activeTaskSkillsEndMarker, anchors.skillsStart+1)
	if end < 0 {
		return anchors, fmt.Errorf("%s marker is missing", activeTaskSkillsEndMarker)
	}
	anchors.skillsEnd = end

	scratch := lineStartAt(content, activeTaskAgentScratchHeading, anchors.skillsEnd+1)
	if scratch < 0 {
		return anchors, fmt.Errorf("%s heading is missing", activeTaskAgentScratchHeading)
	}
	anchors.scratchHeading = scratch
	return anchors, nil
}

// insertGuidanceEntry puts the entry at the bottom of the guidance section,
// before the skills section: the skeleton's placeholder line becomes the first
// entry, later entries stack directly above the skills section heading. The
// newest entry therefore always reads last without ever landing under the
// skills heading.
func insertGuidanceEntry(content string, entry string) (string, error) {
	anchors, err := resolveActiveTaskAnchors(content)
	if err != nil {
		return "", err
	}
	placeholder, err := lastPlaceholderLine(content, anchors)
	if err != nil {
		return "", err
	}
	if placeholder >= 0 {
		return content[:placeholder] + entry + content[placeholder+len(noneYetPlaceholder):], nil
	}
	return content[:anchors.skillsHeading] + entry + "\n" + content[anchors.skillsHeading:], nil
}

// lastPlaceholderLine finds the last whole-line "_None yet_" placeholder inside
// the guidance section. It returns -1 once entries have consumed it.
func lastPlaceholderLine(content string, anchors activeTaskAnchors) (int, error) {
	bodyStart := nextLineEnd(content, anchors.guidanceHeading) + 1
	last := -1
	for at := bodyStart; at < anchors.skillsHeading; {
		lineEnd := nextLineEnd(content, at)
		line := strings.TrimRight(content[at:lineEnd], " \t\r")
		if line == noneYetPlaceholder {
			last = at
		}
		if lineEnd >= len(content) {
			break
		}
		at = lineEnd + 1
	}
	return last, nil
}

// lineStartAt finds the next occurrence of needle at the start of its own line,
// at or after offset. Mid-line quotes from table rows or steering entries never
// match.
func lineStartAt(content string, needle string, offset int) int {
	if offset < 0 || offset >= len(content) {
		return -1
	}
	for at := offset; ; {
		index := strings.Index(content[at:], needle)
		if index < 0 {
			return -1
		}
		pos := at + index
		if pos == 0 || content[pos-1] == '\n' {
			return pos
		}
		at = pos + 1
	}
}

// firstValidHeading returns the first line-start occurrence of a heading whose
// following non-empty line satisfies validate. The renderer writes a deterministic
// shape around each heading, so quoted heading copies without their neighbors are
// skipped in search order.
func firstValidHeading(content string, heading string, validate func(from int) bool) (int, error) {
	for at := 0; ; {
		pos := lineStartAt(content, heading, at)
		if pos < 0 {
			return -1, fmt.Errorf("%s heading is missing", heading)
		}
		if validate(pos) {
			return pos, nil
		}
		at = pos + 1
	}
}

// nextNonEmptyLine returns the byte offset of the first line after the line that
// contains from that carries any non-whitespace content, or -1 when absent.
func nextNonEmptyLine(content string, from int) int {
	for at := nextLineEnd(content, from) + 1; at < len(content); {
		lineEnd := nextLineEnd(content, at)
		if strings.TrimSpace(content[at:min(lineEnd, len(content))]) != "" {
			return at
		}
		if lineEnd >= len(content) {
			break
		}
		at = lineEnd + 1
	}
	return -1
}

// nextLineEnd returns the offset of the '\n' ending the line that contains from,
// or len(content) for the last line.
func nextLineEnd(content string, from int) int {
	end := strings.IndexByte(content[from:], '\n')
	if end < 0 {
		return len(content)
	}
	return from + end
}

// applySkills replaces the block strictly between the skills markers with the
// rendered table. Replace semantics converge by themselves, so pushing the same
// catalog twice needs no sentinel.
func (c *Client) applySkills(skills []ApplySkill) error {
	rendered := renderSkillsTable(skills)
	activeTaskDocMu.Lock()
	defer activeTaskDocMu.Unlock()
	return patchActiveTaskDoc(c.activeTaskDocPath(), func(doc string) (string, error) {
		return replaceSkillsBlock(doc, rendered)
	})
}

// renderSkillsTable reproduces the markdown body the control plane rendered
// before the sidecar took over rendering: intro, table, and the repository-
// skills trailer.
func renderSkillsTable(skills []ApplySkill) string {
	var builder strings.Builder
	builder.WriteString("Read the referenced `SKILL.md` file before performing a task that matches the " +
		"skill's description. Do not read every skill up front.\n\n")
	builder.WriteString("| Skill Name | Path | When to Use |\n")
	builder.WriteString("| :--- | :--- | :--- |\n")
	if len(skills) == 0 {
		builder.WriteString("| _None_ | | |\n")
	} else {
		for _, skill := range skills {
			builder.WriteString("| ")
			builder.WriteString(escapeTableCell(skill.Name))
			builder.WriteString(" | `")
			builder.WriteString(escapeTableCell(skill.RelativeDocsPath))
			builder.WriteString("` | ")
			builder.WriteString(escapeTableCell(skill.Description))
			builder.WriteString(" |\n")
		}
	}
	builder.WriteString("\n")
	builder.WriteString("Repository skills checked into this repository are not listed above. Perform your " +
		"own discovery of repository-skills. Repository skills take precedence over the above skills.")
	return builder.String()
}

// escapeTableCell keeps free skill text from breaking the markdown table.
func escapeTableCell(value string) string {
	value = strings.ReplaceAll(value, "\r\n", " ")
	value = strings.ReplaceAll(value, "\n", " ")
	value = strings.ReplaceAll(value, "\r", " ")
	return strings.ReplaceAll(value, "|", "\\|")
}

// replaceSkillsBlock swaps the bytes between the two marker lines with the
// rendered table, leaving both marker lines byte-identical. The anchors come
// from the order-chained resolver, so content quoting the markers earlier in the
// document is never reached.
func replaceSkillsBlock(content string, rendered string) (string, error) {
	anchors, err := resolveActiveTaskAnchors(content)
	if err != nil {
		return "", err
	}
	return content[:anchors.skillsStart+len(activeTaskSkillsStartMarker)] +
		"\n" + rendered + "\n" + content[anchors.skillsEnd:], nil
}

// patchActiveTaskDoc performs the shared splice: read the doc, resolve anchors
// and transform, write a temp file in the same directory, and rename atomically
// so the agent never observes a partial write. The path comes from the sandbox
// workspace the sidecar owns, never from the payload.
func patchActiveTaskDoc(docPath string, transform func(content string) (string, error)) error {
	content, err := os.ReadFile(docPath) // #nosec G304 -- doc path derives from the connector workspace
	if err != nil {
		return err
	}
	updated, err := transform(string(content))
	if err != nil {
		return err
	}
	return writeAtomicFile(docPath, []byte(updated), 0o640)
}
