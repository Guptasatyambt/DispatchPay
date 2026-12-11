package org.myorg.dispatchpay.voice;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;

/**
 * The intents voice may propose in this release, each with the permission its use case needs. The
 * contract's other intents (MODIFY_ORDER, MARK_ORDER_COMPLETE, RECORD_RETURN, ALLOCATE_VERIFIED_CREDIT)
 * are never sent as allowed, so the service answers them {@code UNSUPPORTED / INTENT_NOT_ALLOWED}.
 */
public enum VoiceIntent {
    CREATE_ORDER(Permission.ORDER_CREATE, false),
    CREATE_DISPATCH(Permission.DISPATCH_CREATE, false),
    RECORD_CASH_RECEIPT(Permission.CASH_RECEIPT_RECORD, false),
    SUBMIT_PAYMENT_CLAIM(Permission.PAYMENT_CLAIM_SUBMIT, false),
    RECORD_CHEQUE(Permission.CHEQUE_MANAGE, false),
    RECORD_STOCK_INWARD(Permission.STOCK_INWARD, false),
    QUERY_OUTSTANDING(Permission.CUSTOMER_RECEIVABLES_READ, true),
    QUERY_STOCK_BALANCE(Permission.STOCK_READ, true),
    QUERY_ORDER_STATUS(Permission.ORDER_READ, true);

    final Permission permission;
    /** Read-only: answered as soon as it resolves, with no confirmation. */
    final boolean query;

    VoiceIntent(Permission permission, boolean query) {
        this.permission = permission;
        this.query = query;
    }

    /** The intents the member may perform now, in declaration order. */
    static List<VoiceIntent> allowedFor(BusinessAccess access) {
        return Arrays.stream(values()).filter(intent -> access.has(intent.permission)).toList();
    }

    static Optional<VoiceIntent> parse(String name) {
        return Arrays.stream(values()).filter(intent -> intent.name().equals(name)).findFirst();
    }
}
