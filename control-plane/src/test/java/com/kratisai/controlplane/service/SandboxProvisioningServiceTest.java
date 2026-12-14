package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.ApplySkillsStatus;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.ExecStatus;
import com.kratisai.controlplane.api.wsdto.GitRegistrationStatus;
import com.kratisai.controlplane.api.wsdto.LaunchStatus;
import com.kratisai.controlplane.config.InstanceProperties;
import com.kratisai.controlplane.config.LiteLLMProperties;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.AgentHarness;
import com.kratisai.controlplane.model.CanvasEntity;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.ModelKind;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.ProviderModel;
import com.kratisai.controlplane.model.ProviderType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.repository.CanvasRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.testsupport.HarnessCatalogFixture;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

/** Covers the write-once ACTIVE_TASK launch seam and the env.apply_skills refresh. */
@ExtendWith(MockitoExtension.class)
class SandboxProvisioningServiceTest {

    private static final UUID TEAM_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID ENVIRONMENT_ID = UUID.fromString("22222222-3333-4444-5555-666666666666");
    private static final UUID EXECUTION_ID = UUID.fromString("abcdef12-3456-7890-abcd-ef1234567890");
    private static final String PROBE_PREFIX = "test -s '";

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private SandboxOrchestratorService sandboxOrchestratorService;

    @Mock
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Mock
    private CanvasRepository canvasRepository;

    @Mock
    private GitCredentialResolver credentialResolver;

    @Mock
    private VirtualKeyService virtualKeyService;

    @Mock
    private LiteLLMProvisioningService litellmProvisioningService;

    @Mock
    private EnvironmentRpcClient environmentRpcClient;

    @Mock
    private SkillProvisioningService skillProvisioningService;

    private final InstanceProperties instanceProperties = new InstanceProperties();
    private final LiteLLMProperties litellmProperties = new LiteLLMProperties();
    private SandboxProperties sandboxProperties;
    private SandboxProvisioningService service;

    @TempDir
    Path tempDir;

    @BeforeAll
    static void loadHarnessCatalog() {
        HarnessCatalogFixture.load();
    }

    @BeforeEach
    void setUp() throws Exception {
        instanceProperties.setHarnessesDirectory(HarnessCatalogFixture.DIRECTORY.toString());
        sandboxProperties = new SandboxProperties();
        sandboxProperties.setWorkspace(tempDir.resolve("workspace").toString());
        litellmProperties.setBaseUrl("http://localhost:4000");
        lenient()
                .when(environmentRpcClient.request(
                        eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class)))
                .thenReturn(new EnvironmentConnectorResult.RegisterGitIdentity(GitRegistrationStatus.SUCCESS));
        service = new SandboxProvisioningService(
                transactionManager,
                sandboxOrchestratorService,
                sandboxExecutionRepository,
                canvasRepository,
                credentialResolver,
                virtualKeyService,
                litellmProvisioningService,
                litellmProperties,
                environmentRpcClient,
                instanceProperties,
                skillProvisioningService,
                sandboxProperties);
    }

    private void stubSandboxExec(int probeExitCode) throws Exception {
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Exec.class)))
                .thenAnswer(invocation -> {
                    String command = ((EnvironmentRpcPayload.Exec) invocation.getArgument(1)).command();
                    if (command.startsWith(PROBE_PREFIX)) {
                        return new EnvironmentConnectorResult.Exec(ExecStatus.COMPLETED, probeExitCode, "");
                    }
                    return new EnvironmentConnectorResult.Exec(ExecStatus.COMPLETED, 0, "");
                });
    }

    // The probe greps for the canvas marker; stub exit 0 only when the command greps for the
    // fingerprint passed here, so a stale doc (no marker) and a missing doc behave alike.
    private void stubCanvasProbe(String currentMarker) throws Exception {
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Exec.class)))
                .thenAnswer(invocation -> {
                    String command = ((EnvironmentRpcPayload.Exec) invocation.getArgument(1)).command();
                    if (command.startsWith(PROBE_PREFIX)) {
                        boolean matched = currentMarker != null
                                && !currentMarker.isEmpty()
                                && command.contains("grep -qF '" + currentMarker + "'");
                        return new EnvironmentConnectorResult.Exec(ExecStatus.COMPLETED, matched ? 0 : 1);
                    }
                    return new EnvironmentConnectorResult.Exec(ExecStatus.COMPLETED, 0, "");
                });
    }

    private void stubLaunchModel(SandboxExecution execution) {
        ModelProvider provider = execution.getModelProvider();
        lenient()
                .when(litellmProvisioningService.buildLiteLLMModelName(provider, execution.getModelName()))
                .thenReturn("openai-test-provider-gpt-4o");
        lenient()
                .when(litellmProvisioningService.verifyModelRegistered(provider, execution.getModelName()))
                .thenReturn(true);
        lenient()
                .when(litellmProvisioningService.buildVirtualKeyAlias(any(), any()))
                .thenReturn("test-alias");
        lenient().when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
    }

    private List<String> executedCommands() throws Exception {
        ArgumentCaptor<EnvironmentRpcPayload.Exec> captor = ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), captor.capture());
        return captor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .toList();
    }

    private List<EnvironmentRpcPayload.ApplySkills> capturedApplySkills() throws Exception {
        ArgumentCaptor<EnvironmentRpcPayload.ApplySkills> captor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.ApplySkills.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), captor.capture());
        return captor.getAllValues();
    }

    @Test
    void launchAgent_docCarryingCurrentCanvasMarker_skipsSkeletonAndAppliesSkillsOnly() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(skillProvisioningService.provisionSkills(any())).thenReturn(List.of());
        stubCanvasProbe(ActiveTaskPrompt.taskMarker(ActiveTaskPrompt.canvasHash("# Canvas\nDo stuff")));
        stubLaunchModel(execution);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.ApplySkills.class)))
                .thenReturn(new EnvironmentConnectorResult.ApplySkills(ApplySkillsStatus.APPLIED, null));
        lenient()
                .when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.LaunchAcpAgent.class)))
                .thenReturn(new EnvironmentConnectorResult.LaunchAcpAgent(
                        LaunchStatus.LAUNCHED, "session-1", "opencode", "1.0.0", null));

        service.launchAgent(execution);

        // While the probe matches the current canvas marker no skeleton write may happen at
        // all, so flagging the temp write path by name pins the regression of an
        // unconditional rewrite (chunk commands would mention it).
        assertThat(executedCommands().stream().noneMatch(command -> command.contains(".ACTIVE_TASK.tmp")))
                .as("an existing ACTIVE_TASK.md with the current canvas marker must not be rewritten")
                .isTrue();
        List<EnvironmentRpcPayload.ApplySkills> applies = capturedApplySkills();
        assertThat(applies).hasSize(1);
        assertThat(applies.getFirst().executionId()).isEqualTo(EXECUTION_ID.toString());
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
    }

    @Test
    void launchAgent_missingDoc_writesSkeletonThenAppliesSkills() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(skillProvisioningService.provisionSkills(any())).thenReturn(List.of());
        stubSandboxExec(1);
        stubLaunchModel(execution);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.ApplySkills.class)))
                .thenReturn(new EnvironmentConnectorResult.ApplySkills(ApplySkillsStatus.APPLIED, null));
        lenient()
                .when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.LaunchAcpAgent.class)))
                .thenReturn(new EnvironmentConnectorResult.LaunchAcpAgent(
                        LaunchStatus.LAUNCHED, "session-1", "opencode", "1.0.0", null));

        service.launchAgent(execution);

        List<String> commands = executedCommands();
        String document = decodeSkeleton(commands);
        assertThat(document).contains("## Guidance updates (newest last)");
        assertThat(document).contains(ActiveTaskPrompt.SKILLS_START_MARKER);
        assertThat(document).contains(ActiveTaskPrompt.SKILLS_END_MARKER);
        assertThat(document).doesNotContain("| Skill Name | Path | When to Use |");
        List<EnvironmentRpcPayload.ApplySkills> applies = capturedApplySkills();
        assertThat(applies).hasSize(1);
        assertThat(applies.getFirst().method()).isEqualTo("env.apply_skills");
    }

    @Test
    void launchAgent_staleCanvasOnReusedEnvironment_rewritesSkeletonFirst() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(skillProvisioningService.provisionSkills(any())).thenReturn(List.of());
        stubCanvasProbe(ActiveTaskPrompt.taskMarker(ActiveTaskPrompt.canvasHash("previous canvas")));
        stubLaunchModel(execution);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.ApplySkills.class)))
                .thenReturn(new EnvironmentConnectorResult.ApplySkills(ApplySkillsStatus.APPLIED, null));
        lenient()
                .when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.LaunchAcpAgent.class)))
                .thenReturn(new EnvironmentConnectorResult.LaunchAcpAgent(
                        LaunchStatus.LAUNCHED, "session-1", "opencode", "1.0.0", null));

        service.launchAgent(execution);

        String document = decodeSkeleton(executedCommands());
        assertThat(document).contains(ActiveTaskPrompt.taskMarker(ActiveTaskPrompt.canvasHash("# Canvas\nDo stuff")));
        assertThat(capturedApplySkills()).hasSize(1);
    }

    @Test
    void launchAgent_probeCommandFails_treatsDocAsMissingAndWritesSkeleton() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(skillProvisioningService.provisionSkills(any())).thenReturn(List.of());
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Exec.class)))
                .thenAnswer(invocation -> {
                    String command = ((EnvironmentRpcPayload.Exec) invocation.getArgument(1)).command();
                    if (command.startsWith(PROBE_PREFIX)) {
                        return new EnvironmentConnectorResult.Exec(ExecStatus.FAILED, 1, "cannot stat");
                    }
                    return new EnvironmentConnectorResult.Exec(ExecStatus.COMPLETED, 0, "");
                });
        stubLaunchModel(execution);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.ApplySkills.class)))
                .thenReturn(new EnvironmentConnectorResult.ApplySkills(ApplySkillsStatus.APPLIED, null));
        lenient()
                .when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.LaunchAcpAgent.class)))
                .thenReturn(new EnvironmentConnectorResult.LaunchAcpAgent(
                        LaunchStatus.LAUNCHED, "session-1", "opencode", "1.0.0", null));

        service.launchAgent(execution);

        assertThat(decodeSkeleton(executedCommands())).contains("> Source of truth");
        verify(environmentRpcClient, atLeastOnce())
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.ApplySkills.class));
    }

    @Test
    void launchAgent_applySkillsRejected_failsLaunch() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(skillProvisioningService.provisionSkills(any())).thenReturn(List.of());
        stubSandboxExec(0);
        stubLaunchModel(execution);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.ApplySkills.class)))
                .thenReturn(new EnvironmentConnectorResult.ApplySkills(ApplySkillsStatus.FAILED, "missing markers"));

        assertThatThrownBy(() -> service.launchAgent(execution))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to apply skills table");
        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.LaunchAcpAgent.class));
    }

    @Test
    void launchAgent_applySkillsRpcReturnsNoResult_failsLaunch() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(skillProvisioningService.provisionSkills(any())).thenReturn(List.of());
        stubSandboxExec(0);
        stubLaunchModel(execution);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.ApplySkills.class)))
                .thenReturn(null);

        assertThatThrownBy(() -> service.launchAgent(execution))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to apply skills table");
    }

    @Test
    void buildApplySkillsPayload_rendersTheResolvedCatalog() {
        List<SkillDefinition> skills = List.of(new SkillDefinition(
                "team-skill", "Team skill description", Path.of("skills/teams/x/team-skill.tar.gz"), SkillSource.TEAM));

        var payload = ActiveTaskPrompt.buildApplySkillsPayload("exec-1", skills, sandboxProperties.getSkillsDir());

        assertThat(payload.method()).isEqualTo("env.apply_skills");
        assertThat(payload.skills()).hasSize(1);
        assertThat(payload.skills().getFirst().name()).isEqualTo("team-skill");
        assertThat(payload.skills().getFirst().description()).isEqualTo("Team skill description");
        assertThat(payload.skills().getFirst().relativeDocsPath())
                .isEqualTo(sandboxProperties.getSkillsDir() + "/team-skill/SKILL.md");
        assertThat(ActiveTaskPrompt.buildApplySkillsPayload("exec-1", List.of(), "dir")
                        .skills())
                .isEmpty();
        assertThat(new EnvironmentRpcPayload.Steer("p", "exec-1").resultType())
                .isEqualTo(EnvironmentConnectorResult.Steer.class);
    }

    private SandboxExecution createTestExecution() {
        Team team = new Team();
        team.setId(TEAM_ID);

        ChatEntity chat = new ChatEntity();
        chat.setId(UUID.randomUUID());
        chat.setTeam(team);

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(ENVIRONMENT_ID);
        environment.setStatus(EnvironmentStatus.CONNECTED);

        ModelProvider provider = new ModelProvider("Test Provider", ProviderType.OPENAI, "sk-key", null);
        provider.setId(UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"));
        provider.setTeam(team);
        provider.setModels(
                List.of(new ProviderModel("gpt-4o", ModelKind.CHAT), new ProviderModel("gpt-4o-mini", ModelKind.CHAT)));

        SandboxExecution execution = new SandboxExecution();
        execution.setId(EXECUTION_ID);
        execution.setChat(chat);
        execution.setEnvironment(environment);
        execution.setHarness(AgentHarness.valueOf("OPENHANDS"));
        execution.setModelProvider(provider);
        execution.setModelName("gpt-4o");

        CanvasEntity canvas = new CanvasEntity();
        canvas.setId(1L);
        canvas.setContent("# Canvas\nDo stuff");
        execution.setCanvas(canvas);
        lenient().when(canvasRepository.findById(any())).thenAnswer(invocation -> Optional.of(canvas));
        return execution;
    }

    private static String decodeSkeleton(List<String> commands) {
        StringBuilder encoded = new StringBuilder();
        for (String command : commands) {
            if (!command.contains("base64 -d") || !command.contains("ACTIVE_TASK")) {
                continue;
            }
            int start = command.indexOf("echo '") + "echo '".length();
            int end = command.indexOf("' | base64 -d");
            encoded.append(command, start, end);
        }
        return new String(Base64.getDecoder().decode(encoded.toString()), StandardCharsets.UTF_8);
    }
}
