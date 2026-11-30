package org.myorg.dispatchpay.dispatch;

/** A return is {@code RECEIVED} with no stock effect, then {@code INSPECTED}, when restocking is posted. */
public enum ReturnStatus {
    RECEIVED, INSPECTED
}
