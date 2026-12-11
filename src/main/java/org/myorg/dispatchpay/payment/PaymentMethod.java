package org.myorg.dispatchpay.payment;

/** How a payer says they paid. Codes are stored: rename or remove one only with a data migration. */
public enum PaymentMethod {

    UPI,
    /** NEFT, RTGS or IMPS. */
    BANK_TRANSFER,
    CHEQUE,
    CASH,
    OTHER;

    /** Whether a claim must give a reference: the UTR, transaction id or cheque number. */
    boolean needsReference() {
        return this == UPI || this == BANK_TRANSFER || this == CHEQUE;
    }
}
