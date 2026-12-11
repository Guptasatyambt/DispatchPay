package org.myorg.dispatchpay.voice;

/**
 * Lifecycle of a voice command: {@code RECEIVED} (waiting for extraction) becomes a proposal
 * ({@code NEEDS_CLARIFICATION} / {@code READY_TO_CONFIRM}), an answer ({@code ANSWERED}, read-only
 * queries) or a dead end ({@code NEEDS_SPLIT}, {@code UNSUPPORTED}, {@code FAILED}); a confirmed
 * proposal is {@code EXECUTED}. {@code CANCELLED} and {@code EXPIRED} end it without effect.
 */
public enum VoiceStatus {
    RECEIVED, NEEDS_CLARIFICATION, READY_TO_CONFIRM, ANSWERED, NEEDS_SPLIT, UNSUPPORTED, FAILED, EXECUTED,
    CANCELLED, EXPIRED;

    /** Nothing more can happen to it. */
    public boolean ended() {
        return this != RECEIVED && this != NEEDS_CLARIFICATION && this != READY_TO_CONFIRM;
    }
}
