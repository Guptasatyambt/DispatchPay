package org.myorg.dispatchpay.payment;

/** Where a proof file is. Only {@code AVAILABLE} proofs can be downloaded. */
public enum ProofStatus {

    /** An upload URL was issued; the file is not checked yet. */
    AWAITING_UPLOAD,
    /** Checked, waiting for an asynchronous malware scanner (none is configured yet). */
    PENDING_SCAN,
    AVAILABLE,
    /** Failed a check; the file was deleted. */
    REJECTED,
    /** Never completed; purged. */
    EXPIRED
}
