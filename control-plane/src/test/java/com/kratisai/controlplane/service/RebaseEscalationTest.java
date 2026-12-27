package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import org.junit.jupiter.api.Test;

class RebaseEscalationTest {

    @Test
    void canEscalate_coversEveryExecutionAndEnvironmentStatus() {
        for (SandboxExecutionStatus execution : SandboxExecutionStatus.values()) {
            for (EnvironmentStatus environment : EnvironmentStatus.values()) {
                boolean expected =
                        (execution == SandboxExecutionStatus.RUNNING || execution == SandboxExecutionStatus.IDLE)
                                && (environment == EnvironmentStatus.CONNECTED
                                        || environment == EnvironmentStatus.SLEEPING
                                        || environment == EnvironmentStatus.PENDING_CONNECT);
                assertThat(RebaseEscalation.canEscalate(execution, environment))
                        .as("execution=%s environment=%s", execution, environment)
                        .isEqualTo(expected);
            }
        }
    }
}
