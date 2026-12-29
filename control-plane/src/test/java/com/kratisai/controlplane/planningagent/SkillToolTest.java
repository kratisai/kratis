package com.kratisai.controlplane.planningagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.service.SkillCatalogService;
import com.kratisai.controlplane.service.SkillDefinition;
import com.kratisai.controlplane.service.SkillSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

class SkillToolTest {

    private static final UUID TEAM_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    private SkillCatalogService skillCatalogService;
    private SkillTool skillTool;
    private ToolContext toolContext;

    @BeforeEach
    void setUp() {
        skillCatalogService = mock(SkillCatalogService.class);
        skillTool = new SkillTool(skillCatalogService);
        toolContext = new ToolContext(Map.of("teamId", TEAM_ID));
    }

    @Test
    void readSkillReturnsInstructionsForKnownPlanningSkill() {
        SkillDefinition skill = skill("writing-a-spec");
        when(skillCatalogService.list(TEAM_ID, SkillScope.PLANNING)).thenReturn(List.of(skill));
        when(skillCatalogService.readInstructions(skill)).thenReturn(Optional.of("# Write a SPEC"));

        String result = skillTool.readSkill("writing-a-spec", toolContext);

        assertThat(result).isEqualTo("# Write a SPEC");
        verify(skillCatalogService).list(TEAM_ID, SkillScope.PLANNING);
    }

    @Test
    void readSkillReturnsNotFoundForUnknownName() {
        when(skillCatalogService.list(TEAM_ID, SkillScope.PLANNING)).thenReturn(List.of());

        String result = skillTool.readSkill("missing", toolContext);

        assertThat(result).isEqualTo("Skill not found: missing. Use a name from the available skills list.");
    }

    @Test
    void readSkillReturnsNotFoundForAgentOnlySkill() {
        when(skillCatalogService.list(TEAM_ID, SkillScope.PLANNING)).thenReturn(List.of(skill("writing-a-spec")));

        String result = skillTool.readSkill("sandbox-playwright-e2e", toolContext);

        assertThat(result)
                .isEqualTo("Skill not found: sandbox-playwright-e2e. Use a name from the available skills list.");
    }

    @Test
    void readSkillReturnsErrorWhenInstructionsAreUnreadable() {
        SkillDefinition skill = skill("writing-a-spec");
        when(skillCatalogService.list(TEAM_ID, SkillScope.PLANNING)).thenReturn(List.of(skill));
        when(skillCatalogService.readInstructions(skill)).thenReturn(Optional.empty());

        String result = skillTool.readSkill("writing-a-spec", toolContext);

        assertThat(result).isEqualTo("Skill writing-a-spec has no readable SKILL.md.");
    }

    private static SkillDefinition skill(String name) {
        return new SkillDefinition(name, "Skill description", Path.of(name), SkillSource.INSTALLATION);
    }
}
