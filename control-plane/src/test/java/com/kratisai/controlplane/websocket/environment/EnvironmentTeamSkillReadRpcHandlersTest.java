package com.kratisai.controlplane.websocket.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResultType;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload.TeamSkillList;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload.TeamSkillShow;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamSkill;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.service.EnvironmentSessionRegistry;
import com.kratisai.controlplane.service.TeamSkillService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
class EnvironmentTeamSkillReadRpcHandlersTest {

    private static final UUID ENV_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID TEAM_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");

    @Mock
    private EnvironmentSessionRegistry sessionRegistry;

    @Mock
    private ExecutionEnvironmentRepository environmentRepository;

    @Mock
    private TeamSkillService teamSkillService;

    private EnvironmentTeamSkillListRpcHandler listHandler;
    private EnvironmentTeamSkillShowRpcHandler showHandler;

    @BeforeEach
    void setUp() {
        listHandler = new EnvironmentTeamSkillListRpcHandler(sessionRegistry, environmentRepository, teamSkillService);
        showHandler = new EnvironmentTeamSkillShowRpcHandler(sessionRegistry, environmentRepository, teamSkillService);
    }

    private void sessionResolvesTeam() {
        when(sessionRegistry.getEnvironmentId("ws-1")).thenReturn(Optional.of(ENV_ID));
        when(environmentRepository.findById(ENV_ID)).thenReturn(Optional.of(environment()));
    }

    private ExecutionEnvironment environment() {
        Team team = new Team();
        team.setId(TEAM_ID);
        ExecutionEnvironment env = new ExecutionEnvironment();
        env.setId(ENV_ID);
        env.setTeam(team);
        return env;
    }

    private static TeamSkill skill(String name, String description) {
        TeamSkill skill = new TeamSkill();
        skill.setId(UUID.randomUUID());
        skill.setTeam(new Team());
        skill.setName(name);
        skill.setDescription(description);
        skill.setBlobPath("skills/teams/" + TEAM_ID + "/" + name + ".tar.gz");
        skill.setChecksumSha256("a".repeat(64));
        skill.setEnabled(true);
        skill.setCreatedAt(Instant.parse("2026-11-20T09:00:00Z"));
        skill.setUpdatedAt(Instant.parse("2026-12-01T10:30:00Z"));
        return skill;
    }

    @Test
    void listReturnsEnabledSkillsForSessionTeam() {
        sessionResolvesTeam();
        when(teamSkillService.listEnabledSkills(TEAM_ID, SkillScope.AGENT))
                .thenReturn(List.of(skill("conventional-commits", "Write conventional commits")));

        Flux<EnvironmentResponsePayload> result = listHandler.handle("ws-1", 1L, new TeamSkillList(null));

        StepVerifier.create(result)
                .assertNext(payload -> {
                    EnvironmentResponsePayload.TeamSkillListResult listed =
                            (EnvironmentResponsePayload.TeamSkillListResult) payload;
                    assertThat(listed.type()).isEqualTo(EnvironmentResultType.ENV_TEAM_SKILL_LIST);
                    assertThat(listed.skills()).hasSize(1);
                    assertThat(listed.skills().get(0).name()).isEqualTo("conventional-commits");
                    assertThat(listed.skills().get(0).description()).isEqualTo("Write conventional commits");
                    assertThat(listed.skills().get(0).updatedAt()).isEqualTo("2026-12-01T10:30:00Z");
                })
                .verifyComplete();
        verify(teamSkillService).listEnabledSkills(TEAM_ID, SkillScope.AGENT);
    }

    @Test
    void listRequiresRegisteredSession() {
        when(sessionRegistry.getEnvironmentId("ws-1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> listHandler.handle("ws-1", 1L, new TeamSkillList(null)))
                .isInstanceOf(RpcErrorException.class);
    }

    @Test
    void showReturnsSkillMetadata() {
        sessionResolvesTeam();
        when(teamSkillService.findSkillByName(TEAM_ID, "conventional-commits", SkillScope.AGENT))
                .thenReturn(Optional.of(skill("conventional-commits", "Write conventional commits")));

        Flux<EnvironmentResponsePayload> result =
                showHandler.handle("ws-1", 1L, new TeamSkillShow(null, "conventional-commits"));

        StepVerifier.create(result)
                .assertNext(payload -> {
                    EnvironmentResponsePayload.TeamSkillShowResult shown =
                            (EnvironmentResponsePayload.TeamSkillShowResult) payload;
                    assertThat(shown.name()).isEqualTo("conventional-commits");
                    assertThat(shown.enabled()).isTrue();
                    assertThat(shown.checksumSha256()).isEqualTo("a".repeat(64));
                    assertThat(shown.createdAt()).isEqualTo("2026-11-20T09:00:00Z");
                    assertThat(shown.updatedAt()).isEqualTo("2026-12-01T10:30:00Z");
                })
                .verifyComplete();
        verify(teamSkillService).findSkillByName(TEAM_ID, "conventional-commits", SkillScope.AGENT);
    }

    @Test
    void showRejectsUnknownSkill() {
        sessionResolvesTeam();
        when(teamSkillService.findSkillByName(TEAM_ID, "missing", SkillScope.AGENT))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> showHandler.handle("ws-1", 1L, new TeamSkillShow(null, "missing")))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("missing"));
    }

    @Test
    void showRejectsInvalidName() {
        assertThatThrownBy(() -> new TeamSkillShow(null, "Not_A_Skill")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void handlersDeclareMethodAndPayloadType() {
        assertThat(listHandler.getMethodName()).isEqualTo("env.team_skill_list");
        assertThat(listHandler.getPayloadType()).isEqualTo(TeamSkillList.class);
        assertThat(showHandler.getMethodName()).isEqualTo("env.team_skill_show");
        assertThat(showHandler.getPayloadType()).isEqualTo(TeamSkillShow.class);
    }
}
