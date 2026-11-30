package org.myorg.dispatchpay.receivable;

/** Why a credit note is given; {@code OTHER} needs a note. */
public enum CreditNoteReason {
    SALES_RETURN, PRICE_CORRECTION, QUALITY_CLAIM, SCHEME, OTHER
}
