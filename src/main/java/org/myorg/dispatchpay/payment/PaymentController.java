package org.myorg.dispatchpay.payment;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.payment.PaymentFeedService.PaymentDetailView;
import org.myorg.dispatchpay.payment.PaymentFeedService.PaymentItemView;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * M09.S09: every money record of the business selected with {@value BusinessAccess#HEADER} (cash
 * receipts, cheques and bank credits) with separate evidence, capture, settlement and allocation
 * statuses. Amounts are paise.
 */
@RestController
public class PaymentController {

    private final PaymentFeedService service;

    public PaymentController(PaymentFeedService service) {
        this.service = service;
    }

    /**
     * Lists money records, newest first, with cursor pagination. With {@code PAYMENT_READ} every
     * record; otherwise the cash receipts ({@code CASH_RECEIPT_RECORD}) and cheques
     * ({@code CHEQUE_MANAGE}) the caller recorded.
     *
     * @param source      {@code CASH_RECEIPT}, {@code CHEQUE} or {@code BANK_CREDIT}
     * @param settlement  {@code UNSETTLED}, {@code SETTLED} or {@code REVERSED}
     * @param allocatable {@code true}: only verified, settled records with something unapplied
     */
    @GetMapping("/v1/payments")
    CursorPage<PaymentItemView> list(BusinessAccess access,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String settlement,
            @RequestParam(required = false) Boolean allocatable,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return service.list(access, parse("source", source, PaymentSource.class),
                uuid(customerId), parse("settlement", settlement, SettlementStatus.class), allocatable, cursor,
                size);
    }

    /** One record, by the id of its cash receipt, cheque or bank credit, with every payment it settled. */
    @GetMapping("/v1/payments/{id}")
    PaymentDetailView get(BusinessAccess access, @PathVariable String id) {
        UUID paymentId;
        try {
            paymentId = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw PaymentFeedService.notFound();
        }
        return service.get(access, paymentId);
    }

    private static <E extends Enum<E>> E parse(String name, String value, Class<E> type) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid(name + " must be one of " + List.of(type.getEnumConstants()));
        }
    }

    private static UUID uuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid("customerId must be a UUID");
        }
    }
}
