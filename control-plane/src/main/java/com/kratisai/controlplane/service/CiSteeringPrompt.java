package com.kratisai.controlplane.service;

import java.util.List;

final class CiSteeringPrompt {

    private static final int MAX_NAME_CHARS = 200;
    private static final int MAX_URL_CHARS = 500;

    private CiSteeringPrompt() {}

    record Failure(String name, String url) {}

    static String build(List<Failure> failures, boolean autoPublish) {
        StringBuilder sb = new StringBuilder();
        sb.append("Upstream CI checks failed on this pull request:\n");
        if (failures == null || failures.isEmpty()) {
            sb.append(
                    "- Inspect the latest failing CI checks with `kratis-pr activity` and `kratis-pr show <id> --logs`.\n");
        } else {
            for (Failure failure : failures) {
                String safeName = sanitizeInline(failure.name(), MAX_NAME_CHARS);
                sb.append("- ").append(safeName.isEmpty() ? "check" : safeName);
                String safeUrl = sanitizeInline(failure.url(), MAX_URL_CHARS);
                if (!safeUrl.isEmpty()) {
                    sb.append(" (").append(safeUrl).append(")");
                }
                sb.append("\n");
            }
        }
        sb.append("\nInvestigate the failure(s):\n");
        sb.append(
                "1. Run `kratis-pr activity` and `kratis-pr show <id> --logs` to inspect the failure details and logs.\n");
        sb.append("2. Reproduce locally in the workspace if applicable.\n");
        sb.append(
                "3. If the failure points to a clear defect caused by our changes, fix it and verify tests pass locally.\n");
        sb.append(
                "4. If the failure looks flaky, unrelated, or ambiguous, explain your evidence and use `kratis-pr consult` (or `elicitation/create`) before making broad changes.\n");
        sb.append("\nImportant: ");
        sb.append(
                autoPublish
                        ? "Auto publish is on for this topic: finish your fix, commit, and keep the workspace ready; the platform will push it to the pull request when your turn completes."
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
            if (Character.isISOControl(ch)) {
                cleaned.append(' ');
            } else {
                cleaned.append(ch);
            }
        }
        return cleaned.toString().trim();
    }
}
