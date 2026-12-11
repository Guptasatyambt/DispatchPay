package org.myorg.dispatchpay.payment;

/** How much of a settled payment item is applied to invoices. */
public enum AllocationState {

    UNALLOCATED,
    PARTIAL,
    FULL
}
