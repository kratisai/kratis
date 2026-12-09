package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

/** Structured question presented to the user in a HITL elicitation/consultation. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record HitlQuestion(
        @JsonProperty("id") String id,
        @JsonProperty("title") String title,
        @JsonProperty("description") String description,
        @JsonProperty("required") Boolean required,
        @JsonProperty("options") List<HitlQuestionOption> options) {

    public HitlQuestion {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(title, "title is required");
        options = options != null ? List.copyOf(options) : List.of();
    }
}
