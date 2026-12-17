package org.myorg.dispatchpay.receivable;

import java.math.BigDecimal;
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
import org.myorg.dispatchpay.receivable.IssuedInvoices.IssueCommand;
import org.myorg.dispatchpay.receivable.IssuedInvoices.IssueLineInput;
import org.myorg.dispatchpay.receivable.IssuedInvoices.LinePriceInput;
import org.myorg.dispatchpay.receivable.IssuedInvoices.PricingCommand;
import org.myorg.dispatchpay.receivable.Receivables.OpeningBalance;
import org.myorg.dispatchpay.receivable.StatementService.Statement;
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

    /**
     * {@code quantity} in {@code unit} (the product's base unit when omitted); {@code unitPrice} paise
     * per that unit, the product's price when omitted; percentages 0 to 100 with 2 decimals.
     */
    public record IssueLineRequest(@NotNull UUID productId, @NotNull BigDecimal quantity, @Size(max = 16) String unit,
            Long unitPrice, BigDecimal discountPercent, BigDecimal taxRate) {
    }

    /** An invoice entered by hand; its number is assigned ({@code AN2612-00001}). */
    public record CreateInvoiceRequest(
            @NotNull UUID customerId,
            String invoiceDate,
            String dueDate,
            @Size(max = IssuedInvoices.MAX_LINES) List<@NotNull IssueLineRequest> lines,
            @Size(max = InvoiceService.MAX_CHARGES) List<@NotNull ChargeRequest> charges,
            @Size(max = InvoiceService.NOTE_MAX) String note) {
    }

    /** Omitted fields leave the line's value unchanged; an unpriced line needs {@code unitPrice}. */
    @Schema(name = "InvoiceLinePriceRequest")
    public record LinePriceRequest(@NotNull UUID invoiceLineId, Long unitPrice, BigDecimal discountPercent,
            BigDecimal taxRate) {
    }

    /** Omitted fields are unchanged; {@code charges} replace all when given. */
    public record PriceInvoiceRequest(
            @NotNull Long version,
            @Size(max = IssuedInvoices.MAX_LINES) List<@NotNull LinePriceRequest> lines,
            @Size(max = InvoiceService.MAX_CHARGES) List<@NotNull ChargeRequest> charges,
            String dueDate,
            @Size(max = InvoiceService.NOTE_MAX) String note) {
    }

    record CreatePayload(UUID businessId, IssueCommand command) {
    }

    record PricePayload(UUID businessId, UUID invoiceId, PricingCommand command) {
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
     * @param status      {@code PRICE_PENDING} (lines to price), {@code OPEN} (something outstanding) or {@code SETTLED}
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

    /**
     * Issues an invoice by hand, with product lines. Lines without a price (none given, none on the
     * product) leave it {@code PRICE_PENDING}, not owed until priced.
     */
    @PostMapping("/v1/invoices")
    ResponseEntity<InvoiceView> create(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreateInvoiceRequest body,
            BusinessAccess access) {
        IssueCommand command = new IssueCommand(body.customerId(), Params.date("invoiceDate", body.invoiceDate()),
                Params.date("dueDate", body.dueDate()), body.lines() == null ? null : body.lines().stream()
                        .map(line -> new IssueLineInput(line.productId(), line.quantity(), line.unit(),
                                line.unitPrice(), line.discountPercent(), line.taxRate()))
                        .toList(),
                charges(body.charges()), body.note());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "invoices.create",
                idempotencyKey, new CreatePayload(access.businessId(), command));
        return idempotentExecutor
                .execute(request, InvoiceView.class, () -> invoiceService.create(access, command))
                .toResponse(HttpStatus.CREATED);
    }

    /**
     * Prices a {@code PRICE_PENDING} invoice last read at {@code version}: line prices, discounts, tax
     * rates, charges, due date and note. It turns {@code OPEN} (owed) once every line is priced; a
     * priced invoice changes only through credit notes and adjustments ({@code 409}).
     */
    @PatchMapping("/v1/invoices/{id}")
    ResponseEntity<InvoiceView> price(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @Valid @RequestBody PriceInvoiceRequest body,
            BusinessAccess access) {
        UUID invoiceId = Params.id(id, InvoiceService::notFound);
        PricingCommand command = new PricingCommand(body.version(), body.lines() == null ? null : body.lines().stream()
                .map(line -> new LinePriceInput(line.invoiceLineId(), line.unitPrice(), line.discountPercent(),
                        line.taxRate()))
                .toList(), charges(body.charges()), Params.date("dueDate", body.dueDate()), body.note());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "invoices.price",
                idempotencyKey, new PricePayload(access.businessId(), invoiceId, command));
        return idempotentExecutor
                .execute(request, InvoiceView.class, () -> invoiceService.price(access, invoiceId, command))
                .toResponse(HttpStatus.OK);
    }

    private static List<ChargeInput> charges(List<ChargeRequest> charges) {
        return charges == null ? null : charges.stream()
                .map(charge -> new ChargeInput(Params.constant(ChargeType.class, "type", charge.type()),
                        charge.label(), charge.amount()))
                .toList();
    }

    /** Returns an invoice with its amounts, lines, linked dispatches, credits and outstanding balance. */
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
