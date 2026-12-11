package org.myorg.dispatchpay.payment;

/** Where a cheque is. Only a CLEARED cheque counts toward what its customer owes. */
public enum ChequeStatus {

    /** Received (possibly post-dated), not yet cleared: changes nothing a customer owes. */
    PENDING,
    /** Cleared by the bank; its payment counts and may be allocated. */
    CLEARED,
    /** Came back unpaid; a cleared one's payment is reversed. May be presented again. */
    RETURNED
}
