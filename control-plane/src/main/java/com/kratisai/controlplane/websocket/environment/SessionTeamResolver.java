package com.kratisai.controlplane.websocket.environment;

import com.kratisai.controlplane.api.wsdto.JsonRpcError;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.service.EnvironmentSessionRegistry;
import java.util.UUID;

/** Resolves the team an environment (sidecar) session is authenticated for. */
final class SessionTeamResolver {

    private SessionTeamResolver() {}

    static UUID resolveTeamId(
            String sessionId,
            EnvironmentSessionRegistry sessionRegistry,
            ExecutionEnvironmentRepository environmentRepository) {
        UUID envId = sessionRegistry
                .getEnvironmentId(sessionId)
                .orElseThrow(() -> new RpcErrorException(
                        JsonRpcError.error(-32001, "Registration required", "Environment session not registered")));
        ExecutionEnvironment env = environmentRepository
                .findById(envId)
                .orElseThrow(() -> new RpcErrorException(
                        JsonRpcError.error(-32002, "Environment not found", "Environment not found in repository")));
        return env.getTeam().getId();
    }
}
