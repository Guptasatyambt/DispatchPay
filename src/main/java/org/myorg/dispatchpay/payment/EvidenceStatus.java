package org.myorg.dispatchpay.payment;

/** How far the money behind a payment item is proven. Only VERIFIED money can be allocated. */
public enum EvidenceStatus {

    /** Nothing proves it: a cheque not yet cleared and not claimed, or a credit marked a duplicate. */
    NONE,
    /** Only the customer's claim backs it (a pending cheque answering a claim); claims never settle. */
    CLAIMED,
    /** A business-side fact: cash taken by a member, a cleared cheque, a credit on an imported statement. */
    VERIFIED
}
