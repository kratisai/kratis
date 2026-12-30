package com.kratisai.controlplane.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.service.ProcessExecutor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;

/**
 * Waits for a real sandbox {@link ExecutionEnvironment} to reach {@link EnvironmentStatus#CONNECTED},
 * failing promptly on {@link EnvironmentStatus#SLEEPING} or {@link EnvironmentStatus#TERMINATED}
 * and attaching persisted execution activities plus the sidecar log on failure or timeout.
 */
final class SandboxConnectionAwaiter {

    private static final String SIDECAR_LOG_LOC = new SandboxProperties().getSidecarLog();
    private static final int MAX_SIDECAR_LOG_CHARS = 8_000;

    private SandboxConnectionAwaiter() {}

    static void awaitConnected(
            UUID envId,
            Duration timeout,
            ExecutionEnvironmentRepository environmentRepository,
            SandboxExecutionRepository executionRepository,
            SandboxExecutionActivityRepository activityRepository,
            ProcessExecutor processExecutor) {
        AtomicReference<EnvironmentStatus> observedStatus = new AtomicReference<>();
        try {
            Awaitility.await("environment " + envId + " to reach CONNECTED")
                    .atMost(timeout.toMillis(), TimeUnit.MILLISECONDS)
                    .pollDelay(Duration.ZERO)
                    .pollInterval(Duration.ofMillis(500))
                    .until(() -> {
                        Optional<ExecutionEnvironment> envOpt = environmentRepository.findById(envId);
                        if (envOpt.isEmpty()) {
                            observedStatus.set(null);
                            return true;
                        }
                        EnvironmentStatus status = envOpt.get().getStatus();
                        observedStatus.set(status);
                        return status == EnvironmentStatus.CONNECTED
                                || status == EnvironmentStatus.SLEEPING
                                || status == EnvironmentStatus.TERMINATED;
                    });
        } catch (ConditionTimeoutException e) {
            String diagnostics = buildDiagnostics(
                    envId, observedStatus.get(), executionRepository, activityRepository, processExecutor);
            throw new AssertionError(
                    "Timed out waiting for environment " + envId + " to reach CONNECTED.\n" + diagnostics, e);
        }

        EnvironmentStatus finalStatus = observedStatus.get();
        if (finalStatus != EnvironmentStatus.CONNECTED) {
            String diagnostics =
                    buildDiagnostics(envId, finalStatus, executionRepository, activityRepository, processExecutor);
            assertThat(finalStatus)
                    .as("Environment %s failed to reach CONNECTED.\n%s", envId, diagnostics)
                    .isEqualTo(EnvironmentStatus.CONNECTED);
        }
    }

    private static String buildDiagnostics(
            UUID envId,
            EnvironmentStatus status,
            SandboxExecutionRepository executionRepository,
            SandboxExecutionActivityRepository activityRepository,
            ProcessExecutor processExecutor) {
        StringBuilder sb = new StringBuilder();
        sb.append("envId=").append(envId).append(", envStatus=").append(status);

        Optional<SandboxExecution> latestExec = executionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(envId);
        if (latestExec.isPresent()) {
            SandboxExecution exec = latestExec.get();
            sb.append(", executionId=")
                    .append(exec.getId())
                    .append(", executionStatus=")
                    .append(exec.getStatus());
            List<SandboxExecutionActivity> activities =
                    activityRepository.findByExecutionIdOrderBySequenceAsc(exec.getId());
            if (!activities.isEmpty()) {
                sb.append("\nActivities:\n");
                sb.append(activities.stream()
                        .map(a -> "  [%d] %s (%s): %s"
                                .formatted(a.getSequence(), a.getActivityType(), a.getStatus(), a.getDescription()))
                        .collect(Collectors.joining("\n")));
            }
        } else {
            sb.append(", execution=none");
        }

        String sidecarLog = extractSidecarLog(envId, processExecutor);
        if (!sidecarLog.isBlank()) {
            if (sidecarLog.length() > MAX_SIDECAR_LOG_CHARS) {
                sidecarLog = "...(truncated)...\n" + sidecarLog.substring(sidecarLog.length() - MAX_SIDECAR_LOG_CHARS);
            }
            sb.append("\nSidecar log:\n").append(sidecarLog);
        } else {
            sb.append("\nSidecar log: <unavailable>");
        }
        return sb.toString();
    }

    private static String extractSidecarLog(UUID envId, ProcessExecutor processExecutor) {
        Path tempLog;
        try {
            tempLog = Files.createTempFile("kratis-sidecar-", ".log");
        } catch (IOException e) {
            return "";
        }
        try {
            ProcessExecutor.ProcessResult result = processExecutor.execute(
                    List.of("docker", "cp", "kratis-sandbox-" + envId + ":" + SIDECAR_LOG_LOC, tempLog.toString()),
                    null,
                    null);
            if (result.exitCode() != 0) {
                return "";
            }
            return Files.readString(tempLog);
        } catch (Exception e) {
            return "";
        } finally {
            try {
                Files.deleteIfExists(tempLog);
            } catch (IOException e) {
                // ignore
            }
        }
    }
}
