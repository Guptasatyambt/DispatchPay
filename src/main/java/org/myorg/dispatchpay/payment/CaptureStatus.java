package org.myorg.dispatchpay.payment;

/** Where the money itself is. */
public enum CaptureStatus {

    /** Cash in a member's hands. */
    RECEIVED,
    /** A cheque in hand that the bank has not cleared. */
    PENDING_CLEARANCE,
    /** In the business's bank: a cleared cheque or a statement credit. */
    CLEARED,
    /** A cheque the bank returned unpaid. */
    RETURNED
}
