package org.myorg.dispatchpay.payment;

/** Where a verified bank credit is. Only an ASSIGNED or LINKED credit has settled a payment. */
public enum BankCreditStatus {

    /** May repeat a credit already imported; waits to be confirmed or marked a duplicate. */
    NEEDS_REVIEW,
    /** Verified money of no customer yet. */
    UNASSIGNED,
    /** Assigned to a customer: its BANK_CREDIT payment lowers that customer's balance. */
    ASSIGNED,
    /** The bank credit of a cleared cheque: it settled that cheque's payment. */
    LINKED,
    /** Marked a repeat of another credit; settles nothing. */
    DUPLICATE
}
