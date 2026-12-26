package com.kratisai.controlplane.service;

import java.util.List;

final class CiSteeringPrompt {

    private static final int MAX_ID_CHARS = 120;
    private static final int MAX_NAME_CHARS = 200;
    private static final int MAX_URL_CHARS = 500;
    private static final int MAX_PREVIEW_CHARS = 240;

    private CiSteeringPrompt() {}

    record Failure(String name, String url) {}

    record ReviewThread(String id, String author, String path, Integer line, String url, String preview) {}

    static String build(List<Failure> failures, List<ReviewThread> reviewThreads, boolean autoPublish) {
        boolean hasFailures = failures != null && !failures.isEmpty();
        boolean hasThreads = reviewThreads != null && !reviewThreads.isEmpty();
        StringBuilder sb = new StringBuilder();
        sb.append(
                "Follow the `sandbox-pr-investigation` skill (`.kratis/skills/sandbox-pr-investigation/SKILL.md`) to investigate and act on the pull request feedback below.\n\n");

        if (hasFailures) {
            sb.append("Upstream CI checks failed on this pull request:\n");
            for (Failure failure : failures) {
                String safeName = sanitizeInline(failure.name(), MAX_NAME_CHARS);
                sb.append("- ").append(safeName.isEmpty() ? "check" : safeName);
                String safeUrl = sanitizeInline(failure.url(), MAX_URL_CHARS);
                if (!safeUrl.isEmpty()) {
                    sb.append(" (").append(safeUrl).append(")");
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        if (hasThreads) {
            sb.append("New or updated open review threads on this pull request:\n");
            for (ReviewThread thread : reviewThreads) {
                String safeId = sanitizeInline(thread.id(), MAX_ID_CHARS);
                sb.append("- `").append(safeId.isEmpty() ? "thread" : safeId).append("`");
                String safeAuthor = sanitizeInline(thread.author(), MAX_ID_CHARS);
                if (!safeAuthor.isEmpty()) {
                    sb.append(" by ").append(safeAuthor);
                }
                String safePath = sanitizeInline(thread.path(), MAX_NAME_CHARS);
                if (!safePath.isEmpty()) {
                    sb.append(" on `").append(safePath);
                    if (thread.line() != null) {
                        sb.append(':').append(thread.line());
                    }
                    sb.append('`');
                }
                String safeUrl = sanitizeInline(thread.url(), MAX_URL_CHARS);
                if (!safeUrl.isEmpty()) {
                    sb.append(" (").append(safeUrl).append(")");
                }
                String safePreview = sanitizeInline(thread.preview(), MAX_PREVIEW_CHARS);
                if (!safePreview.isEmpty()) {
                    sb.append(": ").append(safePreview);
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        if (!hasFailures && !hasThreads) {
            sb.append("- Inspect the pull request with `kratis-pr activity` and `kratis-pr show <id> --logs`.\n\n");
        }

        sb.append("Steps:\n");
        sb.append(
                "1. Run `kratis-pr activity` and `kratis-pr show <id>` (add `--logs` for failed checks) to inspect full details and logs.\n");
        sb.append("2. Verify each finding against the local workspace and reproduce failures if applicable.\n");
        sb.append("3. Fix valid, in-scope issues and verify the relevant tests pass locally.\n");
        sb.append(
                "4. For ambiguous, flaky, unrelated, or invalid items—and to post replies to review threads—collect your evidence and use `kratis-pr consult`.\n");
        sb.append("\nImportant: ");
        sb.append(
                autoPublish
                        ? "Auto publish is on for this topic: finish your fix, commit, and keep the workspace ready; the platform will push it to the pull request when your turn completes. Posting PR replies still goes through `kratis-pr consult`."
                        : "Fixes stay local until the user publishes them.");
        return sb.toString();
    }

    private static String sanitizeInline(String value, int maxChars) {
        if (value == null || value.isBlank()) {
            return "";
        }
        StringBuilder cleaned = new StringBuilder(Math.min(value.length(), maxChars));
        for (int i = 0; i < value.length() && cleaned.length() < maxChars; i++) {
            char ch = value.charAt(i);
            if (Character.isISOControl(ch) || ch == '\u2028' || ch == '\u2029') {
                cleaned.append(' ');
            } else {
                cleaned.append(ch);
            }
        }
        return cleaned.toString().trim();
    }
}
