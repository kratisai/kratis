package com.kratisai.controlplane.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Durable request to evaluate a team's wiki, reconstructed after a restart. */
@Entity
@Table(name = "team_wiki_schedules")
public class TeamWikiSchedule {

    @Id
    @Column(name = "team_id", nullable = false)
    private UUID teamId;

    @Column(name = "requested_at", nullable = false)
    private Instant requestedAt;

    @Column(name = "not_before")
    private Instant notBefore;

    @Column(name = "dirty_since")
    private Instant dirtySince;

    @Column(name = "reason", length = 100)
    private String reason;

    public TeamWikiSchedule() {}

    public TeamWikiSchedule(UUID teamId, Instant requestedAt, @Nullable String reason) {
        this.teamId = Objects.requireNonNull(teamId, "teamId");
        this.requestedAt = Objects.requireNonNull(requestedAt, "requestedAt");
        this.reason = reason;
    }

    public UUID getTeamId() {
        return teamId;
    }

    public void setTeamId(UUID teamId) {
        this.teamId = teamId;
    }

    public Instant getRequestedAt() {
        return requestedAt;
    }

    public void setRequestedAt(Instant requestedAt) {
        this.requestedAt = requestedAt;
    }

    public @Nullable Instant getNotBefore() {
        return notBefore;
    }

    public void setNotBefore(@Nullable Instant notBefore) {
        this.notBefore = notBefore;
    }

    public @Nullable Instant getDirtySince() {
        return dirtySince;
    }

    public void setDirtySince(@Nullable Instant dirtySince) {
        this.dirtySince = dirtySince;
    }

    public @Nullable String getReason() {
        return reason;
    }

    public void setReason(@Nullable String reason) {
        this.reason = reason;
    }
}
