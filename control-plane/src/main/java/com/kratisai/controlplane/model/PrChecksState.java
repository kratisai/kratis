package com.kratisai.controlplane.model;

/** Overall state of the CI / review checks for the head commit of a published pull request. */
public enum PrChecksState {
    NONE,
    PENDING,
    PASSED,
    FAILED
}
