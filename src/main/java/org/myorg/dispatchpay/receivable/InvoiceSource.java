package org.myorg.dispatchpay.receivable;

/**
 * Where an invoice came from: an import, entered when linking a dispatch, entered by hand (an
 * opening balance given with the customer), issued by DispatchPay when a dispatch was confirmed
 * ({@code DISPATCH}), or issued by hand with lines ({@code ISSUED}).
 */
public enum InvoiceSource {
    IMPORTED, EXTERNAL, MANUAL, DISPATCH, ISSUED;

    /** Issued by DispatchPay, numbered by it and built from lines. */
    boolean issued() {
        return this == DISPATCH || this == ISSUED;
    }
}
