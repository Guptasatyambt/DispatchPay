package org.myorg.dispatchpay.receivable;

import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.catalog.ProductRules;
import org.myorg.dispatchpay.dispatch.DispatchService;
import org.myorg.dispatchpay.dispatch.DispatchService.InvoiceableDispatch;
import org.myorg.dispatchpay.dispatch.DispatchStatus;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.order.OrderService;
import org.myorg.dispatchpay.order.OrderService.DispatchValue;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.ReceivableRepository.ChargeRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CreditRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CreditTable;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CustomerRef;
import org.myorg.dispatchpay.receivable.ReceivableRepository.InvoiceFilter;
import org.myorg.dispatchpay.receivable.ReceivableRepository.InvoiceLineRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.InvoiceRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.NewInvoice;
import org.myorg.dispatchpay.receivable.ReceivableRepository.Position;
import org.myorg.dispatchpay.receivable.Receivables.OpeningBalance;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Invoices of the selected business: issued by DispatchPay (one per confirmed dispatch, or entered
 * by hand with lines, see {@link IssuedInvoices}), or from the external accounting system, by import
 * or entered when a dispatch (challan) is linked to one. An invoice is its goods amount less a
 * discount plus tax and charges; what is still owed on it is always derived from approved credit
 * notes, adjustments and allocations. Reading needs
 * {@link Permission#INVOICE_READ}; linking, opening balances and clearing reviews need
 * {@link Permission#INVOICE_MANAGE}. Invoices belong to customers, not godowns.
 */
@Service
public class InvoiceService {

    public static final int NUMBER_MAX = 40;
    public static final int NOTE_MAX = 500;
    public static final int MAX_CHARGES = 10;
    public static final int CHARGE_LABEL_MAX = 60;
    static final int CREDITS_LIMIT = 100;

    // --- commands ---------------------------------------------------------------------------------

    /** @param amount paise */
    public record ChargeInput(ChargeType type, String label, Long amount) {
    }

    /**
     * An external invoice. Amounts are paise; {@code dueDate} defaults to the invoice date plus the
     * customer's payment terms.
     */
    public record InvoiceInput(String number, LocalDate invoiceDate, LocalDate dueDate, Long goodsAmount,
            Long discountAmount, List<ChargeInput> charges, String note) {
    }

    /** Exactly one of {@code invoiceId} (an invoice already here) and {@code invoice} (by number). */
    public record LinkCommand(UUID invoiceId, InvoiceInput invoice) {
    }

    /** Filters of {@link #list}; {@code null} fields do not filter. Dates are inclusive. */
    public record InvoiceQuery(UUID customerId, InvoiceKind kind, InvoiceStatus status, boolean overdue,
            Boolean needsReview, String number, LocalDate dateFrom, LocalDate dateTo, UUID dispatchId) {
    }

    /**
     * {@code PRICE_PENDING}: an issued invoice with lines still to price, owed nowhere yet;
     * {@code SETTLED} once nothing is outstanding.
     */
    public enum InvoiceStatus {
        PRICE_PENDING, OPEN, SETTLED
    }

    // --- views ------------------------------------------------------------------------------------

    @Schema(name = "InvoiceCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    @Schema(name = "InvoiceChargeView")
    public record ChargeView(ChargeType type, String label, long amount) {
    }

    /**
     * A line of an invoice DispatchPay issued. Quantities in {@code unit} except {@code baseQuantity};
     * money in paise per {@code unit}, {@code null} while unpriced.
     *
     * @param dispatchLineId the dispatch line it bills; {@code null} on an invoice entered by hand
     */
    public record InvoiceLineView(
            int line,
            UUID id,
            UUID productId,
            String sku,
            String productName,
            UUID dispatchLineId,
            BigDecimal quantity,
            String unit,
            BigDecimal unitFactor,
            BigDecimal baseQuantity,
            String baseUnit,
            Long unitPrice,
            BigDecimal discountPercent,
            BigDecimal taxRate,
            Long amount,
            Long discountAmount,
            Long taxAmount,
            Long totalAmount) {
    }

    public record DispatchLinkView(UUID dispatchId, String dispatchNumber, UUID linkedByMembershipId,
            Instant linkedAt) {
    }

    /** A credit note or adjustment against the invoice, approved or not. */
    public record CreditRef(UUID id, String kind, String number, String type, long amount, LocalDate date,
            ApprovalStatus status) {
    }

    /**
     * Amounts in paise. {@code totalAmount = goodsAmount - discountAmount + taxAmount + chargesAmount}
     * ({@code taxAmount} is the tax of the lines); {@code outstandingAmount = totalAmount - creditedAmount
     * - adjustedAmount - allocatedAmount}, from approved credits and active allocations of payments
     * only. While {@code PRICE_PENDING} the amounts cover the priced lines only and nothing is
     * outstanding.
     *
     * @param lines         of an invoice DispatchPay issued ({@code source} DISPATCH or ISSUED); empty otherwise
     * @param unpricedLines lines with a quantity and no price yet
     */
    public record InvoiceView(
            UUID id,
            InvoiceKind kind,
            InvoiceSource source,
            String number,
            CustomerView customer,
            LocalDate invoiceDate,
            LocalDate dueDate,
            long goodsAmount,
            long discountAmount,
            long taxAmount,
            List<ChargeView> charges,
            long chargesAmount,
            long totalAmount,
            long creditedAmount,
            long adjustedAmount,
            long allocatedAmount,
            long outstandingAmount,
            InvoiceStatus status,
            boolean overdue,
            ReviewStatus reviewStatus,
            String reviewNote,
            String note,
            List<InvoiceLineView> lines,
            int unpricedLines,
            List<DispatchLinkView> dispatches,
            List<CreditRef> credits,
            UUID createdByMembershipId,
            Instant createdAt,
            Instant updatedAt,
            long version) {
    }

    public record InvoiceSummary(
            UUID id,
            InvoiceKind kind,
            String number,
            CustomerView customer,
            LocalDate invoiceDate,
            LocalDate dueDate,
            long totalAmount,
            long outstandingAmount,
            InvoiceStatus status,
            boolean overdue,
            ReviewStatus reviewStatus,
            Instant createdAt) {
    }

    /**
     * What a dispatch's outstanding quantities are worth at its order's prices, to help enter the
     * invoice; {@code null} amounts for a direct dispatch, which has no prices.
     */
    public record InvoiceSuggestion(UUID dispatchId, String dispatchNumber, UUID orderId, Long goodsAmount,
            Long discountAmount, Long taxAmount, List<InvoiceSummary> linkedInvoices) {
    }

    private final ReceivableRepository repository;
    private final Receivables receivables;
    private final IssuedInvoices issued;
    private final DispatchService dispatches;
    private final OrderService orders;
    private final AuditWriter audit;
    private final Clock clock;

    public InvoiceService(ReceivableRepository repository, Receivables receivables, IssuedInvoices issued,
            DispatchService dispatches, OrderService orders, AuditWriter audit, Clock clock) {
        this.repository = repository;
        this.receivables = receivables;
        this.issued = issued;
        this.dispatches = dispatches;
        this.orders = orders;
        this.audit = audit;
        this.clock = clock;
    }

    // --- issued invoices --------------------------------------------------------------------------

    /**
     * Issues an invoice entered by hand, numbered like dispatch invoices. Without prices it stays
     * {@code PRICE_PENDING}. Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvoiceView create(BusinessAccess access, IssuedInvoices.IssueCommand command) {
        UUID id = issued.create(access, command);
        return view(access.businessId(), repository.findInvoice(access.businessId(), id).orElseThrow());
    }

    /**
     * Prices a {@code PRICE_PENDING} invoice; it turns {@code OPEN} once every line is priced. Runs
     * inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvoiceView price(BusinessAccess access, UUID id, IssuedInvoices.PricingCommand command) {
        issued.price(access, id, command);
        return view(access.businessId(), repository.findInvoice(access.businessId(), id).orElseThrow());
    }

    // --- M08.S02 link a dispatch ------------------------------------------------------------------

    /**
     * Links a confirmed dispatch to an invoice of the same customer: one already here (by id, or by
     * number when the number is known), or a new external invoice. A number that exists is never
     * created again, so linking challans never duplicates an invoice; an invoice may bill several
     * dispatches and a dispatch may be billed by several invoices. Linking the same pair again changes
     * nothing. A dispatch DispatchPay invoiced itself cannot be linked ({@code 409}), and an invoice it
     * issued bills only its own dispatch. Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvoiceView link(BusinessAccess access, UUID dispatchId, LinkCommand command) {
        access.require(Permission.INVOICE_MANAGE);
        if ((command.invoiceId() == null) == (command.invoice() == null)) {
            throw invalid("Give either invoiceId or invoice");
        }
        UUID businessId = access.businessId();
        InvoiceableDispatch dispatch = dispatches.lockForInvoicing(access, dispatchId);
        if (dispatch.status() != DispatchStatus.CONFIRMED) {
            throw new ApiException(ErrorCode.INVALID_DISPATCH_STATE,
                    "Only a confirmed dispatch can be invoiced; this one is " + dispatch.status());
        }
        Optional<UUID> own = repository.issuedInvoiceOfDispatch(businessId, dispatch.id());
        if (own.isPresent()) {
            throw new ApiException(ErrorCode.CONFLICT, "Dispatch " + dispatch.number() + " was invoiced automatically"
                    + " by invoice " + repository.findInvoice(businessId, own.get()).orElseThrow().number()
                    + " when it was confirmed");
        }
        InvoiceRow invoice;
        boolean created = false;
        if (command.invoiceId() != null) {
            invoice = repository.findInvoice(businessId, command.invoiceId())
                    .orElseThrow(() -> invalid("invoiceId: invoice not found"));
        } else {
            InvoiceInput input = command.invoice();
            String number = text("invoice.number", input.number(), NUMBER_MAX);
            if (number == null) {
                throw invalid("invoice.number is required");
            }
            invoice = repository.findInvoiceByNumber(businessId, number).orElse(null);
            if (invoice != null) {
                requireSameAmounts(invoice, input);
            } else {
                invoice = createExternal(access, dispatch.customerId(), number, input);
                created = true;
            }
        }
        if (invoice.kind() != InvoiceKind.INVOICE) {
            throw invalid("An opening balance cannot bill a dispatch");
        }
        if (invoice.source().issued()) {
            throw invalid("Invoice " + invoice.number() + " was issued by DispatchPay and bills only its own lines");
        }
        if (!invoice.customerId().equals(dispatch.customerId())) {
            throw invalid("Invoice " + invoice.number() + " is of another customer than dispatch "
                    + dispatch.number());
        }
        Instant now = now();
        if (repository.link(businessId, invoice.id(), dispatch.id(), access.membershipId(), now)) {
            Map<String, AuditChange> changes = new LinkedHashMap<>();
            changes.put("dispatchId", new AuditChange(null, dispatch.id()));
            changes.put("dispatchNumber", new AuditChange(null, dispatch.number()));
            audit.append(AuditEvent.manual(businessId, access.membershipId(), "invoice.link", Receivables.RESOURCE,
                    invoice.id(), changes));
        }
        return view(businessId, repository.findInvoice(businessId, invoice.id()).orElseThrow());
    }

    /** Creates an external invoice; the caller audits nothing more. */
    private InvoiceRow createExternal(BusinessAccess access, UUID customerId, String number, InvoiceInput input) {
        UUID businessId = access.businessId();
        if (input.invoiceDate() == null) {
            throw invalid("invoice.invoiceDate is required");
        }
        if (input.goodsAmount() == null) {
            throw invalid("invoice.goodsAmount is required");
        }
        long goods = amount("invoice.goodsAmount", input.goodsAmount(), 0);
        long discount = input.discountAmount() == null ? 0 : amount("invoice.discountAmount", input.discountAmount(), 0);
        if (discount > goods) {
            throw invalid("invoice.discountAmount must not exceed goodsAmount");
        }
        List<ChargeRow> charges = charges(input.charges());
        long total = goods - discount + charges.stream().mapToLong(ChargeRow::amount).sum();
        if (total <= 0 || total > Receivables.AMOUNT_MAX) {
            throw invalid("The invoice total must be between 1 and " + Receivables.AMOUNT_MAX + " paise");
        }
        String note = text("invoice.note", input.note(), NOTE_MAX);
        CustomerRef customer = repository.findCustomer(businessId, customerId).orElseThrow();
        LocalDate dueDate = input.dueDate() != null
                ? input.dueDate()
                : Receivables.dueDate(input.invoiceDate(), customer.paymentTermsDays());
        if (dueDate.isBefore(input.invoiceDate())) {
            throw invalid("invoice.dueDate must not be before invoiceDate");
        }
        LocalDate opening = repository.openingDates(businessId, List.of(customerId)).get(customerId);
        if (opening != null && !input.invoiceDate().isAfter(opening)) {
            throw new ApiException(ErrorCode.CONFLICT, "The opening balance of " + customer.name() + " as of "
                    + opening + " already covers invoices dated on or before it");
        }
        UUID id = UUID.randomUUID();
        try {
            repository.insertInvoice(businessId, new NewInvoice(id, customerId, InvoiceKind.INVOICE,
                    InvoiceSource.EXTERNAL, number, input.invoiceDate(), dueDate, goods, discount, charges, note, null,
                    null), access.membershipId(), now());
        } catch (DuplicateKeyException concurrentLink) {
            throw new ApiException(ErrorCode.CONFLICT, "Invoice " + number + " was just recorded; retry to link it");
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("kind", new AuditChange(null, InvoiceKind.INVOICE.name()));
        changes.put("source", new AuditChange(null, InvoiceSource.EXTERNAL.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("customerId", new AuditChange(null, customerId));
        changes.put("invoiceDate", new AuditChange(null, input.invoiceDate()));
        changes.put("dueDate", new AuditChange(null, dueDate));
        changes.put("goodsAmount", new AuditChange(null, goods));
        changes.put("discountAmount", new AuditChange(null, discount));
        changes.put("charges", new AuditChange(null, charges));
        changes.put("totalAmount", new AuditChange(null, total));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "invoice.create", Receivables.RESOURCE, id,
                changes));
        return repository.findInvoice(businessId, id).orElseThrow();
    }

    /** A known number linked again with amounts must repeat the recorded ones; it is never rewritten. */
    private static void requireSameAmounts(InvoiceRow invoice, InvoiceInput input) {
        boolean differs = input.goodsAmount() != null && input.goodsAmount() != invoice.goodsAmount()
                || input.discountAmount() != null && input.discountAmount() != invoice.discountAmount()
                || input.invoiceDate() != null && !input.invoiceDate().equals(invoice.invoiceDate());
        if (differs) {
            throw new ApiException(ErrorCode.CONFLICT, "Invoice " + invoice.number() + " is already recorded with"
                    + " other details (dated " + invoice.invoiceDate() + ", goods " + invoice.goodsAmount()
                    + " paise); link it by number alone or by invoiceId");
        }
    }

    /** What a dispatch is worth at its order's prices, and the invoices it is already linked to. */
    @Transactional
    public InvoiceSuggestion suggest(BusinessAccess access, UUID dispatchId) {
        access.require(Permission.INVOICE_READ);
        UUID businessId = access.businessId();
        InvoiceableDispatch dispatch = dispatches.lockForInvoicing(access, dispatchId);
        DispatchValue value = dispatch.orderId() == null
                ? null
                : orders.valueOf(businessId, dispatch.orderId(), dispatch.outstandingByOrderLine());
        List<InvoiceSummary> linked = repository.invoicesOfDispatch(businessId, dispatchId).stream()
                .map(id -> summary(businessId, repository.findInvoice(businessId, id).orElseThrow()))
                .toList();
        return new InvoiceSuggestion(dispatch.id(), dispatch.number(), dispatch.orderId(),
                value == null ? null : value.goodsAmount(), value == null ? null : value.discountAmount(),
                value == null ? null : value.taxAmount(), linked);
    }

    // --- opening balances -------------------------------------------------------------------------

    /**
     * Records the opening balance of a customer added before receivables existed (new customers give
     * it when they are created). Once only, and never alongside an invoice dated on or before it.
     * Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvoiceView recordOpeningBalance(BusinessAccess access, UUID customerId, OpeningBalance opening) {
        access.require(Permission.INVOICE_MANAGE);
        UUID businessId = access.businessId();
        repository.findCustomer(businessId, customerId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Customer not found"));
        UUID id = receivables.recordOpeningBalance(businessId, access.membershipId(), false, customerId, opening);
        return view(businessId, repository.findInvoice(businessId, id).orElseThrow());
    }

    // --- review -----------------------------------------------------------------------------------

    /**
     * Clears the review flag a reversed dispatch raised, with a note on what was done about it (for
     * example a credit note). Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvoiceView resolveReview(BusinessAccess access, UUID id, String note) {
        access.require(Permission.INVOICE_MANAGE);
        String resolution = text("note", note, NOTE_MAX);
        if (resolution == null) {
            throw invalid("note is required");
        }
        UUID businessId = access.businessId();
        InvoiceRow invoice = receivables.lockedInvoice(businessId, id);
        if (invoice.reviewStatus() != ReviewStatus.NEEDS_REVIEW) {
            throw new ApiException(ErrorCode.CONFLICT, "This invoice does not need a review");
        }
        repository.clearReview(id, resolution, now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("reviewStatus", new AuditChange(ReviewStatus.NEEDS_REVIEW.name(), ReviewStatus.NONE.name()));
        changes.put("reviewNote", new AuditChange(invoice.reviewNote(), resolution));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "invoice.review-resolve",
                Receivables.RESOURCE, id, changes));
        return view(businessId, repository.findInvoice(businessId, id).orElseThrow());
    }

    // --- M08.S03 read -----------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public InvoiceView get(BusinessAccess access, UUID id) {
        access.require(Permission.INVOICE_READ);
        return view(access.businessId(), repository.findInvoice(access.businessId(), id)
                .orElseThrow(InvoiceService::notFound));
    }

    /** Invoices newest first, a cursor page at a time. */
    @Transactional(readOnly = true)
    public CursorPage<InvoiceSummary> list(BusinessAccess access, InvoiceQuery query, String cursor, int size) {
        access.require(Permission.INVOICE_READ);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        if (query.dateFrom() != null && query.dateTo() != null && query.dateFrom().isAfter(query.dateTo())) {
            throw invalid("dateFrom must not be after dateTo");
        }
        UUID businessId = access.businessId();
        Position after = cursor == null || cursor.isBlank() ? null : decodeCursor(cursor);
        String number = query.number() == null || query.number().isBlank() ? null : query.number().strip();
        String status = query.status() == null ? null : query.status().name();
        List<InvoiceRow> rows = repository.searchInvoices(businessId, new InvoiceFilter(query.customerId(),
                query.kind(), status, query.overdue(), today(businessId), query.needsReview(), number,
                query.dateFrom(), query.dateTo(), query.dispatchId()), after, size + 1);
        boolean more = rows.size() > size;
        List<InvoiceRow> page = more ? rows.subList(0, size) : rows;
        LocalDate today = today(businessId);
        List<InvoiceSummary> items = page.stream().map(row -> summary(row, today)).toList();
        return new CursorPage<>(items, more ? encodeCursor(page.getLast()) : null);
    }

    private InvoiceSummary summary(UUID businessId, InvoiceRow row) {
        return summary(row, today(businessId));
    }

    private static InvoiceSummary summary(InvoiceRow row, LocalDate today) {
        return new InvoiceSummary(row.id(), row.kind(), row.number(), new CustomerView(row.customerId(),
                row.customerName()), row.invoiceDate(), row.dueDate(), row.totalAmount(), row.outstanding(),
                status(row), overdue(row, today), row.reviewStatus(), row.createdAt());
    }

    InvoiceView view(UUID businessId, InvoiceRow row) {
        List<ChargeRow> chargeRows = repository.findCharges(businessId, List.of(row.id()))
                .getOrDefault(row.id(), List.of());
        List<ChargeView> charges = chargeRows.stream()
                .map(charge -> new ChargeView(charge.type(), charge.label(), charge.amount()))
                .toList();
        List<InvoiceLineRow> lineRows = repository.findInvoiceLines(businessId, List.of(row.id()))
                .getOrDefault(row.id(), List.of());
        List<InvoiceLineView> lines = lineRows.stream()
                .map(line -> new InvoiceLineView(line.lineNo(), line.id(), line.productId(), line.sku(),
                        line.productName(), line.dispatchLineId(), ProductRules.plain(line.quantity()), line.unit(),
                        ProductRules.plain(line.unitFactor()), ProductRules.plain(line.baseQuantity()), line.baseUnit(),
                        line.unitPrice(), line.discountPercent(), line.taxRate(), line.amount(), line.discountAmount(),
                        line.taxAmount(), line.amount() == null ? null
                                : line.amount() - line.discountAmount() + line.taxAmount()))
                .toList();
        IssuedInvoices.Totals totals = IssuedInvoices.totals(lineRows, chargeRows);
        long goods = row.pricePending() ? totals.goods() : row.goodsAmount();
        long discount = row.pricePending() ? totals.discount() : row.discountAmount();
        long tax = row.pricePending() ? totals.tax() : row.taxAmount();
        long chargesAmount = row.pricePending() ? totals.charges() : row.chargesAmount();
        List<DispatchLinkView> links = repository.findLinksOfInvoice(businessId, row.id()).stream()
                .map(link -> new DispatchLinkView(link.dispatchId(), link.dispatchNumber(),
                        link.linkedByMembershipId(), link.linkedAt()))
                .toList();
        List<CreditRef> credits = new ArrayList<>();
        for (CreditTable table : CreditTable.values()) {
            for (CreditRow credit : repository.searchCredits(table, businessId, null, row.id(), null, null,
                    CREDITS_LIMIT)) {
                credits.add(new CreditRef(credit.id(), table.name(), credit.number(), credit.type(), credit.amount(),
                        credit.date(), credit.status()));
            }
        }
        return new InvoiceView(row.id(), row.kind(), row.source(), row.number(),
                new CustomerView(row.customerId(), row.customerName()), row.invoiceDate(), row.dueDate(),
                goods, discount, tax, charges, chargesAmount, goods - discount + tax + chargesAmount,
                row.credited(), row.adjusted(), row.allocated(), row.outstanding(), status(row), overdue(row, today(businessId)),
                row.reviewStatus(), row.reviewNote(), row.note(), lines, totals.unpriced(), links, credits,
                row.createdByMembershipId(), row.createdAt(), row.updatedAt(), row.version());
    }

    private static InvoiceStatus status(InvoiceRow row) {
        if (row.pricePending()) {
            return InvoiceStatus.PRICE_PENDING;
        }
        return row.outstanding() == 0 ? InvoiceStatus.SETTLED : InvoiceStatus.OPEN;
    }

    private static boolean overdue(InvoiceRow row, LocalDate today) {
        return row.outstanding() > 0 && row.dueDate().isBefore(today);
    }

    /** Today in the business's time zone. */
    LocalDate today(UUID businessId) {
        return LocalDate.ofInstant(clock.instant(), ZoneId.of(repository.businessTimezone(businessId)));
    }

    // --- validation -------------------------------------------------------------------------------

    static List<ChargeRow> charges(List<ChargeInput> inputs) {
        if (inputs == null) {
            return List.of();
        }
        if (inputs.size() > MAX_CHARGES) {
            throw invalid("invoice.charges must have at most " + MAX_CHARGES + " items");
        }
        List<ChargeRow> charges = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            ChargeInput input = inputs.get(i);
            String field = "invoice.charges[" + i + "]";
            if (input == null || input.type() == null) {
                throw invalid(field + ": type is required (TAX or OTHER)");
            }
            String label = text(field + ".label", input.label(), CHARGE_LABEL_MAX);
            if (label == null) {
                label = input.type() == ChargeType.TAX ? "Tax" : null;
            }
            if (label == null) {
                throw invalid(field + ": label is required");
            }
            if (input.amount() == null) {
                throw invalid(field + ": amount is required");
            }
            charges.add(new ChargeRow(input.type(), label, amount(field + ".amount", input.amount(), 1)));
        }
        return charges;
    }

    static long amount(String field, long value, long min) {
        if (value < min || value > Receivables.AMOUNT_MAX) {
            throw invalid(field + " must be between " + min + " and " + Receivables.AMOUNT_MAX + " paise");
        }
        return value;
    }

    /** Stripped text, {@code null} when blank. */
    static String text(String field, String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stripped = value.strip();
        if (stripped.length() > max) {
            throw invalid(field + " must be at most " + max + " characters");
        }
        return stripped;
    }

    static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

    public static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Invoice not found");
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    // --- cursor -----------------------------------------------------------------------------------

    static String encodeCursor(InvoiceRow last) {
        return encode(last.createdAt(), last.id());
    }

    static String encode(Instant createdAt, UUID id) {
        String raw = createdAt + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static Position decodeCursor(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            return new Position(Instant.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | DateTimeParseException e) {
            throw invalid("cursor is invalid");
        }
    }
}
