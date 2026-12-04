package com.kratisai.controlplane.repository;

import com.kratisai.controlplane.model.TeamWikiSchedule;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TeamWikiScheduleRepository extends JpaRepository<TeamWikiSchedule, UUID> {

    /**
     * A new source change clears any future deadline so the next evaluation happens immediately and
     * recomputes every gate. The first dirty time is retained until the evaluator clears the row.
     */
    @Modifying
    @Query(value = """
                    INSERT INTO team_wiki_schedules (team_id, requested_at, not_before, dirty_since, reason)
                    VALUES (:teamId, :requestedAt, NULL, NULL, :reason)
                    ON CONFLICT (team_id) DO UPDATE
                    SET requested_at = EXCLUDED.requested_at,
                        not_before = NULL,
                        reason = EXCLUDED.reason
                    """, nativeQuery = true)
    void upsertRequest(
            @Param("teamId") UUID teamId, @Param("requestedAt") Instant requestedAt, @Param("reason") String reason);

    @Modifying
    @Query(value = """
                    INSERT INTO team_wiki_schedules (team_id, requested_at, dirty_since, not_before, reason)
                    VALUES (:teamId, :requestedAt, :dirtySince, :notBefore, :reason)
                    ON CONFLICT (team_id) DO UPDATE
                    SET requested_at = EXCLUDED.requested_at,
                        dirty_since = EXCLUDED.dirty_since,
                        not_before = EXCLUDED.not_before,
                        reason = EXCLUDED.reason
                    """, nativeQuery = true)
    void upsertPending(
            @Param("teamId") UUID teamId,
            @Param("requestedAt") Instant requestedAt,
            @Param("dirtySince") @Nullable Instant dirtySince,
            @Param("notBefore") @Nullable Instant notBefore,
            @Param("reason") String reason);

    @Modifying(clearAutomatically = true)
    @Query("DELETE FROM TeamWikiSchedule schedule WHERE schedule.teamId = :teamId")
    void deleteByTeamId(@Param("teamId") UUID teamId);

    @Modifying(clearAutomatically = true)
    @Query("""
            DELETE FROM TeamWikiSchedule schedule
            WHERE schedule.teamId = :teamId AND schedule.requestedAt = :requestedAt
            """)
    void deleteByTeamIdAndRequestedAt(@Param("teamId") UUID teamId, @Param("requestedAt") Instant requestedAt);
}
