package org.myorg.dispatchpay.dispatch;

/** Whether a return should get a credit note. Only the decision is recorded; credit notes are M08. */
public enum CreditNoteDecision {
    PENDING, REQUIRED, NOT_REQUIRED
}
