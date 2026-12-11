package org.myorg.dispatchpay.payment;

/** What kind of money arrived. Codes are stored: rename or remove one only with a data migration. */
public enum PaymentKind {

    CASH,
    /** A cleared cheque; one payment per clearance of a cheque receipt. */
    CHEQUE,
    /** A verified bank credit assigned to a customer; one payment per assignment. */
    BANK_CREDIT
}
