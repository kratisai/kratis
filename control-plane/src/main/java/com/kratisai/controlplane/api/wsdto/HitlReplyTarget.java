package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Pull-request thread/comment target and body posted by the control plane when a reply option is selected. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record HitlReplyTarget(
        @JsonProperty("prNumber") Long prNumber,
        @JsonProperty("threadId") String threadId,
        @JsonProperty("commentId") String commentId,
        @JsonProperty("generalComment") Boolean generalComment,
        @JsonProperty("body") String body) {}
