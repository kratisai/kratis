package com.kratisai.controlplane.api.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.restdto.*;
import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.ApprovalOptionKind;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlQuestion;
import com.kratisai.controlplane.api.wsdto.HitlQuestionOption;
import com.kratisai.controlplane.api.wsdto.HitlReplyTarget;
import com.kratisai.controlplane.api.wsdto.HitlRequestSnapshot;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.api.wsdto.PermissionOption;
import com.kratisai.controlplane.api.wsdto.QuestionOptionKind;
import com.kratisai.controlplane.model.*;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.repository.*;
import com.kratisai.controlplane.service.CanvasService;
import com.kratisai.controlplane.service.ExecutionEnvironmentService;
import com.kratisai.controlplane.service.PendingHitlTimeoutService;
import com.kratisai.controlplane.service.SandboxExecutionService;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

@SpringIntegrationTest
class SandboxHitlControllerTest {

    private static final List<PermissionOption> OPTIONS = List.of(
            new PermissionOption("allow-once", "Allow once", ApprovalOptionKind.ALLOW_ONCE),
            new PermissionOption("allow-always", "Always allow", ApprovalOptionKind.ALLOW_ALWAYS),
            new PermissionOption("reject-once", "Reject", ApprovalOptionKind.REJECT_ONCE));

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TeamMemberRepository teamMemberRepository;

    @Autowired
    private ChatRepository chatRepository;

    @Autowired
    private HitlRuleRepository hitlRuleRepository;

    @Autowired
    private ExecutionEnvironmentService executionEnvironmentService;

    @Autowired
    private SandboxExecutionService sandboxExecutionService;

    @Autowired
    private CanvasService canvasService;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private DatabaseCleaner databaseCleaner;

    @Autowired
    private ModelProviderRepository modelProviderRepository;

    @Autowired
    private ExecutionEnvironmentRepository executionEnvironmentRepository;

    @Autowired
    private SandboxExecutionActivityRepository activityRepository;

    @Autowired
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Autowired
    private PendingHitlTimeoutService pendingHitlTimeoutService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private MockMvc mockMvc;
    private String userAuthToken;
    private UUID executionId;
    private UUID teamId;
    private User user;

    @BeforeEach
    void setUp() throws Exception {
        databaseCleaner.cleanAll();

        mockMvc =
                MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();

        RegisterUserRequest registerRequest =
                new RegisterUserRequest("hitluser@example.com", "password123", "Hitl User");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated());

        LoginRequest loginRequest = new LoginRequest("hitluser@example.com", "password123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();

        userAuthToken = objectMapper
                .readTree(loginResult.getResponse().getContentAsString())
                .get("accessToken")
                .asText();

        user = userRepository.findByEmail("hitluser@example.com").orElseThrow();
        Team team = teamMemberRepository.findByUserId(user.getId()).getFirst().getTeam();
        teamId = team.getId();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "HITL Test Chat"));

        Repository repository =
                new Repository("hitl-repo", "https://example.com/hitl-repo.git", "main", RepositoryType.GENERIC);
        repository.setTeam(team);
        repository = repositoryRepository.save(repository);
        canvasService.createCanvas(
                chat.getId(), "test-plan", "Test Plan", "# Test Plan", CanvasType.SPEC, repository, null);

        var createRequest = new CreateExecutionEnvironmentRequest("Test Connector");
        var response = executionEnvironmentService.createConnector(user.getId(), team.getId(), createRequest);
        UUID envId = response.environment().id();

        // HITL resolution presupposes a connected sidecar (a request can only exist after a
        // registered turn); the connector transitions to CONNECTED at env.register.
        executionEnvironmentRepository.findById(envId).ifPresent(env -> {
            env.setStatus(EnvironmentStatus.CONNECTED);
            executionEnvironmentRepository.save(env);
        });

        ModelProvider mp = new ModelProvider("Test Provider", ProviderType.OPENAI, "sk-key", null);
        mp.setTeam(team);
        mp.setModels(List.of(new ProviderModel("gpt-4o", ModelKind.CHAT)));
        mp = modelProviderRepository.save(mp);

        var createExecRequest = new CreateSandboxExecutionRequest(
                null, envId, AgentHarness.valueOf("OPENCODE"), "test-plan", mp.getId(), "gpt-4o");
        var execDto = sandboxExecutionService.createExecution(user.getId(), chat.getId(), createExecRequest);
        executionId = execDto.id();
    }

    private void registerPendingApproval() throws Exception {
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                executionId,
                "tool-call-42",
                HitlKind.APPROVAL,
                "Remove",
                "rm -rf /",
                null,
                null,
                "Remove",
                "execute",
                OPTIONS,
                null,
                null,
                null,
                null,
                null);
        upsertPendingActivity(snapshot, ActivityType.COMMAND, "rm -rf /");
    }

    private void registerPendingQuestion() throws Exception {
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                executionId,
                "el-1",
                HitlKind.QUESTION,
                "Choose a deployment target",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("type", "object"),
                null,
                null,
                null);
        upsertPendingActivity(snapshot, ActivityType.ELICITATION, "Choose a deployment target");
    }

    private void registerPendingSuggestionQuestion() throws Exception {
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                executionId,
                "call-suggest-9",
                HitlKind.QUESTION,
                "Would you like to review the committed changes?",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of(
                        "type",
                        "object",
                        "x-kratis-suggestion",
                        true,
                        "properties",
                        Map.of(
                                "followUp", Map.of("type", "string", "oneOf", List.of()),
                                "direction", Map.of("type", "string"))),
                null,
                null,
                null);
        upsertPendingActivity(snapshot, ActivityType.ELICITATION, "Would you like to review the committed changes?");
    }

    private void registerPendingConsultation() throws Exception {
        List<HitlQuestion> questions = List.of(new HitlQuestion(
                "decision",
                "Null check comment",
                null,
                true,
                List.of(
                        new HitlQuestionOption(
                                "steer", "Apply the fix locally", null, QuestionOptionKind.DECISION, null),
                        new HitlQuestionOption(
                                "reply",
                                "Post reply",
                                null,
                                QuestionOptionKind.REPLY,
                                new HitlReplyTarget(42L, "t1", null, false, "Already validated")),
                        new HitlQuestionOption("custom", "Other", null, QuestionOptionKind.CUSTOM, null))));
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                executionId,
                "pr-feedback-1",
                HitlKind.QUESTION,
                "PR feedback consultation",
                null,
                null,
                null,
                "PR feedback consultation",
                null,
                null,
                null,
                null,
                questions,
                null,
                null);
        upsertPendingActivity(snapshot, ActivityType.ELICITATION, "PR feedback consultation");
    }

    private void upsertPendingActivity(HitlRequestSnapshot snapshot, ActivityType type, String description)
            throws Exception {
        SandboxExecutionActivity row = activityRepository
                .findByExecutionIdAndActionId(executionId, snapshot.actionId())
                .orElseGet(() -> new SandboxExecutionActivity(
                        executionId, 1, snapshot.actionId(), type, ActivityStatus.PENDING, description, null));
        ActivityDetail detail = ActivityDetail.empty().withHitl(ActivityHitl.from(snapshot, HitlState.AWAITING_HUMAN));
        row.setActivityType(type);
        row.setStatus(ActivityStatus.PENDING);
        row.setDescription(description);
        row.setDetail(objectMapper.writeValueAsString(detail));
        activityRepository.save(row);
    }

    // Leaving RUNNING stamps the lazy environment, which needs an open session.
    private void markExecutionIdle() {
        transactionTemplate.executeWithoutResult(status -> {
            SandboxExecution execution =
                    sandboxExecutionRepository.findById(executionId).orElseThrow();
            execution.setStatus(SandboxExecutionStatus.IDLE);
            sandboxExecutionRepository.save(execution);
        });
    }

    @Test
    void resolveApproval_allowOnce_returns204() throws Exception {
        registerPendingApproval();
        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.APPROVED, "allow-once", null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());
    }

    @Test
    void resolveApproval_updatesPendingActivityRowWithSelectedOption() throws Exception {
        activityRepository.save(new SandboxExecutionActivity(
                executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /", null));
        registerPendingApproval();

        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.APPROVED, "allow-once", null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        SandboxExecutionActivity row = activityRepository
                .findFirstByExecutionIdAndActionIdOrderBySequenceDesc(executionId, "tool-call-42")
                .orElseThrow();
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS);
    }

    @Test
    void resolveApproval_rejectOption_marksActivityFailed() throws Exception {
        activityRepository.save(new SandboxExecutionActivity(
                executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /", null));
        registerPendingApproval();

        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.DECLINED, "reject-once", null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        SandboxExecutionActivity row = activityRepository
                .findFirstByExecutionIdAndActionIdOrderBySequenceDesc(executionId, "tool-call-42")
                .orElseThrow();
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.FAILED);
    }

    @Test
    void resolveApproval_withRememberedRules_createsPrefixWildRulesAndReturns204() throws Exception {
        registerPendingApproval();
        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "tool-call-42",
                HitlResponse.APPROVED,
                "allow-once",
                null,
                List.of(new CreateHitlRuleRequest("rm -rf", null, HitlRuleAction.ALLOW)));

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        long ruleCount = hitlRuleRepository.count();
        assertThat(ruleCount).isEqualTo(1);
        HitlRule saved = hitlRuleRepository.findAll().getFirst();
        assertThat(saved.getAction()).isEqualTo(HitlRuleAction.ALLOW);
        assertThat(saved.getRuleType()).isEqualTo(HitlRuleType.PREFIX_WILD);
        assertThat(saved.getCommandRoot()).isEqualTo("rm -rf");
        assertThat(saved.getCreatedBy()).isNotNull();
        assertThat(saved.getCreatedBy().getId()).isEqualTo(user.getId());

        registerPendingApproval();
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(hitlRuleRepository.count()).isEqualTo(1);
    }

    @Test
    void resolveApproval_declinedWithDenyRule_persistsDenyRule() throws Exception {
        registerPendingApproval();
        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "tool-call-42",
                HitlResponse.DECLINED,
                "reject-once",
                null,
                List.of(new CreateHitlRuleRequest("rm -rf", null, HitlRuleAction.DENY)));

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        List<HitlRule> rules = hitlRuleRepository.findByTeamId(teamId);
        assertThat(rules).hasSize(1);
        assertThat(rules.getFirst().getAction()).isEqualTo(HitlRuleAction.DENY);
        assertThat(rules.getFirst().getRuleType()).isEqualTo(HitlRuleType.PREFIX_WILD);
        assertThat(rules.getFirst().getCommandRoot()).isEqualTo("rm -rf");
    }

    @Test
    void resolveApproval_rememberedRule_normalizesWhitespaceAndRejectsCancelled() throws Exception {
        registerPendingApproval();
        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "tool-call-42",
                HitlResponse.APPROVED,
                "allow-once",
                null,
                List.of(new CreateHitlRuleRequest("  npm   run\ttest  ", null, null)));

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        List<HitlRule> rules = hitlRuleRepository.findByTeamId(teamId);
        assertThat(rules).hasSize(1);
        assertThat(rules.getFirst().getCommandRoot()).isEqualTo("npm run test");
        assertThat(rules.getFirst().getAction()).isEqualTo(HitlRuleAction.ALLOW);

        registerPendingApproval();
        ResolveHitlRequest cancelled = new ResolveHitlRequest(
                executionId,
                "tool-call-42",
                HitlResponse.CANCELLED,
                null,
                null,
                List.of(new CreateHitlRuleRequest("git push", null, HitlRuleAction.ALLOW)));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(cancelled)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resolveApproval_unknownOptionId_returns400() throws Exception {
        registerPendingApproval();
        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.APPROVED, "not-offered", null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resolveApproval_noPendingRequest_returns404() throws Exception {
        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.APPROVED, "allow-once", null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNotFound());
    }

    @Test
    void resolveApproval_notFound_returns404() throws Exception {
        UUID nonExistentId = UUID.randomUUID();
        ResolveHitlRequest request =
                new ResolveHitlRequest(nonExistentId, "tool-call-42", HitlResponse.APPROVED, "allow-once", null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNotFound());
    }

    @Test
    void resolveApproval_forbidden_nonTeamMember_returns403() throws Exception {
        RegisterUserRequest registerRequest2 =
                new RegisterUserRequest("hitl-outsider@example.com", "password123", "Outsider");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(registerRequest2)))
                .andExpect(status().isCreated());

        LoginRequest loginRequest2 = new LoginRequest("hitl-outsider@example.com", "password123");
        MvcResult loginResult2 = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(loginRequest2)))
                .andExpect(status().isOk())
                .andReturn();

        String outsiderToken = objectMapper
                .readTree(loginResult2.getResponse().getContentAsString())
                .get("accessToken")
                .asText();

        registerPendingApproval();
        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.APPROVED, "allow-once", null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + outsiderToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isForbidden());
    }

    @Test
    void resolveApproval_unauthenticated_returns401() throws Exception {
        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.APPROVED, "allow-once", null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void resolveApproval_cancelled_marksActivityFailed() throws Exception {
        activityRepository.save(new SandboxExecutionActivity(
                executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /", null));
        registerPendingApproval();

        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.CANCELLED, null, null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        SandboxExecutionActivity row = activityRepository
                .findFirstByExecutionIdAndActionIdOrderBySequenceDesc(executionId, "tool-call-42")
                .orElseThrow();
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.FAILED);
    }

    @Test
    void resolveApproval_cancelled_notFound_returns404() throws Exception {
        UUID nonExistentId = UUID.randomUUID();
        ResolveHitlRequest request =
                new ResolveHitlRequest(nonExistentId, "tool-call-42", HitlResponse.CANCELLED, null, null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNotFound());
    }

    @Test
    void resolveApproval_cancelled_forbidden_nonTeamMember_returns403() throws Exception {
        RegisterUserRequest registerRequest2 =
                new RegisterUserRequest("hitl-outsider2@example.com", "password123", "Outsider 2");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(registerRequest2)))
                .andExpect(status().isCreated());

        LoginRequest loginRequest2 = new LoginRequest("hitl-outsider2@example.com", "password123");
        MvcResult loginResult2 = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(loginRequest2)))
                .andExpect(status().isOk())
                .andReturn();

        String outsiderToken = objectMapper
                .readTree(loginResult2.getResponse().getContentAsString())
                .get("accessToken")
                .asText();

        registerPendingApproval();
        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.CANCELLED, null, null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + outsiderToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isForbidden());
    }

    @Test
    void resolveQuestion_answered_returns204AndRemovesPending() throws Exception {
        registerPendingQuestion();
        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "el-1", HitlResponse.ANSWERED, null, Map.of("target", "staging"));

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        SandboxExecutionActivity row = activityRepository
                .findFirstByExecutionIdAndActionIdOrderBySequenceDesc(executionId, "el-1")
                .orElseThrow();
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
    }

    @Test
    void resolveQuestion_declined_returns204() throws Exception {
        registerPendingQuestion();
        ResolveHitlRequest request = new ResolveHitlRequest(executionId, "el-1", HitlResponse.DECLINED, null, null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());
    }

    @Test
    void resolveQuestion_noPending_returns404() throws Exception {
        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "el-missing", HitlResponse.ANSWERED, null, null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNotFound());
    }

    @Test
    void resolveQuestion_executionNotFound_returns404() throws Exception {
        ResolveHitlRequest request =
                new ResolveHitlRequest(UUID.randomUUID(), "el-1", HitlResponse.ANSWERED, null, null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNotFound());
    }

    @Test
    void resolveQuestion_nonTeamMember_returns403() throws Exception {
        RegisterUserRequest registerRequest2 =
                new RegisterUserRequest("hitl-q-outsider@example.com", "password123", "Q Outsider");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(registerRequest2)))
                .andExpect(status().isCreated());

        LoginRequest loginRequest2 = new LoginRequest("hitl-q-outsider@example.com", "password123");
        MvcResult loginResult2 = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(loginRequest2)))
                .andExpect(status().isOk())
                .andReturn();

        String outsiderToken = objectMapper
                .readTree(loginResult2.getResponse().getContentAsString())
                .get("accessToken")
                .asText();

        registerPendingQuestion();
        ResolveHitlRequest request = new ResolveHitlRequest(executionId, "el-1", HitlResponse.ANSWERED, null, null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + outsiderToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isForbidden());
    }

    @Test
    void resolveQuestion_unauthenticated_returns401() throws Exception {
        ResolveHitlRequest request = new ResolveHitlRequest(executionId, "el-1", HitlResponse.ANSWERED, null, null);

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void resolveQuestion_invalidRequest_returns400() throws Exception {
        String invalidBody = "{\"actionId\":\"el-1\"}";

        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(invalidBody))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resolveApproval_withFeedback_revivesIdleExecutionForSteering() throws Exception {
        markExecutionIdle();
        registerPendingApproval();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "tool-call-42",
                HitlResponse.DECLINED,
                "reject-once",
                null,
                null,
                "Use pnpm instead of npm");
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void resolveApproval_withoutFeedback_leavesIdleExecutionUntouched() throws Exception {
        markExecutionIdle();
        registerPendingApproval();

        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "tool-call-42", HitlResponse.DECLINED, "reject-once", null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void resolveApproval_blankFeedback_ignoresSteering() throws Exception {
        markExecutionIdle();
        registerPendingApproval();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId, "tool-call-42", HitlResponse.DECLINED, "reject-once", null, null, "   ");
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void resolveSuggestion_followUp_steersSelectedPrompt() throws Exception {
        markExecutionIdle();
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId, "call-suggest-9", HitlResponse.ANSWERED, null, Map.of("followUp", "/review unpushed"));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.RUNNING);
        assertThat(activityRepository
                        .findFirstByExecutionIdAndActionIdOrderBySequenceDesc(executionId, "call-suggest-9")
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(ActivityStatus.COMPLETED);
    }

    @Test
    void resolveSuggestion_direction_steersAlternative() throws Exception {
        markExecutionIdle();
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "call-suggest-9",
                HitlResponse.ANSWERED,
                null,
                Map.of("followUp", "/review unpushed", "direction", "Write the release notes first"));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void resolveSuggestion_noSelection_dismissesPendingHarnessTurn() throws Exception {
        markExecutionIdle();
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "call-suggest-9", HitlResponse.ANSWERED, null, Map.of());
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void resolveSuggestion_declined_dismissesPendingHarnessTurn() throws Exception {
        markExecutionIdle();
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "call-suggest-9", HitlResponse.DECLINED, null, null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void resolveQuestion_genericAnswered_withoutFeedback_keepsIdleExecution() throws Exception {
        markExecutionIdle();
        registerPendingQuestion();

        ResolveHitlRequest request =
                new ResolveHitlRequest(executionId, "el-1", HitlResponse.ANSWERED, null, Map.of("target", "staging"));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void resolveQuestion_genericDeclined_withoutFeedback_keepsIdleExecution() throws Exception {
        markExecutionIdle();
        registerPendingQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(executionId, "el-1", HitlResponse.DECLINED, null, null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void resolveSuggestion_oversizedFollowUp_returns400() throws Exception {
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId, "call-suggest-9", HitlResponse.ANSWERED, null, Map.of("followUp", "x".repeat(4001)));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resolveSuggestion_oversizedDirection_returns400() throws Exception {
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId, "call-suggest-9", HitlResponse.ANSWERED, null, Map.of("direction", "x".repeat(4001)));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resolveQuestion_genericSchemaReuseOfContractKeys_isNotHijacked() throws Exception {
        markExecutionIdle();
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                executionId,
                "el-generic",
                HitlKind.QUESTION,
                "Which region should I deploy to?",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "followUp", Map.of("type", "string"),
                                "direction", Map.of("type", "string"),
                                "target", Map.of("type", "string"))),
                null,
                null,
                null);
        upsertPendingActivity(snapshot, ActivityType.ELICITATION, "Which region should I deploy to?");

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "el-generic",
                HitlResponse.ANSWERED,
                null,
                Map.of("direction", "x".repeat(4001), "target", "eu-west"));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void resolveConsultation_answeredAfterTurnEnded_steerDigestAndRevivesExecution() throws Exception {
        registerPendingConsultation();
        markExecutionIdle();
        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "pr-feedback-1",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("decision", Map.of("optionId", "steer", "kind", "decision"))),
                null,
                "Apply fix 1234");
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header("Authorization", "Bearer " + userAuthToken))
                .andExpect(status().isNoContent());

        SandboxExecutionActivity activity = activityRepository
                .findByExecutionIdAndActionId(executionId, "pr-feedback-1")
                .orElseThrow();
        assertThat(activity.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(activity.getDetail()).contains("Apply fix 1234").contains("steer");
        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.RUNNING);
        assertThat(activityRepository.findByExecutionIdAndActivityTypeOrderBySequenceAsc(
                        executionId, ActivityType.MESSAGE))
                .anySatisfy(row -> assertThat(row.getDescription())
                        .contains("apply these decisions now")
                        .contains("Null check comment: Apply the fix locally")
                        .contains("Apply fix 1234"));
    }

    @Test
    void resolveConsultation_answeredWhileTurnRunning_staysInBandWithoutSteering() throws Exception {
        registerPendingConsultation();
        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "pr-feedback-1",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("decision", Map.of("optionId", "steer", "kind", "decision"))),
                null,
                null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header("Authorization", "Bearer " + userAuthToken))
                .andExpect(status().isNoContent());

        SandboxExecutionActivity activity = activityRepository
                .findByExecutionIdAndActionId(executionId, "pr-feedback-1")
                .orElseThrow();
        assertThat(activity.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.RUNNING);
        assertThat(activityRepository.findByExecutionIdAndActivityTypeOrderBySequenceAsc(
                        executionId, ActivityType.MESSAGE))
                .noneSatisfy(row -> assertThat(row.getDescription()).contains("apply these decisions now"));
    }

    @Test
    void resolveConsultation_missingRequiredAnswerIsRejected() throws Exception {
        registerPendingConsultation();
        markExecutionIdle();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "pr-feedback-1",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("decision", Map.of("optionId", " ", "kind", "decision"))),
                null,
                null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header("Authorization", "Bearer " + userAuthToken))
                .andExpect(status().isBadRequest());

        assertThat(activityRepository
                        .findByExecutionIdAndActionId(executionId, "pr-feedback-1")
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(ActivityStatus.PENDING);
    }

    @Test
    void resolveConsultation_emptyCollectionAnswerIsRejected() throws Exception {
        registerPendingConsultation();
        markExecutionIdle();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "pr-feedback-1",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("decision", List.of())),
                null,
                null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header("Authorization", "Bearer " + userAuthToken))
                .andExpect(status().isBadRequest());

        assertThat(activityRepository
                        .findByExecutionIdAndActionId(executionId, "pr-feedback-1")
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(ActivityStatus.PENDING);
    }

    @Test
    void resolveConsultationReply_failureIsRecordedPerQuestionAndResolutionCompletes() throws Exception {
        registerPendingConsultation();
        markExecutionIdle();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "pr-feedback-1",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("decision", Map.of("optionId", "reply", "kind", "reply"))),
                null,
                null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header("Authorization", "Bearer " + userAuthToken))
                .andExpect(status().isNoContent());

        SandboxExecutionActivity activity = activityRepository
                .findByExecutionIdAndActionId(executionId, "pr-feedback-1")
                .orElseThrow();
        assertThat(activity.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(activity.getDetail()).contains("replyPosted").contains("\"replyError\"");
    }

    @Test
    void resolveHarnessQuestion_answered_dispatchesDigestSteering() throws Exception {
        markExecutionIdle();
        List<HitlQuestion> questions = List.of(new HitlQuestion(
                "q1",
                "Target",
                null,
                true,
                List.of(
                        new HitlQuestionOption("staging", "Staging", null, QuestionOptionKind.DECISION, null),
                        new HitlQuestionOption("custom", "Other", null, QuestionOptionKind.CUSTOM, null))));
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                executionId,
                "call-question-1",
                HitlKind.QUESTION,
                "Pick target",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("type", "object", "x-kratis-harness-question", true),
                questions,
                null,
                null);
        upsertPendingActivity(snapshot, ActivityType.ELICITATION, "Pick target");

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "call-question-1",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("q1", Map.of("optionId", "staging", "kind", "decision"))),
                null,
                "Use us-east");
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header("Authorization", "Bearer " + userAuthToken))
                .andExpect(status().isNoContent());

        assertThat(sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow()
                        .getStatus())
                .isEqualTo(SandboxExecutionStatus.RUNNING);
        SandboxExecutionActivity activity = activityRepository
                .findByExecutionIdAndActionId(executionId, "call-question-1")
                .orElseThrow();
        assertThat(activity.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(activity.getDetail()).contains("Use us-east");
    }

    @Test
    void resolveConsultation_nullEntryInContentWithFeedback_returns204() throws Exception {
        registerPendingConsultation();
        markExecutionIdle();

        String body = """
                {
                  "executionId": "%s",
                  "actionId": "pr-feedback-1",
                  "response": "ANSWERED",
                  "content": {
                    "answers": {
                      "decision": {"optionId": "steer", "kind": "decision"}
                    },
                    "optional": null
                  },
                  "feedback": "Keep it short"
                }
                """.formatted(executionId);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(body)
                        .header("Authorization", "Bearer " + userAuthToken))
                .andExpect(status().isNoContent());

        SandboxExecutionActivity activity = activityRepository
                .findByExecutionIdAndActionId(executionId, "pr-feedback-1")
                .orElseThrow();
        assertThat(activity.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(activity.getDetail()).contains("Keep it short");
    }

    @Test
    void resolveSuggestion_oversizedUnifiedCustomText_returns400() throws Exception {
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "call-suggest-9",
                HitlResponse.ANSWERED,
                null,
                Map.of(
                        "answers",
                        Map.of("followUp", Map.of("kind", "custom", "optionId", "custom", "text", "x".repeat(4001)))));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resolveSuggestion_oversizedUnifiedPlainStringAnswer_returns400() throws Exception {
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "call-suggest-9",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("followUp", "x".repeat(4001))));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resolveSuggestion_nonStringAnswerText_returns400() throws Exception {
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "call-suggest-9",
                HitlResponse.ANSWERED,
                null,
                Map.of(
                        "answers",
                        Map.of("followUp", Map.of("kind", "custom", "optionId", "custom", "text", List.of("a")))));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resolveSuggestion_collectionAnswerEntry_returns400() throws Exception {
        registerPendingSuggestionQuestion();

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "call-suggest-9",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("followUp", List.of("x".repeat(4001)))));
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .header("Authorization", "Bearer " + userAuthToken)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void cleanupExpiredHitl_releasedStaleClaimSurvivesSameSweepAndReturnsToPending() throws Exception {
        registerPendingConsultation();
        markExecutionIdle();
        Instant stale = Instant.now().minusSeconds(40 * 60L);
        jdbcTemplate.update(
                "UPDATE sandbox_execution_activities SET status = 'IN_PROGRESS', created_at = ?, updated_at = ? "
                        + "WHERE execution_id = ? AND action_id = ?",
                Timestamp.from(stale),
                Timestamp.from(stale),
                executionId,
                "pr-feedback-1");

        pendingHitlTimeoutService.cleanupExpiredHitl();

        SandboxExecutionActivity afterSweep = activityRepository
                .findByExecutionIdAndActionId(executionId, "pr-feedback-1")
                .orElseThrow();
        assertThat(afterSweep.getStatus()).isEqualTo(ActivityStatus.PENDING);

        ResolveHitlRequest request = new ResolveHitlRequest(
                executionId,
                "pr-feedback-1",
                HitlResponse.ANSWERED,
                null,
                Map.of("answers", Map.of("decision", Map.of("optionId", "steer", "kind", "decision"))),
                null,
                null);
        mockMvc.perform(post("/api/v1/hitl/resolve")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header("Authorization", "Bearer " + userAuthToken))
                .andExpect(status().isNoContent());
    }
}
