package org.myorg.dispatchpay.dispatch;

/** Why a confirmed dispatch was reversed; {@code OTHER} needs a note. */
public enum ReversalReason {
    WRONG_ENTRY, WRONG_CUSTOMER, WRONG_QUANTITY, NOT_DELIVERED, OTHER
}
