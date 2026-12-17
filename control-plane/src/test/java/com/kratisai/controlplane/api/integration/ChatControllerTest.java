package com.kratisai.controlplane.api.integration;

import static com.kratisai.controlplane.testsupport.TestDataFactory.DUMMY_PASSWORD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.restdto.*;
import com.kratisai.controlplane.model.*;
import com.kratisai.controlplane.repository.*;
import com.kratisai.controlplane.repository.ChatUsageSessionRepository;
import com.kratisai.controlplane.service.ChatFluxRegistry;
import com.kratisai.controlplane.service.JwtService;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.TestDataFactory;
import com.kratisai.controlplane.testsupport.llm.FakeChatModel;
import com.kratisai.controlplane.testsupport.llm.PromptMatcher;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringIntegrationTest
class ChatControllerTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TeamRepository teamRepository;

    @Autowired
    private TeamMemberRepository teamMemberRepository;

    @Autowired
    private ChatRepository chatRepository;

    @Autowired
    private ChatUsageSessionRepository chatUsageSessionRepository;

    @Autowired
    private DatabaseCleaner databaseCleaner;

    @Autowired
    private TestDataFactory testDataFactory;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private ChatFluxRegistry chatFluxRegistry;

    @Autowired
    private FakeChatModel fakeChatModel;

    @Autowired
    private WebApplicationContext wac;

    private String authToken;
    private String teamId;
    private UUID userId;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();

        // Clear repositories
        databaseCleaner.cleanAll();

        var context = testDataFactory.createUserAndTeam();
        userId = context.user().getId();
        teamId = context.team().getId().toString();
        authToken = jwtService.generateAccessToken(userId, context.user().getEmail());
    }

    // ==================== Happy Path Tests ====================

    @Test
    void getChatUsage_returnsAggregateWithoutVirtualKey() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "Usage chat"));
        ChatUsageSession session = new ChatUsageSession(chat, "sk-secret-virtual-key");
        session.getUsage().setTotalSpend(1.25);
        session.getUsage().setTotalTokens(250L);
        session.getUsage().setPromptTokens(150L);
        session.getUsage().setCompletionTokens(100L);
        session.getUsage().setUsageLastUpdatedAt(Instant.parse("2026-01-01T00:00:00Z"));
        chatUsageSessionRepository.save(session);

        mockMvc.perform(get("/api/v1/chats/{id}/usage", chat.getId())
                        .param("teamId", teamId)
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalSpend").value(1.25))
                .andExpect(jsonPath("$.totalTokens").value(250))
                .andExpect(jsonPath("$.promptTokens").value(150))
                .andExpect(jsonPath("$.completionTokens").value(100))
                .andExpect(jsonPath("$.usageLastUpdatedAt").value("2026-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.virtualKey").doesNotExist());
    }

    @Test
    void createChat_validRequest_registersFluxAndReturns202() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        ModelProvider provider = testDataFactory.createModelProviderWithLiteLLM(
                team, "OpenAI", ProviderType.OPENAI, "sk-dummy", List.of("gpt-4o"));
        CountDownLatch agentRelease = new CountDownLatch(1);
        fakeChatModel.addMatcherFirst(PromptMatcher.builder()
                .condition(prompt -> !prompt.getContents().contains("Output only the title"))
                .response(prompt -> {
                    try {
                        assertThat(agentRelease.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while waiting to release the fake agent", e);
                    }
                    return new org.springframework.ai.chat.model.ChatResponse(
                            List.of(new org.springframework.ai.chat.model.Generation(
                                    new org.springframework.ai.chat.messages.AssistantMessage("{}"))));
                })
                .build());

        CreateChatRequest createRequest =
                new CreateChatRequest(team.getId(), provider.getId(), "gpt-4o", "Hello, system!");

        MvcResult result = mockMvc.perform(post("/api/v1/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest))
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").exists())
                .andReturn();

        String responseJson = result.getResponse().getContentAsString();
        CreateChatResponse createChatResponse = objectMapper.readValue(responseJson, CreateChatResponse.class);

        try {
            assertThat(chatFluxRegistry.containsKey(createChatResponse.id())).isTrue();
        } finally {
            agentRelease.countDown();
        }
    }

    @Test
    void createChat_validRequest_setsSummaryTitleGeneratedFromInitialPrompt() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        ModelProvider provider = testDataFactory.createModelProviderWithLiteLLM(
                team, "OpenAI", ProviderType.OPENAI, "sk-dummy", List.of("gpt-4o"));
        fakeChatModel.addMatcherFirst(PromptMatcher.builder()
                .contains("Output only the title")
                .response("Debug and fix the flaky test suite now")
                .build());

        CreateChatRequest createRequest =
                new CreateChatRequest(team.getId(), provider.getId(), "gpt-4o", "Debug the flaky test suite");

        MvcResult result = mockMvc.perform(post("/api/v1/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest))
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isAccepted())
                .andReturn();

        CreateChatResponse createChatResponse =
                objectMapper.readValue(result.getResponse().getContentAsString(), CreateChatResponse.class);
        awaitTitle(createChatResponse.id(), "Debug and fix the flaky test suite now");
    }

    @Test
    void createChat_validRequest_fallsBackToPromptWhenTitleGenerationFails() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        ModelProvider provider = testDataFactory.createModelProviderWithLiteLLM(
                team, "OpenAI", ProviderType.OPENAI, "sk-dummy", List.of("gpt-4o"));
        // The title LLM call fails, so the initial title falls back to the prompt itself.
        fakeChatModel.addMatcherFirst(PromptMatcher.builder()
                .contains("Output only the title")
                .throwsException(new RuntimeException("Simulated LLM failure"))
                .build());
        String userPrompt = "Hello, system!";
        CreateChatRequest createRequest = new CreateChatRequest(team.getId(), provider.getId(), "gpt-4o", userPrompt);

        MvcResult result = mockMvc.perform(post("/api/v1/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest))
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isAccepted())
                .andReturn();

        CreateChatResponse createChatResponse =
                objectMapper.readValue(result.getResponse().getContentAsString(), CreateChatResponse.class);
        ChatEntity chat = chatRepository.findById(createChatResponse.id()).orElseThrow();
        assertThat(chat.getTitle()).isEqualTo(userPrompt);
    }

    private void awaitTitle(UUID chatId, String expectedTitle) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            Optional<ChatEntity> found = chatRepository.findById(chatId);
            if (found.isPresent() && expectedTitle.equals(found.get().getTitle())) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Interrupted while awaiting chat title");
            }
        }
        fail("Chat %s title was not updated to '%s'".formatted(chatId, expectedTitle));
    }

    @Test
    void listChats_mineFilter_shouldReturnOnlyUserChats() throws Exception {
        // Create chats for current user
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();

        chatRepository.save(new ChatEntity(team, user, "My Session 1"));
        chatRepository.save(new ChatEntity(team, user, "My Session 2"));

        // List chats with mine filter
        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", teamId)
                        .param("filter", "mine")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void listChats_allFilter_shouldReturnAllTeamChats() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();

        // Create chats for current user
        chatRepository.save(new ChatEntity(team, user, "My Session"));

        // Register a second user and add to team
        RegisterUserRequest registerRequest = new RegisterUserRequest("member@example.com", "password123", "Member");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated());

        User member = userRepository.findByEmail("member@example.com").orElseThrow();
        teamMemberRepository.save(new TeamMember(member, team, "member"));

        // Create chat for second user
        chatRepository.save(new ChatEntity(team, member, "Member Session"));

        // List chats with all filter
        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", teamId)
                        .param("filter", "all")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void listChats_defaultFilter_shouldReturnMine() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();

        chatRepository.save(new ChatEntity(team, user, "My Session"));

        // List chats without filter (should default to mine)
        mockMvc.perform(get("/api/v1/chats").param("teamId", teamId).header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void listChats_noChats_shouldReturnEmptyList() throws Exception {
        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", teamId)
                        .param("filter", "mine")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void listChats_limit20_shouldReturnOnly20() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();

        // Create 25 chats
        for (int i = 0; i < 25; i++) {
            chatRepository.save(new ChatEntity(team, user, "Session " + i));
        }

        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", teamId)
                        .param("filter", "mine")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(20));
    }

    @Test
    void listChats_orderByUpdatedAtDesc_shouldReturnMostRecentFirst() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();

        ChatEntity chat1 = new ChatEntity(team, user, "Old Chat");
        chatRepository.save(chat1);

        // Small delay to ensure different timestamps
        try {
            Thread.sleep(10);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        ChatEntity chat2 = new ChatEntity(team, user, "New Chat");
        chatRepository.save(chat2);

        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", teamId)
                        .param("filter", "mine")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("New Chat"))
                .andExpect(jsonPath("$[1].title").value("Old Chat"));
    }

    @Test
    void getChatUsage_forNonMemberReturns403() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "Usage chat"));
        RegisterUserRequest request = new RegisterUserRequest("usage-outsider@example.com", "password123", "Outsider");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated());
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new LoginRequest("usage-outsider@example.com", "password123"))))
                .andExpect(status().isOk())
                .andReturn();
        String outsiderToken = objectMapper
                .readTree(result.getResponse().getContentAsString())
                .path("accessToken")
                .asText();

        mockMvc.perform(get("/api/v1/chats/{id}/usage", chat.getId())
                        .param("teamId", teamId)
                        .header("Authorization", "Bearer " + outsiderToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void getChatUsage_forMissingChatReturns404() throws Exception {
        mockMvc.perform(get("/api/v1/chats/{id}/usage", UUID.randomUUID())
                        .param("teamId", teamId)
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void getChatUsage_requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/v1/chats/{id}/usage", UUID.randomUUID()).param("teamId", teamId))
                .andExpect(status().isUnauthorized());
    }

    // ==================== Edge Cases ====================

    @Test
    void listChats_notTeamMember_shouldReturn403() throws Exception {
        // Register a second user not in the team
        RegisterUserRequest registerRequest =
                new RegisterUserRequest("outsider@example.com", "password123", "Outsider");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated());

        LoginRequest loginRequest = new LoginRequest("outsider@example.com", "password123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();

        String outsiderToken = objectMapper
                .readTree(loginResult.getResponse().getContentAsString())
                .get("accessToken")
                .asText();

        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", teamId)
                        .param("filter", "mine")
                        .header("Authorization", "Bearer " + outsiderToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void listChats_invalidTeamId_shouldReturn400() throws Exception {
        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", "not-a-uuid")
                        .param("filter", "mine")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isBadRequest());
    }

    @Test
    void listChats_missingTeamId_shouldReturn400() throws Exception {
        mockMvc.perform(get("/api/v1/chats").param("filter", "mine").header("Authorization", "Bearer " + authToken))
                .andExpect(status().isBadRequest());
    }

    @Test
    void listChats_unauthenticated_shouldReturn401() throws Exception {
        mockMvc.perform(get("/api/v1/chats").param("teamId", teamId).param("filter", "mine"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void listChats_chatsPersistAcrossLogins() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();

        chatRepository.save(new ChatEntity(team, user, "Persistent Session"));

        // Login again (simulating a new session)
        LoginRequest loginRequest = new LoginRequest(user.getEmail(), DUMMY_PASSWORD);
        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();

        String newToken = objectMapper
                .readTree(loginResult.getResponse().getContentAsString())
                .get("accessToken")
                .asText();

        // Verify chat still exists
        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", teamId)
                        .param("filter", "mine")
                        .header("Authorization", "Bearer " + newToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].title").value("Persistent Session"));
    }

    // ==================== Permission Mode ====================

    @Test
    void updatePermissions_togglesFlagAndReturns204() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "Permission Session"));

        mockMvc.perform(patch("/api/v1/chats/{id}/permissions", chat.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateChatPermissionsRequest(true)))
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isNoContent());

        assertThat(chatRepository.findById(chat.getId()).orElseThrow().isAllowAllPermissions())
                .isTrue();

        mockMvc.perform(patch("/api/v1/chats/{id}/permissions", chat.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateChatPermissionsRequest(false)))
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isNoContent());

        assertThat(chatRepository.findById(chat.getId()).orElseThrow().isAllowAllPermissions())
                .isFalse();
    }

    @Test
    void updateCiSteering_togglesFlagAndReturns204() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "CI Steering Session"));

        mockMvc.perform(patch("/api/v1/chats/{id}/ci-steering", chat.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateChatCiSteeringRequest(true)))
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isNoContent());

        assertThat(chatRepository.findById(chat.getId()).orElseThrow().isAutoSteerCiFailures())
                .isTrue();

        mockMvc.perform(patch("/api/v1/chats/{id}/ci-steering", chat.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateChatCiSteeringRequest(false)))
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isNoContent());

        assertThat(chatRepository.findById(chat.getId()).orElseThrow().isAutoSteerCiFailures())
                .isFalse();
    }

    @Test
    void updatePermissions_reflectsFlagInChatList() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "List Permission Session"));
        chat.setAllowAllPermissions(true);
        chatRepository.save(chat);

        mockMvc.perform(get("/api/v1/chats")
                        .param("teamId", teamId)
                        .param("filter", "mine")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].allowAllPermissions").value(true));
    }

    @Test
    void updatePermissions_missingField_returns400() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "Invalid Session"));

        mockMvc.perform(patch("/api/v1/chats/{id}/permissions", chat.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isBadRequest());
    }

    @Test
    void updatePermissions_notFound_returns404() throws Exception {
        mockMvc.perform(patch("/api/v1/chats/{id}/permissions", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateChatPermissionsRequest(true)))
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void updatePermissions_notTeamMember_returns403() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "Restricted Session"));

        RegisterUserRequest registerRequest =
                new RegisterUserRequest("perm-outsider@example.com", "password123", "Outsider");
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated());
        LoginRequest loginRequest = new LoginRequest("perm-outsider@example.com", "password123");
        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();
        String outsiderToken = objectMapper
                .readTree(loginResult.getResponse().getContentAsString())
                .get("accessToken")
                .asText();

        mockMvc.perform(patch("/api/v1/chats/{id}/permissions", chat.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateChatPermissionsRequest(true)))
                        .header("Authorization", "Bearer " + outsiderToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void updatePermissions_unauthenticated_returns401() throws Exception {
        Team team = teamRepository.findById(UUID.fromString(teamId)).orElseThrow();
        User user = userRepository.findById(userId).orElseThrow();
        ChatEntity chat = chatRepository.save(new ChatEntity(team, user, "Anonymous Session"));

        mockMvc.perform(patch("/api/v1/chats/{id}/permissions", chat.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateChatPermissionsRequest(true))))
                .andExpect(status().isUnauthorized());
    }
}
