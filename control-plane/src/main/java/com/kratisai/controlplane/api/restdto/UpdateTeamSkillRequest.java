package com.kratisai.controlplane.api.restdto;

import com.kratisai.controlplane.model.SkillScope;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Partial update of team skill availability and scope")
public record UpdateTeamSkillRequest(
        @Schema(description = "Whether the skill is available to executions", example = "true")
        Boolean enabled,

        @Schema(description = "Which agent scope can use the skill")
        SkillScope scope) {}
