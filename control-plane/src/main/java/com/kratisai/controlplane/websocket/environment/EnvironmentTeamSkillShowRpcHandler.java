package com.kratisai.controlplane.websocket.environment;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.TeamSkillShowResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResultType;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcError;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.model.TeamSkill;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.service.EnvironmentSessionRegistry;
import com.kratisai.controlplane.service.TeamSkillService;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

/**
 * Handles {@code env.team_skill_show}: returns the metadata of one team skill of the team the
 * session's environment belongs to.
 */
@Component
public class EnvironmentTeamSkillShowRpcHandler
        implements EnvironmentRpcHandler<EnvironmentRpcPayload.TeamSkillShow, EnvironmentResponsePayload> {

    private final EnvironmentSessionRegistry sessionRegistry;
    private final ExecutionEnvironmentRepository environmentRepository;
    private final TeamSkillService teamSkillService;

    public EnvironmentTeamSkillShowRpcHandler(
            EnvironmentSessionRegistry sessionRegistry,
            ExecutionEnvironmentRepository environmentRepository,
            TeamSkillService teamSkillService) {
        this.sessionRegistry = sessionRegistry;
        this.environmentRepository = environmentRepository;
        this.teamSkillService = teamSkillService;
    }

    @Override
    public String getMethodName() {
        return EnvironmentRpcPayload.TeamSkillShow.METHOD;
    }

    @Override
    public Class<EnvironmentRpcPayload.TeamSkillShow> getPayloadType() {
        return EnvironmentRpcPayload.TeamSkillShow.class;
    }

    @Override
    @Transactional(readOnly = true)
    public Flux<EnvironmentResponsePayload> handle(
            String sessionId, Object requestId, EnvironmentRpcPayload.TeamSkillShow params) {
        UUID teamId = SessionTeamResolver.resolveTeamId(sessionId, sessionRegistry, environmentRepository);
        TeamSkill skill = teamSkillService
                .findSkillByName(teamId, params.name(), SkillScope.AGENT)
                .orElseThrow(() ->
                        new RpcErrorException(JsonRpcError.InvalidParams("Team skill not found: " + params.name())));
        return Flux.just(new TeamSkillShowResult(
                EnvironmentResultType.ENV_TEAM_SKILL_SHOW,
                skill.getName(),
                skill.getDescription(),
                skill.isEnabled(),
                skill.getChecksumSha256(),
                skill.getCreatedAt() == null ? null : skill.getCreatedAt().toString(),
                skill.getUpdatedAt() == null ? null : skill.getUpdatedAt().toString()));
    }
}
