package com.kratisai.controlplane.websocket.environment;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.TeamSkillListResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.TeamSkillSummary;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.model.TeamSkill;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.service.EnvironmentSessionRegistry;
import com.kratisai.controlplane.service.TeamSkillService;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

/**
 * Handles {@code env.team_skill_list}: lists the enabled team skills of the team the session's
 * environment belongs to, sorted by name.
 */
@Component
public class EnvironmentTeamSkillListRpcHandler
        implements EnvironmentRpcHandler<EnvironmentRpcPayload.TeamSkillList, EnvironmentResponsePayload> {

    private final EnvironmentSessionRegistry sessionRegistry;
    private final ExecutionEnvironmentRepository environmentRepository;
    private final TeamSkillService teamSkillService;

    public EnvironmentTeamSkillListRpcHandler(
            EnvironmentSessionRegistry sessionRegistry,
            ExecutionEnvironmentRepository environmentRepository,
            TeamSkillService teamSkillService) {
        this.sessionRegistry = sessionRegistry;
        this.environmentRepository = environmentRepository;
        this.teamSkillService = teamSkillService;
    }

    @Override
    public String getMethodName() {
        return EnvironmentRpcPayload.TeamSkillList.METHOD;
    }

    @Override
    public Class<EnvironmentRpcPayload.TeamSkillList> getPayloadType() {
        return EnvironmentRpcPayload.TeamSkillList.class;
    }

    @Override
    @Transactional(readOnly = true)
    public Flux<EnvironmentResponsePayload> handle(
            String sessionId, Object requestId, EnvironmentRpcPayload.TeamSkillList params) {
        UUID teamId = SessionTeamResolver.resolveTeamId(sessionId, sessionRegistry, environmentRepository);
        List<TeamSkillSummary> skills = teamSkillService.listEnabledSkills(teamId, SkillScope.AGENT).stream()
                .map(EnvironmentTeamSkillListRpcHandler::summary)
                .toList();
        return Flux.just(new TeamSkillListResult(skills));
    }

    private static TeamSkillSummary summary(TeamSkill skill) {
        return new TeamSkillSummary(
                skill.getName(),
                skill.getDescription(),
                skill.isEnabled(),
                skill.getUpdatedAt() == null ? null : skill.getUpdatedAt().toString());
    }
}
