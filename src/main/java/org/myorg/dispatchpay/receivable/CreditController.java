package org.myorg.dispatchpay.receivable;

import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.CreditService.CreditKind;
import org.myorg.dispatchpay.receivable.CreditService.CreditLinePrice;
import org.myorg.dispatchpay.receivable.CreditService.CreditView;
import org.myorg.dispatchpay.receivable.CreditService.NewAdjustment;
import org.myorg.dispatchpay.receivable.CreditService.NewCreditNote;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Credit notes and receivable adjustments of the business selected with
 * {@value BusinessAccess#HEADER}, with their maker-checker approval. Amounts are paise. Every change
 * requires an {@code Idempotency-Key}.
 */
@RestController
public class CreditController {

    /**
     * @param invoiceId omitted: on account
     * @param reason    one of {@link CreditNoteReason}; {@code OTHER} needs a note
     * @param date      today when omitted
     */
    public record CreditNoteRequest(UUID customerId, UUID invoiceId, UUID returnId, String reason, Long amount,
            String date, @Size(max = CreditService.NOTE_MAX) String note) {
    }

    /**
     * @param type one of {@link AdjustmentType}; {@code WRITE_OFF} needs a note
     * @param date today when omitted
     */
    @Schema(name = "CreditAdjustmentRequest")
    public record AdjustmentRequest(UUID invoiceId, String type, Long amount, String date,
            @Size(max = CreditService.NOTE_MAX) String note) {
    }

    public record DecisionRequest(@Size(max = CreditService.NOTE_MAX) String note) {
    }

    /** @param unitPrice paise per the line's price unit */
    @Schema(name = "CreditNoteLinePriceRequest")
    public record LinePriceRequest(@NotNull UUID creditNoteLineId, @NotNull Long unitPrice) {
    }

    @Schema(name = "CreditNoteRepriceRequest")
    public record RepriceRequest(@NotNull Long version, @Size(max = 100) List<@NotNull LinePriceRequest> lines) {
    }

    record CreditNotePayload(UUID businessId, NewCreditNote command) {
    }

    record RepricePayload(UUID businessId, UUID creditNoteId, Long version, List<CreditLinePrice> lines) {
    }

    record AdjustmentPayload(UUID businessId, NewAdjustment command) {
    }

    record DecisionPayload(UUID businessId, CreditKind kind, UUID id, String note) {
    }

    private final CreditService creditService;
    private final IdempotentCommandExecutor idempotentExecutor;

    public CreditController(CreditService creditService, IdempotentCommandExecutor idempotentExecutor) {
        this.creditService = creditService;
        this.idempotentExecutor = idempotentExecutor;
    }

    // --- credit notes -----------------------------------------------------------------------------

    /**
     * Creates a credit note pending approval ({@code 201}); it counts only once approved. Requires
     * {@code RECEIVABLE_ADJUST}; against an invoice, it must fit what is outstanding.
     */
    @PostMapping("/v1/credit-notes")
    ResponseEntity<CreditView> createCreditNote(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreditNoteRequest body,
            BusinessAccess access) {
        NewCreditNote command = new NewCreditNote(body.customerId(), body.invoiceId(), body.returnId(),
                Params.constant(CreditNoteReason.class, "reason", body.reason()), body.amount(),
                Params.date("date", body.date()), body.note());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "credit-notes.create",
                idempotencyKey, new CreditNotePayload(access.businessId(), command));
        return idempotentExecutor
                .execute(request, CreditView.class, () -> creditService.createCreditNote(access, command))
                .toResponse(HttpStatus.CREATED);
    }

    /** Lists credit notes, newest first, with cursor pagination. */
    @GetMapping("/v1/credit-notes")
    CursorPage<CreditView> listCreditNotes(BusinessAccess access,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String invoiceId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return list(access, CreditKind.CREDIT_NOTE, customerId, invoiceId, status, cursor, size);
    }

    /** Returns a credit note. */
    @GetMapping("/v1/credit-notes/{id}")
    CreditView getCreditNote(BusinessAccess access, @PathVariable String id) {
        return creditService.get(access, CreditKind.CREDIT_NOTE, parse(CreditKind.CREDIT_NOTE, id));
    }

    /**
     * Approves a pending credit note. The approver needs {@code RECEIVABLE_ADJUST} and must differ from
     * its creator unless they are the owner; against an invoice it must still fit what is outstanding
     * ({@code 409 OVER_ADJUSTMENT} otherwise).
     */
    @PostMapping("/v1/credit-notes/{id}/approve")
    ResponseEntity<CreditView> approveCreditNote(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody(required = false) DecisionRequest body,
            BusinessAccess access) {
        return decide(access, idempotencyKey, CreditKind.CREDIT_NOTE, id, body, true);
    }

    /**
     * Changes line prices of a pending credit note built from a return (by default each returned item
     * is priced at its invoice line's price); the amount follows. Requires {@code RECEIVABLE_ADJUST}.
     */
    @PatchMapping("/v1/credit-notes/{id}")
    ResponseEntity<CreditView> repriceCreditNote(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody RepriceRequest body,
            BusinessAccess access) {
        UUID creditId = parse(CreditKind.CREDIT_NOTE, id);
        List<CreditLinePrice> prices = body.lines() == null ? null : body.lines().stream()
                .map(line -> new CreditLinePrice(line.creditNoteLineId(), line.unitPrice()))
                .toList();
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "credit-note.reprice",
                idempotencyKey, new RepricePayload(access.businessId(), creditId, body.version(), prices));
        return idempotentExecutor
                .execute(request, CreditView.class,
                        () -> creditService.reprice(access, creditId, body.version(), prices))
                .toResponse(HttpStatus.OK);
    }

    /** Rejects a pending credit note; it then never counts. */
    @PostMapping("/v1/credit-notes/{id}/reject")
    ResponseEntity<CreditView> rejectCreditNote(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody(required = false) DecisionRequest body,
            BusinessAccess access) {
        return decide(access, idempotencyKey, CreditKind.CREDIT_NOTE, id, body, false);
    }

    // --- adjustments ------------------------------------------------------------------------------

    /**
     * Creates a receivable adjustment against an invoice, pending approval ({@code 201}); it counts
     * only once approved. Requires {@code RECEIVABLE_ADJUST}.
     */
    @PostMapping("/v1/receivable-adjustments")
    ResponseEntity<CreditView> createAdjustment(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody AdjustmentRequest body,
            BusinessAccess access) {
        NewAdjustment command = new NewAdjustment(body.invoiceId(),
                Params.constant(AdjustmentType.class, "type", body.type()), body.amount(),
                Params.date("date", body.date()), body.note());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "receivable-adjustments.create",
                idempotencyKey, new AdjustmentPayload(access.businessId(), command));
        return idempotentExecutor
                .execute(request, CreditView.class, () -> creditService.createAdjustment(access, command))
                .toResponse(HttpStatus.CREATED);
    }

    /** Lists receivable adjustments, newest first, with cursor pagination. */
    @GetMapping("/v1/receivable-adjustments")
    CursorPage<CreditView> listAdjustments(BusinessAccess access,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String invoiceId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return list(access, CreditKind.ADJUSTMENT, customerId, invoiceId, status, cursor, size);
    }

    /** Returns a receivable adjustment. */
    @GetMapping("/v1/receivable-adjustments/{id}")
    CreditView getAdjustment(BusinessAccess access, @PathVariable String id) {
        return creditService.get(access, CreditKind.ADJUSTMENT, parse(CreditKind.ADJUSTMENT, id));
    }

    /**
     * Approves a pending adjustment. The approver needs {@code RECEIVABLE_ADJUST} and must differ from
     * its creator unless they are the owner; it must still fit what the invoice has outstanding
     * ({@code 409 OVER_ADJUSTMENT} otherwise).
     */
    @PostMapping("/v1/receivable-adjustments/{id}/approve")
    ResponseEntity<CreditView> approveAdjustment(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody(required = false) DecisionRequest body,
            BusinessAccess access) {
        return decide(access, idempotencyKey, CreditKind.ADJUSTMENT, id, body, true);
    }

    /** Rejects a pending adjustment; it then never counts. */
    @PostMapping("/v1/receivable-adjustments/{id}/reject")
    ResponseEntity<CreditView> rejectAdjustment(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody(required = false) DecisionRequest body,
            BusinessAccess access) {
        return decide(access, idempotencyKey, CreditKind.ADJUSTMENT, id, body, false);
    }

    // --- shared -----------------------------------------------------------------------------------

    private CursorPage<CreditView> list(BusinessAccess access, CreditKind kind, String customerId, String invoiceId,
            String status, String cursor, int size) {
        return creditService.list(access, kind, Params.uuid("customerId", customerId),
                Params.uuid("invoiceId", invoiceId), Params.constant(ApprovalStatus.class, "status", status), cursor,
                size);
    }

    private ResponseEntity<CreditView> decide(BusinessAccess access, String idempotencyKey, CreditKind kind,
            String id, DecisionRequest body, boolean approve) {
        UUID creditId = parse(kind, id);
        String note = body == null ? null : body.note();
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(),
                kind.action + (approve ? ".approve" : ".reject"), idempotencyKey,
                new DecisionPayload(access.businessId(), kind, creditId, note));
        return idempotentExecutor
                .execute(request, CreditView.class, () -> approve
                        ? creditService.approve(access, kind, creditId, note)
                        : creditService.reject(access, kind, creditId, note))
                .toResponse(HttpStatus.OK);
    }

    private static UUID parse(CreditKind kind, String id) {
        return Params.id(id, () -> new ApiException(ErrorCode.NOT_FOUND,
                (kind == CreditKind.CREDIT_NOTE ? "Credit note" : "Adjustment") + " not found"));
    }
}
