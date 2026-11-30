package org.myorg.dispatchpay.receivable;

/** A non-cash reduction of an invoice: tax deducted at source, a settlement discount, a write-off or rounding. */
public enum AdjustmentType {
    TDS, DISCOUNT, WRITE_OFF, ROUND_OFF
}
