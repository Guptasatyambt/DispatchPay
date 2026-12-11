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
import org.myorg.dispatchpay.payment.CashReceiptController.AllocationRequest;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationInput;
import org.myorg.dispatchpay.payment.ChequeReceiptService.ChequeReceiptView;
import org.myorg.dispatchpay.payment.ChequeReceiptService.Clearance;
import org.myorg.dispatchpay.payment.ChequeReceiptService.NewChequeReceipt;
import org.myorg.dispatchpay.payment.ChequeReceiptService.Return;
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
 * Cheque receipts of the business selected with {@value BusinessAccess#HEADER}. A pending cheque
 * changes nothing a customer owes; only clearing does. Every change requires {@code CHEQUE_MANAGE}
 * and an {@code Idempotency-Key}. Amounts are paise.
 */
@RestController
public class ChequeReceiptController {

    /**
     * @param chequeNumber the 6 digits printed on the cheque
     * @param chequeDate   the date on the cheque, like 2026-12-01; may be in the future (post-dated)
     * @param receivedOn   the date received; today when omitted
     * @param claimId      a submitted CHEQUE claim of the customer this answers
     */
    public record ChequeReceiptRequest(UUID customerId, Long amount, String chequeNumber, String chequeDate,
            @Size(max = ChequeReceiptService.BANK_NAME_MAX) String bankName,
            @Size(max = ChequeReceiptService.BANK_NAME_MAX) String branch, String receivedOn,
            @Size(max = ChequeReceiptService.NOTE_MAX) String note, UUID claimId) {
    }

    /**
     * @param clearedOn     the date the bank credited it; today when omitted, never before the cheque date
     * @param bankReference the bank's reference for the credit; one reference clears one cheque
     * @param allocations   parts of the cheque applied to the customer's open invoices; needs
     *                      {@code ALLOCATION_MANAGE}
     */
    @Schema(name = "ChequeClearRequest")
    public record ClearRequest(String clearedOn,
            @Size(max = ChequeReceiptService.BANK_REFERENCE_MAX) String bankReference,
            @Size(max = CashReceiptService.ALLOCATIONS_MAX) List<AllocationRequest> allocations) {
    }

    /** @param returnedOn the date the bank returned it; today when omitted */
    @Schema(name = "ChequeReturnRequest")
    public record ReturnRequest(@Size(max = ChequeReceiptService.NOTE_MAX) String reason, String returnedOn) {
    }

    record RecordPayload(UUID businessId, NewChequeReceipt command) {
    }

    record ClearPayload(UUID businessId, UUID id, Clearance command) {
    }

    record ReturnPayload(UUID businessId, UUID id, Return command) {
    }

    record RepresentPayload(UUID businessId, UUID id) {
    }

    private final ChequeReceiptService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public ChequeReceiptController(ChequeReceiptService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Records a received cheque as {@code PENDING} ({@code 201}). {@code 409 DUPLICATE_CHEQUE} when
     * the customer's cheque with that bank and number is already recorded.
     */
    @PostMapping("/v1/cheque-receipts")
    ResponseEntity<ChequeReceiptView> record(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody ChequeReceiptRequest body,
            BusinessAccess access) {
        NewChequeReceipt command = new NewChequeReceipt(body.customerId(), body.amount(), body.chequeNumber(),
                date("chequeDate", body.chequeDate()), body.bankName(), body.branch(),
                date("receivedOn", body.receivedOn()), body.note(), body.claimId());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "cheque-receipts.record",
                idempotencyKey, new RecordPayload(access.businessId(), command));
        return idempotentExecutor
                .execute(request, ChequeReceiptView.class, () -> service.record(access, command))
                .toResponse(HttpStatus.CREATED);
    }

    /**
     * Lists cheques, newest first, with cursor pagination. Requires {@code PAYMENT_READ} or
     * {@code CHEQUE_MANAGE}.
     *
     * @param chequeDateTo only cheques dated on or before this date, like 2026-12-01
     */
    @GetMapping("/v1/cheque-receipts")
    CursorPage<ChequeReceiptView> list(BusinessAccess access,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String chequeDateTo,
            @RequestParam(required = false) String invoiceId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return service.list(access, uuid("customerId", customerId), status(status), date("chequeDateTo", chequeDateTo),
                uuid("invoiceId", invoiceId), cursor, size);
    }

    /** Returns a cheque with its clearances (and their allocations) and returns. */
    @GetMapping("/v1/cheque-receipts/{id}")
    ChequeReceiptView get(BusinessAccess access, @PathVariable String id) {
        return service.get(access, parse(id));
    }

    /**
     * Clears a pending cheque with the bank's reference, settling it. {@code 409 INVALID_CHEQUE_STATE}
     * when not pending or before its cheque date; {@code 409 DUPLICATE_BANK_REFERENCE} when the
     * reference already settled a payment; {@code 409 OVER_ALLOCATION} when an allocation exceeds what
     * an invoice has outstanding.
     */
    @PostMapping("/v1/cheque-receipts/{id}/clear")
    ResponseEntity<ChequeReceiptView> clear(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody ClearRequest body,
            BusinessAccess access) {
        UUID chequeId = parse(id);
        List<AllocationInput> allocations = body.allocations() == null ? List.of() : body.allocations().stream()
                .map(allocation -> allocation == null ? null
                        : new AllocationInput(allocation.invoiceId(), allocation.amount()))
                .toList();
        Clearance command = new Clearance(date("clearedOn", body.clearedOn()), body.bankReference(), allocations);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "cheque-receipts.clear",
                idempotencyKey, new ClearPayload(access.businessId(), chequeId, command));
        return idempotentExecutor
                .execute(request, ChequeReceiptView.class, () -> service.clear(access, chequeId, command))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Records that a pending or cleared cheque came back unpaid; a cleared one's payment and
     * allocations are reversed. {@code 409 INVALID_CHEQUE_STATE} when already returned.
     */
    @PostMapping("/v1/cheque-receipts/{id}/return")
    ResponseEntity<ChequeReceiptView> returnCheque(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody ReturnRequest body,
            BusinessAccess access) {
        UUID chequeId = parse(id);
        Return command = new Return(body.reason(), date("returnedOn", body.returnedOn()));
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "cheque-receipts.return",
                idempotencyKey, new ReturnPayload(access.businessId(), chequeId, command));
        return idempotentExecutor
                .execute(request, ChequeReceiptView.class, () -> service.returnCheque(access, chequeId, command))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Presents a returned cheque again; it is {@code PENDING} as its next presentation.
     * {@code 409 INVALID_CHEQUE_STATE} unless returned.
     */
    @PostMapping("/v1/cheque-receipts/{id}/represent")
    ResponseEntity<ChequeReceiptView> represent(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            BusinessAccess access) {
        UUID chequeId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "cheque-receipts.represent",
                idempotencyKey, new RepresentPayload(access.businessId(), chequeId));
        return idempotentExecutor
                .execute(request, ChequeReceiptView.class, () -> service.represent(access, chequeId))
                .toResponse(HttpStatus.OK);
    }

    // --- parsing ----------------------------------------------------------------------------------

    private static ChequeStatus status(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return ChequeStatus.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid("status must be one of " + List.of(ChequeStatus.values()));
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
            throw ChequeReceiptService.notFound();
        }
    }
}
