package rpc

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"
)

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
	docPath := c.activeTaskDocPath()
	content, err := os.ReadFile(docPath) // #nosec G304 -- doc path derives from the connector's own sandbox workspace
	if err != nil {
		log.Printf("[STEER] skipped logging guidance %s: read %s: %v", guidanceID(taskPrompt), docPath, err)
		return
	}
	entryID := guidanceID(taskPrompt)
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

// insertGuidanceEntry puts the entry at the bottom of the guidance section,
// before the skills section: the skeleton's placeholder line becomes the first
// entry, later entries stack directly above the skills section heading. The
// newest entry therefore always reads last without ever landing under the
// skills heading.
func insertGuidanceEntry(content string, entry string) (string, error) {
	platform, err := platformOwnedRegion(content)
	if err != nil {
		return "", err
	}
	if _, err := soleMarkerIndex(platform, activeTaskSkillsStartMarker); err != nil {
		return "", err
	}
	if _, err := soleMarkerIndex(platform, activeTaskSkillsEndMarker); err != nil {
		return "", err
	}
	// LastIndex ignores a section heading quoted inside the user task above the
	// real one; the agent-scratch split already excludes copies past the platform region.
	headingAt := strings.LastIndex(platform, activeTaskSkillsHeading)
	if headingAt < 0 {
		return "", fmt.Errorf("%s heading is missing", activeTaskSkillsHeading)
	}
	placeholderAt := strings.LastIndex(platform[:headingAt], noneYetPlaceholder)
	if placeholderAt >= 0 {
		return content[:placeholderAt] + entry + content[placeholderAt+len(noneYetPlaceholder):], nil
	}
	return content[:headingAt] + entry + "\n" + content[headingAt:], nil
}

// platformOwnedRegion returns everything above the agent-scratch heading. All
// anchors for platform patches must be found inside it, so agent-scratch text
// quoting a marker or a heading can never redirect or duplicate a patch, and
// platform writes never read far enough to act on agent content.
func platformOwnedRegion(content string) (string, error) {
	at := strings.Index(content, activeTaskAgentScratchHeading)
	if at < 0 || strings.Contains(content[at+len(activeTaskAgentScratchHeading):], activeTaskAgentScratchHeading) {
		return "", fmt.Errorf("%s heading is missing or duplicated", activeTaskAgentScratchHeading)
	}
	return content[:at], nil
}

// applySkills replaces the block strictly between the skills markers with the
// rendered table. Replace semantics converge by themselves, so pushing the same
// catalog twice needs no sentinel.
func (c *Client) applySkills(skills []ApplySkill) error {
	rendered := renderSkillsTable(skills)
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
// rendered table, leaving both marker lines byte-identical. Marker searches are
// scoped to the platform-owned region, and the returned splice offsets describe
// the full content because the region is a strict prefix of it.
func replaceSkillsBlock(content string, rendered string) (string, error) {
	platform, err := platformOwnedRegion(content)
	if err != nil {
		return "", err
	}
	start, err := soleMarkerIndex(platform, activeTaskSkillsStartMarker)
	if err != nil {
		return "", err
	}
	end, err := soleMarkerIndex(platform, activeTaskSkillsEndMarker)
	if err != nil {
		return "", err
	}
	if end < start+len(activeTaskSkillsStartMarker) {
		return "", fmt.Errorf("skills end marker does not follow the start marker")
	}
	return content[:start+len(activeTaskSkillsStartMarker)] +
		"\n" + rendered + "\n" + content[end:], nil
}

// soleMarkerIndex finds the single occurrence of a marker line and rejects docs
// whose marker set is missing or duplicated, since a splice can then only
// corrupt the platform-owned region.
func soleMarkerIndex(content string, marker string) (int, error) {
	index := strings.Index(content, marker)
	switch {
	case index < 0:
		return -1, fmt.Errorf("%s marker is missing", marker)
	case strings.Contains(content[index+len(marker):], marker):
		return -1, fmt.Errorf("%s marker appears more than once", marker)
	}
	return index, nil
}

// patchActiveTaskDoc performs the shared splice: read the doc, verify the
// marker pair, transform, write a temp file in the same directory, and rename
// atomically so the agent never observes a partial write. The path comes from
// the sandbox workspace the sidecar owns, never from the payload.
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
