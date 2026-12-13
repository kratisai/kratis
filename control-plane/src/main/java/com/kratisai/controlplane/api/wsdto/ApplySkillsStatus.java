package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonValue;

/** Result status for env.apply_skills. */
public enum ApplySkillsStatus {
    APPLIED("applied"),
    FAILED("failed");

    private final String value;

    ApplySkillsStatus(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }
}
