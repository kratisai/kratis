package com.kratisai.controlplane.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(
        name = "chats",
        indexes = {
            @Index(name = "idx_chats_team_user", columnList = "team_id, user_id"),
            @Index(name = "idx_chats_team_updated", columnList = "team_id, updated_at")
        })
public class ChatEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "team_id", nullable = false)
    private Team team;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(nullable = false, length = 500)
    private String title;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "archived_at")
    private Instant archivedAt;

    /** Topic-scoped opt-in: auto-approve every permission request without prompting. */
    @Column(name = "allow_all_permissions", nullable = false)
    private boolean allowAllPermissions = false;

    /** Topic-scoped opt-in: wake/steer the agent automatically when open-PR checks fail. */
    @Column(name = "auto_steer_ci_failures", nullable = false)
    private boolean autoSteerCiFailures = false;

    public ChatEntity() {}

    public ChatEntity(Team team, User user, String title) {
        this.team = team;
        this.user = user;
        this.title = title;
    }

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public Team getTeam() {
        return team;
    }

    public void setTeam(Team team) {
        this.team = team;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void touchUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Instant getArchivedAt() {
        return archivedAt;
    }

    public void setArchivedAt(Instant archivedAt) {
        this.archivedAt = archivedAt;
    }

    public boolean isAllowAllPermissions() {
        return allowAllPermissions;
    }

    public void setAllowAllPermissions(boolean allowAllPermissions) {
        this.allowAllPermissions = allowAllPermissions;
    }

    public boolean isAutoSteerCiFailures() {
        return autoSteerCiFailures;
    }

    public void setAutoSteerCiFailures(boolean autoSteerCiFailures) {
        this.autoSteerCiFailures = autoSteerCiFailures;
    }
}
