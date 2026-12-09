package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

/** One selectable radio option inside a structured {@link HitlQuestion}. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record HitlQuestionOption(
        @JsonProperty("id") String id,
        @JsonProperty("label") String label,
        @JsonProperty("description") String description,
        @JsonProperty("kind") QuestionOptionKind kind,
        @JsonProperty("reply") HitlReplyTarget reply) {

    public HitlQuestionOption {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(label, "label is required");
        Objects.requireNonNull(kind, "kind is required");
    }
}
