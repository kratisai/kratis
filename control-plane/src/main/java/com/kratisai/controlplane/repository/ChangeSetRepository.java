package com.kratisai.controlplane.repository;

import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface ChangeSetRepository extends JpaRepository<ChangeSet, UUID> {
    List<ChangeSet> findByExecutionIdOrderBySeqAsc(UUID executionId);

    @Query("SELECT cs.id FROM ChangeSet cs WHERE cs.prNumber IS NOT NULL"
            + " AND (cs.prStatus IS NULL OR cs.prStatus = :open) AND cs.seq ="
            + " (SELECT MAX(latest.seq) FROM ChangeSet latest WHERE latest.execution = cs.execution"
            + " AND latest.prNumber IS NOT NULL)"
            + " AND cs.execution.startedAt >= :cutoff AND cs.execution.repository IS NOT NULL")
    List<UUID> findRecentOpenPullRequestIds(@Param("open") PublishedPrStatus open, @Param("cutoff") Instant cutoff);

    @Query("SELECT cs FROM ChangeSet cs JOIN FETCH cs.execution e JOIN FETCH e.chat c JOIN FETCH c.team"
            + " LEFT JOIN FETCH e.repository r LEFT JOIN FETCH r.credential WHERE cs.id = :id")
    Optional<ChangeSet> findWithPollingGraphById(@Param("id") UUID id);

    @Query("SELECT cs FROM ChangeSet cs JOIN FETCH cs.execution e JOIN FETCH e.chat c JOIN FETCH c.team"
            + " JOIN FETCH e.environment env LEFT JOIN FETCH e.repository r WHERE cs.id = :id"
            + " AND cs.seq = (SELECT MAX(latest.seq) FROM ChangeSet latest WHERE latest.execution = cs.execution"
            + " AND latest.prNumber IS NOT NULL)")
    Optional<ChangeSet> findWithSteeringGraphById(@Param("id") UUID id);

    @Query("SELECT cs FROM ChangeSet cs JOIN FETCH cs.execution e WHERE cs.id = :id")
    Optional<ChangeSet> findWithExecutionById(@Param("id") UUID id);

    @Modifying
    @Query("UPDATE ChangeSet cs SET cs.ciAutoSteerCount = cs.ciAutoSteerCount + 1"
            + " WHERE cs.id = :id AND cs.ciAutoSteerCount < :maxAttempts")
    int incrementCiAutoSteerCountIfBelow(@Param("id") UUID id, @Param("maxAttempts") int maxAttempts);

    @Modifying
    @Query("UPDATE ChangeSet cs SET cs.prChecksState = :failed"
            + " WHERE cs.id = :id AND (cs.prChecksState IS NULL OR cs.prChecksState <> :failed)")
    int transitionPrChecksStateToFailed(@Param("id") UUID id, @Param("failed") PrChecksState failed);

    @Modifying
    @Query("UPDATE ChangeSet cs SET cs.prChecksState = :pending" + " WHERE cs.id = :id AND cs.prChecksState = :failed")
    int rearmPrChecksState(
            @Param("id") UUID id, @Param("pending") PrChecksState pending, @Param("failed") PrChecksState failed);

    @Modifying
    @Query("UPDATE ChangeSet cs SET cs.ciAutoSteerCount = CASE WHEN cs.ciAutoSteerCount > 0"
            + " THEN cs.ciAutoSteerCount - 1 ELSE 0 END WHERE cs.id = :id")
    int decrementCiAutoSteerCount(@Param("id") UUID id);

    @Modifying
    @Query("UPDATE ChangeSet cs SET cs.prSteeredThreadKeys = :nextKeys"
            + " WHERE cs.id = :id AND ((:expectedKeys IS NULL AND cs.prSteeredThreadKeys IS NULL)"
            + " OR cs.prSteeredThreadKeys = :expectedKeys)")
    int claimPrSteeredThreadKeys(
            @Param("id") UUID id, @Param("expectedKeys") String expectedKeys, @Param("nextKeys") String nextKeys);

    @Modifying
    @Query("UPDATE ChangeSet cs SET cs.prSteeredThreadKeys = :previousKeys"
            + " WHERE cs.id = :id AND cs.prSteeredThreadKeys = :claimedKeys")
    int restorePrSteeredThreadKeys(
            @Param("id") UUID id, @Param("claimedKeys") String claimedKeys, @Param("previousKeys") String previousKeys);

    @Query("SELECT COUNT(cs) > 0 FROM ChangeSet cs WHERE cs.execution.environment.id = :environmentId"
            + " AND cs.prStatus = :open AND cs.prChecksState = :pending"
            + " AND cs.execution.status IN :executionStatuses"
            + " AND cs.seq = (SELECT MAX(latest.seq) FROM ChangeSet latest WHERE latest.execution = cs.execution"
            + " AND latest.prNumber IS NOT NULL)")
    boolean existsActivePendingChecks(
            @Param("environmentId") UUID environmentId,
            @Param("open") PublishedPrStatus open,
            @Param("pending") PrChecksState pending,
            @Param("executionStatuses") Collection<SandboxExecutionStatus> executionStatuses);
}
