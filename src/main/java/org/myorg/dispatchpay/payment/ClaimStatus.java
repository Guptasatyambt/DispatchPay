package org.myorg.dispatchpay.payment;

/** Where a payment claim is. No status of a claim ever changes what a customer owes. */
public enum ClaimStatus {

    SUBMITTED,
    /**
     * Answered by a cash receipt, a cheque or an assigned bank credit; it can no longer be withdrawn.
     * Reversing the receipt, returning the cheque or unassigning the credit makes it SUBMITTED again.
     */
    RECEIVED,
    /** Taken back by its submitter or the owner; its reference may be claimed again. */
    WITHDRAWN
}
