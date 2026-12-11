package org.myorg.dispatchpay.payment;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.payment.BankCreditService.Assignment;
import org.myorg.dispatchpay.payment.BankCreditService.BankCreditView;
import org.myorg.dispatchpay.payment.BankCreditService.DuplicateMark;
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
 * Verified bank credits of the business selected with {@value BusinessAccess#HEADER}, created by
 * statement imports. A credit lowers a customer's balance only once assigned. Every change requires
 * an {@code Idempotency-Key}; amounts are paise.
 */
@RestController
public class BankCreditController {

    @Schema(name = "BankCreditConfirmRequest")
    public record ConfirmRequest(@Size(max = BankCreditService.NOTE_MAX) String note) {
    }

    @Schema(name = "BankCreditDuplicateRequest")
    public record DuplicateRequest(UUID duplicateOfId, @Size(max = BankCreditService.NOTE_MAX) String note) {
    }

    /** @param claimId a submitted UPI, BANK_TRANSFER or OTHER claim of the customer this credit answers */
    @Schema(name = "BankCreditAssignRequest")
    /** @param allocations parts of the credit applied to the customer's open invoices at once */
    public record AssignRequest(UUID customerId, UUID claimId,
            @Size(max = CashReceiptService.ALLOCATIONS_MAX) List<CashReceiptController.AllocationRequest> allocations) {
    }

    @Schema(name = "BankCreditUnassignRequest")
    public record UnassignRequest(@Size(max = BankCreditService.NOTE_MAX) String reason) {
    }

    record ConfirmPayload(UUID businessId, UUID id, String note) {
    }

    record DuplicatePayload(UUID businessId, UUID id, DuplicateMark command) {
    }

    record AssignPayload(UUID businessId, UUID id, Assignment command) {
    }

    record UnassignPayload(UUID businessId, UUID id, String reason) {
    }

    private final BankCreditService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public BankCreditController(BankCreditService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /** Lists credits, newest first, with cursor pagination. Requires {@code PAYMENT_READ}. */
    @GetMapping("/v1/bank-credits")
    CursorPage<BankCreditView> list(BusinessAccess access,
            @RequestParam(required = false) String bankAccountId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String importId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return service.list(access, uuid("bankAccountId", bankAccountId), status(status),
                uuid("customerId", customerId), uuid("importId", importId), cursor, size);
    }

    /** Returns a credit with every payment it settled. Requires {@code PAYMENT_READ}. */
    @GetMapping("/v1/bank-credits/{id}")
    BankCreditView get(BusinessAccess access, @PathVariable String id) {
        return service.get(access, parse(id));
    }

    /**
     * Confirms a credit that needs review as a credit of its own. Requires {@code STATEMENT_IMPORT};
     * {@code 409 INVALID_CREDIT_STATE} unless it needs review.
     */
    @PostMapping("/v1/bank-credits/{id}/confirm")
    ResponseEntity<BankCreditView> confirm(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody ConfirmRequest body,
            BusinessAccess access) {
        UUID creditId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "bank-credits.confirm",
                idempotencyKey, new ConfirmPayload(access.businessId(), creditId, body.note()));
        return idempotentExecutor
                .execute(request, BankCreditView.class, () -> service.confirm(access, creditId, body.note()))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Marks a credit that needs review as a repeat of another. Requires {@code STATEMENT_IMPORT};
     * {@code 409 INVALID_CREDIT_STATE} unless it needs review.
     */
    @PostMapping("/v1/bank-credits/{id}/mark-duplicate")
    ResponseEntity<BankCreditView> markDuplicate(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody DuplicateRequest body,
            BusinessAccess access) {
        UUID creditId = parse(id);
        DuplicateMark command = new DuplicateMark(body.duplicateOfId(), body.note());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "bank-credits.mark-duplicate",
                idempotencyKey, new DuplicatePayload(access.businessId(), creditId, command));
        return idempotentExecutor
                .execute(request, BankCreditView.class, () -> service.markDuplicate(access, creditId, command))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Assigns an unassigned credit to a customer, lowering their balance, optionally allocating parts of
     * it to their open invoices. Requires {@code ALLOCATION_MANAGE}; {@code 409 INVALID_CREDIT_STATE}
     * unless unassigned; {@code 409 OVER_ALLOCATION} beyond an invoice's outstanding.
     */
    @PostMapping("/v1/bank-credits/{id}/assign")
    ResponseEntity<BankCreditView> assign(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody AssignRequest body,
            BusinessAccess access) {
        UUID creditId = parse(id);
        Assignment command = new Assignment(body.customerId(), body.claimId(), body.allocations() == null ? List.of()
                : body.allocations().stream()
                        .map(allocation -> allocation == null ? null
                                : new CashReceiptService.AllocationInput(allocation.invoiceId(), allocation.amount()))
                        .toList());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "bank-credits.assign",
                idempotencyKey, new AssignPayload(access.businessId(), creditId, command));
        return idempotentExecutor
                .execute(request, BankCreditView.class, () -> service.assign(access, creditId, command))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Takes an assigned credit back with a reason, reversing its payment and allocations. Requires
     * {@code ALLOCATION_MANAGE}; {@code 409 INVALID_CREDIT_STATE} unless assigned.
     */
    @PostMapping("/v1/bank-credits/{id}/unassign")
    ResponseEntity<BankCreditView> unassign(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody UnassignRequest body,
            BusinessAccess access) {
        UUID creditId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "bank-credits.unassign",
                idempotencyKey, new UnassignPayload(access.businessId(), creditId, body.reason()));
        return idempotentExecutor
                .execute(request, BankCreditView.class, () -> service.unassign(access, creditId, body.reason()))
                .toResponse(HttpStatus.OK);
    }

    // --- parsing ----------------------------------------------------------------------------------

    private static BankCreditStatus status(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return BankCreditStatus.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid("status must be one of " + List.of(BankCreditStatus.values()));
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

    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw BankCreditService.notFound();
        }
    }
}
