package org.myorg.dispatchpay.imports;

import java.util.List;
import java.util.Set;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;

/**
 * What a CSV file imports, its columns, and the permission it needs on top of
 * {@link Permission#IMPORT_MANAGE}.
 */
public enum ImportType {

    PRODUCTS(Permission.PRODUCT_MANAGE, true,
            List.of("sku", "name", "baseUnit", "brand", "packSize", "price", "aliases", "conversions"),
            Set.of("sku", "name", "baseUnit")),

    CUSTOMERS(Permission.CUSTOMER_MANAGE, true,
            List.of("username", "name", "contactPerson", "phone", "address", "paymentTermsDays", "creditLimit",
                    "aliases", "openingBalance", "openingBalanceAsOf"),
            Set.of("username", "name")),

    OPENING_STOCK(Permission.STOCK_INWARD, true,
            List.of("sku", "godown", "quantity", "unit"),
            Set.of("sku", "godown", "quantity")),

    INVOICES(Permission.INVOICE_MANAGE, true,
            List.of("customer", "number", "invoiceDate", "dueDate", "goodsAmount", "discountAmount", "taxAmount",
                    "otherCharges", "note"),
            Set.of("customer", "number", "invoiceDate", "goodsAmount")),

    /** Lines of one bank account's statement, oldest first; created through {@code /v1/statement-imports}. */
    BANK_STATEMENT(Permission.STATEMENT_IMPORT, true,
            List.of("txnDate", "valueDate", "description", "reference", "credit", "debit", "balance"),
            Set.of("txnDate", "description", "credit", "debit"));

    private final Permission permission;
    private final boolean committable;
    private final List<String> columns;
    private final Set<String> requiredColumns;

    ImportType(Permission permission, boolean committable, List<String> columns, Set<String> requiredColumns) {
        this.permission = permission;
        this.committable = committable;
        this.columns = columns;
        this.requiredColumns = requiredColumns;
    }

    /** Every column the file may have, in the documented order. */
    public List<String> columns() {
        return columns;
    }

    public Set<String> requiredColumns() {
        return requiredColumns;
    }

    public boolean committable() {
        return committable;
    }

    public void requireAccess(BusinessAccess access) {
        access.require(Permission.IMPORT_MANAGE);
        access.require(permission);
    }

    public boolean allows(BusinessAccess access) {
        return access.has(Permission.IMPORT_MANAGE) && access.has(permission);
    }
}
