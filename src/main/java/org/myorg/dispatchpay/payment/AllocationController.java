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
import org.myorg.dispatchpay.payment.AllocationRepository.FromType;
import org.myorg.dispatchpay.payment.AllocationService.AllocationCommand;
import org.myorg.dispatchpay.payment.AllocationService.AllocationDetailView;
import org.myorg.dispatchpay.payment.AllocationService.AllocationOutcomeView;
import org.myorg.dispatchpay.payment.AllocationService.CustomerAdvanceView;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationInput;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationStatus;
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
 * M10: allocations of settled payments and of approved credit notes on account to open invoices of
 * the business selected with {@value BusinessAccess#HEADER}, their reversal, and customer advances
 * (value not yet applied). An allocation never changes a customer's balance. Amounts are paise.
 * Every change requires an {@code Idempotency-Key}.
 */
@RestController
public class AllocationController {

    /**
     * @param allocations each invoice once, with the paise applied to it
     * @param allocatedOn the business date, like 2026-12-01; today when omitted
     */
    public record AllocateRequest(
            @Size(max = CashReceiptService.ALLOCATIONS_MAX) List<CashReceiptController.AllocationRequest> allocations,
            String allocatedOn, @Size(max = AllocationService.NOTE_MAX) String note) {
    }

    @Schema(name = "AllocationReverseRequest")
    public record ReverseRequest(@Size(max = AllocationService.NOTE_MAX) String reason) {
    }

    record AllocatePayload(UUID businessId, UUID id, AllocationCommand command) {
    }

    record ReversePayload(UUID businessId, UUID id, String reason) {
    }

    private final AllocationService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public AllocationController(AllocationService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Allocates parts of a money record's settled payment to the customer's open invoices
     * ({@code 201}); partial and split allocations allowed. {@code id} is the cash receipt, cheque or
     * bank credit, as in {@code /v1/payments/{id}}. Requires {@code ALLOCATION_MANAGE};
     * {@code 409 INVALID_PAYMENT_STATE} unless verified and settled; {@code 409 OVER_ALLOCATION} beyond
     * the unapplied amount or an invoice's outstanding.
     */
    @PostMapping("/v1/payments/{id}/allocations")
    ResponseEntity<AllocationOutcomeView> allocatePayment(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody AllocateRequest body,
            BusinessAccess access) {
        UUID recordId = parse(id, PaymentFeedService.notFound());
        AllocationCommand command = command(body);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "payments.allocate",
                idempotencyKey, new AllocatePayload(access.businessId(), recordId, command));
        return idempotentExecutor
                .execute(request, AllocationOutcomeView.class,
                        () -> service.allocatePayment(access, recordId, command))
                .toResponse(HttpStatus.CREATED);
    }

    /**
     * Lists allocations, newest first, with cursor pagination. Requires {@code PAYMENT_READ}.
     *
     * @param fromId a money record ({@code /v1/payments/{id}}) or credit note
     * @param status {@code ACTIVE} or {@code REVERSED}
     */
    @GetMapping("/v1/allocations")
    CursorPage<AllocationDetailView> list(BusinessAccess access,
            @RequestParam(required = false) String fromId,
            @RequestParam(required = false) String invoiceId,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return service.list(access, uuid("fromId", fromId), uuid("invoiceId", invoiceId),
                uuid("customerId", customerId), parse("status", status, AllocationStatus.class), cursor, size);
    }

    /** Returns one allocation. Requires {@code PAYMENT_READ}. */
    @GetMapping("/v1/allocations/{id}")
    AllocationDetailView get(BusinessAccess access, @PathVariable String id) {
        return service.get(access, parse(id, AllocationService.notFound()));
    }

    /**
     * Reverses an active allocation with a reason, reopening its invoice. Requires
     * {@code ALLOCATION_MANAGE}; {@code 409 INVALID_ALLOCATION_STATE} when already reversed.
     */
    @PostMapping("/v1/allocations/{id}/reverse")
    ResponseEntity<AllocationDetailView> reverse(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody ReverseRequest body,
            BusinessAccess access) {
        UUID allocationId = parse(id, AllocationService.notFound());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "allocations.reverse",
                idempotencyKey, new ReversePayload(access.businessId(), allocationId, body.reason()));
        return idempotentExecutor
                .execute(request, AllocationDetailView.class,
                        () -> service.reverse(access, allocationId, body.reason()))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Lists customer advances, newest first: settled payments and approved credit notes on account
     * with something unapplied. Requires {@code PAYMENT_READ}.
     *
     * @param type {@code PAYMENT} or {@code CREDIT_NOTE}
     */
    @GetMapping("/v1/customer-advances")
    CursorPage<CustomerAdvanceView> advances(BusinessAccess access,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return service.advances(access, uuid("customerId", customerId), parse("type", type, FromType.class), cursor,
                size);
    }

    /**
     * Allocates an advance's unapplied value to the customer's open invoices ({@code 201}). {@code id}
     * is a money record ({@code /v1/payments/{id}}) or an approved credit note on account. Requires
     * {@code ALLOCATION_MANAGE}; {@code 409 OVER_ALLOCATION} beyond what is unapplied or outstanding.
     */
    @PostMapping("/v1/customer-advances/{id}/allocations")
    ResponseEntity<AllocationOutcomeView> allocateAdvance(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody AllocateRequest body,
            BusinessAccess access) {
        UUID advanceId = parse(id, PaymentFeedService.notFound());
        AllocationCommand command = command(body);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "customer-advances.allocate",
                idempotencyKey, new AllocatePayload(access.businessId(), advanceId, command));
        return idempotentExecutor
                .execute(request, AllocationOutcomeView.class,
                        () -> service.allocateAdvance(access, advanceId, command))
                .toResponse(HttpStatus.CREATED);
    }

    private static AllocationCommand command(AllocateRequest body) {
        List<AllocationInput> allocations = body.allocations() == null ? List.of() : body.allocations().stream()
                .map(allocation -> allocation == null ? null
                        : new AllocationInput(allocation.invoiceId(), allocation.amount()))
                .toList();
        return new AllocationCommand(allocations, date("allocatedOn", body.allocatedOn()), body.note());
    }

    static <E extends Enum<E>> E parse(String name, String value, Class<E> type) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid(name + " must be one of " + List.of(type.getEnumConstants()));
        }
    }

    static UUID uuid(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid(name + " must be a UUID");
        }
    }

    static LocalDate date(String name, String value) {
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
    static UUID parse(String id, RuntimeException notFound) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw notFound;
        }
    }
}
