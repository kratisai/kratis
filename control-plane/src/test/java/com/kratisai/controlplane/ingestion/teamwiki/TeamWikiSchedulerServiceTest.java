package com.kratisai.controlplane.ingestion.teamwiki;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kratisai.controlplane.api.wsdto.IngestionStatusEvent;
import com.kratisai.controlplane.config.IngestionProperties;
import com.kratisai.controlplane.ingestion.teamwiki.TeamWikiSchedulerService.DeferralReason;
import com.kratisai.controlplane.ingestion.teamwiki.TeamWikiSchedulerService.TeamWikiScheduleStatus;
import com.kratisai.controlplane.model.Ceiling;
import com.kratisai.controlplane.model.CtxRepoRelation;
import com.kratisai.controlplane.model.Direction;
import com.kratisai.controlplane.model.IngestionBatch;
import com.kratisai.controlplane.model.IngestionStatus;
import com.kratisai.controlplane.model.Nature;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamWikiBatch;
import com.kratisai.controlplane.model.TeamWikiBuildMode;
import com.kratisai.controlplane.model.TeamWikiTriggerKind;
import com.kratisai.controlplane.model.event.TeamEntityChangedEvent;
import com.kratisai.controlplane.model.event.TeamEntityType;
import com.kratisai.controlplane.model.event.TeamWikiInputsChangedEvent;
import com.kratisai.controlplane.repository.CtxRepoRelationRepository;
import com.kratisai.controlplane.repository.IngestionBatchRepository;
import com.kratisai.controlplane.repository.TeamRepository;
import com.kratisai.controlplane.repository.TeamWikiBatchRepository;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.TestDataFactory;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@SpringIntegrationTest
class TeamWikiSchedulerServiceTest {

    @Autowired
    private TeamWikiSchedulerService schedulerService;

    @Autowired
    private TeamWikiSnapshotService snapshotService;

    @Autowired
    private TestDataFactory testDataFactory;

    @Autowired
    private DatabaseCleaner databaseCleaner;

    @Autowired
    private IngestionBatchRepository ingestionBatchRepository;

    @Autowired
    private TeamWikiBatchRepository teamWikiBatchRepository;

    @Autowired
    private TeamRepository teamRepository;

    @Autowired
    private CtxRepoRelationRepository relationRepository;

    @Autowired
    private TeamWikiWorker teamWikiWorker;

    @Autowired
    private IngestionProperties ingestionProperties;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private Team team;
    private Repository repo1;
    private IngestionBatch batch1;
    private boolean previousTeamWikiEnabled;

    @BeforeEach
    void setUp() {
        previousTeamWikiEnabled = ingestionProperties.getTeamWiki().isEnabled();
        ingestionProperties.getTeamWiki().setEnabled(true);
        doNothing().when(teamWikiWorker).runBuild(any());
        databaseCleaner.cleanAll();
        TestDataFactory.TestContext ctx = testDataFactory.createDefaultContext("Sched Team", "repo-one");
        team = ctx.team();
        repo1 = ctx.repository();
        batch1 = ctx.batch();
        batch1.setStatus(IngestionStatus.SUCCESS);
        batch1.setCompletedAt(Instant.now().minus(10, ChronoUnit.MINUTES));
        batch1.setActive(true);
        ingestionBatchRepository.saveAndFlush(batch1);
    }

    @AfterEach
    void tearDown() {
        ingestionProperties.getTeamWiki().setEnabled(previousTeamWikiEnabled);
        databaseCleaner.cleanAll();
    }

    private Repository createRepo(String name) {
        return testDataFactory.createRepository(team, name, TestDataFactory.getOrCreateDummyRepo(), "main", null);
    }

    private void createBatch(Repository repo, IngestionStatus status, boolean active, Instant completedAt) {
        IngestionBatch batch = new IngestionBatch(repo);
        batch.setStatus(status);
        batch.setActive(active);
        batch.setCompletedAt(completedAt);
        batch.setCommitHash(UUID.randomUUID().toString());
        ingestionBatchRepository.saveAndFlush(batch);
    }

    private void assertSkippedWithDebugMessage(String reason) {
        Logger serviceLogger = (Logger) LoggerFactory.getLogger(TeamWikiSchedulerService.class);
        Level previousLevel = serviceLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        serviceLogger.addAppender(appender);
        serviceLogger.setLevel(Level.DEBUG);
        String threadName = Thread.currentThread().getName();
        try {
            assertThat(schedulerService.evaluateTeam(team.getId())).isNull();
            assertThat(appender.list)
                    .anyMatch(event -> event.getLevel() == Level.DEBUG
                            && threadName.equals(event.getThreadName())
                            && event.getFormattedMessage().contains(team.getId().toString())
                            && event.getFormattedMessage().contains(reason));
        } finally {
            serviceLogger.detachAppender(appender);
            appender.stop();
            serviceLogger.setLevel(previousLevel);
        }
    }

    @Test
    void evaluateTeam_requiresAtLeastTwoIngestedRepos_andDeactivatesIfBelowThreshold() {
        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();

        TeamWikiBatch staleActive = new TeamWikiBatch(
                team,
                TeamWikiBuildMode.FULL,
                TeamWikiTriggerKind.AUTOMATIC,
                snapshotService.captureCurrentState(team.getId()).snapshot());
        staleActive.setStatus(IngestionStatus.SUCCESS);
        staleActive.setActive(true);
        teamWikiBatchRepository.saveAndFlush(staleActive);

        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();
        assertThat(teamWikiBatchRepository.findByTeamIdAndIsActiveTrue(team.getId()))
                .isEmpty();
    }

    @Test
    void evaluateTeam_schedulesFullWhenTwoReposIngested_andDefersWhileInFlightWithin90m() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        // Add a 3rd repo currently PROCESSING -> should defer because dirtySince is 10m ago (< 90m)
        Repository repo3 = createRepo("repo-three");
        createBatch(repo3, IngestionStatus.PROCESSING, false, null);

        assertSkippedWithDebugMessage("repository ingestion in progress");
        TeamWikiScheduleStatus deferredStatus = schedulerService.computeStatus(team.getId());
        assertThat(deferredStatus.dirty()).isTrue();
        assertThat(deferredStatus.deferralReason()).isEqualTo(DeferralReason.IN_FLIGHT_REPOS);

        // Age batch1 past 90 minutes -> max deferral exceeded -> triggers despite in-flight repo3
        batch1.setCompletedAt(Instant.now().minus(95, ChronoUnit.MINUTES));
        ingestionBatchRepository.saveAndFlush(batch1);

        UUID queuedBatchId = schedulerService.evaluateTeam(team.getId());
        assertThat(queuedBatchId).isNotNull();
        TeamWikiBatch queued = teamWikiBatchRepository.findById(queuedBatchId).orElseThrow();
        assertThat(queued.getBuildMode()).isEqualTo(TeamWikiBuildMode.FULL);
        assertThat(queued.getTriggerKind()).isEqualTo(TeamWikiTriggerKind.AUTOMATIC);
        verify(teamWikiWorker).runBuild(queuedBatchId);
    }

    @Test
    void evaluateTeam_respectsRolling24hQuota_andManualBypassesQuota() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        for (int i = 0; i < 4; i++) {
            TeamWikiBatch past = new TeamWikiBatch(
                    team,
                    TeamWikiBuildMode.INCREMENTAL,
                    TeamWikiTriggerKind.AUTOMATIC,
                    snapshotService.captureCurrentState(team.getId()).snapshot());
            past.setStatus(IngestionStatus.SUCCESS);
            past.setStartedAt(Instant.now().minus(4 - i, ChronoUnit.HOURS));
            past.setCompletedAt(Instant.now().minus(4 - i, ChronoUnit.HOURS));
            teamWikiBatchRepository.saveAndFlush(past);
        }

        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();
        assertThat(schedulerService.computeStatus(team.getId()).deferralReason())
                .isEqualTo(DeferralReason.QUOTA_REACHED);

        TeamWikiBatch manual = schedulerService.triggerManualBuild(team.getId(), TeamWikiBuildMode.FULL);
        assertThat(manual.getTriggerKind()).isEqualTo(TeamWikiTriggerKind.MANUAL);
        assertThat(manual.getBuildMode()).isEqualTo(TeamWikiBuildMode.FULL);
        verify(teamWikiWorker).runBuild(manual.getId());
    }

    @Test
    void evaluateTeam_ignoresNonStructuralReingestion_andSchedulesIncrementalOnStructuralChange() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        TeamWikiBatch active = new TeamWikiBatch(
                team,
                TeamWikiBuildMode.FULL,
                TeamWikiTriggerKind.AUTOMATIC,
                snapshotService.captureCurrentState(team.getId()).snapshot());
        active.setStatus(IngestionStatus.SUCCESS);
        active.setActive(true);
        active.setCompletedAt(Instant.now().minus(1, ChronoUnit.HOURS));
        teamWikiBatchRepository.saveAndFlush(active);

        // Non-structural re-ingestion of repo1 on new commit
        batch1.setActive(false);
        ingestionBatchRepository.saveAndFlush(batch1);
        createBatch(repo1, IngestionStatus.SUCCESS, true, Instant.now());

        assertSkippedWithDebugMessage("no structural changes");
        assertThat(schedulerService.computeStatus(team.getId()).nonStructuralChangedRepoCount())
                .isEqualTo(1);

        // Structural change: ingest a 3rd repo
        Repository repo3 = createRepo("repo-three");
        createBatch(repo3, IngestionStatus.SUCCESS, true, Instant.now());

        UUID incrementalId = schedulerService.evaluateTeam(team.getId());
        assertThat(incrementalId).isNotNull();
        assertThat(teamWikiBatchRepository.findById(incrementalId).orElseThrow().getBuildMode())
                .isEqualTo(TeamWikiBuildMode.INCREMENTAL);
    }

    @Test
    void triggerManualBuild_rejectsWhenFewerThanTwoRepos() {
        assertThatThrownBy(() -> schedulerService.triggerManualBuild(team.getId(), null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("At least 2 ingested repositories");
    }

    @Test
    void evaluateTeam_suppressesAutomaticBuildWhenFailedInputsAreUnchanged() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        TeamWikiBatch failed = new TeamWikiBatch(
                team,
                TeamWikiBuildMode.FULL,
                TeamWikiTriggerKind.AUTOMATIC,
                snapshotService.captureCurrentState(team.getId()).snapshot());
        failed.setStatus(IngestionStatus.FAILED);
        failed.setCompletedAt(Instant.now().minus(1, ChronoUnit.MINUTES));
        teamWikiBatchRepository.saveAndFlush(failed);

        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();
        assertThat(schedulerService.computeStatus(team.getId()).deferralReason())
                .isEqualTo(DeferralReason.FAILURE_SUPPRESSED);
        assertThat(schedulerService.computeStatus(team.getId()).nextEligibleAt())
                .isNull();

        // Time alone never clears the suppression.
        schedulerService.reconcileOnStartup();
        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();
    }

    @Test
    void evaluateTeam_retriesWhenInputsChangeAfterFailure() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        TeamWikiBatch failed = new TeamWikiBatch(
                team,
                TeamWikiBuildMode.FULL,
                TeamWikiTriggerKind.AUTOMATIC,
                snapshotService.captureCurrentState(team.getId()).snapshot());
        failed.setStatus(IngestionStatus.FAILED);
        failed.setCompletedAt(Instant.now().minus(1, ChronoUnit.MINUTES));
        teamWikiBatchRepository.saveAndFlush(failed);

        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();

        // Re-ingest repo1 with a new commit. The wiki is still dirty because no active wiki exists.
        batch1.setActive(false);
        ingestionBatchRepository.saveAndFlush(batch1);
        createBatch(repo1, IngestionStatus.SUCCESS, true, Instant.now());

        UUID queuedId = schedulerService.evaluateTeam(team.getId());
        assertThat(queuedId).isNotNull();
        assertThat(teamWikiBatchRepository.findById(queuedId).orElseThrow().getSourceSnapshot())
                .isNotEqualTo(failed.getSourceSnapshot());
    }

    @Test
    void triggerManualBuild_bypassesFailureSuppression() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        TeamWikiBatch failed = new TeamWikiBatch(
                team,
                TeamWikiBuildMode.FULL,
                TeamWikiTriggerKind.AUTOMATIC,
                snapshotService.captureCurrentState(team.getId()).snapshot());
        failed.setStatus(IngestionStatus.FAILED);
        failed.setCompletedAt(Instant.now().minus(1, ChronoUnit.MINUTES));
        teamWikiBatchRepository.saveAndFlush(failed);

        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();
        TeamWikiBatch manual = schedulerService.triggerManualBuild(team.getId(), TeamWikiBuildMode.FULL);
        assertThat(manual.getTriggerKind()).isEqualTo(TeamWikiTriggerKind.MANUAL);
        verify(teamWikiWorker).runBuild(manual.getId());
    }

    @Test
    void requestEvaluation_runsCoalescedAutomaticEvaluation() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        for (int i = 0; i < 5; i++) {
            schedulerService.requestEvaluation(team.getId(), "test event");
        }

        await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).untilAsserted(() -> assertThat(
                        teamWikiBatchRepository.findByTeamIdOrderByStartedAtDesc(team.getId()))
                .hasSize(1));
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(
                        teamWikiBatchRepository.findByTeamIdOrderByStartedAtDesc(team.getId()))
                .hasSize(1));
    }

    @Test
    void reconcileOnStartup_queuesDirtyTeamsOnce() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        schedulerService.reconcileOnStartup();

        await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).untilAsserted(() -> assertThat(
                        teamWikiBatchRepository.findByTeamIdOrderByStartedAtDesc(team.getId()))
                .hasSize(1));
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(
                        teamWikiBatchRepository.findByTeamIdOrderByStartedAtDesc(team.getId()))
                .hasSize(1));
    }

    @Test
    void evaluateTeam_doesNotRetryWhenOnlyModelConfigurationChangesAfterFailure() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        TeamWikiBatch failed = new TeamWikiBatch(
                team,
                TeamWikiBuildMode.FULL,
                TeamWikiTriggerKind.AUTOMATIC,
                snapshotService.captureCurrentState(team.getId()).snapshot());
        failed.setStatus(IngestionStatus.FAILED);
        failed.setCompletedAt(Instant.now().minus(1, ChronoUnit.MINUTES));
        teamWikiBatchRepository.saveAndFlush(failed);

        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();

        team.setIngestionModel("gpt-5");
        teamRepository.saveAndFlush(team);

        assertThat(schedulerService.evaluateTeam(team.getId())).isNull();
        assertThat(schedulerService.computeStatus(team.getId()).deferralReason())
                .isEqualTo(DeferralReason.FAILURE_SUPPRESSED);
    }

    @Test
    void repositoryChangedEvent_requestsEvaluation() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> eventPublisher.publishEvent(
                        new TeamEntityChangedEvent(team.getId(), TeamEntityType.REPOSITORIES)));

        await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).untilAsserted(() -> assertThat(
                        teamWikiBatchRepository.findByTeamIdOrderByStartedAtDesc(team.getId()))
                .isNotEmpty());
    }

    @Test
    void modelConfigurationEvent_requestsEvaluation() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> eventPublisher.publishEvent(
                        new TeamWikiInputsChangedEvent(team.getId(), "model configuration changed")));

        await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).untilAsserted(() -> assertThat(
                        teamWikiBatchRepository.findByTeamIdOrderByStartedAtDesc(team.getId()))
                .isNotEmpty());
    }

    @Test
    void ingestionTerminalEvent_requestsEvaluation() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            IngestionBatch loaded = ingestionBatchRepository
                    .findByIdWithRepositoryAndTeam(batch1.getId())
                    .orElseThrow();
            eventPublisher.publishEvent(new IngestionStatusEvent(loaded));
        });

        await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).untilAsserted(() -> assertThat(
                        teamWikiBatchRepository.findByTeamIdOrderByStartedAtDesc(team.getId()))
                .isNotEmpty());
    }

    @Test
    void quotaWaitTimeUsesTheAttemptThatFreesASlot() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        Instant base = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        List<Instant> startedAt = List.of(
                base.minus(5, ChronoUnit.HOURS),
                base.minus(4, ChronoUnit.HOURS),
                base.minus(3, ChronoUnit.HOURS),
                base.minus(2, ChronoUnit.HOURS),
                base.minus(1, ChronoUnit.HOURS));
        for (Instant started : startedAt) {
            TeamWikiBatch past = new TeamWikiBatch(
                    team,
                    TeamWikiBuildMode.INCREMENTAL,
                    TeamWikiTriggerKind.AUTOMATIC,
                    snapshotService.captureCurrentState(team.getId()).snapshot());
            past.setStatus(IngestionStatus.SUCCESS);
            past.setStartedAt(started);
            past.setCompletedAt(started);
            teamWikiBatchRepository.saveAndFlush(past);
        }

        schedulerService.evaluateTeam(team.getId());
        TeamWikiScheduleStatus status = schedulerService.computeStatus(team.getId());
        assertThat(status.deferralReason()).isEqualTo(DeferralReason.QUOTA_REACHED);
        assertThat(status.nextEligibleAt()).isEqualTo(startedAt.get(1).plus(Duration.ofHours(24)));
    }

    @Test
    void evaluateTeam_queuesIncrementalWhenRelationTupleIsAdded() {
        Repository repo2 = createRepo("repo-two");
        createBatch(repo2, IngestionStatus.SUCCESS, true, Instant.now().minus(5, ChronoUnit.MINUTES));

        TeamWikiBatch active = new TeamWikiBatch(
                team,
                TeamWikiBuildMode.FULL,
                TeamWikiTriggerKind.AUTOMATIC,
                snapshotService.captureCurrentState(team.getId()).snapshot());
        active.setStatus(IngestionStatus.SUCCESS);
        active.setActive(true);
        active.setCompletedAt(Instant.now().minus(1, ChronoUnit.HOURS));
        teamWikiBatchRepository.saveAndFlush(active);

        assertThat(schedulerService.computeStatus(team.getId()).dirty()).isFalse();

        IngestionBatch batch2 = ingestionBatchRepository.findActiveByTeamId(team.getId()).stream()
                .filter(batch -> !batch.getId().equals(batch1.getId()))
                .findFirst()
                .orElseThrow();
        CtxRepoRelation relation = CtxRepoRelation.compareBySqlOrder(repo1.getId(), repo2.getId()) < 0
                ? new CtxRepoRelation(team.getId(), batch1, batch2, Nature.CALLS, Direction.A_TO_B, Ceiling.CONFIRMED)
                : new CtxRepoRelation(team.getId(), batch2, batch1, Nature.CALLS, Direction.B_TO_A, Ceiling.CONFIRMED);
        relationRepository.saveAndFlush(relation);

        TeamWikiScheduleStatus status = schedulerService.computeStatus(team.getId());
        assertThat(status.dirty()).isTrue();

        UUID incrementalId = schedulerService.evaluateTeam(team.getId());
        assertThat(incrementalId).isNotNull();
        assertThat(teamWikiBatchRepository.findById(incrementalId).orElseThrow().getBuildMode())
                .isEqualTo(TeamWikiBuildMode.INCREMENTAL);
    }
}
