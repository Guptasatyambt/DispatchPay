package org.myorg.dispatchpay.receivable;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditSource;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.catalog.ProductRules;
import org.myorg.dispatchpay.catalog.ProductService;
import org.myorg.dispatchpay.catalog.ProductService.OrderProduct;
import org.myorg.dispatchpay.catalog.Unit;
import org.myorg.dispatchpay.dispatch.DispatchBilling;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.notification.NotificationService;
import org.myorg.dispatchpay.order.OrderMoney;
import org.myorg.dispatchpay.order.OrderMoney.LineAmounts;
import org.myorg.dispatchpay.order.OrderService;
import org.myorg.dispatchpay.order.OrderService.LinePrice;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.receivable.InvoiceService.ChargeInput;
import org.myorg.dispatchpay.receivable.ReceivableRepository.ChargeRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CreditLineRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CreditTable;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CustomerRef;
import org.myorg.dispatchpay.receivable.ReceivableRepository.InvoiceLineRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.InvoiceRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.NewIssuedInvoice;
import org.myorg.dispatchpay.receivable.ReceivableRepository.ReturnAwaitingCredit;
import org.myorg.dispatchpay.receivable.ReceivableRepository.ReturnedLineRow;
import org.myorg.dispatchpay.stock.StockQuantity;
import org.myorg.dispatchpay.stock.StockQuantity.Converted;
import org.myorg.dispatchpay.stock.StockQuantity.Problem;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Invoices DispatchPay issues itself: one for every confirmed dispatch, and invoices entered by hand
 * with lines. Each is numbered {@code <2 letters of the business name><YYMM>-<serial>}, the serial
 * counting from 00001 every month of the invoice date. Lines are priced from the dispatch's order
 * line, else from the product's price; a line left without one keeps the invoice
 * {@code PRICE_PENDING} (owed nowhere, every header amount 0) and notifies the members who manage
 * invoices, until someone prices it and it turns {@code OPEN}. Pricing is only possible while
 * pending: an open invoice changes through credit notes and adjustments.
 *
 * <p>A return inspected with a credit note REQUIRED becomes a {@code SALES_RETURN} credit note priced
 * from the invoice lines it came from, pending approval like every credit note; for an invoice still
 * pending, when it is priced. Everything runs in the caller's transaction.
 */
@Component
public class IssuedInvoices implements DispatchBilling {

    public static final int MAX_LINES = 100;
    static final String NUMBER_SERIES = "INV";
    static final String CREDIT_NOTE_PENDING = "CREDIT_NOTE_PENDING";

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal NO_PERCENT = BigDecimal.ZERO.setScale(2);

    /**
     * A line of an invoice entered by hand: {@code quantity} in {@code unit} (the product's base unit
     * when omitted); {@code unitPrice} in paise per that unit, the product's price when omitted.
     */
    public record IssueLineInput(UUID productId, BigDecimal quantity, String unit, Long unitPrice,
            BigDecimal discountPercent, BigDecimal taxRate) {
    }

    /**
     * @param invoiceDate today when {@code null}
     * @param dueDate     the invoice date plus the customer's payment terms when {@code null}
     */
    public record IssueCommand(UUID customerId, LocalDate invoiceDate, LocalDate dueDate, List<IssueLineInput> lines,
            List<ChargeInput> charges, String note) {
    }

    /** {@code null} fields leave the line's value unchanged; an unpriced line needs {@code unitPrice}. */
    public record LinePriceInput(UUID invoiceLineId, Long unitPrice, BigDecimal discountPercent, BigDecimal taxRate) {
    }

    /** {@code null} leaves a field unchanged; {@code charges} replace all. */
    public record PricingCommand(Long version, List<LinePriceInput> lines, List<ChargeInput> charges,
            LocalDate dueDate, String note) {
    }

    /** Sums of priced lines and charges, in paise; {@code unpriced} lines with a quantity and no price. */
    record Totals(long goods, long discount, long tax, long charges, int unpriced) {

        long total() {
            return goods - discount + tax + charges;
        }

        boolean pending() {
            return unpriced > 0 || total() <= 0;
        }
    }

    private final ReceivableRepository repository;
    private final OrderService orders;
    private final ProductService products;
    private final NotificationService notifications;
    private final AuditWriter audit;
    private final Clock clock;

    IssuedInvoices(ReceivableRepository repository, OrderService orders, ProductService products,
            NotificationService notifications, AuditWriter audit, Clock clock) {
        this.repository = repository;
        this.orders = orders;
        this.products = products;
        this.notifications = notifications;
        this.audit = audit;
        this.clock = clock;
    }

    // --- dispatch confirmed -----------------------------------------------------------------------

    /**
     * Issues the invoice of a just-confirmed dispatch, one line per dispatch line. A dispatch dated on
     * or before the customer's opening balance is already in it, so it is not invoiced (the managers
     * are told).
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void dispatchConfirmed(BusinessAccess access, ConfirmedDispatch dispatch) {
        UUID businessId = access.businessId();
        if (repository.issuedInvoiceOfDispatch(businessId, dispatch.id()).isPresent()) {
            return;
        }
        CustomerRef customer = repository.findCustomer(businessId, dispatch.customerId()).orElseThrow();
        LocalDate opening = repository.openingDates(businessId, List.of(customer.id())).get(customer.id());
        if (opening != null && !dispatch.dispatchDate().isAfter(opening)) {
            notifications.notifyHolders(businessId, Permission.INVOICE_MANAGE,
                    NotificationService.DISPATCH_NOT_INVOICED, "Dispatch " + dispatch.number() + " was not invoiced",
                    "Dispatch " + dispatch.number() + " is dated " + dispatch.dispatchDate() + ", on or before the"
                            + " opening balance of " + customer.name() + " as of " + opening
                            + ", which already covers it.",
                    "dispatch", dispatch.id());
            return;
        }
        Map<UUID, LinePrice> orderPrices = dispatch.orderId() == null
                ? Map.of()
                : orders.linePrices(businessId, dispatch.orderId());
        Map<UUID, Long> productPrices = repository.productPrices(businessId,
                dispatch.lines().stream().map(ConfirmedLine::productId).distinct().toList());
        UUID id = UUID.randomUUID();
        List<InvoiceLineRow> lines = new ArrayList<>();
        for (ConfirmedLine line : dispatch.lines()) {
            LinePrice ordered = line.orderLineId() == null ? null : orderPrices.get(line.orderLineId());
            Long price = ordered == null ? null : ordered.unitPrice();
            if (price == null) {
                Long basePrice = productPrices.get(line.productId());
                price = basePrice == null ? null : OrderMoney.unitPrice(basePrice, line.unitFactor());
            }
            BigDecimal discount = ordered == null ? NO_PERCENT : ordered.discountPercent();
            BigDecimal tax = ordered == null ? NO_PERCENT : ordered.taxRate();
            InvoiceLineRow row = new InvoiceLineRow(UUID.randomUUID(), id, lines.size() + 1, line.productId(), null,
                    null, null, line.dispatchLineId(), line.quantity(), line.unit(), line.unitFactor(),
                    line.baseQuantity(), price, discount, tax, null, null, null);
            try {
                lines.add(priced(row));
            } catch (ArithmeticException tooLarge) {
                lines.add(unpriced(row));
            }
        }
        issue(businessId, access.membershipId(), id, customer, InvoiceSource.DISPATCH, dispatch.dispatchDate(), null,
                lines, List.of(), "Dispatch " + dispatch.number(), dispatch);
    }

    // --- entered by hand --------------------------------------------------------------------------

    /** Issues an invoice entered by hand; returns its id. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID create(BusinessAccess access, IssueCommand command) {
        access.require(Permission.INVOICE_MANAGE);
        UUID businessId = access.businessId();
        if (command.customerId() == null) {
            throw invalid("customerId is required");
        }
        CustomerRef customer = repository.findCustomer(businessId, command.customerId())
                .orElseThrow(() -> invalid("customerId: customer not found"));
        LocalDate invoiceDate = command.invoiceDate() != null ? command.invoiceDate() : today(businessId);
        if (command.dueDate() != null && command.dueDate().isBefore(invoiceDate)) {
            throw invalid("dueDate must not be before invoiceDate");
        }
        LocalDate opening = repository.openingDates(businessId, List.of(customer.id())).get(customer.id());
        if (opening != null && !invoiceDate.isAfter(opening)) {
            throw new ApiException(ErrorCode.CONFLICT, "The opening balance of " + customer.name() + " as of "
                    + opening + " already covers invoices dated on or before it");
        }
        List<IssueLineInput> inputs = command.lines() == null ? List.of() : command.lines();
        if (inputs.isEmpty() || inputs.size() > MAX_LINES) {
            throw invalid("lines must have between 1 and " + MAX_LINES + " items");
        }
        Map<UUID, Integer> firstLine = new LinkedHashMap<>();
        for (int i = 0; i < inputs.size(); i++) {
            IssueLineInput input = inputs.get(i);
            if (input == null || input.productId() == null || input.quantity() == null) {
                throw lineError(i, "productId and quantity are required");
            }
            Integer first = firstLine.putIfAbsent(input.productId(), i);
            if (first != null) {
                throw lineError(i, "the same product as lines[" + first + "]; list each product once");
            }
        }
        Map<UUID, OrderProduct> found = products.findForOrders(businessId, firstLine.keySet());
        UUID id = UUID.randomUUID();
        List<InvoiceLineRow> lines = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            IssueLineInput input = inputs.get(i);
            OrderProduct product = found.get(input.productId());
            if (product == null) {
                throw lineError(i, "product not found");
            }
            if (input.quantity().signum() <= 0) {
                throw lineError(i, "quantity must be greater than zero");
            }
            Unit unit = null;
            if (input.unit() != null && !input.unit().isBlank()) {
                unit = ProductRules.unit(input.unit());
                if (unit == null) {
                    throw lineError(i, "unit must be one of " + List.of(Unit.values()));
                }
            }
            StockQuantity quantity = switch (StockQuantity.convert(product.stock(), input.quantity(), unit)) {
                case Converted converted -> converted.quantity();
                case Problem problem -> throw lineError(i, problem.message());
            };
            Long price = input.unitPrice() != null
                    ? price(i, input.unitPrice())
                    : product.price() == null ? null : OrderMoney.unitPrice(product.price(), quantity.factor());
            InvoiceLineRow row = new InvoiceLineRow(UUID.randomUUID(), id, i + 1, product.stock().id(), null, null,
                    null, null, quantity.entered(), quantity.unit().name(), quantity.factor(), quantity.base(), price,
                    percent(i, "discountPercent", input.discountPercent(), NO_PERCENT),
                    percent(i, "taxRate", input.taxRate(), NO_PERCENT), null, null, null);
            try {
                lines.add(priced(row));
            } catch (ArithmeticException e) {
                throw lineError(i, "amount is too large");
            }
        }
        List<ChargeRow> charges = InvoiceService.charges(command.charges());
        String note = InvoiceService.text("note", command.note(), InvoiceService.NOTE_MAX);
        requireWithinMax(totals(lines, charges));
        return issue(businessId, access.membershipId(), id, customer, InvoiceSource.ISSUED, invoiceDate,
                command.dueDate(), lines, charges, note, null);
    }

    // --- pricing ----------------------------------------------------------------------------------

    /**
     * Prices a {@code PRICE_PENDING} invoice last read at {@code version}: line prices, discounts and
     * tax rates, its charges, due date and note. Once every line with a quantity has a price and the
     * total is above zero it turns {@code OPEN}, its notifications are resolved and credit notes are
     * built for its returns awaiting one.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void price(BusinessAccess access, UUID id, PricingCommand command) {
        access.require(Permission.INVOICE_MANAGE);
        if (command.version() == null) {
            throw invalid("version is required");
        }
        UUID businessId = access.businessId();
        if (!repository.lockInvoice(businessId, id)) {
            throw InvoiceService.notFound();
        }
        InvoiceRow invoice = repository.findInvoice(businessId, id).orElseThrow();
        if (!invoice.source().issued()) {
            throw new ApiException(ErrorCode.CONFLICT, "Invoice " + invoice.number() + " came from outside"
                    + " DispatchPay and has no lines to price");
        }
        if (!invoice.pricePending()) {
            throw new ApiException(ErrorCode.CONFLICT, "Invoice " + invoice.number() + " is already priced; change"
                    + " what is owed with a credit note or an adjustment");
        }
        if (invoice.version() != command.version()) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT,
                    "This invoice was changed by another request; reload and retry");
        }
        List<InvoiceLineRow> lines = new ArrayList<>(repository.findInvoiceLines(businessId, List.of(id))
                .getOrDefault(id, List.of()));
        Map<UUID, Integer> positions = new HashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            positions.put(lines.get(i).id(), i);
        }
        List<LinePriceInput> inputs = command.lines() == null ? List.of() : command.lines();
        Map<UUID, Integer> firstLine = new HashMap<>();
        List<Map<String, Object>> changedLines = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            LinePriceInput input = inputs.get(i);
            if (input == null || input.invoiceLineId() == null) {
                throw lineError(i, "invoiceLineId is required");
            }
            Integer first = firstLine.putIfAbsent(input.invoiceLineId(), i);
            if (first != null) {
                throw lineError(i, "the same invoice line as lines[" + first + "]; list each line once");
            }
            Integer position = positions.get(input.invoiceLineId());
            if (position == null) {
                throw lineError(i, "invoice line not found");
            }
            InvoiceLineRow line = lines.get(position);
            Long price = input.unitPrice() != null ? price(i, input.unitPrice()) : line.unitPrice();
            if (price == null) {
                throw lineError(i, "unitPrice is required for a line without a price");
            }
            InvoiceLineRow changed = new InvoiceLineRow(line.id(), line.invoiceId(), line.lineNo(), line.productId(),
                    line.sku(), line.productName(), line.baseUnit(), line.dispatchLineId(), line.quantity(),
                    line.unit(), line.unitFactor(), line.baseQuantity(), price,
                    percent(i, "discountPercent", input.discountPercent(), line.discountPercent()),
                    percent(i, "taxRate", input.taxRate(), line.taxRate()), null, null, null);
            try {
                changed = priced(changed);
            } catch (ArithmeticException e) {
                throw lineError(i, "amount is too large");
            }
            lines.set(position, changed);
            repository.updateInvoiceLine(changed);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("invoiceLineId", line.id());
            entry.put("unitPrice", new AuditChange(line.unitPrice(), changed.unitPrice()));
            entry.put("discountPercent", new AuditChange(line.discountPercent(), changed.discountPercent()));
            entry.put("taxRate", new AuditChange(line.taxRate(), changed.taxRate()));
            changedLines.add(entry);
        }
        List<ChargeRow> charges;
        if (command.charges() != null) {
            charges = InvoiceService.charges(command.charges());
            repository.replaceCharges(businessId, id, charges);
        } else {
            charges = repository.findCharges(businessId, List.of(id)).getOrDefault(id, List.of());
        }
        LocalDate dueDate = command.dueDate() != null ? command.dueDate() : invoice.dueDate();
        if (dueDate.isBefore(invoice.invoiceDate())) {
            throw invalid("dueDate must not be before invoiceDate");
        }
        String note = command.note() != null
                ? InvoiceService.text("note", command.note(), InvoiceService.NOTE_MAX)
                : invoice.note();
        Totals totals = totals(lines, charges);
        requireWithinMax(totals);
        if (totals.unpriced() == 0 && totals.total() <= 0) {
            throw invalid("The invoice total must be greater than 0");
        }
        Instant now = now();
        repository.updateIssuedHeader(id, totals.pending(), totals.goods(), totals.discount(), totals.tax(),
                totals.charges(), dueDate, note, now);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        if (!changedLines.isEmpty()) {
            changes.put("lines", new AuditChange(null, changedLines));
        }
        if (command.charges() != null) {
            changes.put("charges", new AuditChange(null, charges));
        }
        if (!dueDate.equals(invoice.dueDate())) {
            changes.put("dueDate", new AuditChange(invoice.dueDate(), dueDate));
        }
        if (command.note() != null) {
            changes.put("note", new AuditChange(invoice.note(), note));
        }
        if (!totals.pending()) {
            changes.put("status", new AuditChange("PRICE_PENDING", "OPEN"));
            changes.put("totalAmount", new AuditChange(0L, totals.total()));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "invoice.price", Receivables.RESOURCE, id,
                changes));
        if (!totals.pending()) {
            notifications.resolve(businessId, NotificationService.INVOICE_PRICE_PENDING, id);
            LocalDate today = today(businessId);
            for (ReturnAwaitingCredit pending : repository.returnsAwaitingCredit(businessId, id)) {
                creditReturn(businessId, access.membershipId(), pending.id(), pending.number(),
                        pending.dispatchNumber(), pending.customerId(), today, repository.returnedLines(pending.id()));
            }
        }
    }

    // --- dispatch reversed ------------------------------------------------------------------------

    /**
     * Takes reversed quantities off the dispatch's invoice while it is still {@code PRICE_PENDING};
     * returns its id then. A priced invoice is left alone (the caller flags it for review).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> reduceForReversal(UUID businessId, UUID initiatorMembershipId, UUID dispatchId,
            String reason) {
        Optional<UUID> found = repository.issuedInvoiceOfDispatch(businessId, dispatchId);
        if (found.isEmpty() || !repository.lockInvoice(businessId, found.get())) {
            return Optional.empty();
        }
        UUID id = found.get();
        InvoiceRow invoice = repository.findInvoice(businessId, id).orElseThrow();
        if (!invoice.pricePending()) {
            return Optional.empty();
        }
        Map<UUID, BigDecimal> left = repository.unreversedQuantities(businessId, dispatchId);
        List<Map<String, Object>> changedLines = new ArrayList<>();
        for (InvoiceLineRow line : repository.findInvoiceLines(businessId, List.of(id)).getOrDefault(id, List.of())) {
            BigDecimal base = line.dispatchLineId() == null ? null : left.get(line.dispatchLineId());
            if (base == null || base.compareTo(line.baseQuantity()) == 0) {
                continue;
            }
            BigDecimal quantity = ProductRules.plain(base.divide(line.unitFactor(), ProductRules.SCALE,
                    RoundingMode.HALF_UP));
            InvoiceLineRow changed = new InvoiceLineRow(line.id(), line.invoiceId(), line.lineNo(), line.productId(),
                    line.sku(), line.productName(), line.baseUnit(), line.dispatchLineId(), quantity, line.unit(),
                    line.unitFactor(), ProductRules.plain(base), line.unitPrice(), line.discountPercent(),
                    line.taxRate(), null, null, null);
            repository.updateInvoiceLine(priced(changed));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("invoiceLineId", line.id());
            entry.put("baseQuantity", new AuditChange(ProductRules.plain(line.baseQuantity()), ProductRules.plain(base)));
            changedLines.add(entry);
        }
        Instant now = now();
        repository.updateIssuedHeader(id, true, 0, 0, 0, 0, invoice.dueDate(), invoice.note(), now);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("lines", new AuditChange(null, changedLines));
        changes.put("reason", new AuditChange(null, reason));
        audit.append(AuditEvent.system(businessId, initiatorMembershipId, AuditSource.SYSTEM, "invoice.reversal-adjust",
                Receivables.RESOURCE, id, changes));
        return Optional.of(id);
    }

    // --- returns ----------------------------------------------------------------------------------

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void returnNeedsCredit(BusinessAccess access, InspectedReturn inspected) {
        creditReturn(access.businessId(), access.membershipId(), inspected.id(), inspected.number(),
                inspected.dispatchNumber(), inspected.customerId(), inspected.inspectedOn(), inspected.lines().stream()
                        .map(line -> new ReturnedLineRow(line.returnLineId(), line.dispatchLineId(), line.quantity(),
                                line.unit(), line.baseQuantity()))
                        .toList());
    }

    /**
     * Builds the pending credit note of a return from the invoice lines of its dispatch, each returned
     * quantity at its invoice line's price, discount and tax rate. Against the invoice when it still
     * owes that much, on account otherwise. Nothing when the dispatch was not invoiced here, the
     * invoice is still pending (it is built when priced) or a credit note was already built.
     */
    private void creditReturn(UUID businessId, UUID membershipId, UUID returnId, String returnNumber,
            String dispatchNumber, UUID customerId, LocalDate date, List<ReturnedLineRow> returned) {
        if (repository.returnHasCreditNote(returnId)) {
            return;
        }
        Map<UUID, InvoiceLineRow> billed = repository.invoiceLinesOfDispatchLines(businessId,
                returned.stream().map(ReturnedLineRow::dispatchLineId).toList());
        if (billed.isEmpty()) {
            return;
        }
        UUID invoiceId = billed.values().iterator().next().invoiceId();
        repository.lockInvoice(businessId, invoiceId);
        InvoiceRow invoice = repository.findInvoice(businessId, invoiceId).orElseThrow();
        if (invoice.pricePending()) {
            return;
        }
        UUID id = UUID.randomUUID();
        List<CreditLineRow> lines = new ArrayList<>();
        long total = 0;
        for (ReturnedLineRow line : returned) {
            InvoiceLineRow source = billed.get(line.dispatchLineId());
            if (source == null || source.unitPrice() == null) {
                continue;
            }
            LineAmounts amounts = OrderMoney.line(source.unitPrice(), line.baseQuantity(), source.unitFactor(),
                    source.discountPercent(), source.taxRate());
            lines.add(new CreditLineRow(UUID.randomUUID(), id, lines.size() + 1, source.id(), line.returnLineId(),
                    source.productId(), null, null, ProductRules.plain(line.quantity()), line.unit(),
                    ProductRules.plain(line.baseQuantity()), source.unitPrice(), source.unit(), source.unitFactor(),
                    source.discountPercent(), source.taxRate(), amounts.amount(), amounts.discount(), amounts.tax()));
            total += amounts.total();
        }
        if (total <= 0) {
            return;
        }
        UUID against = total <= invoice.outstanding() ? invoice.id() : null;
        String number = "CN-%06d".formatted(repository.nextNumber(businessId, CreditTable.CREDIT_NOTE.series));
        String note = "Return " + returnNumber + " of dispatch " + dispatchNumber + (against != null ? ""
                : "; more than invoice " + invoice.number() + " still owes, so on account");
        Instant now = now();
        repository.insertCreditNote(id, businessId, number, customerId, against, returnId,
                CreditNoteReason.SALES_RETURN, total, date, note, membershipId, now);
        repository.markReturnSource(id);
        lines.forEach(line -> repository.insertCreditLine(businessId, line));
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, ApprovalStatus.PENDING_APPROVAL.name()));
        changes.put("source", new AuditChange(null, "RETURN"));
        changes.put("number", new AuditChange(null, number));
        changes.put("customerId", new AuditChange(null, customerId));
        changes.put("invoiceId", new AuditChange(null, against));
        changes.put("returnId", new AuditChange(null, returnId));
        changes.put("reason", new AuditChange(null, CreditNoteReason.SALES_RETURN.name()));
        changes.put("amount", new AuditChange(null, total));
        changes.put("date", new AuditChange(null, date));
        audit.append(AuditEvent.system(businessId, membershipId, AuditSource.SYSTEM, "credit-note.create",
                "credit_note", id, changes));
        notifications.notifyHolders(businessId, Permission.RECEIVABLE_ADJUST, CREDIT_NOTE_PENDING,
                "Credit note " + number + " awaits approval",
                "Credit note " + number + " of " + total + " paise for return " + returnNumber + " (invoice "
                        + invoice.number() + ") was built from the invoice prices. Check the prices and approve it.",
                "credit_note", id);
    }

    // --- shared -----------------------------------------------------------------------------------

    private UUID issue(UUID businessId, UUID membershipId, UUID id, CustomerRef customer, InvoiceSource source,
            LocalDate invoiceDate, LocalDate dueDate, List<InvoiceLineRow> lines, List<ChargeRow> charges, String note,
            ConfirmedDispatch dispatch) {
        Totals totals = totals(lines, charges);
        LocalDate due = dueDate != null ? dueDate : Receivables.dueDate(invoiceDate, customer.paymentTermsDays());
        String number = nextNumber(businessId, invoiceDate);
        Instant now = now();
        repository.insertIssuedInvoice(businessId, new NewIssuedInvoice(id, customer.id(), source, number, invoiceDate,
                due, totals.pending(), totals.pending() ? 0 : totals.goods(), totals.pending() ? 0 : totals.discount(),
                totals.pending() ? 0 : totals.tax(), totals.pending() ? 0 : totals.charges(), charges, note),
                membershipId, now);
        lines.forEach(line -> repository.insertInvoiceLine(businessId, line));
        if (dispatch != null) {
            repository.link(businessId, id, dispatch.id(), membershipId, now);
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("kind", new AuditChange(null, InvoiceKind.INVOICE.name()));
        changes.put("source", new AuditChange(null, source.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("customerId", new AuditChange(null, customer.id()));
        changes.put("invoiceDate", new AuditChange(null, invoiceDate));
        changes.put("dueDate", new AuditChange(null, due));
        changes.put("status", new AuditChange(null, totals.pending() ? "PRICE_PENDING" : "OPEN"));
        changes.put("lineCount", new AuditChange(null, lines.size()));
        changes.put("totalAmount", new AuditChange(null, totals.pending() ? 0 : totals.total()));
        if (dispatch != null) {
            changes.put("dispatchId", new AuditChange(null, dispatch.id()));
            changes.put("dispatchNumber", new AuditChange(null, dispatch.number()));
        }
        audit.append(AuditEvent.manual(businessId, membershipId, "invoice.create", Receivables.RESOURCE, id, changes));
        if (totals.pending()) {
            String what = totals.unpriced() > 0
                    ? totals.unpriced() + (totals.unpriced() == 1 ? " line has" : " lines have") + " no price"
                    : "its total is 0";
            notifications.notifyHolders(businessId, Permission.INVOICE_MANAGE, NotificationService.INVOICE_PRICE_PENDING,
                    "Invoice " + number + " needs prices",
                    "Invoice " + number + " for " + customer.name()
                            + (dispatch == null ? "" : " (dispatch " + dispatch.number() + ")") + ": " + what
                            + ". It is not owed until every line is priced.",
                    Receivables.RESOURCE, id);
        }
        return id;
    }

    /**
     * The next number for an invoice dated {@code date}: two letters of the business name, then YYMM,
     * then the month's serial; a number already taken (by an imported invoice) is skipped.
     */
    String nextNumber(UUID businessId, LocalDate date) {
        String head = prefix(repository.businessName(businessId))
                + "%02d%02d".formatted(date.getYear() % 100, date.getMonthValue());
        String series = NUMBER_SERIES + head.substring(2);
        while (true) {
            String number = head + "-%05d".formatted(repository.nextNumber(businessId, series));
            if (repository.takenNumbers(businessId, List.of(number)).isEmpty()) {
                return number;
            }
        }
    }

    /** The first two Latin letters of the name, upper-case, padded with X. */
    static String prefix(String name) {
        StringBuilder prefix = new StringBuilder(2);
        for (int i = 0; i < name.length() && prefix.length() < 2; i++) {
            char c = name.charAt(i);
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z') {
                prefix.append(Character.toUpperCase(c));
            }
        }
        while (prefix.length() < 2) {
            prefix.append('X');
        }
        return prefix.toString();
    }

    static Totals totals(List<InvoiceLineRow> lines, List<ChargeRow> charges) {
        long goods = 0;
        long discount = 0;
        long tax = 0;
        int unpriced = 0;
        for (InvoiceLineRow line : lines) {
            if (line.amount() == null) {
                if (line.baseQuantity().signum() > 0) {
                    unpriced++;
                }
                continue;
            }
            goods += line.amount();
            discount += line.discountAmount();
            tax += line.taxAmount();
        }
        return new Totals(goods, discount, tax, charges.stream().mapToLong(ChargeRow::amount).sum(), unpriced);
    }

    /** The line with its amounts computed from its price; unchanged amounts ({@code null}) without one. */
    private static InvoiceLineRow priced(InvoiceLineRow line) {
        if (line.unitPrice() == null) {
            return unpriced(line);
        }
        LineAmounts amounts = OrderMoney.line(line.unitPrice(), line.baseQuantity(), line.unitFactor(),
                line.discountPercent(), line.taxRate());
        return new InvoiceLineRow(line.id(), line.invoiceId(), line.lineNo(), line.productId(), line.sku(),
                line.productName(), line.baseUnit(), line.dispatchLineId(), line.quantity(), line.unit(),
                line.unitFactor(), line.baseQuantity(), line.unitPrice(), line.discountPercent(), line.taxRate(),
                amounts.amount(), amounts.discount(), amounts.tax());
    }

    private static InvoiceLineRow unpriced(InvoiceLineRow line) {
        return new InvoiceLineRow(line.id(), line.invoiceId(), line.lineNo(), line.productId(), line.sku(),
                line.productName(), line.baseUnit(), line.dispatchLineId(), line.quantity(), line.unit(),
                line.unitFactor(), line.baseQuantity(), null, line.discountPercent(), line.taxRate(), null, null, null);
    }

    private static void requireWithinMax(Totals totals) {
        if (totals.total() > Receivables.AMOUNT_MAX) {
            throw invalid("The invoice total must be at most " + Receivables.AMOUNT_MAX + " paise");
        }
    }

    private static Long price(int index, long price) {
        if (price < 0 || price > ProductRules.PRICE_MAX) {
            throw lineError(index, "unitPrice must be between 0 and " + ProductRules.PRICE_MAX + " paise");
        }
        return price;
    }

    /** A percentage from 0 to 100 with at most 2 decimals; {@code fallback} when {@code null}. */
    static BigDecimal percent(int index, String field, BigDecimal value, BigDecimal fallback) {
        if (value == null) {
            return fallback;
        }
        if (value.signum() < 0 || value.compareTo(HUNDRED) > 0 || value.stripTrailingZeros().scale() > 2) {
            throw lineError(index, field + " must be between 0 and 100 with at most 2 decimals");
        }
        return value.setScale(2);
    }

    private LocalDate today(UUID businessId) {
        return LocalDate.ofInstant(clock.instant(), ZoneId.of(repository.businessTimezone(businessId)));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException lineError(int index, String message) {
        return invalid("lines[" + index + "]: " + message);
    }

    private static ApiException invalid(String message) {
        return InvoiceService.invalid(message);
    }
}
