package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonValue;

/** Wire values for the client execution_activity activityType. */
public enum ActivityType {
    THINKING("THINKING"),
    RESEARCH("RESEARCH"),
    EDITED("EDITED"),
    END_TURN("END_TURN"),
    SLEEP("SLEEP"),
    RESUME("RESUME"),
    COMMAND("COMMAND"),
    MESSAGE("MESSAGE"),
    ELICITATION("ELICITATION"),
    PLAN("PLAN"),
    ERROR("ERROR"),
    WARNING("WARNING"),
    PUBLISH("PUBLISH"),
    ATTACHMENT("ATTACHMENT"),
    PREVIEW("PREVIEW");

    private final String value;

    ActivityType(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }

    public boolean isTransient() {
        return this == SLEEP || this == RESUME || this == END_TURN;
    }

    public static ActivityType fromString(String val) {
        for (ActivityType type : values()) {
            if (type.value.equalsIgnoreCase(val) || type.name().equalsIgnoreCase(val)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown activity type: " + val);
    }
}
