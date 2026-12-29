package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ActiveTaskPromptTest {

    @TempDir
    Path directory;

    /** Counts whole-line occurrences: mid-line quotes in table rows never match. */
    private static int countLiteralLines(String haystack, String needle) {
        int total = 0;
        for (String line : haystack.split("\n", -1)) {
            if (line.equals(needle)) {
                total++;
            }
        }
        return total;
    }

    private String workspace() {
        return directory.resolve("workspace").toString();
    }

    private String activeTaskPath() {
        return workspace() + "/.kratis/ACTIVE_TASK.md";
    }

    private String platformDir() {
        return workspace() + "/.kratis";
    }

    private String skillsDir() {
        return platformDir() + "/skills";
    }

    @Test
    void buildTaskPrompt_containsChaptersAndCanonicalPointer() {
        String prompt = ActiveTaskPrompt.buildTaskPrompt("# Plan\nDo stuff", activeTaskPath());

        assertThat(prompt).contains("You are running as a non-root user inside a sandbox that you own.");
        assertThat(prompt).contains("Passwordless sudo is available.");
        assertThat(prompt).doesNotContain("prefix the command with sudo");
        assertThat(prompt).doesNotContain("sudo apt update && sudo apt install");
        assertThat(prompt).contains("The `sandbox-package-install` skill");
        assertThat(prompt).contains("Approval prompts WILL be answered via HITL");
        assertThat(prompt).contains("Canonical task copy: " + activeTaskPath());
        assertThat(prompt).contains("Keep command output bounded");
        assertThat(prompt).contains("Prefer task-specific tools over ad-hoc scripting");
        assertThat(prompt).contains("check available skills and platform tools");
        String guidanceLines = prompt.lines()
                .filter(line -> line.contains("Prefer task-specific tools")
                        || line.contains("platform tools before writing generic shell."))
                .collect(Collectors.joining("\n"));
        assertThat(guidanceLines).isNotEmpty().doesNotContain("kratis").doesNotContain("sandbox-");
        assertThat(prompt).contains("Execute the user's task systematically: prepare, execute and verify.");
        assertThat(prompt).contains("First, Prepare the environment.");
        assertThat(prompt).contains("Inspect `AGENTS.md`, `CLAUDE.md`, `CONTRIBUTING.md`");
        assertThat(prompt).contains("Install toolchains and project dependencies.");
        assertThat(prompt).contains("Next execute the task.");
        assertThat(prompt).contains("extract the Definition of Done");
        assertThat(prompt).contains("verify-as-you-go");
        assertThat(prompt).contains("Ensure test-coverage and run relevant tests and checks.");
        assertThat(prompt).contains("Finally verify completeness and quality.");
        assertThat(prompt).contains("Re-read the task copy and ensure that all steps have been completed.");
        assertThat(prompt).contains("Execute a strict Definition Of Done as defined by the repository.");
        assertThat(prompt).contains("Finally report to the user.");
        assertThat(prompt).contains("sandbox-share-with-user");
        assertThat(prompt).contains("kratis-share preview");
        assertThat(prompt).contains("`.kratis/` is git-excluded");
        assertThat(prompt)
                .containsSubsequence(
                        "First, Prepare the environment.",
                        "Next execute the task.",
                        "Finally verify completeness and quality.",
                        "Finally report to the user.",
                        "### User Task follows - use the above structure to fully deliver this task");
        assertThat(prompt).contains("### User Task follows - use the above structure to fully deliver this task");
        assertThat(prompt).contains("=====================================");
        assertThat(prompt).contains("# Plan\nDo stuff");
        // The simplified prompt no longer wraps the canvas in plan_context markers.
        assertThat(prompt).doesNotContain("<plan_context>");
    }

    @Test
    void uiScreenshotGuidance_isIncludedInPromptAndActiveTaskDocument() {
        String prompt = ActiveTaskPrompt.buildTaskPrompt("# Plan", activeTaskPath());
        String document = ActiveTaskPrompt.buildActiveTaskDocument("# Plan");

        assertThat(prompt)
                .contains("For UI work, capture screenshots of what you built")
                .contains("headless browser automation such as the Playwright skill into .kratis/")
                .contains("kratis-share attachment command")
                .contains("do this during execution, not after concluding")
                .contains("Do not write conclusions about UI work without first sharing visual evidence.")
                .contains("sandbox-playwright-e2e");
        assertThat(document)
                .contains("capture screenshots with Playwright in headless mode into `.kratis/`")
                .contains("share them with `kratis-share attachment`")
                .contains(
                        "- [ ] UI visual verification (if UI changed): screenshots captured and shared via kratis-share attachment — evidence:");
    }

    @Test
    void withTaskPointer_prefixesCanonicalFileAndGateResume() {
        String wrapped = ActiveTaskPrompt.withTaskPointer("please continue", activeTaskPath());

        assertThat(wrapped).startsWith("Before acting, re-read the canonical task file fresh: ");
        assertThat(wrapped).contains(activeTaskPath());
        assertThat(wrapped).contains("first gate whose exit is not");
        assertThat(wrapped).endsWith("please continue");
    }

    @Test
    void withTaskPointer_nullPrompt_toleratesNullBody() {
        assertThat(ActiveTaskPrompt.withTaskPointer(null, activeTaskPath())).contains(activeTaskPath());
    }

    @Test
    void buildActiveTaskDocument_containsImmutableSectionsAndAgentScratch() {
        String document = ActiveTaskPrompt.buildActiveTaskDocument("# Plan\nDo stuff");

        assertThat(document).contains("## USER TASK (platform, immutable)");
        assertThat(document).contains("# Plan\nDo stuff");
        assertThat(document).contains(ActiveTaskPrompt.taskMarker(ActiveTaskPrompt.canvasHash("# Plan\nDo stuff")));
        // The marker must sit on the last platform line: only a completed chunked write can
        // make the launch grep pass, so an interruption after an earlier chunk self-heals.
        String marker = ActiveTaskPrompt.taskMarker(ActiveTaskPrompt.canvasHash("# Plan\nDo stuff"));
        int markerAt = document.indexOf(marker);
        int scratchHeadingAt = document.lastIndexOf(ActiveTaskPrompt.AGENT_SCRATCH_HEADING);
        assertThat(markerAt).isLessThan(scratchHeadingAt);
        assertThat(document.substring(markerAt + marker.length(), scratchHeadingAt)
                        .strip())
                .as("the marker must be the last platform-owned line")
                .isEmpty();
        assertThat(document).contains("## Guidance updates (newest last)");
        assertThat(document).contains("## DOCKER (platform, immutable)");
        assertThat(document).contains("$TESTCONTAINERS_HOST_OVERRIDE");
        assertThat(document).contains("## OUTPUT (platform, immutable)");
        assertThat(document).contains("Keep command output bounded");
        assertThat(document).contains("## TOOLS (platform, immutable)");
        assertThat(document).contains("Prefer task-specific tools over ad-hoc scripting");
        // Order guard: TOOLS section sits between OUTPUT and REPORT.
        assertThat(document.indexOf("## OUTPUT (platform, immutable)"))
                .isLessThan(document.indexOf("## TOOLS (platform, immutable)"));
        assertThat(document.indexOf("## TOOLS (platform, immutable)"))
                .isLessThan(document.indexOf("## REPORT (platform, immutable)"));
        String toolsSection = document.substring(
                document.indexOf("## TOOLS (platform, immutable)"),
                document.indexOf("## REPORT (platform, immutable)"));
        assertThat(toolsSection).doesNotContain("kratis").doesNotContain("sandbox-");
        assertThat(document).contains("## REPORT (platform, immutable)");
        assertThat(document).contains("## PUBLISH (platform, immutable)");
        assertThat(document).contains("Publishing is not a command you run.");
        assertThat(document.indexOf("## REPORT (platform, immutable)"))
                .isLessThan(document.indexOf("## PUBLISH (platform, immutable)"));
        assertThat(document).contains("### Report");
        assertThat(document).contains("- [ ] Evidence shared — command + printed URL:");
        assertThat(document).contains(ActiveTaskPrompt.AGENT_SCRATCH_HEADING);
        assertThat(document).contains("### Plan");
        assertThat(document).contains("- [ ] step — exit: <command + expected>");
        assertThat(document).contains("### DoD (from canvas + repo docs)");
        assertThat(document).contains("### Evidence log");
    }

    @Test
    void publishGuidance_saysEndingTheTurnPublishes() {
        String prompt = ActiveTaskPrompt.buildTaskPrompt("# Plan", activeTaskPath());
        String document = ActiveTaskPrompt.buildActiveTaskDocument("# Plan");

        assertThat(prompt)
                .contains("End the turn when the workspace is ready to publish")
                .contains("Read the PUBLISH section of the task copy.");
        assertThat(document)
                .contains("End the turn when the workspace is ready to publish")
                .contains("Do not push the branch")
                .contains("no publish happens");
    }

    @Test
    void publishGuidance_namesNoInternalSwitch() {
        String prompt = ActiveTaskPrompt.buildTaskPrompt("# Plan", activeTaskPath());
        String document = ActiveTaskPrompt.buildActiveTaskDocument("# Plan");

        for (String rendered : List.of(prompt, document)) {
            assertThat(rendered)
                    .doesNotContain("Auto CI")
                    .doesNotContain("autoCi")
                    .doesNotContain("auto steer")
                    .doesNotContain("automatic")
                    .doesNotContain("manual");
        }
    }

    @Test
    void buildActiveTaskDocument_shipsGuidanceAndSkillsPlaceholdersWithoutATable() {
        String document = ActiveTaskPrompt.buildActiveTaskDocument("# Canvas");

        assertThat(document.indexOf("## Guidance updates (newest last)"))
                .as("The guidance section must follow the user task")
                .isLessThan(document.indexOf(ActiveTaskPrompt.SKILLS_SECTION_HEADING));
        assertThat(document.substring(document.indexOf("## Guidance updates")))
                .containsSubsequence("## Guidance updates (newest last)", ActiveTaskPrompt.GUIDANCE_PLACEHOLDER);
        assertThat(document).contains(ActiveTaskPrompt.SKILLS_SECTION_HEADING);
        assertThat(document).contains(ActiveTaskPrompt.SKILLS_START_MARKER);
        assertThat(document).contains(ActiveTaskPrompt.SKILLS_END_MARKER);
        // The sidecar renders the table via env.apply_skills; the skeleton must stay table-free.
        assertThat(document).doesNotContain("| Skill Name | Path | When to Use |");
        assertThat(document).doesNotContain("Repository skills checked into this repository");

        String betweenMarkers = document.substring(
                document.indexOf(ActiveTaskPrompt.SKILLS_START_MARKER) + ActiveTaskPrompt.SKILLS_START_MARKER.length(),
                document.indexOf(ActiveTaskPrompt.SKILLS_END_MARKER));
        assertThat(betweenMarkers.trim()).isEqualTo(ActiveTaskPrompt.GUIDANCE_PLACEHOLDER);
        // Both placeholders share the sentinel placeholder; the guidance one sits above the
        // skills heading so the sidecar can turn it into the first guidance entry.
        assertThat(document.indexOf(ActiveTaskPrompt.GUIDANCE_PLACEHOLDER)
                        + ActiveTaskPrompt.GUIDANCE_PLACEHOLDER.length())
                .isLessThan(document.indexOf(ActiveTaskPrompt.SKILLS_SECTION_HEADING));
    }

    @Test
    void buildApplySkillsPayload_carriesCatalogAsRenderedDocsPaths() {
        List<SkillDefinition> skills = List.of(new SkillDefinition(
                "sandbox-service-export",
                "Expose | a | port\nfor verification",
                Path.of("skills/teams/x/sandbox-service-export.tar.gz"),
                SkillSource.TEAM));

        var payload = ActiveTaskPrompt.buildApplySkillsPayload("exec-1", skills, "/kratis/workspace/.kratis/skills");

        assertThat(payload.method()).isEqualTo("env.apply_skills");
        assertThat(payload.skills()).hasSize(1);
        assertThat(payload.skills().getFirst().name()).isEqualTo("sandbox-service-export");
        assertThat(payload.skills().getFirst().relativeDocsPath())
                .isEqualTo("/kratis/workspace/.kratis/skills/sandbox-service-export/SKILL.md");
        assertThat(ActiveTaskPrompt.buildApplySkillsPayload("exec-1", null, skillsDir())
                        .skills())
                .isEmpty();
    }

    @Test
    void buildActiveTaskDocument_neutralizesAnchorShapedCanvasLines() {
        String canvas = String.join(
                "\n",
                "# Task",
                "## Available Skills",
                "## Guidance updates (newest last)",
                "## Agent scratch (agent owns below this line)",
                "<!-- kratis:skills:start -->",
                "<!-- kratis:skills:end -->",
                "_None yet_");

        String document = ActiveTaskPrompt.buildActiveTaskDocument(canvas);
        String sanitized =
                document.substring(document.indexOf("# Task"), document.lastIndexOf(ActiveTaskPrompt.GUIDANCE_HEADING));

        for (String anchor : List.of(
                ActiveTaskPrompt.SKILLS_SECTION_HEADING,
                ActiveTaskPrompt.GUIDANCE_HEADING,
                ActiveTaskPrompt.AGENT_SCRATCH_HEADING,
                ActiveTaskPrompt.SKILLS_START_MARKER,
                ActiveTaskPrompt.SKILLS_END_MARKER)) {
            assertThat(countLiteralLines(sanitized, anchor))
                    .as("no unescaped anchor-shaped line may remain in the canvas region: %s", anchor)
                    .isZero();
        }
        // The placeholder only appears in the skeleton's own two slots.
        assertThat(countLiteralLines(document, ActiveTaskPrompt.GUIDANCE_PLACEHOLDER))
                .isEqualTo(2);
        assertThat(sanitized).contains("\\## Available Skills");
    }

    @Test
    void activeTaskContract_constantsMatchTheSidecarByteForByte() throws Exception {
        Map<String, String> sidecarConstants = sidecarActiveTaskConstants();

        assertThat(sidecarConstants.get("activeTaskSkillsStartMarker")).isEqualTo(ActiveTaskPrompt.SKILLS_START_MARKER);
        assertThat(sidecarConstants.get("activeTaskSkillsEndMarker")).isEqualTo(ActiveTaskPrompt.SKILLS_END_MARKER);
        assertThat(sidecarConstants.get("activeTaskSkillsHeading")).isEqualTo(ActiveTaskPrompt.SKILLS_SECTION_HEADING);
        assertThat(sidecarConstants.get("noneYetPlaceholder")).isEqualTo(ActiveTaskPrompt.GUIDANCE_PLACEHOLDER);
        assertThat(sidecarConstants.get("activeTaskAgentScratchHeading"))
                .isEqualTo(ActiveTaskPrompt.AGENT_SCRATCH_HEADING);
        assertThat(sidecarConstants.get("activeTaskGuidanceHeading")).isEqualTo(ActiveTaskPrompt.GUIDANCE_HEADING);
        assertThat(sidecarConstants.get("activeTaskTaskMarkerPrefix")).isEqualTo(ActiveTaskPrompt.TASK_MARKER_PREFIX);
        assertThat(sidecarConstants.get("guidanceSentinelPrefix")).isEqualTo(ActiveTaskPrompt.GUIDANCE_SENTINEL_PREFIX);
        assertThat(sidecarConstants.get("activeTaskGuidanceDir")).isEqualTo(ActiveTaskPrompt.GUIDANCE_DIR);
        assertThat(sidecarConstants.get("activeTaskInlinePromptLimit"))
                .isEqualTo(Integer.toString(ActiveTaskPrompt.INLINE_PROMPT_LIMIT));
        assertThat(sidecarConstants.get("activeTaskHeadChars"))
                .isEqualTo(Integer.toString(ActiveTaskPrompt.HEAD_CHARS));
    }

    // Reads the Go constants file so the contract cannot drift between the renderers.
    private static Map<String, String> sidecarActiveTaskConstants() throws IOException {
        Path sidecarRoot = repoRoot().resolve("sidecar");
        Path constantsFile = sidecarRoot.resolve("rpc/activetask_constants.go");
        assertThat(constantsFile)
                .as("Sidecar constants file %s must exist; run this test from the control-plane module", constantsFile)
                .exists();
        String source = Files.readString(constantsFile);
        Pattern quoted = Pattern.compile("(\\w+)\\s*=\\s*\"([^\"]*)\"");
        Map<String, String> values = new HashMap<>();
        Matcher matcher = quoted.matcher(source);
        while (matcher.find()) {
            values.put(matcher.group(1), matcher.group(2));
        }
        Pattern numbers = Pattern.compile("(\\w+)\\s*=\\s*(\\d+)");
        Matcher numbersMatcher = numbers.matcher(source);
        while (numbersMatcher.find()) {
            values.putIfAbsent(numbersMatcher.group(1), numbersMatcher.group(2));
        }
        return values;
    }

    private static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null && !(dir.resolve("sidecar").toFile().isDirectory())) {
            dir = dir.getParent();
        }
        if (dir == null) {
            throw new IllegalStateException(
                    "Cannot locate the sidecar directory; run tests from the control-plane module");
        }
        return dir;
    }

    @Test
    void buildWriteCommands_targetsActiveTaskPathAndRoundTrips() {
        String document = ActiveTaskPrompt.buildActiveTaskDocument("# Plan\nDo stuff");

        List<String> commands = ActiveTaskPrompt.buildWriteCommands(document, activeTaskPath(), platformDir());

        assertThat(commands).isNotEmpty();
        String tempPath = platformDir() + "/.ACTIVE_TASK.tmp";
        // Chunks land in the platform's temp file; the final command moves it into place.
        assertThat(commands.getLast())
                .contains("mv '" + tempPath + "' '" + activeTaskPath() + "'")
                .doesNotContain("base64 -d")
                .contains("test -s '" + activeTaskPath() + "'");
        StringBuilder encoded = new StringBuilder();
        for (String command : commands.subList(0, commands.size() - 1)) {
            assertThat(command).contains(tempPath);
            int start = command.indexOf("echo '") + "echo '".length();
            int end = command.indexOf("' | base64 -d");
            encoded.append(command, start, end);
        }
        assertThat(new String(Base64.getDecoder().decode(encoded.toString()), StandardCharsets.UTF_8))
                .isEqualTo(document);
    }
}
