package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Renders the sandbox ACTIVE_TASK.md skeleton used by the write-once launch path. */
public final class ActiveTaskPrompt {

    private static final int WRITE_CHUNK_CHARS = 8000;

    // Wire values of the ACTIVE_TASK patch contract shared with sidecar/rpc/activetask*.go.
    // The parity tests in both codebases fail the build when either copy drifts. The guidance
    // id and the task marker are derived on one side only and then carried as opaque text:
    // guidance ids come from the sidecar's content hash, and the task marker embeds the
    // canvas fingerprint computed here so the launch probe can self-heal stale docs.
    public static final String TASK_MARKER_PREFIX = "<!-- kratis:task:";
    public static final String SKILLS_SECTION_HEADING = "## Available Skills";
    public static final String SKILLS_START_MARKER = "<!-- kratis:skills:start -->";
    public static final String SKILLS_END_MARKER = "<!-- kratis:skills:end -->";
    public static final String GUIDANCE_HEADING = "## Guidance updates (newest last)";
    public static final String GUIDANCE_PLACEHOLDER = "_None yet_";
    public static final String AGENT_SCRATCH_HEADING = "## Agent scratch (agent owns below this line)";
    public static final String GUIDANCE_SENTINEL_PREFIX = "kratis-guidance:";
    public static final String GUIDANCE_DIR = ".kratis/active-task/guidance/";
    public static final int INLINE_PROMPT_LIMIT = 512;
    public static final int HEAD_CHARS = 200;

    private static final String DOCKER_GUIDANCE = """
            Docker talks to a rootless Docker-in-Docker sibling over TCP (`DOCKER_HOST`; there is no \
            socket) and Testcontainers is preconfigured.

            - Reach inner containers by their published port on `$TESTCONTAINERS_HOST_OVERRIDE`, \
            never by container IP: container IPs are not routable from here.
            - `--privileged` inner containers fail to start; do not reach for it.
            - Ryuk is disabled and container reuse is enabled, so containers persist across runs. \
            Remove the reusable container if state goes stale.
            """;

    // A single unbounded command result (dependency downloads, full build logs) can exceed the model
    // context window and abort the run, so keep output small and inspect files by range.
    private static final String OUTPUT_GUIDANCE = """
            Keep command output bounded. Redirect noisy build/test/install logs to a file and read \
            only the tail (e.g. `./mvnw -q verify > /tmp/verify.log 2>&1; tail -n 120 /tmp/verify.log`); \
            never `cat` a whole large file or log, and read only the relevant line range instead. \
            A single multi-megabyte command result can exceed the model context window and abort the run.
            """;

    // A purpose-built tool already encodes addressing, retry, and audit behavior; ad-hoc shell
    // for the same job silently drifts from it.
    private static final String TOOL_GUIDANCE = "Prefer task-specific tools over ad-hoc scripting: check available "
            + "skills and platform tools before writing generic shell.";

    private static final String PUBLISH_GUIDANCE = """
            ## PUBLISH (platform, immutable)

            Publishing is not a command you run. It happens after your turn is complete.

            - End the turn when the workspace is ready to publish. Write the report, stop all tool calls, and finish your response.
            - A publish takes the workspace as it is. Stop only at a state that you are willing to publish.
            - To ask the user a question, use a HITL question or permission request. The turn stays open and no publish happens.
            - Do not push the branch or open a pull request yourself. The platform owns publishing.
            - You do not have to commit. A publish commits the whole change set for you.
            - A publish happens after your turn completes, never inside it. Do not poll `kratis-pr status` for the publish that
              your turn will trigger.
            - When a base-branch conflict or a failed check comes back to you, fix it, verify it, and end the turn again.
            """;

    private ActiveTaskPrompt() {}

    public static String withTaskPointer(String promptText, String activeTaskPath) {
        String body = promptText != null ? promptText : "";
        return """
                Before acting, re-read the canonical task file fresh: %s (§1 Task plus §3 Gates) and \
                continue from the first gate whose exit is not yet evidenced in-session. Do not claim \
                completion without that evidence.

                %s""".formatted(activeTaskPath, body);
    }

    public static String buildTaskPrompt(String canvasContent, String activeTaskPath) {
        //                Execute the user's task systematically: prepare, execute and verify.
        //                First, Prepare the environment.
        //                 - Inspect `AGENTS.md`, `CLAUDE.md`, `CONTRIBUTING.md` (repo root first, then the task
        //                 subproject) and any repo `skills` for build/setup instructions
        String canvas = canvasContent != null ? canvasContent : "";
        return """
                You are running as a non-root user inside a sandbox that you own. You can and should \
                make changes to this sandbox as needed to complete the task. Passwordless sudo is \
                available. Approval prompts WILL be answered via HITL — always attempt the action, \
                never skip work to avoid a prompt.

                Canonical task copy: %s — re-read it at every gate.

                %s

                Execute the user's task systematically: prepare, execute and verify.
                First, Prepare the environment.
                 - Inspect `AGENTS.md`, `CLAUDE.md`, `CONTRIBUTING.md` (repo root first, then the task
                 subproject) and any repo `skills` for build/setup instructions
                 - Install toolchains and project dependencies. The `sandbox-package-install` skill \
                 covers system packages, language toolchains, and project dependencies.
                 - %s

                Next execute the task.
                 - Plan. Before edits: extract the Definition of Done (canvas acceptance plus \
                the repo-doc checks: build/test/lint/typecheck etc.)
                 - Implement the task as described in the task copy and verify-as-you-go.
                 - Ensure test-coverage and run relevant tests and checks.

                Finally verify completeness and quality.
                 - Re-read the task copy and ensure that all steps have been completed.
                 - Inspect `AGENTS.md`, `CLAUDE.md`, `CONTRIBUTING.md` (repo root first, then the task \
                subproject) and any repo `skills` and ensure that all guidance has been met.
                 - Execute a strict Definition Of Done as defined by the repository. Validate all \
                quality gates.

                Finally report to the user.
                 - Write a short final message: what changed, how you verified it, and any
                remaining risk.
                 - Share the evidence the user cannot see from the diff. Use the
                `sandbox-share-with-user` skill; do not invent flags.
                   - For UI work, capture screenshots of what you built (using headless browser \
                automation such as the Playwright skill into .kratis/) and share them using the \
                kratis-share attachment command — do this during execution, not after concluding. \
                Do not write conclusions about UI work without first sharing visual evidence. Use \
                the sandbox-playwright-e2e skill in headless mode.
                   - Running application: share the preview URL with `kratis-share preview`.
                   - Long log or written summary: write a markdown file under `.kratis/` and
                share it as an attachment.
                 - Claim a shared attachment or preview only after `kratis-share` exits 0 and
                prints a `/attachments/...` or `/preview/...` URL.
                 - Never commit report artifacts. `.kratis/` is git-excluded.
                 - Do not end the task without the report. A report with no evidence is
                correct only when the task produced nothing to show.
                 - End the turn when the workspace is ready to publish. Read the PUBLISH \
                section of the task copy.

                ### User Task follows - use the above structure to fully deliver this task
                =====================================
                %s
                """.formatted(activeTaskPath, OUTPUT_GUIDANCE, TOOL_GUIDANCE, canvas);
    }

    // The skills section ships as a marker pair with a placeholder only: the sidecar renders and
    // splices the table via env.apply_skills, so no shell quoting of free text happens here. The
    // canvas is sanitized and fingerprinted first: docs a reused environment inherited from a
    // previous execution lack the current task marker, which is what re-triggers the skeleton
    // write, and anchor-shaped canvas lines are backslash-escaped so quoted headings, markers,
    // and the placeholder can never redirect or wedge the sidecar's splices. The marker sits on
    // the LAST platform line, so only a completed chunked write can make the grep probe pass:
    // an interruption after any earlier chunk leaves the doc without it and self-heals.
    public static String buildActiveTaskDocument(String canvasContent) {
        return buildActiveTaskDocument(canvasContent, canvasHash(canvasContent));
    }

    static String buildActiveTaskDocument(String canvasContent, String canvasHash) {
        String canvas = canvasContent != null ? canvasContent : "";
        return """
                > Source of truth. Re-read fresh at each gate below.
                > PLATFORM sections: do not edit. AGENT section: you own.

                ## USER TASK (platform, immutable)

                %s

                ## Guidance updates (newest last)

                %s

                %s

                <!-- kratis:skills:start -->
                %s
                <!-- kratis:skills:end -->

                ## DOCKER (platform, immutable)

                %s

                ## OUTPUT (platform, immutable)

                %s

                ## TOOLS (platform, immutable)

                %s

                ## REPORT (platform, immutable)

                Report once, at the end of the task, after the Definition of Done gates pass.

                - Write a short final message: changes, verification, remaining risk.
                - Share evidence with the `sandbox-share-with-user` skill.
                - UI or visual change: capture screenshots with Playwright in headless mode into `.kratis/`, \
                then share them with `kratis-share attachment`.
                - Running application: `kratis-share preview`.
                - Long log or written summary: markdown attachment from `.kratis/`.
                - Claim a share only after `kratis-share` exits 0 and prints a URL.
                - Never commit report artifacts. `.kratis/` is git-excluded.

                %s

                <!-- kratis:task:%s -->

                %s

                ### Plan

                - [ ] step — exit: <command + expected>

                ### DoD (from canvas + repo docs)

                - [ ] <check> — evidence:
                - [ ] UI visual verification (if UI changed): screenshots captured and shared via kratis-share attachment — evidence:

                ### Evidence log

                ### Report

                - [ ] Summary message — what changed, how verified:
                - [ ] Evidence shared — command + printed URL:
                """.formatted(
                        neutralizeAnchorShapes(canvas),
                        GUIDANCE_PLACEHOLDER,
                        SKILLS_SECTION_HEADING,
                        GUIDANCE_PLACEHOLDER,
                        DOCKER_GUIDANCE,
                        OUTPUT_GUIDANCE,
                        TOOL_GUIDANCE,
                        PUBLISH_GUIDANCE,
                        canvasHash,
                        AGENT_SCRATCH_HEADING);
    }

    /** The probe line pinning the doc to one canvas content. */
    public static String taskMarker(String canvasHash) {
        return TASK_MARKER_PREFIX + canvasHash + " -->";
    }

    /** Hex SHA-256 over the canvas content, so doc freshness is content-addressed. */
    public static String canvasHash(String canvasContent) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((canvasContent != null ? canvasContent : "")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Prefixes a backslash before anchor-shaped lines (section headings, the marker pair, the
     * placeholder) in the canvas, so quoted heading/ marker text cannot redirect or wedge the
     * sidecar's line-anchored splices. Markdown renders the escape away, so the agent reads
     * the text unchanged.
     */
    static String neutralizeAnchorShapes(String canvasContent) {
        String canvas = canvasContent != null ? canvasContent : "";
        if (canvas.isEmpty()) {
            return canvas;
        }
        List<String> anchorLines = List.of(
                GUIDANCE_HEADING,
                SKILLS_SECTION_HEADING,
                AGENT_SCRATCH_HEADING,
                SKILLS_START_MARKER,
                SKILLS_END_MARKER,
                GUIDANCE_PLACEHOLDER,
                TASK_MARKER_PREFIX);
        return java.util.Arrays.stream(canvas.split("\n", -1))
                .map(line -> {
                    for (String anchor : anchorLines) {
                        if (line.stripLeading().startsWith(anchor)) {
                            return "\\" + line;
                        }
                    }
                    return line;
                })
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    public static EnvironmentRpcPayload.ApplySkills buildApplySkillsPayload(
            String executionId, List<SkillDefinition> skills, String skillsDir) {
        List<EnvironmentRpcPayload.ApplySkill> items = (skills == null ? List.<SkillDefinition>of() : skills)
                .stream()
                        .map(skill -> new EnvironmentRpcPayload.ApplySkill(
                                skill.name(), skill.description(), skill.catalogPath(skillsDir)))
                        .toList();
        return new EnvironmentRpcPayload.ApplySkills(executionId, items);
    }

    // Each chunk lands in a temp file inside the git-ignored platform directory and the final
    // command moves it into place: the agent never observes a partial skeleton, and an
    // interrupted write leaves the task path missing so the next launch's probe rewrites it.
    // The canvas marker stays on the last platform line for the stale-doc probe.
    public static List<String> buildWriteCommands(String document, String activeTaskPath, String platformDir) {
        String skeleton = document != null ? document : "";
        String encoded = Base64.getEncoder().encodeToString(skeleton.getBytes(StandardCharsets.UTF_8));
        String tempPath = platformDir + "/.ACTIVE_TASK.tmp";
        List<String> commands = new ArrayList<>();
        String quotedPath = "'" + activeTaskPath + "'";
        String quotedDir = "'" + platformDir + "'";
        String quotedTemp = "'" + tempPath + "'";
        if (encoded.isEmpty()) {
            commands.add("mkdir -p " + quotedDir + " && test -s " + quotedPath);
            return List.copyOf(commands);
        }
        boolean first = true;
        for (int i = 0; i < encoded.length(); i += WRITE_CHUNK_CHARS) {
            String chunk = encoded.substring(i, Math.min(i + WRITE_CHUNK_CHARS, encoded.length()));
            String redirect = first ? ">" : ">>";
            commands.add(
                    "mkdir -p " + quotedDir + " && echo '" + chunk + "' | base64 -d " + redirect + " " + quotedTemp);
            first = false;
        }
        commands.add("mv " + quotedTemp + " " + quotedPath
                + " && printf '%s\\n' '.kratis/' >> .git/info/exclude 2>/dev/null || true; "
                + "git check-ignore -q '.kratis/ACTIVE_TASK.md' 2>/dev/null || true; test -s " + quotedPath);
        return List.copyOf(commands);
    }
}
