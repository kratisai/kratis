package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.kratisai.controlplane.config.InstanceProperties;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.EnvironmentProvider;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.ExecutionProviderType;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class LocalDockerSandboxProviderTest {

    private static final String SIDECAR_LOG_LOC = new SandboxProperties().getSidecarLog();

    private ProcessExecutor mockProcessExecutor;
    private LocalDockerSandboxProvider provider;

    private static LocalDockerSandboxProvider sandboxProvider(
            ProcessExecutor processExecutor,
            String connectUrl,
            String registryMirror,
            String runnerImage,
            boolean debug) {
        InstanceProperties instanceProperties = new InstanceProperties();
        instanceProperties.setId("unit-test-instance");
        SandboxProperties sandboxProperties = new SandboxProperties();
        sandboxProperties.getDocker().setConnectUrl(connectUrl);
        sandboxProperties.getDocker().setRegistryMirror(registryMirror);
        sandboxProperties.getDocker().setRunnerImage(runnerImage);
        sandboxProperties.getDocker().setDebug(debug);
        return new LocalDockerSandboxProvider(processExecutor, sandboxProperties, instanceProperties);
    }

    private static ExecutionEnvironment newEnvironment(UUID envId) {
        ExecutionEnvironment env = new ExecutionEnvironment();
        env.setId(envId);
        return env;
    }

    // Subnet allocation depends on whether the daemon is nested; pin the candidate so the
    // expectations are identical on both a developer host and inside a sandbox.
    private LocalDockerSandboxProvider providerWithControlPlaneAddress(String address) {
        LocalDockerSandboxProvider spied = spy(provider);
        doReturn(address).when(spied).hostInternalAddressCandidate();
        return spied;
    }

    @BeforeEach
    void setUp() {
        mockProcessExecutor = mock(ProcessExecutor.class);
        provider = sandboxProvider(
                mockProcessExecutor,
                "ws://localhost:8080/ws",
                "http://host.docker.internal:5001",
                "kratis-runner-base:latest",
                false);
    }

    private void stubAllCommandsSucceed() throws Exception {
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenAnswer(invocation -> defaultMockResult(invocation.getArgument(0)));
    }

    private final java.util.Set<String> removedInTest =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private ProcessExecutor.ProcessResult defaultMockResult(List<String> cmd) {
        if (cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm")) {
            removedInTest.add(cmd.getLast());
            return new ProcessExecutor.ProcessResult(0, "".getBytes());
        }
        if (cmd.size() >= 4
                && cmd.get(0).equals("docker")
                && cmd.get(1).equals("network")
                && cmd.get(2).equals("rm")) {
            removedInTest.add(cmd.get(3));
            return new ProcessExecutor.ProcessResult(0, "".getBytes());
        }
        if (cmd.stream().anyMatch(arg -> arg.contains("index .Config.Labels") || arg.contains("index .Labels"))) {
            // After an `rm` the label lookup fails, so ownership checks report "not ours".
            return removedInTest.contains(cmd.getLast())
                    ? new ProcessExecutor.ProcessResult(1, "".getBytes())
                    : new ProcessExecutor.ProcessResult(0, "unit-test-instance\n".getBytes());
        }
        if (cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")) {
            // After an `rm`, the resource is gone; before, it exists.
            return removedInTest.contains(cmd.get(3))
                    ? new ProcessExecutor.ProcessResult(1, "".getBytes())
                    : new ProcessExecutor.ProcessResult(0, "mock-id\n".getBytes());
        }
        if (cmd.size() >= 6
                && cmd.get(0).equals("docker")
                && cmd.get(1).equals("network")
                && cmd.get(2).equals("inspect")) {
            return removedInTest.contains(cmd.getLast())
                    ? new ProcessExecutor.ProcessResult(1, "".getBytes())
                    : defaultMockResult(List.of(
                            "docker",
                            "network",
                            "inspect",
                            "--format",
                            "{{index .Labels \"kratis.instance.id\"}}",
                            "x"));
        }
        return new ProcessExecutor.ProcessResult(0, "".getBytes());
    }

    @org.junit.jupiter.api.BeforeEach
    void clearRemovedInTest() {
        removedInTest.clear();
    }

    private void verifyRunnerRemoved(UUID envId) throws Exception {
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "kratis-sandbox-" + envId)), any(), any());
    }

    @Test
    void testGetProviderType() {
        assertThat(provider.getProviderType()).isEqualTo(ExecutionProviderType.DOCKER);
    }

    @Test
    void testSpawnSandboxRejectsEnvironmentWithoutId() {
        ExecutionEnvironment env = new ExecutionEnvironment();

        assertThatThrownBy(() -> provider.spawnSandbox(env))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Environment id is required");

        verifyNoInteractions(mockProcessExecutor);
    }

    @Test
    void testSpawnSandboxAndInitializeWorkspaceSuccessDefaultImage() throws Exception {
        UUID envId = UUID.randomUUID();
        ExecutionEnvironment env = newEnvironment(envId);
        env.setProvider(null);

        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes()));

        provider.spawnSandbox(env);
        provider.initializeWorkspace(envId, "test-token");

        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("network")
                                && cmd.contains("create")
                                && cmd.contains("kratis.role=network")
                                && cmd.contains("kratis.instance.id=unit-test-instance")),
                        any(),
                        any());

        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("docker:dind-rootless")
                                && cmd.contains("kratis.role=dind")
                                && cmd.contains("--security-opt")
                                && cmd.contains("seccomp=unconfined")
                                && cmd.contains("systempaths=unconfined")
                                && cmd.contains("--device")
                                && cmd.contains("/dev/net/tun")
                                && cmd.contains("dockerd-entrypoint.sh")),
                        any(),
                        any());

        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("kratis-runner-base:latest")
                                && cmd.contains("--init")
                                && cmd.contains("sleep")
                                && cmd.contains("infinity")
                                && cmd.contains("kratis.instance.id=unit-test-instance")
                                && cmd.contains("kratis.role=runner")
                                && cmd.stream().anyMatch(arg -> arg.startsWith("DOCKER_HOST=tcp://kratis-dind-"))
                                && cmd.stream()
                                        .anyMatch(arg -> arg.startsWith("TESTCONTAINERS_HOST_OVERRIDE=kratis-dind-"))
                                && cmd.contains("TESTCONTAINERS_RYUK_DISABLED=true")
                                && cmd.contains("TESTCONTAINERS_REUSE_ENABLE=true")
                                && cmd.contains("KRATIS_ENVIRONMENT_ID=" + envId)
                                && cmd.stream().noneMatch(arg -> arg.equals("kratis.managed=true"))),
                        any(),
                        any());

        // The runner is addressed by its deterministic name; the connector is started
        // with the token passed in as a parameter, and the protocol no longer carries a container id.
        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("exec")
                                && cmd.contains("--token")
                                && cmd.contains("test-token")
                                && cmd.contains("--server-url")
                                && cmd.contains("ws://localhost:8080/ws")
                                && cmd.contains("--mode=sidecar")
                                && cmd.stream().noneMatch(arg -> arg.equals("--container-id"))),
                        any(),
                        any());
    }

    @Test
    void testSpawnSandboxAllocatesSubnetAroundNetworksAlreadyOnTheDaemon() throws Exception {
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (isNetworkIdListing(cmd)) {
                return result(0, "net-a net-b");
            }
            if (isSubnetInspection(cmd)) {
                return result(0, "10.210.0.0/24 10.210.1.0/24 10.210.2.128/25 172.18.0.0/16\n");
            }
            return defaultMockResult(cmd);
        });
        LocalDockerSandboxProvider pinned = providerWithControlPlaneAddress(null);

        pinned.spawnSandbox(newEnvironment(UUID.randomUUID()));

        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd ->
                                cmd.contains("create") && cmd.contains("network") && cmd.contains("10.210.2.0/28")),
                        any(),
                        any());
    }

    @Test
    void testSpawnSandboxRetriesWhenTheSubnetIsClaimedConcurrently() throws Exception {
        AtomicInteger creates = new AtomicInteger();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (isNetworkIdListing(cmd) || isSubnetInspection(cmd)) {
                return result(0, "");
            }
            if (cmd.contains("create") && cmd.contains("network")) {
                return creates.getAndIncrement() == 0
                        ? result(
                                1,
                                "Error response from daemon: invalid pool request:"
                                        + " Pool overlaps with other one on this address space")
                        : result(0, "network-id");
            }
            return defaultMockResult(cmd);
        });
        LocalDockerSandboxProvider pinned = providerWithControlPlaneAddress(null);

        pinned.spawnSandbox(newEnvironment(UUID.randomUUID()));

        assertThat(creates).hasValue(2);
        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd ->
                                cmd.contains("create") && cmd.contains("network") && cmd.contains("10.210.0.0/28")),
                        any(),
                        any());
        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd ->
                                cmd.contains("create") && cmd.contains("network") && cmd.contains("10.210.0.16/28")),
                        any(),
                        any());
    }

    @Test
    void testSpawnSandboxFailsWhenTheSandboxSubnetPoolIsExhausted() throws Exception {
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (isNetworkIdListing(cmd)) {
                return result(0, "net-a");
            }
            if (isSubnetInspection(cmd)) {
                return result(0, "10.210.0.0/16\n");
            }
            return defaultMockResult(cmd);
        });
        LocalDockerSandboxProvider pinned = providerWithControlPlaneAddress(null);

        assertThatThrownBy(() -> pinned.spawnSandbox(newEnvironment(UUID.randomUUID())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No free /28");

        verify(mockProcessExecutor, never())
                .execute(argThat(cmd -> cmd.contains("create") && cmd.contains("network")), any(), any());
    }

    @Test
    void testSpawnSandboxSkipsTheSubnetThatContainsTheControlPlaneAddress() throws Exception {
        // No networks are on the daemon; the first free /28 is 10.210.0.0/28, which would
        // swallow the pinned control plane address 10.210.0.3 as an unowned on-link address.
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenAnswer(invocation -> defaultMockResult(invocation.getArgument(0)));
        LocalDockerSandboxProvider pinned = providerWithControlPlaneAddress("10.210.0.3");

        pinned.spawnSandbox(newEnvironment(UUID.randomUUID()));

        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd ->
                                cmd.contains("create") && cmd.contains("network") && cmd.contains("10.210.0.16/28")),
                        any(),
                        any());
        verify(mockProcessExecutor, never())
                .execute(argThat(cmd -> cmd.contains("network") && cmd.contains("10.210.0.0/28")), any(), any());
    }

    @Test
    void testSpawnSandboxSkipsTheReservedSubnetForEveryAttemptedAddressFamily() throws Exception {
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (isNetworkIdListing(cmd)) {
                return result(0, "net-a net-b net-c");
            }
            if (isSubnetInspection(cmd)) {
                return result(0, "10.210.0.0/24 10.210.1.0/24 fd00::/64\n");
            }
            return defaultMockResult(cmd);
        });
        LocalDockerSandboxProvider pinned = providerWithControlPlaneAddress("10.210.2.5");

        pinned.spawnSandbox(newEnvironment(UUID.randomUUID()));

        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd ->
                                cmd.contains("create") && cmd.contains("network") && cmd.contains("10.210.2.16/28")),
                        any(),
                        any());
        verify(mockProcessExecutor, never())
                .execute(argThat(cmd -> cmd.contains("network") && cmd.contains("10.210.2.0/28")), any(), any());
    }

    @Test
    void testSpawnSandboxToleratesNetworkDeletedBetweenListAndInspect() throws Exception {
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (isNetworkIdListing(cmd)) {
                return result(0, "net-live net-gone");
            }
            if (isSubnetInspection(cmd)) {
                if (cmd.size() > 6) {
                    return result(1, "Error response from daemon: network net-gone not found");
                }
                if (cmd.contains("net-live")) {
                    return result(0, "10.210.0.0/24\n");
                }
                return result(1, "Error response from daemon: network net-gone not found");
            }
            return defaultMockResult(cmd);
        });
        LocalDockerSandboxProvider pinned = providerWithControlPlaneAddress(null);

        pinned.spawnSandbox(newEnvironment(UUID.randomUUID()));

        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd ->
                                cmd.contains("create") && cmd.contains("network") && cmd.contains("10.210.1.0/28")),
                        any(),
                        any());
    }

    @Test
    void testSandboxSubnetPoolCoversFourThousandNinetySixSlots() {
        assertThat(LocalDockerSandboxProvider.sandboxSubnetForIndex(0)).isEqualTo("10.210.0.0/28");
        assertThat(LocalDockerSandboxProvider.sandboxSubnetForIndex(1)).isEqualTo("10.210.0.16/28");
        assertThat(LocalDockerSandboxProvider.sandboxSubnetForIndex(15)).isEqualTo("10.210.0.240/28");
        assertThat(LocalDockerSandboxProvider.sandboxSubnetForIndex(16)).isEqualTo("10.210.1.0/28");
        assertThat(LocalDockerSandboxProvider.sandboxSubnetForIndex(4095)).isEqualTo("10.210.255.240/28");
        assertThatThrownBy(() -> LocalDockerSandboxProvider.sandboxSubnetForIndex(4096))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testIpv4RangeParsesCidrsAndIgnoresOtherAddressFamilies() {
        assertThat(LocalDockerSandboxProvider.ipv4Range("10.210.3.0/24")).containsExactly(0x0AD20300L, 0x0AD203FFL);
        assertThat(LocalDockerSandboxProvider.ipv4Range("10.210.0.0/16")).containsExactly(0x0AD20000L, 0x0AD2FFFFL);
        assertThat(LocalDockerSandboxProvider.ipv4Range("fd00::/64")).isNull();
        assertThat(LocalDockerSandboxProvider.ipv4Range("10.210.3.0")).isNull();
        assertThat(LocalDockerSandboxProvider.ipv4Range("10.210.3.0/33")).isNull();
        assertThat(LocalDockerSandboxProvider.ipv4Range("10.210.3.0/not-a-prefix"))
                .isNull();
    }

    private static ProcessExecutor.ProcessResult result(int exitCode, String output) {
        return new ProcessExecutor.ProcessResult(exitCode, output.getBytes());
    }

    private static boolean isNetworkIdListing(List<String> cmd) {
        return cmd.size() == 5
                && cmd.get(0).equals("docker")
                && cmd.get(1).equals("network")
                && cmd.get(2).equals("ls");
    }

    private static boolean isSubnetInspection(List<String> cmd) {
        return cmd.size() >= 6
                && cmd.get(0).equals("docker")
                && cmd.get(1).equals("network")
                && cmd.get(2).equals("inspect")
                && cmd.get(4).equals("{{range .IPAM.Config}}{{.Subnet}} {{end}}");
    }

    @Test
    void testSpawnSandboxUsesConfiguredRunnerImage() throws Exception {
        LocalDockerSandboxProvider customImageProvider = sandboxProvider(
                mockProcessExecutor,
                "ws://localhost:8080/ws",
                "http://host.docker.internal:5001",
                "ghcr.io/kratisai/kratis-runner-base:latest",
                false);

        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes()));

        customImageProvider.spawnSandbox(env);

        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("ghcr.io/kratisai/kratis-runner-base:latest")
                                && cmd.contains("kratis.role=runner")),
                        any(),
                        any());
    }

    @Test
    void testInitializeWorkspaceAppendsDebugFlagWhenEnabled() throws Exception {
        LocalDockerSandboxProvider debugProvider = sandboxProvider(
                mockProcessExecutor,
                "ws://localhost:8080/ws",
                "http://host.docker.internal:5001",
                "kratis-runner-base:latest",
                true);

        stubAllCommandsSucceed();

        debugProvider.initializeWorkspace(UUID.randomUUID(), "test-token");

        verify(mockProcessExecutor, atLeastOnce())
                .execute(argThat(cmd -> cmd.contains("--mode=sidecar") && cmd.contains("--debug")), any(), any());
    }

    @Test
    void testInitializeWorkspaceOmitsDebugFlagByDefault() throws Exception {
        stubAllCommandsSucceed();

        provider.initializeWorkspace(UUID.randomUUID(), "test-token");

        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("--mode=sidecar")
                                && cmd.stream().noneMatch(arg -> arg.equals("--debug"))
                                && cmd.stream().noneMatch(arg -> arg.equals("--prompt-quiet-period"))),
                        any(),
                        any());
    }

    @Test
    void testInitializeWorkspaceForwardsCustomPromptQuietPeriod() throws Exception {
        stubAllCommandsSucceed();
        InstanceProperties instanceProperties = new InstanceProperties();
        instanceProperties.setId("unit-test-instance");
        SandboxProperties sandboxProperties = new SandboxProperties();
        sandboxProperties.getDocker().setPromptQuietPeriod(Duration.ofSeconds(1));
        LocalDockerSandboxProvider customProvider =
                new LocalDockerSandboxProvider(mockProcessExecutor, sandboxProperties, instanceProperties);

        customProvider.initializeWorkspace(UUID.randomUUID(), "test-token");

        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("--mode=sidecar")
                                && cmd.contains("--prompt-quiet-period")
                                && cmd.contains("1000ms")),
                        any(),
                        any());
    }

    @Test
    void testSpawnSandboxAddsOnlyPackageManagementCapabilities() throws Exception {
        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes()));

        provider.spawnSandbox(env);

        // Every capability is dropped except the minimum required for package
        // management through sudo (apt-get/dpkg). The connector still runs as the
        // non-root user 1000, so ownership of sandbox directories is established
        // once, at image build time, never at container runtime.
        List<String> expected = List.of(
                "--cap-add=CHOWN",
                "--cap-add=DAC_OVERRIDE",
                "--cap-add=FOWNER",
                "--cap-add=FSETID",
                "--cap-add=KILL",
                "--cap-add=SETGID",
                "--cap-add=SETUID",
                "--cap-add=AUDIT_WRITE");
        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("--cap-drop=ALL")
                                && cmd.contains("--user=1000")
                                && cmd.containsAll(expected)
                                && cmd.stream()
                                        .noneMatch(arg -> arg.startsWith("--cap-add=") && !expected.contains(arg))),
                        any(),
                        any());
    }

    @Test
    void testSpawnSandboxNeverGrantsDockerEscapePaths() throws Exception {
        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes()));

        provider.spawnSandbox(env);

        // The docker escape boundaries must stay intact even though sudo grants
        // root-in-container: the host docker socket is never mounted, the sandbox
        // is never privileged, and the escape-relevant capabilities stay dropped.
        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("docker")
                                && cmd.contains("run")
                                && cmd.stream().noneMatch(arg -> arg.contains("docker.sock"))
                                && cmd.stream().noneMatch(arg -> arg.equals("--privileged"))
                                && cmd.stream().noneMatch(arg -> arg.equals("--cap-add=SYS_ADMIN"))
                                && cmd.stream().noneMatch(arg -> arg.equals("--cap-add=SYS_PTRACE"))
                                && cmd.stream().noneMatch(arg -> arg.equals("--cap-add=NET_ADMIN"))
                                && cmd.stream().noneMatch(arg -> arg.equals("--cap-add=NET_RAW"))),
                        any(),
                        any());
    }

    @Test
    void testSpawnDindSiblingUnmasksProcWithoutPrivilegeOrExtraCapabilities() throws Exception {
        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes()));

        provider.spawnSandbox(env);

        // systempaths=unconfined must stay the only relaxation. --cap-drop=ALL is asserted absent
        // because rootlesskit's setuid newuidmap needs SETUID/SETGID left in the bounding set.
        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd -> cmd.contains("docker:dind-rootless")
                                && cmd.contains("systempaths=unconfined")
                                && cmd.stream().anyMatch(arg -> arg.startsWith("--host-gateway-ip="))
                                && cmd.stream().noneMatch(arg -> arg.equals("--privileged"))
                                && cmd.stream().noneMatch(arg -> arg.startsWith("--cap-add="))
                                && cmd.stream().noneMatch(arg -> arg.equals("--cap-drop=ALL"))
                                && cmd.stream().noneMatch(arg -> arg.contains("docker.sock"))),
                        any(),
                        any());
    }

    @Test
    void testSpawnDindSiblingSkipsHostGatewayIpWhenNetworkGatewayIsUnknown() throws Exception {
        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (isNetworkIdListing(cmd)) {
                return result(0, "");
            }
            if (isSubnetInspection(cmd)) {
                return result(0, "");
            }
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("network") && cmd.contains("inspect")) {
                // An unreadable gateway must not fail provisioning
                return new ProcessExecutor.ProcessResult(1, new byte[0]);
            }
            return new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes());
        });

        provider.spawnSandbox(env);

        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd -> cmd.contains("docker:dind-rootless")
                                && cmd.stream().noneMatch(arg -> arg.startsWith("--host-gateway-ip="))),
                        any(),
                        any());
    }

    @Test
    void isReachable_reflectsTcpConnectivity() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            assertThat(LocalDockerSandboxProvider.isReachable("127.0.0.1", server.getLocalPort()))
                    .isTrue();
        }
        assertThat(LocalDockerSandboxProvider.isReachable("127.0.0.1", 1)).isFalse();
    }

    @Test
    void testInitializeWorkspaceNeverExecutesAsRoot() throws Exception {
        stubAllCommandsSucceed();

        provider.initializeWorkspace(UUID.randomUUID(), "test-token");

        // No command should ever run as root (`-u 0`) inside the sandbox: ownership of
        // /kratis/* is established once, at image build time, and never fixed up (or
        // fixable) at container runtime.
        verify(mockProcessExecutor, never())
                .execute(argThat(cmd -> cmd.contains("-u") && cmd.contains("0")), any(), any());
        // Nor should chown/chmod ever be attempted inside the container.
        verify(mockProcessExecutor, never())
                .execute(argThat(cmd -> cmd.contains("chown") || cmd.contains("chmod")), any(), any());
    }

    @Test
    void testInitializeWorkspaceNeverTrustsAllDirectoriesForGit() throws Exception {
        stubAllCommandsSucceed();

        provider.initializeWorkspace(UUID.randomUUID(), "test-token");

        verify(mockProcessExecutor, never())
                .execute(argThat(cmd -> cmd.contains("git") && cmd.contains("safe.directory")), any(), any());
    }

    @Test
    void testInitializeWorkspaceFailsFastWhenSandboxImageContractViolated() throws Exception {
        UUID envId = UUID.randomUUID();

        // Simulate a non-conformant sandbox image: /kratis/workspace was never
        // pre-created/chowned to the sandbox user at image build time, so the
        // writability check fails (the control plane never fixes ownership at
        // runtime, regardless of the package-management capabilities granted).
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("test -d '/kratis/workspace' && test -w '/kratis/workspace'")) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            return defaultMockResult(cmd);
        });

        assertThatThrownBy(() -> provider.initializeWorkspace(envId, "test-token"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Sandbox image contract violation")
                .hasMessageContaining("/kratis/workspace")
                .hasMessageContaining("IMAGE BUILD TIME");

        // Must fail fast on the very first directory check, before ever attempting to
        // inject the connector binary via `docker cp` (the diagnostic log extraction
        // inside the failure path is not the connector injection).
        verify(mockProcessExecutor, never())
                .execute(
                        argThat(cmd -> cmd.contains("cp") && cmd.contains("/usr/local/bin/kratis-connector")),
                        any(),
                        any());
    }

    @Test
    void testSpawnSandboxSuccessCustomImage() throws Exception {
        EnvironmentProvider envProvider = new EnvironmentProvider();
        envProvider.setDockerImage("custom-image:v1");

        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());
        env.setProvider(envProvider);

        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes()));

        provider.spawnSandbox(env);

        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd ->
                                cmd.contains("custom-image:v1") && cmd.contains("sleep") && cmd.contains("infinity")),
                        any(),
                        any());
    }

    @Test
    void testSpawnSandboxFailureExitCode() throws Exception {
        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (isNetworkIdListing(cmd) || isSubnetInspection(cmd)) {
                return result(0, "");
            }
            return result(1, "error message");
        });

        assertThatThrownBy(() -> provider.spawnSandbox(env))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed to spawn docker sandbox: error message");
    }

    @Test
    void testSpawnSandboxFailureException() throws Exception {
        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (isNetworkIdListing(cmd) || isSubnetInspection(cmd)) {
                return result(0, "");
            }
            throw new IOException("Simulated IO error");
        });

        assertThatThrownBy(() -> provider.spawnSandbox(env))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed to spawn docker sandbox: Simulated IO error");
    }

    @Test
    void testTerminateSandboxSuccessRemovesDeterministicResources() throws Exception {
        UUID envId = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "runner-container-id\n".getBytes());
            }
            return defaultMockResult(cmd);
        });

        provider.terminateSandbox(envId);

        InOrder inOrder = inOrder(mockProcessExecutor);
        inOrder.verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "runner-container-id")), any(), any());
        verifyRunnerRemoved(envId);
        inOrder.verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "kratis-dind-" + envId)), any(), any());
        inOrder.verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "network", "rm", "kratis-net-" + envId)), any(), any());

        // Teardown is pure resource removal: log capture is a separate, explicit call.
        verify(mockProcessExecutor, never()).execute(argThat(cmd -> cmd.contains("cp")), any(), any());
    }

    @Test
    void testTerminateSandboxNeverTouchesForeignInstanceResources() throws Exception {
        UUID envId = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("ps")) {
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if (cmd.stream().anyMatch(arg -> arg.contains("index .Config.Labels") || arg.contains("index .Labels"))) {
                return new ProcessExecutor.ProcessResult(0, "other-instance\n".getBytes());
            }
            if (cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            return new ProcessExecutor.ProcessResult(0, "".getBytes());
        });

        provider.terminateSandbox(envId);

        verify(mockProcessExecutor, never())
                .execute(eq(List.of("docker", "rm", "-f", "-v", "kratis-sandbox-" + envId)), any(), any());
        verify(mockProcessExecutor, never())
                .execute(eq(List.of("docker", "rm", "-f", "-v", "kratis-dind-" + envId)), any(), any());
        verify(mockProcessExecutor, never())
                .execute(eq(List.of("docker", "network", "rm", "kratis-net-" + envId)), any(), any());
    }

    @Test
    void testTerminateSandboxFallsBackToDeterministicRunnerName() throws Exception {
        UUID envId = UUID.randomUUID();
        stubAllCommandsSucceed();

        provider.terminateSandbox(envId);

        verifyRunnerRemoved(envId);
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "kratis-dind-" + envId)), any(), any());
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "network", "rm", "kratis-net-" + envId)), any(), any());
    }

    @Test
    void testTerminateSandboxRemovesResourcesWhenLabelLookupThrows() throws Exception {
        UUID envId = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("ps")) {
                throw new IOException("Simulated IO error");
            }
            return defaultMockResult(cmd);
        });

        // Should handle the exception gracefully without throwing
        provider.terminateSandbox(envId);

        verifyRunnerRemoved(envId);
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "network", "rm", "kratis-net-" + envId)), any(), any());
    }

    @Test
    void testTerminateSandboxWithLabelInspection() throws Exception {
        UUID envId = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("ps")) {
                // After the rm, the label is gone too.
                return removedInTest.contains("custom-runner-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "custom-runner-id\n".getBytes());
            }
            if (cmd.size() == 4
                    && cmd.get(0).equals("docker")
                    && cmd.get(1).equals("inspect")
                    && (cmd.get(3).startsWith("kratis-sandbox-") || cmd.get(3).startsWith("kratis-dind-"))) {
                // Only the label-discovered runner exists in this test; deterministic names do not.
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.size() >= 6
                    && cmd.get(0).equals("docker")
                    && cmd.get(1).equals("network")
                    && cmd.get(2).equals("inspect")) {
                return new ProcessExecutor.ProcessResult(0, "unit-test-instance\n".getBytes());
            }
            return defaultMockResult(cmd);
        });

        provider.terminateSandbox(envId);

        // The runner is addressed by its label-discovered id; the sibling/network names
        // are always derived from the environment id.
        verify(mockProcessExecutor).execute(eq(List.of("docker", "rm", "-f", "-v", "custom-runner-id")), any(), any());
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "kratis-dind-" + envId)), any(), any());
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "network", "rm", "kratis-net-" + envId)), any(), any());
    }

    @Test
    void testCaptureSidecarLogsCopiesLogFromResolvedRunner() throws Exception {
        UUID envId = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "runner-container-id\n".getBytes());
            }
            if (cmd.size() > 1 && cmd.get(1).equals("cp")) {
                Files.writeString(Path.of(cmd.get(3)), "sidecar log line 1\nsidecar log line 2\n");
                return defaultMockResult(cmd);
            }
            return defaultMockResult(cmd);
        });

        provider.captureSidecarLogs(envId);

        verify(mockProcessExecutor, times(1))
                .execute(
                        argThat(cmd ->
                                cmd.get(1).equals("cp") && cmd.get(2).equals("runner-container-id:" + SIDECAR_LOG_LOC)),
                        any(),
                        any());
    }

    @Test
    void testCaptureSidecarLogsFallsBackToDeterministicRunnerName() throws Exception {
        UUID envId = UUID.randomUUID();
        stubAllCommandsSucceed();

        provider.captureSidecarLogs(envId);

        verify(mockProcessExecutor, times(1))
                .execute(
                        argThat(cmd -> cmd.get(1).equals("cp")
                                && cmd.get(2).equals("kratis-sandbox-" + envId + ":" + SIDECAR_LOG_LOC)),
                        any(),
                        any());
    }

    @Test
    void testCaptureSidecarLogsDoesNothingWhenNoRunnerExists() throws Exception {
        UUID envId = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(1, "".getBytes()));

        provider.captureSidecarLogs(envId);

        verify(mockProcessExecutor, never()).execute(argThat(cmd -> cmd.contains("cp")), any(), any());
    }

    @Test
    void testListActiveEnvIdsSuccessAndSkipsUnparseableLabels() throws Exception {
        UUID envA = UUID.randomUUID();
        UUID envB = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, (envA + "\nnot-a-uuid\n" + envB + "\n").getBytes()));

        Set<UUID> activeIds = provider.listActiveEnvIds();
        assertThat(activeIds).containsExactlyInAnyOrder(envA, envB);

        // The provider must only ever see runner containers owned by this instance.
        verify(mockProcessExecutor)
                .execute(
                        eq(List.of(
                                "docker",
                                "ps",
                                "-a",
                                "--filter",
                                "label=kratis.instance.id=unit-test-instance",
                                "--filter",
                                "label=kratis.role=runner",
                                "--format",
                                "{{.Label \"kratis.sandbox.id\"}}")),
                        any(),
                        any());
    }

    @Test
    void testListActiveEnvIdsEmptyOutput() throws Exception {
        stubAllCommandsSucceed();

        Set<UUID> activeIds = provider.listActiveEnvIds();
        assertThat(activeIds).isEmpty();
    }

    @Test
    void testListActiveEnvIdsFailureExitCode() throws Exception {
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(127, "command not found".getBytes()));

        assertThatThrownBy(() -> provider.listActiveEnvIds()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void testListSuspendedEnvIdsParsesEnvIdsFromTags() throws Exception {
        UUID envA = UUID.randomUUID();
        UUID envB = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(
                        0, ("kratis-snapshot-" + envA + "\nnot-a-repo\nkratis-snapshot-" + envB + "\n").getBytes()));

        Set<UUID> snapshotIds = provider.listRetainedEnvIds();
        assertThat(snapshotIds).containsExactlyInAnyOrder(envA, envB);

        verify(mockProcessExecutor)
                .execute(
                        eq(List.of(
                                "docker",
                                "images",
                                "--filter",
                                "reference=kratis-snapshot-*:latest",
                                "--format",
                                "{{.Repository}}")),
                        any(),
                        any());
    }

    @Test
    void testListSuspendedEnvIdsFailureExitCode() throws Exception {
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(1, "".getBytes()));

        assertThatThrownBy(() -> provider.listRetainedEnvIds()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void testSpawnSandboxWithCustomRegistryMirror() throws Exception {
        LocalDockerSandboxProvider customMirrorProvider = sandboxProvider(
                mockProcessExecutor,
                "ws://localhost:8080/ws",
                "http://custom-mirror:5001",
                "kratis-runner-base:latest",
                false);

        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes()));

        customMirrorProvider.spawnSandbox(env);

        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd -> cmd.contains("docker:dind-rootless")
                                && cmd.contains("--registry-mirror=http://custom-mirror:5001")),
                        any(),
                        any());
    }

    @Test
    void testIsSysctlEnabled() throws Exception {
        Path enabled = Files.createTempFile("kratis-sysctl-enabled", ".txt");
        Files.writeString(enabled, "1\n");
        Path disabled = Files.createTempFile("kratis-sysctl-disabled", ".txt");
        Files.writeString(disabled, "0\n");
        try {
            assertThat(LocalDockerSandboxProvider.isSysctlEnabled(enabled)).isTrue();
            assertThat(LocalDockerSandboxProvider.isSysctlEnabled(disabled)).isFalse();
            assertThat(LocalDockerSandboxProvider.isSysctlEnabled(Path.of("/proc/kratis-missing-sysctl")))
                    .isFalse();
        } finally {
            Files.deleteIfExists(enabled);
            Files.deleteIfExists(disabled);
        }
    }

    @Test
    void testSpawnSandboxGrantsRootlesskitApparmorProfileOnlyWhenUsernsRestricted() throws Exception {
        ExecutionEnvironment env = newEnvironment(UUID.randomUUID());

        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes()));

        provider.spawnSandbox(env);

        boolean restricted = LocalDockerSandboxProvider.apparmorRestrictsUnprivilegedUserns();
        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd -> cmd.contains("docker:dind-rootless")
                                && cmd.contains("apparmor=rootlesskit") == restricted),
                        any(),
                        any());
    }

    @Test
    void testSuspendCommitsSnapshotAndTearsDownSandbox() throws Exception {
        UUID envUuid = UUID.randomUUID();

        AtomicInteger imageLookups = new AtomicInteger();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("inspect") && cmd.stream().anyMatch(arg -> arg.contains("kratis-snapshot-"))) {
                return imageLookups.getAndIncrement() == 0
                        ? new ProcessExecutor.ProcessResult(0, "old-image-id".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "new-image-id".getBytes());
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "runner-container-id\n".getBytes());
            }
            return defaultMockResult(cmd);
        });

        assertThat(provider.suspend(envUuid)).isTrue();

        String snapshotRef = "kratis-snapshot-" + envUuid + ":latest";
        // The tar export walks the container's live writable layer, so background writes of a
        // live agent can tear the diff; suspend snapshots a stopped filesystem instead.
        InOrder suspendSequence = inOrder(mockProcessExecutor);
        suspendSequence
                .verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "stop", "runner-container-id")), any(), any());
        suspendSequence
                .verify(mockProcessExecutor)
                .execute(
                        eq(List.of(
                                "docker",
                                "commit",
                                "--change",
                                "LABEL kratis.instance.id=unit-test-instance",
                                "--change",
                                "LABEL kratis.sandbox.id=" + envUuid,
                                "--change",
                                "LABEL kratis.role=runner",
                                "runner-container-id",
                                snapshotRef)),
                        any(),
                        any());
        verify(mockProcessExecutor).execute(eq(List.of("docker", "rmi", "-f", "old-image-id")), any(), any());
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "runner-container-id")), any(), any());
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "kratis-dind-" + envUuid)), any(), any());
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "network", "rm", "kratis-net-" + envUuid)), any(), any());
    }

    @Test
    void testSuspendReturnsFalseWhenNothingIsLeftToPreserve() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (cmd.contains("ps") || cmd.contains("images")) {
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            // Every inspect/listing of an absent resource answers with a nonzero exit.
            return new ProcessExecutor.ProcessResult(1, "".getBytes());
        });

        assertThat(provider.suspend(envUuid)).isFalse();
    }

    @Test
    void testSuspendThrowsWhenDockerExecutionFails() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(1, "".getBytes()));

        // A failed docker invocation is not an absence verdict: the caller must fail open.
        assertThatThrownBy(() -> provider.suspend(envUuid)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void testSuspendKeepsCommittingWhenTheDaemonCannotStopTheRunner() throws Exception {
        UUID envUuid = UUID.randomUUID();
        AtomicInteger imageLookups = new AtomicInteger();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (cmd.equals(List.of("docker", "stop", "runner-container-id"))) {
                return new ProcessExecutor.ProcessResult(1, "container is paused".getBytes());
            }
            if (cmd.contains("inspect") && cmd.stream().anyMatch(arg -> arg.contains("kratis-snapshot-"))) {
                return imageLookups.getAndIncrement() == 0
                        ? new ProcessExecutor.ProcessResult(1, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "new-image-id".getBytes());
            }
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "runner-container-id\n".getBytes());
            }
            return defaultMockResult(cmd);
        });

        // A daemon-side stop failure degrades to the unfrozen commit instead of wedging the
        // environment in a state that can never suspend.
        assertThat(provider.suspend(envUuid)).isTrue();
        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd ->
                                cmd.contains("commit") && cmd.contains("kratis-snapshot-" + envUuid + ":latest")),
                        any(),
                        any());
    }

    @Test
    void testSuspendFallsBackToDeterministicRunnerNameWhenLabelLookupIsEmpty() throws Exception {
        UUID envUuid = UUID.randomUUID();

        AtomicInteger imageLookups = new AtomicInteger();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("inspect") && cmd.stream().anyMatch(arg -> arg.contains("kratis-snapshot-"))) {
                return imageLookups.getAndIncrement() == 0
                        ? new ProcessExecutor.ProcessResult(0, "old-image-id".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "new-image-id".getBytes());
            }
            if (cmd.contains("ps")) {
                // No container carries the sandbox label; the deterministic name resolves instead.
                return defaultMockResult(cmd);
            }
            return defaultMockResult(cmd);
        });

        assertThat(provider.suspend(envUuid)).isTrue();

        // The container-existence probe uses `docker inspect` on the deterministic name.
        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        eq(List.of("docker", "inspect", "--format", "{{.Id}}", "kratis-sandbox-" + envUuid)),
                        any(),
                        any());
        verify(mockProcessExecutor)
                .execute(
                        argThat(cmd -> cmd.contains("commit") && cmd.contains("kratis-sandbox-" + envUuid)),
                        any(),
                        any());
    }

    @Test
    void testIsSandboxRunningTrueWhenInspectReportsRunning() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("{{.State.Running}}")) {
                return new ProcessExecutor.ProcessResult(0, "true\n".getBytes());
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "runner-container-id\n".getBytes());
            }
            return defaultMockResult(cmd);
        });

        assertThat(provider.isSandboxRunning(envUuid)).isTrue();
    }

    @Test
    void testIsSandboxRunningFalseWhenInspectReportsStopped() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("{{.State.Running}}")) {
                return new ProcessExecutor.ProcessResult(0, "false\n".getBytes());
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "runner-container-id\n".getBytes());
            }
            return defaultMockResult(cmd);
        });

        assertThat(provider.isSandboxRunning(envUuid)).isFalse();
    }

    @Test
    void testIsSandboxRunningFalseWhenNoContainerExists() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (cmd.contains("ps")) {
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            return new ProcessExecutor.ProcessResult(1, "".getBytes());
        });

        assertThat(provider.isSandboxRunning(envUuid)).isFalse();
    }

    @Test
    void testIsSandboxRunningThrowsWhenRuntimeStateUnobservable() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("{{.State.Running}}")) {
                throw new IOException("docker down");
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "runner-container-id\n".getBytes());
            }
            return defaultMockResult(cmd);
        });

        // Unobservable is not absent (nor "running"): callers must fail open, not guess.
        assertThatThrownBy(() -> provider.isSandboxRunning(envUuid)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void testIsSandboxRunningFalseForNullEnvId() {
        assertThat(provider.isSandboxRunning(null)).isFalse();
        verifyNoInteractions(mockProcessExecutor);
    }

    @Test
    void testResumeStartsRunnerFromSnapshotImage() throws Exception {
        UUID envUuid = UUID.randomUUID();
        ExecutionEnvironment env = newEnvironment(envUuid);
        env.setProvider(null);

        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("inspect") && cmd.stream().anyMatch(arg -> arg.contains("kratis-snapshot-"))) {
                return new ProcessExecutor.ProcessResult(0, "snapshot-image-id".getBytes());
            }
            return new ProcessExecutor.ProcessResult(0, "mock-container-id\n".getBytes());
        });

        provider.resume(env);

        verify(mockProcessExecutor, atLeastOnce())
                .execute(
                        argThat(cmd -> cmd.contains("kratis-snapshot-" + envUuid + ":latest")
                                && cmd.contains("kratis.role=runner")
                                && cmd.stream().noneMatch(arg -> arg.equals("kratis-runner-base:latest"))),
                        any(),
                        any());
        verify(mockProcessExecutor, atLeastOnce())
                .execute(argThat(cmd -> cmd.contains("network") && cmd.contains("create")), any(), any());
        verify(mockProcessExecutor, atLeastOnce())
                .execute(argThat(cmd -> cmd.contains("docker:dind-rootless")), any(), any());
    }

    @Test
    void testResumeFailsWhenSnapshotIsMissing() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(0, "".getBytes()));
        ExecutionEnvironment env = newEnvironment(envUuid);

        assertThatThrownBy(() -> provider.resume(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No suspended snapshot");

        verify(mockProcessExecutor, never())
                .execute(argThat(cmd -> cmd.contains("network") && cmd.contains("create")), any(), any());
    }

    @Test
    void testDestroyRemovesSnapshotImageForSleepingEnvironment() throws Exception {
        UUID envUuid = UUID.randomUUID();
        stubAllCommandsSucceed();

        provider.destroy(envUuid);

        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rmi", "-f", "kratis-snapshot-" + envUuid + ":latest")), any(), any());
    }

    @Test
    void testDestroyTerminatesRunningResourcesAndRemovesSnapshot() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if ((cmd.size() >= 5 && cmd.get(0).equals("docker") && cmd.get(1).equals("rm"))
                    || (cmd.size() >= 4
                            && cmd.get(0).equals("docker")
                            && cmd.get(1).equals("network")
                            && cmd.get(2).equals("rm"))) {
                removedInTest.add(cmd.getLast());
                return new ProcessExecutor.ProcessResult(0, "".getBytes());
            }
            if ((cmd.size() == 4 && cmd.get(0).equals("docker") && cmd.get(1).equals("inspect")
                            || cmd.size() >= 6
                                    && cmd.get(0).equals("docker")
                                    && cmd.get(1).equals("network")
                                    && cmd.get(2).equals("inspect"))
                    && removedInTest.contains(cmd.getLast())) {
                return new ProcessExecutor.ProcessResult(1, "".getBytes());
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? new ProcessExecutor.ProcessResult(0, "".getBytes())
                        : new ProcessExecutor.ProcessResult(0, "runner-container-id\n".getBytes());
            }
            return defaultMockResult(cmd);
        });

        provider.destroy(envUuid);

        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "runner-container-id")), any(), any());
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rmi", "-f", "kratis-snapshot-" + envUuid + ":latest")), any(), any());
    }

    @Test
    void testDestroyIsTolerantOfMissingSnapshotAndContainer() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(1, "No such image".getBytes()));

        Assertions.assertThatCode(() -> provider.destroy(envUuid)).doesNotThrowAnyException();
    }

    @Test
    void testDestroyIsIdempotent() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any()))
                .thenReturn(new ProcessExecutor.ProcessResult(1, "No such image".getBytes()));

        provider.destroy(envUuid);
        provider.destroy(envUuid);

        verify(mockProcessExecutor, times(2))
                .execute(eq(List.of("docker", "rmi", "-f", "kratis-snapshot-" + envUuid + ":latest")), any(), any());
    }

    @Test
    void testResolveSandboxHostForHostDaemon() {
        String gateway = "10.210.4.1";
        assertThat(LocalDockerSandboxProvider.resolveSandboxHost(gateway, null, false))
                .isEqualTo(gateway);
        assertThat(LocalDockerSandboxProvider.resolveSandboxHost(gateway, null, true))
                .isEqualTo(gateway);
        assertThat(LocalDockerSandboxProvider.resolveSandboxHost(gateway, "unix:///var/run/docker.sock", true))
                .isEqualTo(gateway);
    }

    @Test
    void testResolveSandboxHostForNestedDaemonUsesOwnAddress() {
        String gateway = "172.17.0.1";
        String resolved = LocalDockerSandboxProvider.resolveSandboxHost(gateway, "tcp://kratis-dind-test:2375", true);

        assertThat(LocalDockerSandboxProvider.usesNestedDaemon("tcp://kratis-dind-test:2375", true))
                .isTrue();
        assertThat(resolved).isNotBlank();
        assertThat(resolved).isNotEqualTo(gateway);
    }

    @Test
    void testSuspendRetriesTransientSnapshotExportFailureAndRecovers() throws Exception {
        UUID envUuid = UUID.randomUUID();
        AtomicInteger commitAttempts = new AtomicInteger();
        LocalDockerSandboxProvider spied = spy(provider);
        doNothing().when(spied).sleepBeforeSnapshotRetry(anyInt());

        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (cmd.size() >= 2 && "docker".equals(cmd.get(0)) && "commit".equals(cmd.get(1))) {
                int attempt = commitAttempts.incrementAndGet();
                if (attempt == 1) {
                    return result(1, "failed to export layer: write /var/lib/docker: broken pipe");
                }
                if (attempt == 2) {
                    return result(1, "Error response from daemon: archive/tar: write too long");
                }
                return result(0, "sha256:new\n");
            }
            if (cmd.contains("ps")) {
                return removedInTest.contains("runner-container-id")
                        ? result(0, "")
                        : result(0, "runner-container-id\n");
            }
            return defaultMockResult(cmd);
        });

        assertThat(spied.suspend(envUuid)).isTrue();
        assertThat(commitAttempts.get()).isEqualTo(3);
        verify(spied).sleepBeforeSnapshotRetry(1);
        verify(spied).sleepBeforeSnapshotRetry(2);
        verify(mockProcessExecutor)
                .execute(eq(List.of("docker", "rm", "-f", "-v", "runner-container-id")), any(), any());
    }

    @Test
    void testSuspendRethrowsAfterMaxTransientSnapshotExportFailures() throws Exception {
        UUID envUuid = UUID.randomUUID();
        AtomicInteger commitAttempts = new AtomicInteger();
        LocalDockerSandboxProvider spied = spy(provider);
        doNothing().when(spied).sleepBeforeSnapshotRetry(anyInt());

        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (cmd.size() >= 2 && "docker".equals(cmd.get(0)) && "commit".equals(cmd.get(1))) {
                commitAttempts.incrementAndGet();
                return result(1, "mount callback failed on layer export");
            }
            if (cmd.contains("ps")) {
                return result(0, "runner-container-id\n");
            }
            return defaultMockResult(cmd);
        });

        assertThatThrownBy(() -> spied.suspend(envUuid))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("mount callback failed");
        assertThat(commitAttempts.get()).isEqualTo(3);
        verify(spied, times(2)).sleepBeforeSnapshotRetry(anyInt());
        verify(mockProcessExecutor, never()).execute(argThat(cmd -> cmd.contains("rm")), any(), any());
    }

    @Test
    void testSuspendRethrowsImmediatelyOnNonTransientSnapshotFailure() throws Exception {
        UUID envUuid = UUID.randomUUID();
        AtomicInteger commitAttempts = new AtomicInteger();
        LocalDockerSandboxProvider spied = spy(provider);
        doNothing().when(spied).sleepBeforeSnapshotRetry(anyInt());

        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (cmd.size() >= 2 && "docker".equals(cmd.get(0)) && "commit".equals(cmd.get(1))) {
                commitAttempts.incrementAndGet();
                return result(1, "No space left on device");
            }
            if (cmd.contains("ps")) {
                return result(0, "runner-container-id\n");
            }
            return defaultMockResult(cmd);
        });

        assertThatThrownBy(() -> spied.suspend(envUuid))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("No space left on device");
        assertThat(commitAttempts.get()).isEqualTo(1);
        verify(spied, never()).sleepBeforeSnapshotRetry(anyInt());
    }

    @Test
    void testSuspendPreservesInterruptAndThrowsWhenSnapshotRetrySleepInterrupted() throws Exception {
        UUID envUuid = UUID.randomUUID();
        when(mockProcessExecutor.execute(any(), any(), any())).thenAnswer(invocation -> {
            List<String> cmd = invocation.getArgument(0);
            if (cmd.size() >= 2 && "docker".equals(cmd.get(0)) && "commit".equals(cmd.get(1))) {
                return result(1, "failed to export layer");
            }
            if (cmd.contains("ps")) {
                return result(0, "runner-container-id\n");
            }
            return defaultMockResult(cmd);
        });

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> provider.suspend(envUuid))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Interrupted while retrying sandbox snapshot commit");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void testResolveSandboxHostWithoutGateway() {
        assertThat(LocalDockerSandboxProvider.resolveSandboxHost(null, null, false))
                .isNull();
        assertThat(LocalDockerSandboxProvider.resolveSandboxHost("  ", null, false))
                .isNull();
    }
}
