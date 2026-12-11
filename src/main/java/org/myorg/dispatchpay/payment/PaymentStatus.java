package org.myorg.dispatchpay.payment;

/** Whether a payment counts toward what its customer owes. */
public enum PaymentStatus {

    /** Counts: the customer's balance is lower by its amount. */
    SETTLED,
    /** Reversed by a linked reversal; no longer counts and its allocations are reversed. */
    REVERSED
}
