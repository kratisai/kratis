package com.kratisai.controlplane.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.api.restdto.ChatDto;
import com.kratisai.controlplane.api.restdto.PublishCapabilitiesDto;
import com.kratisai.controlplane.api.restdto.PublishPrRequestDto;
import com.kratisai.controlplane.api.restdto.PullRequestResultDto;
import com.kratisai.controlplane.api.restdto.TopicStatus;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.ExecStatus;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.AgentHarness;
import com.kratisai.controlplane.model.CanvasEntity;
import com.kratisai.controlplane.model.CanvasType;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.CredentialType;
import com.kratisai.controlplane.model.EnvironmentProvider;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionDiffSnapshot;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.ExecutionEnvironmentType;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.ProviderType;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.RepoCredential;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.repository.CanvasRepository;
import com.kratisai.controlplane.repository.ChangeSetRepository;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.EnvironmentProviderRepository;
import com.kratisai.controlplane.repository.ExecutionDiffSnapshotRepository;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.RepositoryRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.service.ChatService;
import com.kratisai.controlplane.service.EnvironmentRpcClient;
import com.kratisai.controlplane.service.LocalDockerSandboxProvider;
import com.kratisai.controlplane.service.PrStatusPoller;
import com.kratisai.controlplane.service.ProcessExecutor;
import com.kratisai.controlplane.service.SandboxExecutionPublishService;
import com.kratisai.controlplane.service.SandboxProvisioningService;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.FakeGitHubApiClientConfig;
import com.kratisai.controlplane.testsupport.SlowTest;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.TestDataFactory;
import com.kratisai.controlplane.testsupport.TestIsolationScope;
import com.kratisai.controlplane.testsupport.TestTimingRegistry;
import com.kratisai.controlplane.testsupport.UseRealNativeBinaries;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * End-to-end integration test running the real {@code kratis-connector} binary inside a real
 * Docker container against real git repositories (no LLM). Exercises the full publish, direct
 * agent push, rebase-merge, and post-merge edit lifecycle driving {@link ChatService} status.
 */
@SpringIntegrationTest
@SlowTest(slotGroup = "END_TO_END", maxConcurrency = 4, lane = 2)
@UseRealNativeBinaries
class PublishAndChatStatusConnectorIntegrationTest {

    private static final String RUNNER_IMAGE = TestIsolationScope.runnerImageTag();
    private static final String UPSTREAM_INIT_SCRIPT =
            "set -e; rm -rf /tmp/seed /tmp/up.git; git init -q -b main /tmp/seed;"
                    + " cd /tmp/seed; git config user.email a@b.c; git config user.name Seed;"
                    + " echo base > README.md; echo old > obsolete.md; git add .; git commit -qm base;"
                    + " git clone -q --bare /tmp/seed /tmp/up.git";

    @LocalServerPort
    private int port;

    @Autowired
    private DatabaseCleaner databaseCleaner;

    @Autowired
    private TestDataFactory testDataFactory;

    @Autowired
    private EnvironmentProviderRepository providerRepository;

    @Autowired
    private ExecutionEnvironmentRepository environmentRepository;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private ChatRepository chatRepository;

    @Autowired
    private CanvasRepository canvasRepository;

    @Autowired
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Autowired
    private ExecutionDiffSnapshotRepository diffSnapshotRepository;

    @Autowired
    private ChangeSetRepository changeSetRepository;

    @Autowired
    private LocalDockerSandboxProvider provider;

    @Autowired
    private SandboxProvisioningService provisioningService;

    @Autowired
    private EnvironmentRpcClient environmentRpcClient;

    @Autowired
    private ProcessExecutor processExecutor;

    @Autowired
    private SandboxProperties sandboxProperties;

    @Autowired
    private SandboxExecutionPublishService publishService;

    @Autowired
    private PrStatusPoller prStatusPoller;

    @Autowired
    private ChatService chatService;

    @Autowired
    private FakeGitHubApiClientConfig.FakeGitHubApiClient fakeGitHubApiClient;

    private TestDataFactory.TestContext testContext;
    private ExecutionEnvironment environment;
    private Repository repository;
    private ModelProvider modelProvider;
    private CanvasEntity canvas;
    private ChatEntity chat;

    @BeforeAll
    static void ensureImagesBuilt() throws Exception {
        AbstractAgentExecutionRealTest.ensureE2eImagesBuilt();
    }

    @BeforeEach
    void setUp() {
        databaseCleaner.cleanAll();
        fakeGitHubApiClient.reset();

        testContext = testDataFactory.createUserAndTeam();
        EnvironmentProvider envProvider = providerRepository
                .findByTeamId(testContext.team().getId())
                .stream()
                .filter(p -> "Default Docker Provider".equals(p.getName()))
                .findFirst()
                .orElseThrow();
        envProvider.setDockerImage(RUNNER_IMAGE);
        providerRepository.save(envProvider);

        ExecutionEnvironment env = new ExecutionEnvironment();
        env.setTeam(testContext.team());
        env.setName("Sandbox - publish status e2e");
        env.setType(ExecutionEnvironmentType.SANDBOX);
        env.setStatus(EnvironmentStatus.PENDING_CONNECT);
        env.setProvider(envProvider);
        env.setAuthToken(UUID.randomUUID().toString());
        environment = environmentRepository.save(env);

        RepoCredential credential =
                testDataFactory.createCredential(testContext.team(), "Fake PAT", CredentialType.PAT, "ghp_fake_token");
        credential.setProviderMetadata("{\"provider\":\"github\"}");

        repository = new Repository(
                "test-repo", "https://github.com/test-owner/test-repo.git", "main", RepositoryType.GITHUB);
        repository.setTeam(testContext.team());
        repository.setCredential(credential);
        repository = repositoryRepository.save(repository);

        modelProvider = testDataFactory.createModelProviderWithLiteLLM(
                testContext.team(), "Test Provider", ProviderType.OPENAI, "sk-test", List.of("gpt-4o"));

        chat = chatRepository.save(new ChatEntity(testContext.team(), testContext.user(), "Publish Lifecycle Chat"));
        canvas = new CanvasEntity(chat.getId(), "e2e-spec", "Spec", "content");
        canvas.setCanvasType(CanvasType.SPEC);
        canvas.setRepository(repository);
        canvas = canvasRepository.save(canvas);

        provider.setConnectUrl("ws://host.docker.internal:" + port + "/ws/env");
    }

    @AfterEach
    void tearDown() {
        provider.setConnectUrl(sandboxProperties.getDocker().getConnectUrl());
        fakeGitHubApiClient.reset();
        if (environment != null) {
            provider.destroy(environment.getId());
        }
        databaseCleaner.cleanAll();
    }

    @Test
    void publishDirectAgentPushRebaseMergeAndPostMergeEditKeepChatStatusAccurate() throws Exception {
        UUID envId = environment.getId();
        UUID teamId = testContext.team().getId();
        UUID userId = testContext.user().getId();
        String runner = "kratis-sandbox-" + envId;

        long provStart = System.nanoTime();
        provisioningService.provisionEnvironment(environment, environment.getAuthToken());
        awaitEnvStatus(envId, EnvironmentStatus.CONNECTED);
        TestTimingRegistry.instance().recordSubPhase("provisionAndConnect", System.nanoTime() - provStart);

        runOnConnector(UPSTREAM_INIT_SCRIPT, UUID.randomUUID().toString());
        runOnConnector(
                "git clone -q file:///tmp/up.git /kratis/workspace && printf 'main\\n' > /kratis/diff_base_branch",
                UUID.randomUUID().toString());

        // Create the execution after checkout settles so checkout_complete does not auto-launch
        // OpenCode against the dummy repository URL; the next env.exec sets currentExecutionID.
        SandboxExecution exec = new SandboxExecution();
        exec.setEnvironment(environmentRepository.findById(envId).orElseThrow());
        exec.setRepository(repository);
        exec.setCanvas(canvas);
        exec.setChat(chat);
        exec.setHarness(AgentHarness.valueOf("OPENCODE"));
        exec.setTaskPrompt("E2E publish status test");
        exec.setModelProvider(modelProvider);
        exec.setModelName("gpt-4o");
        exec.setTargetBranch("main");
        exec.setStartedAt(Instant.now().minusSeconds(60));
        exec.setStatus(SandboxExecutionStatus.IDLE);
        UUID execId = sandboxExecutionRepository.save(exec).getId();

        // 1. Agent commits locally without pushing: snapshot reports unpushed work -> READY_TO_PUBLISH.
        runOnConnector(
                "cd /kratis/workspace"
                        + " && git config user.email agent@kratis.ai && git config user.name Agent"
                        + " && git checkout -b feat/e2e-flow"
                        + " && printf 'feature work\\n' > feature.txt"
                        + " && git add feature.txt"
                        + " && git commit -qm 'feat: initial work'",
                execId.toString());
        awaitChatStatus(teamId, userId, TopicStatus.READY_TO_PUBLISH);
        ExecutionDiffSnapshot initialSnapshot =
                diffSnapshotRepository.findByExecutionId(execId).orElseThrow();
        assertThat(initialSnapshot.isHasUnpushedChanges()).isTrue();
        assertThat(initialSnapshot.getTotalAdditions()).isGreaterThan(0);

        // 2. User publishes PR #42 through Kratis -> branch pushed to /tmp/up.git, status becomes MR_PUSHED.
        PullRequestResultDto prResult = publishService.publishPullRequest(
                userId,
                chat.getId(),
                execId,
                new PublishPrRequestDto("feat/e2e-flow", "main", "Feature flow", "Body", false, true));
        assertThat(prResult.prNumber()).isEqualTo(42L);
        assertThat(dockerExec(
                        runner, "git", "--git-dir=/tmp/up.git", "rev-parse", "--verify", "refs/heads/feat/e2e-flow"))
                .isNotBlank();
        awaitChatStatus(teamId, userId, TopicStatus.MR_PUSHED);

        // 3. Agent makes a follow-up commit locally (READY_TO_PUBLISH), then pushes directly via git.
        runOnConnector(
                "cd /kratis/workspace"
                        + " && printf 'follow up\\n' > followup.txt"
                        + " && git add followup.txt"
                        + " && git commit -qm 'fix: follow up'",
                execId.toString());
        awaitChatStatus(teamId, userId, TopicStatus.READY_TO_PUBLISH);

        runOnConnector("cd /kratis/workspace && git push origin feat/e2e-flow", execId.toString());
        String headAfterDirectPush = dockerExec(runner, "git", "-C", "/kratis/workspace", "rev-parse", "HEAD");
        Awaitility.await("direct push clears unpushed flag and updates headCommit")
                .atMost(Duration.ofSeconds(30))
                .pollDelay(Duration.ZERO)
                .untilAsserted(() -> {
                    ExecutionDiffSnapshot afterPush =
                            diffSnapshotRepository.findByExecutionId(execId).orElseThrow();
                    assertThat(afterPush.isHasUnpushedChanges()).isFalse();
                    assertThat(afterPush.getHeadCommit()).isEqualTo(headAfterDirectPush);
                });
        assertThat(singleChat(teamId, userId).status()).isEqualTo(TopicStatus.MR_PUSHED);

        // 3b. Upstream main advances (deleting obsolete.md); agent rebases locally onto origin/main.
        //     getPublishCapabilities must report UP_TO_DATE with only the feature files (never
        //     obsolete.md), and publishPullRequest must update PR #42 without un-rebasing.
        runOnConnector(
                "set -e; rm -rf /tmp/up-advance; git clone -q /tmp/up.git /tmp/up-advance;"
                        + " cd /tmp/up-advance; git config user.email up@kratis.ai; git config user.name Upstream;"
                        + " git rm -q obsolete.md; git commit -qm 'chore: remove obsolete.md';"
                        + " git push -q origin main",
                execId.toString());
        runOnConnector("cd /kratis/workspace && git fetch origin && git rebase -q origin/main", execId.toString());
        String advancedMainSha = dockerExec(runner, "git", "-C", "/kratis/workspace", "rev-parse", "origin/main");

        PublishCapabilitiesDto rebasedCaps = publishService.getPublishCapabilities(userId, chat.getId(), execId);
        assertThat(rebasedCaps.rebaseVerdict()).isEqualTo(PublishCapabilitiesDto.RebaseVerdict.NOT_NEEDED);
        assertThat(rebasedCaps.incomingCommits()).isZero();
        assertThat(rebasedCaps.stats().hasChanges()).isTrue();
        assertThat(rebasedCaps.changeSet().files())
                .extracting(PublishCapabilitiesDto.ChangeSetFileDto::path)
                .containsExactlyInAnyOrder("feature.txt", "followup.txt");

        publishService.publishPullRequest(
                userId,
                chat.getId(),
                execId,
                new PublishPrRequestDto("feat/e2e-flow", "main", "Feature flow", "Body", false, true));
        String publishedAfterRebase =
                dockerExec(runner, "git", "--git-dir=/tmp/up.git", "rev-parse", "refs/heads/feat/e2e-flow");
        assertThat(dockerExec(
                        runner,
                        "git",
                        "-C",
                        "/kratis/workspace",
                        "merge-base",
                        "--is-ancestor",
                        advancedMainSha,
                        publishedAfterRebase))
                .isEmpty();

        // 4. Upstream rebase-merges PR #42 onto main (creating new SHAs so merge-base stays behind)
        //    and deletes the PR branch; PrStatusPoller records MERGED, sandbox fetches origin.
        runOnConnector(
                "set -e; rm -rf /tmp/up-merge; git clone -q /tmp/up.git /tmp/up-merge;"
                        + " cd /tmp/up-merge; git config user.email merger@kratis.ai; git config user.name Merger;"
                        + " printf 'unrelated\\n' > unrelated.txt; git add unrelated.txt; git commit -qm 'chore: unrelated';"
                        + " git cherry-pick origin/feat/e2e-flow;"
                        + " git push -q origin main;"
                        + " git push -q origin :feat/e2e-flow",
                execId.toString());
        Instant mergedAt = Instant.now().plusSeconds(1);
        fakeGitHubApiClient.setPullRequestResponse(
                "{\"number\":42,\"html_url\":\"https://github.com/test-owner/test-repo/pull/42\","
                        + "\"head\":{\"ref\":\"feat/e2e-flow\",\"sha\":\"sha1\"},"
                        + "\"base\":{\"ref\":\"main\"},\"state\":\"closed\",\"merged\":true,"
                        + "\"merged_at\":\"" + mergedAt + "\"}");
        prStatusPoller.pollOpenPullRequests();
        assertThat(changeSetRepository
                        .findByExecutionIdOrderBySeqAsc(execId)
                        .getLast()
                        .getPrStatus())
                .isEqualTo(PublishedPrStatus.MERGED);

        runOnConnector("cd /kratis/workspace && git fetch --prune origin", execId.toString());
        awaitChatStatus(teamId, userId, TopicStatus.MR_MERGED);
        ExecutionDiffSnapshot mergedSnapshot =
                diffSnapshotRepository.findByExecutionId(execId).orElseThrow();
        assertThat(mergedSnapshot.isHasUnpushedChanges()).isFalse();
        assertThat(mergedSnapshot.getTotalAdditions())
                .as("Changes tab snapshot keeps the feature diff after merge")
                .isGreaterThan(0);

        // 5. New local edit after merge flips the chat back to READY_TO_PUBLISH.
        runOnConnector("cd /kratis/workspace && printf 'next task\\n' > next.txt", execId.toString());
        awaitChatStatus(teamId, userId, TopicStatus.READY_TO_PUBLISH);
    }

    private ChatDto singleChat(UUID teamId, UUID userId) {
        List<ChatDto> chats = chatService.listChatsForTeam(teamId, userId, false, "active");
        assertThat(chats).hasSize(1);
        return chats.getFirst();
    }

    private void awaitChatStatus(UUID teamId, UUID userId, TopicStatus expected) {
        Awaitility.await("chat status " + expected)
                .atMost(Duration.ofSeconds(30))
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(250))
                .untilAsserted(
                        () -> assertThat(singleChat(teamId, userId).status()).isEqualTo(expected));
    }

    private void awaitEnvStatus(UUID envId, EnvironmentStatus expected) {
        Awaitility.await("environment " + expected)
                .atMost(Duration.ofSeconds(120))
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> assertThat(environmentRepository
                                .findById(envId)
                                .orElseThrow()
                                .getStatus())
                        .isEqualTo(expected));
    }

    private void runOnConnector(String command, String execId) throws Exception {
        EnvironmentConnectorResult.Exec result = environmentRpcClient.request(
                environment.getId(), new EnvironmentRpcPayload.Exec(command, false, execId));
        assertThat(result.status()).as(String.valueOf(result.error())).isEqualTo(ExecStatus.COMPLETED);
        assertThat(result.exitCode()).as(String.valueOf(result.error())).isZero();
    }

    private String dockerExec(String container, String... command) throws Exception {
        List<String> full = new ArrayList<>(List.of("docker", "exec", container));
        full.addAll(List.of(command));
        ProcessExecutor.ProcessResult result = processExecutor.execute(full, null, null);
        assertThat(result.exitCode())
                .as("%s: %s", String.join(" ", full), new String(result.output()))
                .isZero();
        return new String(result.output()).trim();
    }
}
