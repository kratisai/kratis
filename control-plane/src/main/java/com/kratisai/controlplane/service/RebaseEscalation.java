package com.kratisai.controlplane.service;

import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.SandboxExecutionStatus;

public final class RebaseEscalation {

    private RebaseEscalation() {}

    public static boolean canEscalate(SandboxExecutionStatus execution, EnvironmentStatus environment) {
        return (execution == SandboxExecutionStatus.RUNNING || execution == SandboxExecutionStatus.IDLE)
                && (environment == EnvironmentStatus.CONNECTED
                        || environment == EnvironmentStatus.SLEEPING
                        || environment == EnvironmentStatus.PENDING_CONNECT);
    }
}
