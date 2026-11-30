package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.model.CanvasEntity;
import com.kratisai.controlplane.model.CanvasType;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.ExecutionEnvironmentType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.repository.CanvasRepository;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.TestDataFactory;
import jakarta.persistence.EntityManager;
import java.io.InputStream;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * Exercises {@code 032-activity-type-preview-backfill}: previews persisted as {@code PUBLISH}
 * activities must be retyped, while PR publishes and empty details must stay untouched.
 */
@SpringIntegrationTest
@Transactional
class ActivityPreviewBackfillMigrationTest {

    private static final String PREVIEW_DETAIL = "{\"previewUrl\":\"/preview/e/3000/\",\"previewLabel\":\"Web app\"}";
    private static final String PR_PUBLISH_DETAIL =
            "{\"prUrl\":\"https://github.com/test/repo/pull/42\",\"prNumber\":42,\"previewUrl\":\"/preview/e/3000/\"}";

    @Autowired
    private DatabaseCleaner databaseCleaner;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TestDataFactory testDataFactory;

    @Autowired
    private ChatRepository chatRepository;

    @Autowired
    private CanvasRepository canvasRepository;

    @Autowired
    private ExecutionEnvironmentRepository executionEnvironmentRepository;

    @Autowired
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Autowired
    private SandboxExecutionActivityRepository activityRepository;

    @Autowired
    private ExecutionActivityPersistenceService persistenceService;

    private SandboxExecution execution;

    @BeforeEach
    void setUp() {
        databaseCleaner.cleanAll();
        TestDataFactory.TestContext context = testDataFactory.createDefaultContext();

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setTeam(context.team());
        environment.setName("Backfill Test Sandbox");
        environment.setType(ExecutionEnvironmentType.SANDBOX);
        environment.setStatus(EnvironmentStatus.CONNECTED);
        executionEnvironmentRepository.save(environment);

        ChatEntity chat = new ChatEntity(context.team(), context.user(), "Backfill Test Chat");
        chatRepository.save(chat);
        CanvasEntity canvas = new CanvasEntity(chat.getId(), "backfill-spec", "Test Spec", "content");
        canvas.setCanvasType(CanvasType.SPEC);
        canvas.setNewRepoName("Backfill Repository");
        canvasRepository.save(canvas);

        SandboxExecution persisted = new SandboxExecution();
        persisted.setEnvironment(environment);
        persisted.setCanvas(canvas);
        persisted.setChat(chat);
        persisted.setTaskPrompt("Test task");
        persisted.setStatus(SandboxExecutionStatus.RUNNING);
        execution = sandboxExecutionRepository.save(persisted);
    }

    @Test
    void retypesPublishRowsThatCarryOnlyPreviewDetail() {
        UUID activityId = insertPublish("preview:3000", PREVIEW_DETAIL);

        runBackfill();
        flushAndClear();

        assertThat(activityRepository.findById(activityId).orElseThrow().getActivityType())
                .isEqualTo(ActivityType.PREVIEW);
    }

    @Test
    void keepsPullRequestPublishRows() {
        UUID activityId = insertPublish("pub:pr:42", PR_PUBLISH_DETAIL);

        runBackfill();
        flushAndClear();

        assertThat(activityRepository.findById(activityId).orElseThrow().getActivityType())
                .isEqualTo(ActivityType.PUBLISH);
    }

    @Test
    void keepsPublishRowsWithNullDetail() {
        UUID activityId = insertPublish("pub:null", null);

        runBackfill();
        flushAndClear();

        assertThat(activityRepository.findById(activityId).orElseThrow().getActivityType())
                .isEqualTo(ActivityType.PUBLISH);
    }

    @Test
    void keepsPublishRowsWithEmptyDetail() {
        UUID activityId = insertPublish("pub:empty", "{}");

        runBackfill();
        flushAndClear();

        assertThat(activityRepository.findById(activityId).orElseThrow().getActivityType())
                .isEqualTo(ActivityType.PUBLISH);
    }

    @Test
    void rerunningTheBackfillChangesNothing() {
        UUID activityId = insertPublish("preview:3000", PREVIEW_DETAIL);

        runBackfill();
        flushAndClear();
        int changedOnSecondRun = runBackfill();
        flushAndClear();

        assertThat(changedOnSecondRun).isZero();
        assertThat(activityRepository.findById(activityId).orElseThrow().getActivityType())
                .isEqualTo(ActivityType.PREVIEW);
    }

    @Test
    void retypedRowsReadBackThroughThePersistenceDetailMapper() {
        UUID activityId = insertPublish("preview:3000", PREVIEW_DETAIL);

        runBackfill();
        flushAndClear();

        SandboxExecutionActivity row = activityRepository.findById(activityId).orElseThrow();
        assertThat(ActivityType.valueOf("PREVIEW")).isEqualTo(row.getActivityType());
        assertThat(persistenceService.detailOf(row).previewLabel()).isEqualTo("Web app");
        assertThat(persistenceService.detailOf(row).previewUrl()).isEqualTo("/preview/e/3000/");
    }

    private UUID insertPublish(String actionId, String detail) {
        SandboxExecutionActivity activity = new SandboxExecutionActivity(
                execution.getId(),
                activityRepository
                                .findByExecutionIdOrderBySequenceAsc(execution.getId())
                                .size()
                        + 1,
                actionId,
                ActivityType.PUBLISH,
                ActivityStatus.COMPLETED,
                "Published preview",
                detail);
        activityRepository.save(activity);
        entityManager.flush();
        return activity.getId();
    }

    private int runBackfill() {
        return jdbcTemplate.update(backfillSql());
    }

    private void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }

    private static String backfillSql() {
        try (InputStream in =
                new ClassPathResource("db/changelog/v0.1/032-activity-type-preview-backfill.yaml").getInputStream()) {
            JsonNode root = new YAMLMapper().readTree(in);
            return root.path("databaseChangeLog")
                    .get(0)
                    .path("changeSet")
                    .path("changes")
                    .get(0)
                    .path("sql")
                    .path("sql")
                    .asText();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read the preview backfill changelog", e);
        }
    }
}
