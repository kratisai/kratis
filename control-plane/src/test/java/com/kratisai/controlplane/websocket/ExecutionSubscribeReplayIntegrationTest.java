package com.kratisai.controlplane.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.restdto.*;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.ClientRpcPayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcInboundRequest;
import com.kratisai.controlplane.model.*;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.ModelProviderRepository;
import com.kratisai.controlplane.repository.RepositoryRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.TeamMemberRepository;
import com.kratisai.controlplane.repository.UserRepository;
import com.kratisai.controlplane.service.*;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

/**
 * Integration test verifying that clients subscribing to an execution after activities have been
 * broadcast (simulating a reconnect or control-plane restart) receive the persisted activity log
 * and pending permission replayed by the execution.subscribe handler.
 */
@SpringIntegrationTest
class ExecutionSubscribeReplayIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TeamMemberRepository teamMemberRepository;

    @Autowired
    private ChatRepository chatRepository;

    @Autowired
    private ModelProviderRepository modelProviderRepository;

    @Autowired
    private LiteLLMProvisioningService liteLLMProvisioningService;

    @Autowired
    private ExecutionEnvironmentService executionEnvironmentService;

    @Autowired
    private SandboxExecutionService sandboxExecutionService;

    @Autowired
    private CanvasService canvasService;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SandboxExecutionActivityRepository activityRepository;

    @Autowired
    private DatabaseCleaner databaseCleaner;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String userAuthToken;
    private User user;
    private Team team;
    private ModelProvider modelProvider;
    private ChatEntity chat;

    @BeforeEach
    void setUp() throws Exception {
        databaseCleaner.cleanAll();

        MockMvc mockMvc =
                MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();

        RegisterUserRequest registerRequest =
                new RegisterUserRequest("replayuser@example.com", "password123", "Replay User");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated());

        LoginRequest loginRequest = new LoginRequest("replayuser@example.com", "password123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();

        userAuthToken = objectMapper
                .readTree(loginResult.getResponse().getContentAsString())
                .get("accessToken")
                .asText();

        user = userRepository.findByEmail("replayuser@example.com").orElseThrow();
        team = teamMemberRepository.findByUserId(user.getId()).getFirst().getTeam();

        ModelProvider provider = new ModelProvider("test-provider", ProviderType.OPENAI, "dummy-api-key", null);
        provider.setTeam(team);
        provider.setModels(List.of(new ProviderModel("gpt-4o", ModelKind.CHAT)));
        modelProvider = modelProviderRepository.save(provider);
        liteLLMProvisioningService.provisionModel(modelProvider);

        chat = chatRepository.save(new ChatEntity(team, user, "Replay Test Session"));
    }

    private Repository createExecutionRepository(String name) {
        Repository repository =
                new Repository(name, "https://example.com/" + name + ".git", "main", RepositoryType.GENERIC);
        repository.setTeam(team);
        return repositoryRepository.save(repository);
    }

    @AfterEach
    void tearDown() {
        databaseCleaner.cleanAll();
    }

    @Test
    void lateSubscriberReceivesReplayedActivitiesAndPendingPermission() throws Exception {
        // 1. Create a workspace connector environment
        var createRequest = new CreateExecutionEnvironmentRequest("Replay Test Connector");
        var response = executionEnvironmentService.createConnector(user.getId(), team.getId(), createRequest);
        var envDto = response.environment();
        UUID envId = envDto.id();
        String connectorToken = envDto.authToken();

        // 2. Create a SPEC canvas and sandbox execution
        canvasService.createCanvas(
                chat.getId(),
                "test-plan-replay",
                "Test Plan",
                "# Test Plan",
                CanvasType.SPEC,
                createExecutionRepository("replay-repo"),
                null);
        var createExecRequest = new CreateSandboxExecutionRequest(
                null, envId, AgentHarness.valueOf("OPENCODE"), "test-plan-replay", modelProvider.getId(), "gpt-4o");
        var execDto = sandboxExecutionService.createExecution(user.getId(), chat.getId(), createExecRequest);
        UUID executionId = execDto.id();

        // 3. Connect sidecar and simulate an agent that streams an activity and then requests
        //    permission (this persists the activity row and registers the pending permission)
        StandardWebSocketClient client = new StandardWebSocketClient();
        SidecarWebSocketFixture sidecarFixture = new SidecarWebSocketFixture(connectorToken)
                .whenMethod("env.acp_prompt", (session, payload) -> {
                    JsonRpcInboundRequest promptRequest = objectMapper.readValue(payload, JsonRpcInboundRequest.class);
                    Object id = promptRequest.id() != null ? promptRequest.id() : 0;
                    session.sendMessage(new TextMessage(objectMapper.writeValueAsString(
                            Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("status", "completed")))));

                    JsonRpcInboundRequest activity = new JsonRpcInboundRequest(
                            EnvironmentRpcPayload.Activity.METHOD,
                            objectMapper.valueToTree(Map.of(
                                    "activityType",
                                    ActivityType.RESEARCH.getValue(),
                                    "description",
                                    "Reading main.go",
                                    "status",
                                    ActivityStatus.IN_PROGRESS.getValue(),
                                    "actionId",
                                    "tc-read",
                                    "executionId",
                                    executionId.toString())),
                            null);
                    session.sendMessage(new TextMessage(objectMapper.writeValueAsString(activity)));

                    JsonRpcInboundRequest toolActivity = new JsonRpcInboundRequest(
                            EnvironmentRpcPayload.Activity.METHOD,
                            objectMapper.valueToTree(Map.of(
                                    "activityType",
                                    ActivityType.COMMAND.getValue(),
                                    "description",
                                    "rm -rf /",
                                    "status",
                                    ActivityStatus.PENDING.getValue(),
                                    "actionId",
                                    "tool-call-100",
                                    "executionId",
                                    executionId.toString())),
                            null);
                    session.sendMessage(new TextMessage(objectMapper.writeValueAsString(toolActivity)));

                    JsonRpcInboundRequest permRequest = new JsonRpcInboundRequest(
                            EnvironmentRpcPayload.HitlActivity.METHOD,
                            objectMapper.valueToTree(Map.of(
                                    "actionId", "tool-call-100",
                                    "message", "Approve rm -rf /",
                                    "kind", "approval",
                                    "executionId", executionId.toString(),
                                    "command", "rm -rf /",
                                    "options", SidecarWebSocketFixture.defaultPermissionOptions())),
                            100);
                    session.sendMessage(new TextMessage(objectMapper.writeValueAsString(permRequest)));

                    JsonRpcInboundRequest previewRequest = new JsonRpcInboundRequest(
                            EnvironmentRpcPayload.Preview.METHOD,
                            objectMapper.valueToTree(Map.of(
                                    "executionId", executionId.toString(),
                                    "port", 3000,
                                    "label", "Web app",
                                    "path", "/",
                                    "description", "Published the web app")),
                            101);
                    session.sendMessage(new TextMessage(objectMapper.writeValueAsString(previewRequest)));
                });

        WebSocketSession sidecarSession = client.execute(sidecarFixture, "ws://localhost:" + port + "/ws/env")
                .get(5, TimeUnit.SECONDS);

        assertThat(sidecarFixture.awaitTrigger("env.launch_acp_agent", 5, TimeUnit.SECONDS))
                .as("Sidecar should receive env.launch_acp_agent dispatch")
                .isTrue();

        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    List<SandboxExecutionActivity> rows =
                            activityRepository.findByExecutionIdOrderBySequenceAsc(executionId);
                    assertThat(rows).hasSize(3);
                    assertThat(rows.get(1).getDetail()).contains("awaiting_human");
                    assertThat(rows.get(2).getActivityType()).isEqualTo(ActivityType.PREVIEW);
                    assertThat(rows.get(2).getDetail()).contains("previewUrl").contains("Web app");
                });

        List<SandboxExecutionActivity> activities = activityRepository.findByExecutionIdOrderBySequenceAsc(executionId);
        assertThat(activities.getFirst().getActivityType()).isEqualTo(ActivityType.RESEARCH);
        assertThat(activities.getFirst().getDescription()).isEqualTo("Reading main.go");
        assertThat(activities.getFirst().getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS);
        assertThat(activities.get(1).getActivityType()).isEqualTo(ActivityType.COMMAND);
        assertThat(activities.get(1).getStatus()).isEqualTo(ActivityStatus.PENDING);
        assertThat(activities.get(1).getActionId()).isEqualTo("tool-call-100");
        assertThat(activities.get(2).getActivityType()).isEqualTo(ActivityType.PREVIEW);
        assertThat(activities.get(2).getActionId()).isEqualTo("preview:3000");

        // 4. Connect a NEW client (simulating a reconnect) that sends execution.subscribe after auth
        ClientWebSocketFixtureWithExecutionSubscribe lateJoinerFixture =
                new ClientWebSocketFixtureWithExecutionSubscribe(userAuthToken, team.getId(), executionId);

        WebSocketSession lateJoinerSession = client.execute(lateJoinerFixture, "ws://localhost:" + port + "/ws/client")
                .get(5, TimeUnit.SECONDS);

        // 5. Assert the late joiner receives replayed activity and pending permission. Replay emits
        //    the activity log in sequence, so the permission frame follows the tool frame; await each
        //    frame's own content rather than the first arrival to avoid racing the second frame.
        assertThat(lateJoinerFixture.awaitMessageContaining(
                        5, TimeUnit.SECONDS, "execution_activity", executionId.toString()))
                .as("Replayed activity should reference the execution")
                .isTrue();
        assertThat(lateJoinerFixture.awaitMessageContaining(
                        5, TimeUnit.SECONDS, "execution_activity", "awaiting_human", "rm -rf /"))
                .as("Replayed activity should contain awaiting_human and the command")
                .isTrue();
        assertThat(lateJoinerFixture.awaitMessageContaining(
                        5, TimeUnit.SECONDS, "execution_activity", "PREVIEW", "Web app"))
                .as("Replayed activity should contain the persisted preview")
                .isTrue();

        // 6. A second fresh client (restart-equivalent: no in-memory state) must receive the same
        //    replay from the database
        ClientWebSocketFixtureWithExecutionSubscribe restartClientFixture =
                new ClientWebSocketFixtureWithExecutionSubscribe(userAuthToken, team.getId(), executionId);

        WebSocketSession restartClientSession = client.execute(
                        restartClientFixture, "ws://localhost:" + port + "/ws/client")
                .get(5, TimeUnit.SECONDS);

        assertThat(restartClientFixture.awaitMessageContaining(
                        5, TimeUnit.SECONDS, "execution_activity", executionId.toString()))
                .as("Replayed activity should reference the execution")
                .isTrue();
        assertThat(restartClientFixture.awaitMessageContaining(
                        5, TimeUnit.SECONDS, "execution_activity", "awaiting_human"))
                .as("Fresh client should receive the replayed pending permission in activity")
                .isTrue();
        assertThat(restartClientFixture.awaitMessageContaining(
                        5, TimeUnit.SECONDS, "execution_activity", "PREVIEW", "Web app"))
                .as("Fresh client should receive the replayed preview in activity")
                .isTrue();

        // Clean up
        sidecarSession.close();
        lateJoinerSession.close();
        restartClientSession.close();
    }

    /**
     * Custom fixture that sends execution.subscribe after authentication (in addition to the team
     * subscription). This simulates a client reconnecting and subscribing to a specific execution.
     */
    private static class ClientWebSocketFixtureWithExecutionSubscribe extends ClientWebSocketFixture {

        public ClientWebSocketFixtureWithExecutionSubscribe(String token, UUID teamId, UUID executionId) {
            super(token, teamId);
            whenContains("authenticated", (sess, payload) -> {
                JsonRpcInboundRequest executionSubRequest = new JsonRpcInboundRequest(
                        ClientRpcPayload.ExecutionSubscribe.METHOD,
                        objectMapper.valueToTree(Map.of("executionId", executionId.toString())),
                        3);
                sess.sendMessage(new TextMessage(objectMapper.writeValueAsString(executionSubRequest)));
            });
        }
    }
}
