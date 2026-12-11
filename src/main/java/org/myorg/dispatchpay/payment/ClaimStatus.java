package org.myorg.dispatchpay.payment;

/** Where a payment claim is. No status of a claim ever changes what a customer owes. */
public enum ClaimStatus {

    SUBMITTED,
    /**
     * Answered by a cash receipt or a cheque; it can no longer be withdrawn. Reversing the receipt or
     * returning the cheque makes it SUBMITTED again.
     */
    RECEIVED,
    /** Taken back by its submitter or the owner; its reference may be claimed again. */
    WITHDRAWN
}
