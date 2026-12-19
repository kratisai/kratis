package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

/**
 * Snapshot of a team-skill archive the connector staged in its state root while requesting approval
 * to persist it. The control plane reads the archive back via {@code env.read_file_bytes} only after
 * approval, verifies the digest and size against this snapshot, and persists it. The connector never
 * performs the write itself.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SkillWriteStaged(
        @JsonProperty("path") String path,
        @JsonProperty("sha256") String sha256,
        @JsonProperty("sizeBytes") long sizeBytes,
        @JsonProperty("name") String name,
        @JsonProperty("description") String description) {

    public SkillWriteStaged {
        Objects.requireNonNull(path, "path is required");
        if (path.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        Objects.requireNonNull(sha256, "sha256 is required");
        if (sha256.isBlank()) {
            throw new IllegalArgumentException("sha256 is required");
        }
        if (sizeBytes < 1) {
            throw new IllegalArgumentException("sizeBytes must be at least 1");
        }
        Objects.requireNonNull(name, "name is required");
        if (name.isBlank()) {
            throw new IllegalArgumentException("name is required");
        }
    }
}
