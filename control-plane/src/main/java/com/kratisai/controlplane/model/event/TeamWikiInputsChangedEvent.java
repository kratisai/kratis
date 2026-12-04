package com.kratisai.controlplane.model.event;

import java.util.UUID;

/** Published when a team's wiki inputs change outside repository ingestion. */
public record TeamWikiInputsChangedEvent(UUID teamId, String reason) {}
