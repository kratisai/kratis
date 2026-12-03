package com.kratisai.controlplane.ingestion.write;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public final class WikiLinkStatus {

    private WikiLinkStatus() {}

    /** One broken link: the pages that reference it, and what to do about it. */
    public record Problem(
            String link, List<String> referrers, @Nullable String remedy) {
        public Problem {
            referrers = List.copyOf(referrers);
        }

        public String render() {
            StringBuilder text = new StringBuilder(link)
                    .append(" (referenced by: ")
                    .append(String.join(", ", referrers))
                    .append(')');
            if (remedy != null && !remedy.isBlank()) {
                text.append(" — ").append(remedy);
            }
            return text.toString();
        }
    }

    public static List<Problem> fromReferrerMap(Map<String, List<String>> referrersByLink) {
        return fromReferrerMap(referrersByLink, Map.of());
    }

    public static List<Problem> fromReferrerMap(
            Map<String, List<String>> referrersByLink, Map<String, String> remedyByLink) {
        return referrersByLink.entrySet().stream()
                .map(entry -> new Problem(entry.getKey(), entry.getValue(), remedyByLink.get(entry.getKey())))
                .toList();
    }

    public static String render(List<Problem> problems) {
        if (problems.isEmpty()) return "(none - all links resolve)";
        return problems.stream().map(Problem::render).toList().toString();
    }
}
