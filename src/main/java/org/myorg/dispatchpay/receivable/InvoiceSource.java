package org.myorg.dispatchpay.receivable;

/**
 * Where an invoice came from: an import, entered when linking a dispatch, or entered by hand (an
 * opening balance given with the customer).
 */
public enum InvoiceSource {
    IMPORTED, EXTERNAL, MANUAL
}
