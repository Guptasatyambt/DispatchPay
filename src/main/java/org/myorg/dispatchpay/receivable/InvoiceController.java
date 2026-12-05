package org.myorg.dispatchpay.receivable;

import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.dispatch.DispatchService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.InvoiceService.ChargeInput;
import org.myorg.dispatchpay.receivable.InvoiceService.InvoiceInput;
import org.myorg.dispatchpay.receivable.InvoiceService.InvoiceQuery;
import org.myorg.dispatchpay.receivable.InvoiceService.InvoiceStatus;
import org.myorg.dispatchpay.receivable.InvoiceService.InvoiceSuggestion;
import org.myorg.dispatchpay.receivable.InvoiceService.InvoiceSummary;
import org.myorg.dispatchpay.receivable.InvoiceService.InvoiceView;
import org.myorg.dispatchpay.receivable.InvoiceService.LinkCommand;
import org.myorg.dispatchpay.receivable.Receivables.OpeningBalance;
import org.myorg.dispatchpay.receivable.StatementService.Statement;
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
 * Invoices, dispatch invoice links, opening balances and statements of the business selected with
 * {@value BusinessAccess#HEADER}. Money is integer paise; dates are ISO calendar dates. Every change
 * requires an {@code Idempotency-Key}.
 */
@RestController
public class InvoiceController {

    /** @param type {@code TAX} or {@code OTHER}; a tax charge without a label is labelled "Tax" */
    @Schema(name = "InvoiceChargeRequest")
    public record ChargeRequest(String type, @Size(max = InvoiceService.CHARGE_LABEL_MAX) String label, Long amount) {
    }

    /** An external invoice: {@code total = goodsAmount - discountAmount + Σ charges}. */
    public record InvoiceRequest(
            @Size(max = InvoiceService.NUMBER_MAX) String number,
            String invoiceDate,
            String dueDate,
            Long goodsAmount,
            Long discountAmount,
            @Size(max = InvoiceService.MAX_CHARGES) List<@NotNull ChargeRequest> charges,
            @Size(max = InvoiceService.NOTE_MAX) String note) {
    }

    /** Exactly one of {@code invoiceId} and {@code invoice}. */
    public record LinkRequest(UUID invoiceId, @Valid InvoiceRequest invoice) {
    }

    @Schema(name = "InvoiceOpeningBalanceRequest")
    public record OpeningBalanceRequest(@NotNull Long amount, @NotNull String asOfDate) {
    }

    public record ResolveReviewRequest(@Size(max = InvoiceService.NOTE_MAX) String note) {
    }

    record LinkPayload(UUID businessId, UUID dispatchId, LinkCommand command) {
    }

    record OpeningPayload(UUID businessId, UUID customerId, OpeningBalance opening) {
    }

    record ReviewPayload(UUID businessId, UUID invoiceId, String note) {
    }

    private final InvoiceService invoiceService;
    private final StatementService statementService;
    private final IdempotentCommandExecutor idempotentExecutor;

    public InvoiceController(InvoiceService invoiceService, StatementService statementService,
            IdempotentCommandExecutor idempotentExecutor) {
        this.invoiceService = invoiceService;
        this.statementService = statementService;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Lists invoices, newest first, with cursor pagination.
     *
     * @param status      {@code OPEN} (something outstanding) or {@code SETTLED}
     * @param overdue     only open invoices past their due date
     * @param needsReview only invoices flagged by a dispatch reversal ({@code true}) or not ({@code false})
     * @param q           invoice-number prefix, ignoring case
     */
    @GetMapping("/v1/invoices")
    CursorPage<InvoiceSummary> list(
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "false") boolean overdue,
            @RequestParam(required = false) Boolean needsReview,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            @RequestParam(required = false) String dispatchId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size,
            BusinessAccess access) {
        InvoiceQuery query = new InvoiceQuery(Params.uuid("customerId", customerId),
                Params.constant(InvoiceKind.class, "kind", kind), Params.constant(InvoiceStatus.class, "status", status),
                overdue, needsReview, q, Params.date("dateFrom", dateFrom), Params.date("dateTo", dateTo),
                Params.uuid("dispatchId", dispatchId));
        return invoiceService.list(access, query, cursor, size);
    }

    /** Returns an invoice with its amounts, linked dispatches, credits and outstanding balance. */
    @GetMapping("/v1/invoices/{id}")
    InvoiceView get(BusinessAccess access, @PathVariable String id) {
        return invoiceService.get(access, Params.id(id, InvoiceService::notFound));
    }

    /** Clears the review flag a reversed dispatch raised, with a note on what was done about it. */
    @PostMapping("/v1/invoices/{id}/resolve-review")
    ResponseEntity<InvoiceView> resolveReview(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @Valid @RequestBody ResolveReviewRequest body,
            BusinessAccess access) {
        UUID invoiceId = Params.id(id, InvoiceService::notFound);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "invoices.resolve-review",
                idempotencyKey, new ReviewPayload(access.businessId(), invoiceId, body.note()));
        return idempotentExecutor
                .execute(request, InvoiceView.class,
                        () -> invoiceService.resolveReview(access, invoiceId, body.note()))
                .toResponse(HttpStatus.OK);
    }

    // --- M08.S02 dispatch links -------------------------------------------------------------------

    /**
     * Links a confirmed dispatch to an invoice of the same customer: an existing one (by id or number)
     * or a new external invoice. Linking the same pair again changes nothing.
     */
    @PostMapping("/v1/dispatches/{id}/invoice-link")
    ResponseEntity<InvoiceView> link(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @Valid @RequestBody LinkRequest body,
            BusinessAccess access) {
        UUID dispatchId = Params.id(id, DispatchService::notFound);
        InvoiceRequest invoice = body.invoice();
        LinkCommand command = new LinkCommand(body.invoiceId(), invoice == null ? null : new InvoiceInput(
                invoice.number(), Params.date("invoice.invoiceDate", invoice.invoiceDate()),
                Params.date("invoice.dueDate", invoice.dueDate()), invoice.goodsAmount(), invoice.discountAmount(),
                invoice.charges() == null ? null : invoice.charges().stream()
                        .map(charge -> new ChargeInput(Params.constant(ChargeType.class, "type", charge.type()),
                                charge.label(), charge.amount()))
                        .toList(),
                invoice.note()));
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "dispatches.invoice-link",
                idempotencyKey, new LinkPayload(access.businessId(), dispatchId, command));
        return idempotentExecutor
                .execute(request, InvoiceView.class, () -> invoiceService.link(access, dispatchId, command))
                .toResponse(HttpStatus.OK);
    }

    /** What the dispatch is worth at its order's prices, and the invoices already linked to it. */
    @GetMapping("/v1/dispatches/{id}/invoice-suggestion")
    InvoiceSuggestion suggest(BusinessAccess access, @PathVariable String id) {
        return invoiceService.suggest(access, Params.id(id, DispatchService::notFound));
    }

    // --- customers --------------------------------------------------------------------------------

    /** For customers added before receivables; new customers give it when they are created. */
    @PostMapping("/v1/customers/{id}/opening-balance")
    ResponseEntity<InvoiceView> openingBalance(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @Valid @RequestBody OpeningBalanceRequest body,
            BusinessAccess access) {
        UUID customerId = Params.id(id, InvoiceController::customerNotFound);
        OpeningBalance opening = new OpeningBalance(body.amount(), Params.date("asOfDate", body.asOfDate()));
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "customers.opening-balance",
                idempotencyKey, new OpeningPayload(access.businessId(), customerId, opening));
        return idempotentExecutor
                .execute(request, InvoiceView.class,
                        () -> invoiceService.recordOpeningBalance(access, customerId, opening))
                .toResponse(HttpStatus.CREATED);
    }

    /**
     * Returns the customer's statement: opening balance, invoices, credits and running balance.
     *
     * @param from first date included; the whole history when omitted
     * @param to   last date included; today when omitted
     */
    @GetMapping("/v1/customers/{id}/statement")
    Statement statement(BusinessAccess access, @PathVariable String id,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        return statementService.statement(access, Params.id(id, InvoiceController::customerNotFound),
                Params.date("from", from), Params.date("to", to));
    }

    private static ApiException customerNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Customer not found");
    }
}
