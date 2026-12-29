package com.kratisai.controlplane.planningagent;

import com.kratisai.controlplane.agentloop.KratisTool;
import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.service.SkillCatalogService;
import com.kratisai.controlplane.service.SkillDefinition;
import java.util.Optional;
import java.util.UUID;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class SkillTool {

    private final SkillCatalogService skillCatalogService;

    public SkillTool(SkillCatalogService skillCatalogService) {
        this.skillCatalogService = skillCatalogService;
    }

    @KratisTool(
            name = "read_skill",
            description = "Read the SKILL.md instructions for a planning skill listed in the system prompt. "
                    + "Read a skill before you do work that matches its description.")
    public String readSkill(
            @ToolParam(description = "Exact skill name from the available skills list") String name,
            ToolContext toolContext) {
        UUID teamId = (UUID) toolContext.getContext().get("teamId");
        Optional<SkillDefinition> skill = skillCatalogService.list(teamId, SkillScope.PLANNING).stream()
                .filter(candidate -> candidate.name().equals(name))
                .findFirst();
        if (skill.isEmpty()) {
            return "Skill not found: " + name + ". Use a name from the available skills list.";
        }
        return skillCatalogService.readInstructions(skill.get()).orElse("Skill " + name + " has no readable SKILL.md.");
    }
}
