package org.myorg.dispatchpay.receivable;

/** Credit notes and adjustments reduce what is owed only once {@code APPROVED}. */
public enum ApprovalStatus {
    PENDING_APPROVAL, APPROVED, REJECTED
}
