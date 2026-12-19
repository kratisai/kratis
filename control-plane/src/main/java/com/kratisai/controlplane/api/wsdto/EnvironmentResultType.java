package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.HashMap;
import java.util.Map;

public enum EnvironmentResultType {
    ENV_REGISTER("env_register"),
    ENV_HEARTBEAT("env_heartbeat"),
    ENV_DIFF_MANIFEST("env_diff_manifest"),
    ENV_DIFF_SECTIONS("env_diff_sections"),
    ENV_PREVIEW("env_preview"),
    ENV_ATTACHMENT("env_attachment"),
    ENV_PR_ACTIVITY("env_pr_activity"),
    ENV_PR_ACTIVITY_ITEM("env_pr_activity_item"),
    ENV_TEAM_SKILL_LIST("env_team_skill_list"),
    ENV_TEAM_SKILL_SHOW("env_team_skill_show");

    private static final Map<String, EnvironmentResultType> BY_WIRE = new HashMap<>();

    static {
        for (EnvironmentResultType type : values()) {
            BY_WIRE.put(type.wire, type);
        }
    }

    private final String wire;

    EnvironmentResultType(String wire) {
        this.wire = wire;
    }

    @JsonValue
    public String getWire() {
        return wire;
    }

    @JsonCreator
    public static EnvironmentResultType fromWire(String wire) {
        EnvironmentResultType type = BY_WIRE.get(wire);
        if (type == null) {
            throw new IllegalArgumentException("Unknown environment result type: " + wire);
        }
        return type;
    }
}
