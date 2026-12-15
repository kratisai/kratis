package com.kratisai.controlplane.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.model.CanvasEntity;
import com.kratisai.controlplane.model.CanvasType;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.TestDataFactory;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@SpringIntegrationTest
@Transactional
class ChangeSetRepositoryTest {

    @Autowired
    private ChangeSetRepository changeSetRepository;

    @Autowired
    private TestDataFactory testDataFactory;

    @Autowired
    private DatabaseCleaner databaseCleaner;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private ChatRepository chatRepository;

    @Autowired
    private CanvasRepository canvasRepository;

    @Autowired
    private ExecutionEnvironmentRepository executionEnvironmentRepository;

    @Autowired
    private SandboxExecutionRepository sandboxExecutionRepository;

    private SandboxExecution execution;

    @BeforeEach
    void setUp() {
        databaseCleaner.cleanAll();

        TestDataFactory.TestContext ctx = testDataFactory.createUserAndTeam();
        Team team = ctx.team();

        ChatEntity chat = new ChatEntity(team, ctx.user(), "Repository Test Chat");
        chatRepository.save(chat);
        CanvasEntity canvas = new CanvasEntity(chat.getId(), "changeset-spec", "Test Spec", "content");
        canvas.setCanvasType(CanvasType.SPEC);
        canvas.setNewRepoName("Test Repository");
        canvasRepository.save(canvas);

        ExecutionEnvironment env = new ExecutionEnvironment();
        env.setTeam(team);
        env.setName("sandbox-1");
        env.setType(com.kratisai.controlplane.model.ExecutionEnvironmentType.CONNECTOR);
        env.setStatus(com.kratisai.controlplane.model.EnvironmentStatus.CONNECTED);
        env.setAuthToken("token-1");
        executionEnvironmentRepository.save(env);

        execution = new SandboxExecution();
        execution.setEnvironment(env);
        execution.setCanvas(canvas);
        execution.setChat(chat);
        execution.setStatus(com.kratisai.controlplane.model.SandboxExecutionStatus.RUNNING);
        execution.setStartedAt(Instant.now());
        sandboxExecutionRepository.save(execution);

        entityManager.flush();
    }

    @Test
    void findByExecutionIdOrderBySeqAsc_returnsChangeSetsInOrder() {
        ChangeSet cs1 = new ChangeSet(
                execution, 1, "base-1", "push-1", "branch-1", 101L, "https://pr/101", "main", Instant.now());
        ChangeSet cs2 = new ChangeSet(
                execution,
                2,
                "base-2",
                "push-2",
                "branch-2",
                102L,
                "https://pr/102",
                "main",
                Instant.now().plusSeconds(10));
        entityManager.persist(cs2);
        entityManager.persist(cs1);
        entityManager.flush();
        entityManager.clear();

        List<ChangeSet> results = changeSetRepository.findByExecutionIdOrderBySeqAsc(execution.getId());

        assertThat(results).hasSize(2);
        assertThat(results.get(0).getSeq()).isEqualTo(1);
        assertThat(results.get(0).getPrNumber()).isEqualTo(101L);
        assertThat(results.get(1).getSeq()).isEqualTo(2);
        assertThat(results.get(1).getPrNumber()).isEqualTo(102L);
    }

    @Test
    void existsActivePendingChecks_ignoresAutoSteerPreference() {
        ChatEntity chat = chatRepository.findAll().getFirst();
        chat.setAutoSteerCiFailures(false);
        chatRepository.save(chat);

        ChangeSet changeSet =
                new ChangeSet(execution, 3, "base", "push", "branch", 42L, "https://pr/42", "main", Instant.now());
        changeSet.setPrStatus(PublishedPrStatus.OPEN);
        changeSet.setPrChecksState(PrChecksState.PENDING);
        entityManager.persist(changeSet);
        entityManager.flush();
        entityManager.clear();

        UUID environmentId = executionEnvironmentRepository.findAll().getFirst().getId();
        assertThat(changeSetRepository.existsActivePendingChecks(
                        environmentId,
                        PublishedPrStatus.OPEN,
                        PrChecksState.PENDING,
                        List.of(SandboxExecutionStatus.RUNNING, SandboxExecutionStatus.IDLE)))
                .isTrue();
    }

    @Test
    void transitionPrChecksStateToFailed_isAOneShotLatchGuardedByTheQuery() {
        ChangeSet changeSet = persistOpenChangeSet(null);

        assertThat(changeSetRepository.transitionPrChecksStateToFailed(changeSet.getId(), PrChecksState.FAILED))
                .isEqualTo(1);
        assertThat(reload(changeSet.getId()).getPrChecksState()).isEqualTo(PrChecksState.FAILED);

        // The guard lives in the JPQL, so an already-FAILED row must report no transition.
        assertThat(changeSetRepository.transitionPrChecksStateToFailed(changeSet.getId(), PrChecksState.FAILED))
                .isZero();
        assertThat(reload(changeSet.getId()).getPrChecksState()).isEqualTo(PrChecksState.FAILED);
    }

    @Test
    void transitionPrChecksStateToFailed_flipsAnAlreadyPendingRow() {
        ChangeSet changeSet = persistOpenChangeSet(PrChecksState.PENDING);

        assertThat(changeSetRepository.transitionPrChecksStateToFailed(changeSet.getId(), PrChecksState.FAILED))
                .isEqualTo(1);
        assertThat(reload(changeSet.getId()).getPrChecksState()).isEqualTo(PrChecksState.FAILED);
    }

    @Test
    void rearmPrChecksState_onlyMovesAFailedRowBackToPending() {
        ChangeSet failed = persistOpenChangeSet(PrChecksState.FAILED);

        assertThat(changeSetRepository.rearmPrChecksState(failed.getId(), PrChecksState.PENDING, PrChecksState.FAILED))
                .isEqualTo(1);
        assertThat(reload(failed.getId()).getPrChecksState()).isEqualTo(PrChecksState.PENDING);

        // A row that is not FAILED is not a re-armable episode.
        assertThat(changeSetRepository.rearmPrChecksState(failed.getId(), PrChecksState.PENDING, PrChecksState.FAILED))
                .isZero();
        assertThat(reload(failed.getId()).getPrChecksState()).isEqualTo(PrChecksState.PENDING);
    }

    @Test
    void incrementCiAutoSteerCountIfBelow_stopsAtTheCapAndDecrementNeverGoesNegative() {
        ChangeSet changeSet = persistOpenChangeSet(PrChecksState.PENDING);

        assertThat(changeSetRepository.incrementCiAutoSteerCountIfBelow(changeSet.getId(), 2))
                .isEqualTo(1);
        assertThat(changeSetRepository.incrementCiAutoSteerCountIfBelow(changeSet.getId(), 2))
                .isEqualTo(1);
        assertThat(changeSetRepository.incrementCiAutoSteerCountIfBelow(changeSet.getId(), 2))
                .isZero();
        assertThat(autoSteerCount(changeSet.getId())).isEqualTo(2);

        assertThat(changeSetRepository.decrementCiAutoSteerCount(changeSet.getId()))
                .isEqualTo(1);
        assertThat(autoSteerCount(changeSet.getId())).isEqualTo(1);
        assertThat(changeSetRepository.decrementCiAutoSteerCount(changeSet.getId()))
                .isEqualTo(1);
        assertThat(changeSetRepository.decrementCiAutoSteerCount(changeSet.getId()))
                .isEqualTo(1);
        assertThat(autoSteerCount(changeSet.getId())).isZero();
    }

    private int autoSteerCount(UUID changeSetId) {
        entityManager.clear();
        return entityManager
                .createQuery("SELECT cs.ciAutoSteerCount FROM ChangeSet cs WHERE cs.id = :id", Integer.class)
                .setParameter("id", changeSetId)
                .getSingleResult();
    }

    private ChangeSet persistOpenChangeSet(PrChecksState checksState) {
        ChangeSet changeSet =
                new ChangeSet(execution, 7, "base", "push", "branch", 42L, "https://pr/42", "main", Instant.now());
        changeSet.setPrStatus(PublishedPrStatus.OPEN);
        changeSet.setPrChecksState(checksState);
        entityManager.persist(changeSet);
        entityManager.flush();
        entityManager.clear();
        return changeSet;
    }

    private ChangeSet reload(UUID changeSetId) {
        ChangeSet reloaded = changeSetRepository.findById(changeSetId).orElseThrow();
        entityManager.clear();
        return reloaded;
    }
}
