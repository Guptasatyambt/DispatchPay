package org.myorg.dispatchpay.payment;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationInput;
import org.myorg.dispatchpay.payment.CashReceiptService.CashReceiptView;
import org.myorg.dispatchpay.payment.CashReceiptService.NewCashReceipt;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Cash receipts of the business selected with {@value BusinessAccess#HEADER}. A receipt lowers the
 * customer's balance at once; only its allocations lower invoices. Amounts are paise. Every change
 * requires an {@code Idempotency-Key}.
 */
@RestController
public class CashReceiptController {

    /**
     * @param receivedOn  the date received, like 2026-12-01; today when omitted
     * @param claimId     a submitted CASH claim of the customer this answers
     * @param allocations parts of the receipt applied to the customer's open invoices; needs
     *                    {@code ALLOCATION_MANAGE}
     */
    public record CashReceiptRequest(UUID customerId, Long amount, String receivedOn,
            @Size(max = CashReceiptService.NOTE_MAX) String note, UUID claimId,
            @Size(max = CashReceiptService.ALLOCATIONS_MAX) List<AllocationRequest> allocations) {
    }

    public record AllocationRequest(UUID invoiceId, Long amount) {
    }

    @Schema(name = "CashReceiptReverseRequest")
    public record ReverseRequest(@Size(max = CashReceiptService.NOTE_MAX) String reason) {
    }

    record RecordPayload(UUID businessId, NewCashReceipt command) {
    }

    record ReversePayload(UUID businessId, UUID id, String reason) {
    }

    private final CashReceiptService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public CashReceiptController(CashReceiptService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Records cash the caller received ({@code 201}). Requires {@code CASH_RECEIPT_RECORD};
     * {@code 409 OVER_ALLOCATION} when an allocation exceeds what an invoice has outstanding.
     */
    @PostMapping("/v1/cash-receipts")
    ResponseEntity<CashReceiptView> record(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CashReceiptRequest body,
            BusinessAccess access) {
        List<AllocationInput> allocations = body.allocations() == null ? List.of() : body.allocations().stream()
                .map(allocation -> allocation == null ? null
                        : new AllocationInput(allocation.invoiceId(), allocation.amount()))
                .toList();
        NewCashReceipt command = new NewCashReceipt(body.customerId(), body.amount(),
                date("receivedOn", body.receivedOn()), body.note(), body.claimId(), allocations);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "cash-receipts.record",
                idempotencyKey, new RecordPayload(access.businessId(), command));
        return idempotentExecutor
                .execute(request, CashReceiptView.class, () -> service.record(access, command))
                .toResponse(HttpStatus.CREATED);
    }

    /**
     * Lists cash receipts, newest first, with cursor pagination. With {@code PAYMENT_READ} every
     * receipt; with only {@code CASH_RECEIPT_RECORD} those the caller received.
     */
    @GetMapping("/v1/cash-receipts")
    CursorPage<CashReceiptView> list(BusinessAccess access,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String invoiceId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return service.list(access, uuid("customerId", customerId), status(status), uuid("invoiceId", invoiceId),
                cursor, size);
    }

    /** Returns a cash receipt with its allocations and reversal. */
    @GetMapping("/v1/cash-receipts/{id}")
    CashReceiptView get(BusinessAccess access, @PathVariable String id) {
        return service.get(access, parse(id));
    }

    /**
     * Reverses a receipt with a reason, reopening the invoices it settled. Requires
     * {@code CASH_RECEIPT_REVERSE}; {@code 409 INVALID_PAYMENT_STATE} when already reversed.
     */
    @PostMapping("/v1/cash-receipts/{id}/reverse")
    ResponseEntity<CashReceiptView> reverse(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody ReverseRequest body,
            BusinessAccess access) {
        UUID paymentId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "cash-receipts.reverse",
                idempotencyKey, new ReversePayload(access.businessId(), paymentId, body.reason()));
        return idempotentExecutor
                .execute(request, CashReceiptView.class, () -> service.reverse(access, paymentId, body.reason()))
                .toResponse(HttpStatus.OK);
    }

    // --- parsing ----------------------------------------------------------------------------------

    private static PaymentStatus status(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return PaymentStatus.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid("status must be one of " + List.of(PaymentStatus.values()));
        }
    }

    private static UUID uuid(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid(name + " must be a UUID");
        }
    }

    private static LocalDate date(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw PaymentClaimService.invalid(name + " must be a date like 2026-12-01");
        }
    }

    /** A path id; a malformed one is just another id that does not exist here. */
    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw CashReceiptService.notFound();
        }
    }
}
