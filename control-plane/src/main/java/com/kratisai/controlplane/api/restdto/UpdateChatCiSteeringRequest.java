package com.kratisai.controlplane.api.restdto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

@Schema(description = "Request payload toggling automatic CI failure steering for a topic")
public record UpdateChatCiSteeringRequest(
        @Schema(
                description = "When true, failed open-PR checks wake the sandbox and steer the agent automatically",
                example = "false")
        @NotNull(message = "autoSteerCiFailures is required")
        @JsonProperty("autoSteerCiFailures")
        Boolean autoSteerCiFailures) {}
