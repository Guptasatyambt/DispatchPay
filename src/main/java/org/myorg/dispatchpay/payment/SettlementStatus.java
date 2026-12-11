package org.myorg.dispatchpay.payment;

/** Whether a payment item counts toward what a customer owes. */
public enum SettlementStatus {

    /** Counts toward no customer: a pending cheque, an unassigned credit. */
    UNSETTLED,
    /** Lowers its customer's balance. */
    SETTLED,
    /** Settled once, then reversed: a reversed cash receipt, a cheque returned after clearing. */
    REVERSED
}
