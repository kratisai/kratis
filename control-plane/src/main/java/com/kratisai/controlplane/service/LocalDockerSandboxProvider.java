package com.kratisai.controlplane.service;

import com.kratisai.controlplane.config.InstanceProperties;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.ExecutionProviderType;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class LocalDockerSandboxProvider implements SandboxProvider {
    private static final Logger logger = LoggerFactory.getLogger(LocalDockerSandboxProvider.class);
    private static final Path APPARMOR_USERNS_RESTRICTION_SYSCTL =
            Path.of("/proc/sys/kernel/apparmor_restrict_unprivileged_userns");

    /**
     * Capabilities re-granted so the sandbox user can install packages through
     * sudo (apt-get/dpkg need to write system paths, chown/chmod files, create
     * users, and signal maintainer scripts). Everything else - in particular
     * CAP_SYS_ADMIN (mounting the host docker socket), CAP_SYS_PTRACE,
     * CAP_NET_ADMIN and CAP_NET_RAW - stays dropped.
     */
    private static final List<String> PACKAGE_MANAGEMENT_CAPABILITIES =
            List.of("CHOWN", "DAC_OVERRIDE", "FOWNER", "FSETID", "KILL", "SETGID", "SETUID", "AUDIT_WRITE");

    private final ProcessExecutor processExecutor;
    private final String instanceId;
    private final SandboxProperties sandboxProperties;
    private final String registryMirror;
    private final String runnerImage;
    private final boolean debug;
    private String connectUrl;

    public LocalDockerSandboxProvider(
            ProcessExecutor processExecutor,
            SandboxProperties sandboxProperties,
            InstanceProperties instanceProperties) {
        this.processExecutor = processExecutor;
        this.sandboxProperties = sandboxProperties;
        this.instanceId = instanceProperties.getId();
        this.registryMirror = sandboxProperties.getDocker().getRegistryMirror();
        this.runnerImage = sandboxProperties.getDocker().getRunnerImage();
        this.debug = sandboxProperties.getDocker().isDebug();
        this.connectUrl = sandboxProperties.getDocker().getConnectUrl();
    }

    private List<String> requiredSandboxDirectories() {
        return List.of(sandboxProperties.getWorkspace(), sandboxProperties.getLogsDir());
    }

    public void setConnectUrl(String connectUrl) {
        this.connectUrl = connectUrl;
    }

    @Override
    public ExecutionProviderType getProviderType() {
        return ExecutionProviderType.DOCKER;
    }

    private String resolveHostConnectorPath() {
        String envPath = System.getenv("KRATIS_CONNECTOR_PATH");
        if (envPath != null && !envPath.isBlank()) {
            return envPath;
        }
        String sysProp = System.getProperty("kratis.connector.path");
        if (sysProp != null && !sysProp.isBlank()) {
            return sysProp;
        }
        for (String candidate : List.of("../sidecar/kratis-connector", "sidecar/kratis-connector")) {
            File f = new File(candidate);
            if (f.exists()) {
                try {
                    return f.getCanonicalPath();
                } catch (IOException e) {
                    return f.getAbsolutePath();
                }
            }
        }
        return "/usr/local/bin/kratis-connector";
    }

    private static String requireEnvId(ExecutionEnvironment environment) {
        if (environment == null || environment.getId() == null) {
            throw new IllegalArgumentException("Environment id is required to address sandbox resources");
        }
        return environment.getId().toString();
    }

    private static String runnerName(String envId) {
        return "kratis-sandbox-" + envId;
    }

    private static String dindName(String envId) {
        return "kratis-dind-" + envId;
    }

    private static String networkName(String envId) {
        return "kratis-net-" + envId;
    }

    // The committed image tag subsumes any prior version, so the mapping envId -> image is
    // deterministic and survives control-plane restarts without provider-side in-memory state.
    private static String snapshotRef(String envId) {
        return "kratis-snapshot-" + envId + ":latest";
    }

    @Override
    public void spawnSandbox(ExecutionEnvironment environment) {
        String envId = requireEnvId(environment);
        logger.info("Spawning sandbox environment {}", envId);

        try {
            createSandboxNetwork(envId, networkName(envId));
            spawnDindSibling(envId, networkName(envId), dindName(envId));
            spawnRunnerContainer(environment, envId, networkName(envId), dindName(envId), runnerName(envId), null);
        } catch (RuntimeException spawnFailure) {
            try {
                terminateSandboxResources(envId);
            } catch (RuntimeException teardownFailure) {
                spawnFailure.addSuppressed(teardownFailure);
            }
            throw spawnFailure;
        }
    }

    @Override
    public boolean isSandboxRunning(UUID envId) {
        if (envId == null) {
            return false;
        }
        String runnerRef = resolveRunnerRef(envId.toString());
        if (runnerRef == null) {
            return false;
        }
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of("docker", "inspect", "--format", "{{.State.Running}}", runnerRef), null, null);
            return result.exitCode() == 0 && "true".equals(new String(result.output()).trim());
        } catch (IOException | InterruptedException e) {
            // Unobservable is not absent: let callers fail open instead of guessing.
            throw new IllegalStateException("Failed to inspect running state of container " + runnerRef, e);
        }
    }

    @Override
    public boolean suspend(UUID envId) {
        if (envId == null) {
            throw new IllegalArgumentException("Environment id is required to suspend a sandbox");
        }
        logger.info("Suspending sandbox environment {}", envId);
        String envKey = envId.toString();
        String runnerRef = resolveRunnerRef(envKey);
        // If the runner is gone but suspended state exists, the commit already happened on an
        // earlier attempt whose teardown was interrupted; skip straight to the teardown.
        if (runnerRef == null) {
            if (isRetained(envId)) {
                terminateSandboxResources(envKey);
                return true;
            }
            logger.info("No runner container or suspended state for environment {}; nothing to preserve", envId);
            return false;
        }
        // The tar export walks the container's live writable layer, so background writes of a
        // live agent (git clones, package installs) tear the commit with "archive/tar: write
        // too long". Suspend ends in teardown right after, so stop the container first and
        // snapshot a filesystem no process can mutate.
        stopRunnerContainer(runnerRef);
        commitSnapshot(envKey, runnerRef);
        terminateSandboxResources(envKey);
        return true;
    }

    // Best effort: a runner the daemon cannot stop keeps the previous unfrozen commit path
    // (still guarded by the transient retry), and a stopped runner is committed as-is, which
    // is fully deterministic compared to the running one.
    private void stopRunnerContainer(String runnerRef) {
        try {
            ProcessExecutor.ProcessResult result =
                    processExecutor.execute(List.of("docker", "stop", runnerRef), null, null);
            if (result.exitCode() != 0) {
                logger.warn(
                        "Could not stop runner {} before snapshot; committing without a stopped filesystem", runnerRef);
            }
        } catch (IOException | InterruptedException e) {
            logger.warn("Failed to stop runner before snapshot: {}", runnerRef, e);
        }
    }

    @Override
    public void resume(ExecutionEnvironment environment) {
        String envId = requireEnvId(environment);
        String snapshot = snapshotRef(envId);
        if (imageIdOf(snapshot) == null) {
            throw new IllegalStateException("No suspended snapshot exists for environment " + envId);
        }
        logger.info("Resuming sandbox environment {} from snapshot {}", envId, snapshot);

        try {
            createSandboxNetwork(envId, networkName(envId));
            spawnDindSibling(envId, networkName(envId), dindName(envId));
            spawnRunnerContainer(environment, envId, networkName(envId), dindName(envId), runnerName(envId), snapshot);
        } catch (RuntimeException e) {
            terminateSandboxResources(envId);
            throw e;
        }
    }

    @Override
    public void terminateSandbox(UUID envId) {
        if (envId == null) {
            return;
        }
        logger.info("Terminating sandbox runtime for environment {}", envId);
        terminateSandboxResources(envId.toString());
    }

    @Override
    public void destroy(UUID envId) {
        if (envId == null) {
            return;
        }
        String envKey = envId.toString();
        try {
            terminateSandboxResources(envKey);
        } catch (RuntimeException e) {
            logger.warn("Failed to terminate sandbox resources for environment {}: {}", envId, e.getMessage());
        }
        try {
            removeSnapshot(envKey);
        } catch (Exception e) {
            logger.warn("Failed to remove suspend snapshot for environment {}: {}", envId, e.getMessage());
        }
    }

    @Override
    public void captureSidecarLogs(UUID envId) {
        if (envId == null) {
            return;
        }
        String runnerRef = resolveRunnerRef(envId.toString());
        if (runnerRef == null) {
            return;
        }
        extractAndLogSidecarLogs(runnerRef);
    }

    @Override
    public Set<UUID> listActiveEnvIds() {
        // Any live element counts; the runner listing would miss a leftover dind or network,
        // so each kind contributes its own ids.
        Set<UUID> envIds = new LinkedHashSet<>(listEnvIdLabels(List.of(
                "docker",
                "ps",
                "-a",
                "--filter",
                "label=kratis.instance.id=" + instanceId,
                "--filter",
                "label=kratis.role=runner",
                "--format",
                "{{.Label \"kratis.sandbox.id\"}}")));
        envIds.addAll(listEnvIdLabels(List.of(
                "docker",
                "ps",
                "-a",
                "--filter",
                "label=kratis.instance.id=" + instanceId,
                "--filter",
                "label=kratis.role=dind",
                "--format",
                "{{.Label \"kratis.sandbox.id\"}}")));
        envIds.addAll(listNetworkEnvIds());
        return envIds;
    }

    /** Instance-scoped networks with an env label; a leftover network alone is runtime remains. */
    private Set<UUID> listNetworkEnvIds() {
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of(
                            "docker",
                            "network",
                            "ls",
                            "--filter",
                            "label=kratis.instance.id=" + instanceId,
                            "--filter",
                            "label=kratis.role=network",
                            "--format",
                            "{{.Label \"kratis.sandbox.id\"}}"),
                    null,
                    null);
            if (result.exitCode() != 0) {
                throw new IllegalStateException("Docker network listing failed (exit " + result.exitCode() + ")");
            }
            String output = new String(result.output()).trim();
            if (output.isEmpty()) {
                return Set.of();
            }
            Set<UUID> envIds = new LinkedHashSet<>();
            for (String line : output.split("\\s+")) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    envIds.add(UUID.fromString(line));
                } catch (IllegalArgumentException e) {
                    logger.warn("Skipping network with unparseable kratis.sandbox.id label: {}", line);
                }
            }
            return envIds;
        } catch (IOException e) {
            throw new IllegalStateException("Docker network listing failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Docker network listing interrupted", e);
        }
    }

    @Override
    public Set<UUID> listRetainedEnvIds() {
        // The images formatter exposes no label fields, so derive ownership from the
        // deterministic tag (kratis-snapshot-<envId>:latest) instead of label filters.
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of(
                            "docker",
                            "images",
                            "--filter",
                            "reference=kratis-snapshot-*:latest",
                            "--format",
                            "{{.Repository}}"),
                    null,
                    null);
            if (result.exitCode() != 0) {
                throw new IllegalStateException(
                        "Docker suspended-state listing failed (exit " + result.exitCode() + ")");
            }
            String output = new String(result.output()).trim();
            if (output.isEmpty()) {
                return Set.of();
            }
            Set<UUID> envIds = new LinkedHashSet<>();
            for (String repo : output.split("\\s+")) {
                String id = repo.startsWith("kratis-snapshot-") ? repo.substring("kratis-snapshot-".length()) : repo;
                try {
                    envIds.add(UUID.fromString(id));
                } catch (IllegalArgumentException e) {
                    logger.warn("Skipping suspended image with unparseable env id: {}", repo);
                }
            }
            return envIds;
        } catch (IOException e) {
            throw new IllegalStateException("Docker suspended-state listing failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Docker suspended-state listing interrupted", e);
        }
    }

    private Set<UUID> listEnvIdLabels(List<String> command) {
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(command, null, null);
            if (result.exitCode() != 0) {
                throw new IllegalStateException(
                        "Docker listing failed (exit " + result.exitCode() + "): " + String.join(" ", command));
            }
            String output = new String(result.output()).trim();
            if (output.isEmpty()) {
                return Set.of();
            }
            Set<UUID> envIds = new LinkedHashSet<>();
            for (String line : output.split("\\s+")) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    envIds.add(UUID.fromString(line));
                } catch (IllegalArgumentException e) {
                    logger.warn("Skipping sandbox resource with unparseable kratis.sandbox.id label: {}", line);
                }
            }
            return envIds;
        } catch (IOException e) {
            throw new IllegalStateException("Docker listing failed: " + String.join(" ", command), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Docker listing interrupted: " + String.join(" ", command), e);
        }
    }

    @Override
    public void removeSnapshot(UUID envId) {
        if (envId == null) {
            return;
        }
        if (!ownsSnapshot(envId.toString())) {
            logger.debug("Snapshot for environment {} not owned by this instance; keeping", envId);
            return;
        }
        removeSnapshot(envId.toString());
    }

    private void removeSnapshot(String envId) {
        String snapshot = snapshotRef(envId);
        logger.info("Removing sandbox snapshot image {}", snapshot);
        try {
            ProcessExecutor.ProcessResult result =
                    processExecutor.execute(List.of("docker", "rmi", "-f", snapshot), null, null);
            if (result.exitCode() != 0) {
                logger.debug("Snapshot image {} already absent", snapshot);
            }
        } catch (IOException | InterruptedException e) {
            logger.warn("Failed to remove sandbox snapshot image {}: {}", snapshot, e.getMessage());
        }
    }

    private static boolean isTransientSnapshotExportFailure(RuntimeException e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        return message.contains("failed to export layer")
                || message.contains("archive/tar: write too long")
                || message.contains("mount callback failed");
    }

    void sleepBeforeSnapshotRetry(int attempt) {
        try {
            Thread.sleep(500L * attempt);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying sandbox snapshot commit", interrupted);
        }
    }

    private void commitSnapshot(String envId, String runnerRef) {
        String snapshot = snapshotRef(envId);
        String previousImageId = imageIdOf(snapshot);
        for (int attempt = 1; attempt <= SNAPSHOT_COMMIT_ATTEMPTS; attempt++) {
            try {
                executeCommand(
                        "Committing sandbox snapshot",
                        List.of(
                                "docker",
                                "commit",
                                "--change",
                                "LABEL kratis.instance.id=" + instanceId,
                                "--change",
                                "LABEL kratis.sandbox.id=" + envId,
                                "--change",
                                "LABEL kratis.role=runner",
                                runnerRef,
                                snapshot));
                break;
            } catch (RuntimeException e) {
                if (attempt == SNAPSHOT_COMMIT_ATTEMPTS || !isTransientSnapshotExportFailure(e)) {
                    throw e;
                }
                logger.warn(
                        "Snapshot commit for environment {} hit a transient export race (attempt {}/{}); retrying",
                        envId,
                        attempt,
                        SNAPSHOT_COMMIT_ATTEMPTS);
                sleepBeforeSnapshotRetry(attempt);
            }
        }
        String committedImageId = imageIdOf(snapshot);
        if (previousImageId != null && !previousImageId.equals(committedImageId)) {
            try {
                processExecutor.execute(List.of("docker", "rmi", "-f", previousImageId), null, null);
            } catch (IOException | InterruptedException e) {
                logger.warn("Failed to remove superseded snapshot image {}: {}", previousImageId, e.getMessage());
            }
        }
    }

    /** Null only for a definite absence; failed docker executions raise so callers fail open. */
    private String imageIdOf(String imageRef) {
        try {
            ProcessExecutor.ProcessResult result =
                    processExecutor.execute(List.of("docker", "inspect", "--format", "{{.Id}}", imageRef), null, null);
            if (result.exitCode() != 0) {
                return null;
            }
            String output = new String(result.output()).trim();
            return output.isEmpty() ? null : output;
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("Failed to inspect image " + imageRef, e);
        }
    }

    /**
     * True when the snapshot image exists and carries this instance's label. Images without the
     * label predate ownership tracking and are never removed automatically.
     */
    private boolean ownsSnapshot(String envId) {
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of(
                            "docker",
                            "image",
                            "inspect",
                            "--format",
                            "{{index .Config.Labels \"kratis.instance.id\"}}",
                            snapshotRef(envId)),
                    null,
                    null);
            if (result.exitCode() != 0) {
                return false;
            }
            return instanceId.equals(new String(result.output()).trim());
        } catch (IOException | InterruptedException e) {
            logger.debug("Failed to inspect ownership of snapshot {}: {}", envId, e.getMessage());
            return false;
        }
    }

    private static final String SANDBOX_SUBNET_PREFIX = "10.210.";
    private static final int SANDBOX_SUBNET_POOL_SIZE = 4096;
    private static final int SANDBOX_SUBNET_HOST_BITS = 4;
    private static final int SNAPSHOT_COMMIT_ATTEMPTS = 3;
    private static final String SUBNET_INSPECT_FORMAT = "{{range .IPAM.Config}}{{.Subnet}} {{end}}";

    /**
     * Allocates the first free /28 in the sandbox pool from the daemon's live state. A counter
     * cannot work here: it resets with the JVM and is per-process, while networks outlive a
     * control-plane restart and several instances (or a test JVM) may share one daemon.
     */
    private void createSandboxNetwork(String envId, String networkName) {
        Set<String> attempted = new LinkedHashSet<>();
        RuntimeException lastOverlap = null;
        List<long[]> used = usedSandboxSubnetRanges();
        for (int attempt = 0; attempt < SANDBOX_SUBNET_POOL_SIZE; attempt++) {
            String subnet = nextFreeSandboxSubnet(attempted, used);
            if (subnet == null) {
                break;
            }
            attempted.add(subnet);
            try {
                executeCommand("Creating docker network", networkCreateCommand(envId, networkName, subnet));
                return;
            } catch (RuntimeException createFailure) {
                // Another process may have claimed the same /28 between listing and creating.
                if (!isSubnetPoolOverlap(createFailure)) {
                    throw createFailure;
                }
                lastOverlap = createFailure;
                used = usedSandboxSubnetRanges();
            }
        }
        throw new IllegalStateException(
                "No free /28 in " + SANDBOX_SUBNET_PREFIX + "0.0/16 for sandbox network " + networkName, lastOverlap);
    }

    private List<long[]> usedSandboxSubnetRanges() {
        List<long[]> used = listUsedIpv4Ranges();
        String controlPlaneAddress = hostInternalAddressCandidate();
        if (controlPlaneAddress != null) {
            long[] self = ipv4Range(controlPlaneAddress + "/32");
            if (self != null) {
                // The runner dials the control plane at host.docker.internal, pinned to this
                // container's own address under a nested daemon. A subnet that contains it would
                // swallow the address as an on-link route with no owner, so reserve that subnet.
                List<long[]> reserved = new ArrayList<>(used);
                reserved.add(self);
                used = reserved;
            }
        }
        return used;
    }

    // Only a nested daemon (`/.dockerenv` + a tcp DOCKER_HOST) pins host.docker.internal to this
    // container's own address; a direct daemon uses the sandbox gateway, which is inside its
    // network by design. Null means nothing to reserve.
    String hostInternalAddressCandidate() {
        return usesNestedDaemon(System.getenv("DOCKER_HOST"), Files.exists(Path.of("/.dockerenv")))
                ? localHostAddress(null)
                : null;
    }

    private List<String> networkCreateCommand(String envId, String networkName, String subnet) {
        return List.of(
                "docker",
                "network",
                "create",
                "--subnet",
                subnet,
                "--label",
                "kratis.instance.id=" + instanceId,
                "--label",
                "kratis.sandbox.id=" + envId,
                "--label",
                "kratis.role=network",
                networkName);
    }

    private String nextFreeSandboxSubnet(Set<String> attempted, List<long[]> used) {
        for (int idx = 0; idx < SANDBOX_SUBNET_POOL_SIZE; idx++) {
            String candidate = sandboxSubnetForIndex(idx);
            if (attempted.contains(candidate)) {
                continue;
            }
            long[] candidateRange = Objects.requireNonNull(ipv4Range(candidate));
            if (used.stream().noneMatch(range -> rangesOverlap(candidateRange, range))) {
                return candidate;
            }
        }
        return null;
    }

    /** Maps a pool index to its /28 CIDR inside {@code 10.210.0.0/16}. */
    static String sandboxSubnetForIndex(int idx) {
        if (idx < 0 || idx >= SANDBOX_SUBNET_POOL_SIZE) {
            throw new IllegalArgumentException("Sandbox subnet index out of range: " + idx);
        }
        int hostBits = SANDBOX_SUBNET_HOST_BITS;
        int step = 1 << hostBits;
        return SANDBOX_SUBNET_PREFIX + (idx / step) + "." + ((idx % step) * step) + "/" + (32 - hostBits);
    }

    private List<long[]> listUsedIpv4Ranges() {
        try {
            ProcessExecutor.ProcessResult listed =
                    processExecutor.execute(List.of("docker", "network", "ls", "--format", "{{.ID}}"), null, null);
            if (listed.exitCode() != 0) {
                throw new IllegalStateException("Docker network listing failed (exit " + listed.exitCode() + ")");
            }
            List<String> ids = splitWords(new String(listed.output()));
            if (ids.isEmpty()) {
                return List.of();
            }
            List<String> command =
                    new ArrayList<>(List.of("docker", "network", "inspect", "--format", SUBNET_INSPECT_FORMAT));
            command.addAll(ids);
            ProcessExecutor.ProcessResult inspected = processExecutor.execute(command, null, null);
            if (inspected.exitCode() == 0) {
                return parseIpv4Ranges(new String(inspected.output()));
            }
            // A concurrently removed network fails batch inspect; re-inspect individually and skip vanished IDs.
            List<long[]> ranges = new ArrayList<>();
            for (String id : ids) {
                ProcessExecutor.ProcessResult single = processExecutor.execute(
                        List.of("docker", "network", "inspect", "--format", SUBNET_INSPECT_FORMAT, id), null, null);
                if (single.exitCode() == 0) {
                    ranges.addAll(parseIpv4Ranges(new String(single.output())));
                }
            }
            return ranges;
        } catch (IOException e) {
            throw new IllegalStateException("Docker network listing failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Docker network listing interrupted", e);
        }
    }

    private static List<long[]> parseIpv4Ranges(String output) {
        List<long[]> ranges = new ArrayList<>();
        for (String subnet : splitWords(output)) {
            long[] range = ipv4Range(subnet);
            if (range != null) {
                ranges.add(range);
            }
        }
        return ranges;
    }

    private static List<String> splitWords(String output) {
        String trimmed = output.trim();
        return trimmed.isEmpty() ? List.of() : List.of(trimmed.split("\\s+"));
    }

    /** Inclusive address range of an IPv4 CIDR; null for anything else, including IPv6 entries. */
    static long[] ipv4Range(String cidr) {
        int slash = cidr.indexOf('/');
        if (slash < 0) {
            return null;
        }
        String[] octets = cidr.substring(0, slash).split("\\.");
        if (octets.length != 4) {
            return null;
        }
        long address = 0;
        for (String octet : octets) {
            int value;
            try {
                value = Integer.parseInt(octet);
            } catch (NumberFormatException e) {
                return null;
            }
            if (value < 0 || value > 255) {
                return null;
            }
            address = (address << 8) | value;
        }
        int prefix;
        try {
            prefix = Integer.parseInt(cidr.substring(slash + 1));
        } catch (NumberFormatException e) {
            return null;
        }
        if (prefix < 0 || prefix > 32) {
            return null;
        }
        long mask = prefix == 0 ? 0 : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
        long network = address & mask;
        return new long[] {network, network | (~mask & 0xFFFFFFFFL)};
    }

    private static boolean rangesOverlap(long[] left, long[] right) {
        return left[0] <= right[1] && right[0] <= left[1];
    }

    private static boolean isSubnetPoolOverlap(Throwable failure) {
        String message = failure.getMessage();
        return message != null && message.contains("Pool overlaps with other one on this address space");
    }

    private void spawnDindSibling(String envId, String networkName, String dindName) {
        String sandboxHost = sandboxHost(networkName);
        // dockerd maps `host-gateway` to its own bridge by default, which is this sibling's daemon
        // rather than the machine running the control plane. Point it at the resolved sandbox host
        // so every container inside the sibling reaches the control plane via host.docker.internal.
        String hostInternal = sandboxHost != null ? sandboxHost : "host-gateway";
        List<String> command = new ArrayList<>(List.of(
                "docker",
                "run",
                "-d",
                "--name",
                dindName,
                "--network",
                networkName,
                "--security-opt",
                "seccomp=unconfined",
                // Docker's masked paths leave non-empty child mounts under /proc, which the kernel
                // rejects a nested procfs mount over (fs_fully_visible), so no inner container
                // could start. Removing the masks grants no capability, device, or socket.
                "--security-opt",
                "systempaths=unconfined",
                //  /dev/net/tun needed for rootlesskit's slirp4netns network driver
                "--device",
                "/dev/net/tun"));
        if (apparmorRestrictsUnprivilegedUserns()) {
            // enable unprivileged userns_create needed for rootlesskit.
            command.addAll(List.of("--security-opt", "apparmor=rootlesskit"));
        }
        command.addAll(List.of(
                "--add-host",
                "host.docker.internal:" + hostInternal,
                "-e",
                "DOCKER_TLS_CERTDIR=",
                "--label",
                "kratis.instance.id=" + instanceId,
                "--label",
                "kratis.sandbox.id=" + envId,
                "--label",
                "kratis.role=dind",
                "docker:dind-rootless",
                "dockerd-entrypoint.sh"));
        if (sandboxHost != null) {
            command.add("--host-gateway-ip=" + sandboxHost);
        } else {
            logger.warn(
                    "Could not resolve the gateway of {} (kratis.sandbox.*); containers inside the sibling"
                            + " will not be able to reach this control plane via host.docker.internal",
                    networkName);
        }
        if (registryMirror != null && !registryMirror.isBlank()) {
            warnIfRegistryMirrorUnreachable(registryMirror);
            command.add("--registry-mirror=" + registryMirror);
        }
        executeCommand("Spawning dind container", command);
    }

    /**
     * Address that sandboxes use for {@code host.docker.internal}. A host daemon (on the host or
     * inside a compose container) is reachable through the sandbox network gateway. Only a nested
     * dind, where {@code DOCKER_HOST} points at the sibling over TCP, needs this process's own
     * address: its bridge gateway is the dind itself, not the control plane.
     */
    public static String resolveSandboxHost(String networkGateway, String dockerHost, boolean inContainer) {
        if (networkGateway == null || networkGateway.isBlank()) {
            return null;
        }
        return usesNestedDaemon(dockerHost, inContainer) ? localHostAddress(networkGateway) : networkGateway;
    }

    public static boolean usesNestedDaemon(String dockerHost, boolean inContainer) {
        return inContainer && dockerHost != null && dockerHost.startsWith("tcp://");
    }

    private static String localHostAddress(String fallback) {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException e) {
            return fallback;
        }
    }

    private String sandboxHost(String networkName) {
        return resolveSandboxHost(
                dockerNetworkGateway(networkName), System.getenv("DOCKER_HOST"), Files.exists(Path.of("/.dockerenv")));
    }

    private String dockerNetworkGateway(String networkName) {
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of(
                            "docker",
                            "network",
                            "inspect",
                            "--format",
                            "{{(index .IPAM.Config 0).Gateway}}",
                            networkName),
                    null,
                    null);
            if (result.exitCode() != 0) {
                logger.warn("Could not read the gateway of docker network {}", networkName);
                return null;
            }
            String output = new String(result.output()).trim();
            return output.isBlank() ? null : output;
        } catch (IOException | InterruptedException | RuntimeException e) {
            logger.warn("Failed to read the gateway of docker network {}", networkName, e);
            return null;
        }
    }

    private void warnIfRegistryMirrorUnreachable(String registryMirror) {
        try {
            URI uri = URI.create(registryMirror);
            int port = uri.getPort() > 0 ? uri.getPort() : 443;
            if (!isReachable(uri.getHost(), port)) {
                logger.warn(
                        "Registry mirror {} is unreachable; image pulls will bypass the cache"
                                + " (check kratis.sandbox.docker.registry-mirror)",
                        registryMirror);
            }
        } catch (RuntimeException e) {
            logger.debug("Could not probe registry mirror {}", registryMirror, e);
        }
    }

    static boolean isReachable(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 2_000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // Check whether userns is allowed for unprivileged users
    static boolean apparmorRestrictsUnprivilegedUserns() {
        return isSysctlEnabled(APPARMOR_USERNS_RESTRICTION_SYSCTL);
    }

    static boolean isSysctlEnabled(Path sysctl) {
        try {
            return Files.isReadable(sysctl)
                    && "1".equals(Files.readString(sysctl).trim());
        } catch (IOException e) {
            return false;
        }
    }

    private void spawnRunnerContainer(
            ExecutionEnvironment environment,
            String envId,
            String networkName,
            String dindName,
            String runnerName,
            String imageOverride) {
        String image = imageOverride;
        if (image == null) {
            image = runnerImage;
            if (environment.getProvider() != null && environment.getProvider().getDockerImage() != null) {
                image = environment.getProvider().getDockerImage();
            }
        }

        String sandboxHost = sandboxHost(networkName);
        String hostInternal = sandboxHost != null ? sandboxHost : "host-gateway";

        List<String> command = new ArrayList<>(List.of(
                "docker",
                "run",
                "-d",
                "--name",
                runnerName,
                "--network",
                networkName,
                "--add-host",
                "host.docker.internal:" + hostInternal,
                "-e",
                "DOCKER_HOST=tcp://" + dindName + ":2375",
                "-e",
                "TESTCONTAINERS_HOST_OVERRIDE=" + dindName,
                "-e",
                "TESTCONTAINERS_RYUK_DISABLED=true",
                // Ryuk cannot reach the sibling daemon, so nothing reaps testcontainers. Reuse
                // keeps each `mvnw test` from leaving another Postgres + LiteLLM pair behind.
                "-e",
                "TESTCONTAINERS_REUSE_ENABLE=true",
                "-e",
                "KRATIS_ENVIRONMENT_ID=" + envId,
                "--label",
                "kratis.instance.id=" + instanceId,
                "--label",
                "kratis.sandbox.id=" + envId,
                "--label",
                "kratis.role=runner",
                "--cap-drop=ALL"));
        PACKAGE_MANAGEMENT_CAPABILITIES.forEach(capability -> command.add("--cap-add=" + capability));
        // `sleep` as PID 1 has a default-disposition SIGTERM (the kernel refuses to deliver
        // non-handled signals to PID 1), so every `docker stop` burned the full 10s grace
        // before SIGKILL. tini handles SIGTERM and exits immediately.
        command.addAll(List.of("--init", "--user=1000", "--entrypoint", "", image, "sleep", "infinity"));

        executeCommand("Spawning runner container", command);
    }

    private void executeCommand(String actionDescription, List<String> command) {
        logger.info("{}: {}", actionDescription, String.join(" ", command));
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(command, null, null);
            if (result.exitCode() != 0) {
                String errorMsg = new String(result.output()).trim();
                logger.error("{} failed. Exit code: {}, Output: {}", actionDescription, result.exitCode(), errorMsg);
                throw new RuntimeException("Failed to spawn docker sandbox: " + errorMsg);
            }
        } catch (IOException | InterruptedException e) {
            logger.error("{} failed with exception", actionDescription, e);
            throw new RuntimeException("Failed to spawn docker sandbox: " + e.getMessage(), e);
        }
    }

    private void verifySandboxDirectoryWritable(String runnerRef, String directory)
            throws IOException, InterruptedException {
        List<String> command = List.of(
                "docker", "exec", runnerRef, "sh", "-c", "test -d '" + directory + "' && test -w '" + directory + "'");
        ProcessExecutor.ProcessResult result = processExecutor.execute(command, null, null);
        if (result.exitCode() != 0) {
            String errorDetail = String.format(
                    "Sandbox image contract violation in container %s: directory %s does not exist or is not "
                            + "writable by the sandbox's default (non-root) user. Sandbox images must pre-create "
                            + "and chown this directory to that user at IMAGE BUILD TIME (see "
                            + "build/Dockerfile.runner-base for the reference implementation); ownership is never "
                            + "fixed up at container runtime.",
                    runnerRef, directory);
            logger.error(errorDetail);
            throw new RuntimeException(errorDetail);
        }
    }

    @Override
    public void initializeWorkspace(UUID envId, String token) {
        String envKey = envId.toString();
        String runnerRef = resolveRunnerRef(envKey);
        if (runnerRef == null) {
            throw new RuntimeException("No runner container found for environment " + envId);
        }
        logger.info("Initializing workspace and installing sidecar for environment {}", envId);

        // Inject the kratis-connector binary via docker cp
        try {
            for (String directory : requiredSandboxDirectories()) {
                verifySandboxDirectoryWritable(runnerRef, directory);
            }

            String hostBinaryPath = resolveHostConnectorPath();
            File hostBinaryFile = new File(hostBinaryPath);
            if (hostBinaryFile.exists() && !hostBinaryFile.canExecute()) {
                if (!hostBinaryFile.setExecutable(true, false)) {
                    logger.warn(
                            "Failed to mark connector binary {} executable before injection; docker cp may not "
                                    + "preserve executable bits",
                            hostBinaryPath);
                }
            }
            logger.info("Injecting connector from host {} to environment {}", hostBinaryPath, envId);

            ProcessExecutor.ProcessResult cpResult = processExecutor.execute(
                    List.of("docker", "cp", hostBinaryPath, runnerRef + ":/usr/local/bin/kratis-connector"),
                    null,
                    null);
            if (cpResult.exitCode() != 0) {
                throw new RuntimeException("docker cp failed: " + new String(cpResult.output()));
            }

            List<String> execCommand = new ArrayList<>(List.of(
                    "docker",
                    "exec",
                    "-d",
                    "-w",
                    sandboxProperties.getWorkspace(),
                    runnerRef,
                    "/usr/local/bin/kratis-connector",
                    "--mode=sidecar",
                    "--server-url",
                    connectUrl,
                    "--token",
                    token,
                    "--log-file",
                    sandboxProperties.getSidecarLog()));
            if (debug) {
                execCommand.add("--debug");
            }
            Duration promptQuietPeriod = sandboxProperties.getDocker().getPromptQuietPeriod();
            if (promptQuietPeriod != null && !Duration.ofSeconds(10).equals(promptQuietPeriod)) {
                execCommand.add("--prompt-quiet-period");
                execCommand.add(promptQuietPeriod.toMillis() + "ms");
            }

            logger.info("Starting connector in environment {} with command: {}", envId, String.join(" ", execCommand));
            ProcessExecutor.ProcessResult execResult = processExecutor.execute(execCommand, null, null);
            if (execResult.exitCode() != 0) {
                throw new RuntimeException("docker exec to start connector failed: " + new String(execResult.output()));
            }

        } catch (RuntimeException | InterruptedException | IOException e) {
            logger.error("Failed to inject/run connector for environment {}", envId, e);
            captureSidecarLogs(envId);
            terminateSandboxResources(envKey);
            throw new RuntimeException("Failed to initialize connector in environment: " + e.getMessage(), e);
        }
    }

    private String resolveRunnerRef(String envId) {
        String byLabel = findRunnerContainerByLabel(envId);
        if (byLabel != null) {
            return byLabel;
        }
        String name = runnerName(envId);
        if (!containerExists(name)) {
            return null;
        }
        if (!ownsContainer(name)) {
            logger.warn(
                    "Runner container {} exists but is not owned by instance {}; refusing to touch it",
                    name,
                    instanceId);
            return null;
        }
        return name;
    }

    /** False only for a definite absence; failed docker executions raise so callers fail open. */
    private boolean containerExists(String containerRef) {
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of("docker", "inspect", "--format", "{{.Id}}", containerRef), null, null);
            return result.exitCode() == 0;
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("Failed to inspect container " + containerRef, e);
        }
    }

    /** False only for a definite non-ownership verdict; failed docker executions raise. */
    private boolean ownsContainer(String containerRef) {
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of(
                            "docker",
                            "inspect",
                            "--format",
                            "{{index .Config.Labels \"kratis.instance.id\"}}",
                            containerRef),
                    null,
                    null);
            if (result.exitCode() != 0) {
                return false;
            }
            return instanceId.equals(new String(result.output()).trim());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("Failed to inspect ownership of container " + containerRef, e);
        }
    }

    /** Keeps the tag direct-check for a half-written commit the listing may miss. */
    public boolean isRetained(UUID envId) {
        if (envId == null) {
            return false;
        }
        if (listRetainedEnvIds().contains(envId)) {
            return true;
        }
        boolean exists = imageIdOf(snapshotRef(envId.toString())) != null;
        logger.debug("Suspended-state tag fallback for environment {}: exists={}", envId, exists);
        return exists;
    }

    private String findRunnerContainerByLabel(String envId) {
        List<String> command = List.of(
                "docker",
                "ps",
                "-a",
                "--filter",
                "label=kratis.instance.id=" + instanceId,
                "--filter",
                "label=kratis.sandbox.id=" + envId,
                "--filter",
                "label=kratis.role=runner",
                "--no-trunc",
                "-q");
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(command, null, null);
            if (result.exitCode() != 0) {
                logger.debug("Docker runner listing failed (exit {}); using deterministic name", result.exitCode());
                return null;
            }
            String output = new String(result.output()).trim();
            if (output.isEmpty()) {
                return null;
            }
            return output.split("\\s+")[0];
        } catch (IOException | InterruptedException e) {
            logger.debug("Failed to resolve runner container by label for environment {}: {}", envId, e.getMessage());
            return null;
        }
    }

    private void terminateSandboxResources(String envId) {
        // -v matters: docker:dind-rootless declares two VOLUMEs holding its image store, so each
        // sibling leaks gigabytes without it. Every removal below is ownership-checked: names are
        // deterministic (kratis-<role>-<envId>) so a foreign instance's same-named resource must
        // never be touched.
        String runnerRef = findRunnerContainerByLabel(envId);
        String runnerName = runnerName(envId);
        if (runnerRef != null) {
            try {
                processExecutor.execute(List.of("docker", "rm", "-f", "-v", runnerRef), null, null);
            } catch (IOException | InterruptedException e) {
                logger.error("Failed to terminate runner container: {}", runnerRef, e);
            }
        }
        if (!runnerName.equals(runnerRef) && ownsContainer(runnerName)) {
            try {
                processExecutor.execute(List.of("docker", "rm", "-f", "-v", runnerName), null, null);
            } catch (Exception e) {
                logger.debug("Runner container {} already removed or not found", runnerName);
            }
        }

        // Remove DinD sibling container
        String dindName = dindName(envId);
        if (ownsContainer(dindName)) {
            try {
                processExecutor.execute(List.of("docker", "rm", "-f", "-v", dindName), null, null);
            } catch (IOException | InterruptedException e) {
                logger.error("Failed to terminate dind container: {}", dindName, e);
            }
        }

        // Remove network. Disconnect first: a stopped but still-attached container blocks
        // `network rm` and would otherwise leak one subnet from the daemon pool per sandbox.
        String networkName = networkName(envId);
        if (ownsNetwork(networkName)) {
            forceDisconnectAll(networkName);
            try {
                ProcessExecutor.ProcessResult rmResult =
                        processExecutor.execute(List.of("docker", "network", "rm", networkName), null, null);
                if (rmResult.exitCode() != 0) {
                    throw new IllegalStateException(
                            "docker network rm " + networkName + ": " + new String(rmResult.output()).trim());
                }
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException("Failed to remove docker network: " + networkName, e);
            }
        }
        verifyGone(envId);
    }

    /**
     * Throws when any provider-owned element for this environment remains, so a failed
     * teardown surfaces instead of being logged away and rediscovered by the sweep. A
     * leftover is confirmed against the listing as well as the deterministic names, so a
     * resource with an unexpected name is still caught.
     */
    private void verifyGone(String envId) {
        Set<String> leftovers = new LinkedHashSet<>();
        if (resolveRunnerRef(envId) != null) {
            leftovers.add(runnerName(envId));
        }
        if (ownsContainer(dindName(envId))) {
            leftovers.add(dindName(envId));
        }
        if (ownsNetwork(networkName(envId))) {
            leftovers.add(networkName(envId));
        }
        try {
            UUID id = UUID.fromString(envId);
            if (listActiveEnvIds().contains(id)) {
                leftovers.add("listed-active:" + envId);
            }
        } catch (IllegalArgumentException e) {
            logger.debug("Skipping listing check for non-UUID env key {}", envId);
        } catch (RuntimeException e) {
            logger.warn("Teardown verification listing failed for environment {}: {}", envId, e.getMessage());
        }
        if (!leftovers.isEmpty()) {
            throw new IllegalStateException(
                    "Teardown incomplete for environment " + envId + "; remaining: " + String.join(", ", leftovers));
        }
    }

    private boolean ownsNetwork(String networkName) {
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of(
                            "docker",
                            "network",
                            "inspect",
                            "--format",
                            "{{index .Labels \"kratis.instance.id\"}}",
                            networkName),
                    null,
                    null);
            if (result.exitCode() != 0) {
                return false;
            }
            return instanceId.equals(new String(result.output()).trim());
        } catch (IOException | InterruptedException e) {
            logger.debug("Failed to inspect ownership of network {}: {}", networkName, e.getMessage());
            return false;
        }
    }

    private Set<String> listAttachedContainers(String networkName) {
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of(
                            "docker",
                            "network",
                            "inspect",
                            "--format",
                            "{{range $k, $v := .Containers}}{{$v.Name}} {{end}}",
                            networkName),
                    null,
                    null);
            if (result.exitCode() != 0) {
                return Set.of();
            }
            String output = new String(result.output()).trim();
            if (output.isEmpty()) {
                return Set.of();
            }
            Set<String> names = new LinkedHashSet<>();
            for (String name : output.split("\\s+")) {
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
            return names;
        } catch (IOException | InterruptedException e) {
            logger.debug("Failed to list attached containers for network {}: {}", networkName, e.getMessage());
            return Set.of();
        }
    }

    private void forceDisconnectAll(String networkName) {
        for (String container : listAttachedContainers(networkName)) {
            try {
                processExecutor.execute(
                        List.of("docker", "network", "disconnect", "-f", networkName, container), null, null);
            } catch (IOException | InterruptedException e) {
                logger.debug(
                        "Failed to disconnect container {} from network {}: {}",
                        container,
                        networkName,
                        e.getMessage());
            }
        }
    }

    /** Copies the sidecar's log file out of the container so abnormal teardowns leave a trace. */
    private void extractAndLogSidecarLogs(String runnerRef) {
        try {
            Path tempLog = Files.createTempFile("kratis-sidecar-", ".log");
            try {
                ProcessExecutor.ProcessResult cpResult = processExecutor.execute(
                        List.of(
                                "docker",
                                "cp",
                                runnerRef + ":" + sandboxProperties.getSidecarLog(),
                                tempLog.toString()),
                        null,
                        null);
                if (cpResult.exitCode() == 0) {
                    String logs = Files.readString(tempLog);
                    if (!logs.isBlank()) {
                        logger.info("Sidecar logs for container {}:\n{}", runnerRef, logs);
                    } else {
                        logger.info("Sidecar log file is empty for container {}", runnerRef);
                    }
                } else {
                    logger.warn(
                            "Failed to extract sidecar log file from container {} (exit code {}): {}",
                            runnerRef,
                            cpResult.exitCode(),
                            new String(cpResult.output()));
                }
            } finally {
                Files.deleteIfExists(tempLog);
            }
        } catch (Exception e) {
            logger.warn("Failed to extract container logs for {}: {}", runnerRef, e.getMessage());
        }
    }
}
