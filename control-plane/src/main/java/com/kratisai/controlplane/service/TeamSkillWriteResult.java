package com.kratisai.controlplane.service;

import java.util.Objects;

/** Outcome of persisting a team-skill archive uploaded or staged from a sandbox. */
public record TeamSkillWriteResult(Status status, String name, String checksumSha256) {

    public TeamSkillWriteResult {
        Objects.requireNonNull(status, "status is required");
        Objects.requireNonNull(name, "name is required");
        Objects.requireNonNull(checksumSha256, "checksumSha256 is required");
    }

    public enum Status {
        CREATED,
        UPDATED
    }
}
