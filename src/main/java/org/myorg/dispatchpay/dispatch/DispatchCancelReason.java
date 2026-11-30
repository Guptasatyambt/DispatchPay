package org.myorg.dispatchpay.dispatch;

/** Why a draft dispatch was cancelled; {@code OTHER} needs a note. */
public enum DispatchCancelReason {
    NOT_NEEDED, DUPLICATE, WRONG_DETAILS, OUT_OF_STOCK, OTHER
}
