package org.myorg.dispatchpay.payment;

/** Where a payment claim is. No status of a claim ever changes what a customer owes. */
public enum ClaimStatus {

    SUBMITTED,
    /** Taken back by its submitter or the owner; its reference may be claimed again. */
    WITHDRAWN
}
