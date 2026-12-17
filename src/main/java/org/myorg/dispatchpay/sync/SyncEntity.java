package org.myorg.dispatchpay.sync;

/**
 * The record types an offline device caches, in snapshot order. Orders, dispatches, returns and
 * godowns are limited to the member's godown scope.
 */
public enum SyncEntity {
    GODOWN("godown", true),
    PRODUCT("product", false),
    CUSTOMER("customer", false),
    ORDER("sales_order", true),
    DISPATCH("dispatch", true),
    RETURN("sales_return", true);

    final String table;
    final boolean godownScoped;

    SyncEntity(String table, boolean godownScoped) {
        this.table = table;
        this.godownScoped = godownScoped;
    }
}
