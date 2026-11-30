package org.myorg.dispatchpay.dispatch;

/** Why part of a returned line was not restocked at inspection; {@code OTHER} needs a note. */
public enum WriteOffReason {
    DAMAGED, EXPIRED, DEFECTIVE, WRONG_ITEM, OTHER
}
