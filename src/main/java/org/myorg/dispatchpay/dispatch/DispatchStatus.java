package org.myorg.dispatchpay.dispatch;

/**
 * Runtime lifecycle of a dispatch: {@code DRAFT → CONFIRMED}, and {@code CONFIRMED → REVERSED} once
 * every line is reversed in full. Only a draft can be cancelled; a confirmed dispatch is reversed.
 */
public enum DispatchStatus {
    DRAFT, CONFIRMED, REVERSED, CANCELLED
}
