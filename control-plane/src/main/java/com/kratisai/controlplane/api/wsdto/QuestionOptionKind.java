package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** Semantic kind of an option in a structured HITL question. */
public enum QuestionOptionKind {
    DECISION("decision"),
    REPLY("reply"),
    CUSTOM("custom");

    private final String value;

    QuestionOptionKind(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }

    @JsonCreator
    public static QuestionOptionKind fromString(String val) {
        for (QuestionOptionKind kind : values()) {
            if (kind.value.equalsIgnoreCase(val) || kind.name().equalsIgnoreCase(val)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("Unknown question option kind: " + val);
    }
}
