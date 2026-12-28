package com.kratisai.controlplane.agentloop;

/** Signals that a turn was hard-cancelled; it must not be retried or fed back to the model. */
public class ReActLoopCancelledException extends RuntimeException {

    public ReActLoopCancelledException(String message) {
        super(message);
    }
}
