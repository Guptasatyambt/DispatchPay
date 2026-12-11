package org.myorg.dispatchpay.payment;

/** Which record a {@code /v1/payments} item is. */
public enum PaymentSource {

    CASH_RECEIPT,
    CHEQUE,
    BANK_CREDIT
}
