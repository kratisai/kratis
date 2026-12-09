package com.kratisai.controlplane.api.restdto;

import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;

public record LatestPullRequestStatusDto(
        Long prNumber,
        PublishedPrStatus prStatus,
        String prUrl,
        String headBranch,
        String baseBranch,
        PrChecksState prChecksState) {}
