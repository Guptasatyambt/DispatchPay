package org.myorg.dispatchpay.receivable;

import java.math.BigDecimal;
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
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.catalog.ProductRules;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.order.OrderMoney;
import org.myorg.dispatchpay.order.OrderMoney.LineAmounts;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CreditLineRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CreditRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CreditTable;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CustomerRef;
import org.myorg.dispatchpay.receivable.ReceivableRepository.InvoiceRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.Position;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Credit notes and receivable adjustments (TDS, discount, write-off, round-off): the non-cash ways
 * an amount owed goes down. Both need {@link Permission#RECEIVABLE_ADJUST} and are created
 * {@code PENDING_APPROVAL}; only an approval by another member holding that permission (or the
 * owner, who may approve their own) makes them count. Against an invoice, neither may take it below
 * zero, checked under the invoice's lock both when created and when approved, so concurrent
 * approvals cannot over-adjust. A credit note may also be on account, for the customer as a whole.
 * Reading needs {@link Permission#INVOICE_READ}.
 */
@Service
public class CreditService {

    public static final int NOTE_MAX = 500;

    /** Which kind of credit an id refers to. */
    public enum CreditKind {
        CREDIT_NOTE(CreditTable.CREDIT_NOTE, "credit_note", "credit-note"),
        ADJUSTMENT(CreditTable.ADJUSTMENT, "receivable_adjustment", "receivable-adjustment");

        final CreditTable table;
        final String resource;
        final String action;

        CreditKind(CreditTable table, String resource, String action) {
            this.table = table;
            this.resource = resource;
            this.action = action;
        }
    }

    /**
     * @param invoiceId {@code null}: on account
     * @param returnId  the return it compensates, if any; of the same customer
     * @param date      the credit note's date; today when {@code null}
     */
    public record NewCreditNote(UUID customerId, UUID invoiceId, UUID returnId, CreditNoteReason reason, Long amount,
            LocalDate date, String note) {
    }

    /** @param date the adjustment's date; today when {@code null} */
    public record NewAdjustment(UUID invoiceId, AdjustmentType type, Long amount, LocalDate date, String note) {
    }

    @Schema(name = "CreditCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    /**
     * A returned line a {@code RETURN} credit note pays back: {@code quantity} in {@code unit} as
     * returned; {@code unitPrice} paise per {@code priceUnit} (the invoice line's unit).
     */
    public record CreditLineView(int line, UUID id, UUID invoiceLineId, UUID returnLineId, UUID productId, String sku,
            String productName, BigDecimal quantity, String unit, BigDecimal baseQuantity, long unitPrice,
            String priceUnit, BigDecimal discountPercent, BigDecimal taxRate, long amount, long discountAmount,
            long taxAmount, long totalAmount) {
    }

    /** A new price for a line of a pending {@code RETURN} credit note, in paise per its price unit. */
    public record CreditLinePrice(UUID creditNoteLineId, Long unitPrice) {
    }

    /**
     * A credit note ({@code type} is its reason) or an adjustment ({@code type} is its type).
     *
     * @param invoiceId {@code null} for a credit note on account
     * @param source    {@code MANUAL}, or {@code RETURN} for a credit note built from an inspected return
     * @param lines     the returned goods of a {@code RETURN} credit note; empty otherwise
     */
    public record CreditView(
            UUID id,
            CreditKind kind,
            String number,
            CustomerView customer,
            UUID invoiceId,
            String invoiceNumber,
            UUID returnId,
            String type,
            long amount,
            LocalDate date,
            String note,
            ApprovalStatus status,
            String source,
            List<CreditLineView> lines,
            UUID createdByMembershipId,
            Instant createdAt,
            UUID decidedByMembershipId,
            Instant decidedAt,
            String decisionNote,
            long version) {
    }

    private final ReceivableRepository repository;
    private final Receivables receivables;
    private final AuditWriter audit;
    private final Clock clock;

    public CreditService(ReceivableRepository repository, Receivables receivables, AuditWriter audit, Clock clock) {
        this.repository = repository;
        this.receivables = receivables;
        this.audit = audit;
        this.clock = clock;
    }

    // --- create -----------------------------------------------------------------------------------

    /** Runs inside the idempotent command's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public CreditView createCreditNote(BusinessAccess access, NewCreditNote command) {
        access.require(Permission.RECEIVABLE_ADJUST);
        if (command.reason() == null) {
            throw invalid("reason is required");
        }
        String note = InvoiceService.text("note", command.note(), NOTE_MAX);
        if (command.reason() == CreditNoteReason.OTHER && note == null) {
            throw invalid("note is required when reason is OTHER");
        }
        long amount = requiredAmount(command.amount());
        UUID businessId = access.businessId();
        if (command.customerId() == null) {
            throw invalid("customerId is required");
        }
        CustomerRef customer = repository.findCustomer(businessId, command.customerId())
                .orElseThrow(() -> invalid("customerId: customer not found"));
        if (command.returnId() != null) {
            UUID returnCustomer = repository.returnCustomer(businessId, command.returnId())
                    .orElseThrow(() -> invalid("returnId: return not found"));
            if (!returnCustomer.equals(customer.id())) {
                throw invalid("returnId: the return is of another customer");
            }
        }
        if (command.invoiceId() != null) {
            InvoiceRow invoice = lockedInvoiceOf(businessId, command.invoiceId(), customer.id());
            requireWithinOutstanding(invoice, amount);
        }
        UUID id = UUID.randomUUID();
        String number = "CN-%06d".formatted(repository.nextNumber(businessId, CreditTable.CREDIT_NOTE.series));
        LocalDate date = command.date() != null ? command.date() : today(businessId);
        repository.insertCreditNote(id, businessId, number, customer.id(), command.invoiceId(), command.returnId(),
                command.reason(), amount, date, note, access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, ApprovalStatus.PENDING_APPROVAL.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("customerId", new AuditChange(null, customer.id()));
        changes.put("invoiceId", new AuditChange(null, command.invoiceId()));
        changes.put("returnId", new AuditChange(null, command.returnId()));
        changes.put("reason", new AuditChange(null, command.reason().name()));
        changes.put("amount", new AuditChange(null, amount));
        changes.put("date", new AuditChange(null, date));
        if (note != null) {
            changes.put("note", new AuditChange(null, note));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "credit-note.create",
                CreditKind.CREDIT_NOTE.resource, id, changes));
        return view(businessId, CreditKind.CREDIT_NOTE, repository.findCredit(CreditTable.CREDIT_NOTE, businessId, id)
                .orElseThrow());
    }

    /** Runs inside the idempotent command's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public CreditView createAdjustment(BusinessAccess access, NewAdjustment command) {
        access.require(Permission.RECEIVABLE_ADJUST);
        if (command.type() == null) {
            throw invalid("type is required");
        }
        if (command.invoiceId() == null) {
            throw invalid("invoiceId is required");
        }
        String note = InvoiceService.text("note", command.note(), NOTE_MAX);
        if (command.type() == AdjustmentType.WRITE_OFF && note == null) {
            throw invalid("note is required for a WRITE_OFF");
        }
        long amount = requiredAmount(command.amount());
        UUID businessId = access.businessId();
        InvoiceRow invoice = lockedInvoiceOf(businessId, command.invoiceId(), null);
        requireWithinOutstanding(invoice, amount);
        UUID id = UUID.randomUUID();
        String number = "ADJ-%06d".formatted(repository.nextNumber(businessId, CreditTable.ADJUSTMENT.series));
        LocalDate date = command.date() != null ? command.date() : today(businessId);
        repository.insertAdjustment(id, businessId, number, invoice.customerId(), invoice.id(), command.type(), amount,
                date, note, access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, ApprovalStatus.PENDING_APPROVAL.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("invoiceId", new AuditChange(null, invoice.id()));
        changes.put("type", new AuditChange(null, command.type().name()));
        changes.put("amount", new AuditChange(null, amount));
        changes.put("date", new AuditChange(null, date));
        if (note != null) {
            changes.put("note", new AuditChange(null, note));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "receivable-adjustment.create",
                CreditKind.ADJUSTMENT.resource, id, changes));
        return view(businessId, CreditKind.ADJUSTMENT, repository.findCredit(CreditTable.ADJUSTMENT, businessId, id)
                .orElseThrow());
    }

    // --- approval ---------------------------------------------------------------------------------

    /**
     * Approves a pending credit note or adjustment. The approver must hold
     * {@link Permission#RECEIVABLE_ADJUST} and differ from its creator, unless they are the owner.
     * Against an invoice, it must still fit what is outstanding now ({@code 409 OVER_ADJUSTMENT}
     * otherwise: reject it). Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CreditView approve(BusinessAccess access, CreditKind kind, UUID id, String note) {
        return decide(access, kind, id, ApprovalStatus.APPROVED, note);
    }

    /** Rejects a pending credit note or adjustment; it then never counts. */
    @Transactional(propagation = Propagation.MANDATORY)
    public CreditView reject(BusinessAccess access, CreditKind kind, UUID id, String note) {
        return decide(access, kind, id, ApprovalStatus.REJECTED, note);
    }

    private CreditView decide(BusinessAccess access, CreditKind kind, UUID id, ApprovalStatus decision, String note) {
        access.require(Permission.RECEIVABLE_ADJUST);
        String decisionNote = InvoiceService.text("note", note, NOTE_MAX);
        UUID businessId = access.businessId();
        CreditRow credit = repository.lockCredit(kind.table, businessId, id).orElseThrow(() -> notFound(kind));
        if (credit.status() != ApprovalStatus.PENDING_APPROVAL) {
            throw new ApiException(ErrorCode.INVALID_APPROVAL_STATE,
                    credit.number() + " is already " + credit.status());
        }
        if (decision == ApprovalStatus.APPROVED && credit.createdByMembershipId().equals(access.membershipId())
                && !access.isOwner()) {
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "Another member must approve " + credit.number() + "; you created it");
        }
        if (decision == ApprovalStatus.APPROVED && credit.invoiceId() != null) {
            requireWithinOutstanding(receivables.lockedInvoice(businessId, credit.invoiceId()), credit.amount());
        }
        repository.decide(kind.table, id, decision, decisionNote, access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(credit.status().name(), decision.name()));
        if (decisionNote != null) {
            changes.put("decisionNote", new AuditChange(null, decisionNote));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(),
                kind.action + (decision == ApprovalStatus.APPROVED ? ".approve" : ".reject"), kind.resource, id,
                changes));
        return view(businessId, kind, repository.findCredit(kind.table, businessId, id).orElseThrow());
    }

    // --- return credit notes ----------------------------------------------------------------------

    /**
     * Changes line prices of a pending credit note built from a return (its amount follows) before it
     * is decided. Against an invoice it must still fit what the invoice owes. Runs inside the
     * idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CreditView reprice(BusinessAccess access, UUID id, Long version, List<CreditLinePrice> prices) {
        access.require(Permission.RECEIVABLE_ADJUST);
        if (version == null) {
            throw invalid("version is required");
        }
        if (prices == null || prices.isEmpty()) {
            throw invalid("lines must have at least one item");
        }
        UUID businessId = access.businessId();
        CreditRow credit = repository.lockCredit(CreditTable.CREDIT_NOTE, businessId, id)
                .orElseThrow(() -> notFound(CreditKind.CREDIT_NOTE));
        if (!"RETURN".equals(credit.source())) {
            throw new ApiException(ErrorCode.CONFLICT, credit.number() + " has no lines; it was entered as an amount");
        }
        if (credit.status() != ApprovalStatus.PENDING_APPROVAL) {
            throw new ApiException(ErrorCode.INVALID_APPROVAL_STATE, credit.number() + " is already " + credit.status());
        }
        if (credit.version() != version) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT,
                    "This credit note was changed by another request; reload and retry");
        }
        Map<UUID, CreditLineRow> lines = new LinkedHashMap<>();
        repository.findCreditLines(businessId, List.of(id)).getOrDefault(id, List.of())
                .forEach(line -> lines.put(line.id(), line));
        Map<UUID, Integer> firstLine = new HashMap<>();
        List<Map<String, Object>> changed = new ArrayList<>();
        for (int i = 0; i < prices.size(); i++) {
            CreditLinePrice price = prices.get(i);
            String field = "lines[" + i + "]";
            if (price == null || price.creditNoteLineId() == null || price.unitPrice() == null) {
                throw invalid(field + ": creditNoteLineId and unitPrice are required");
            }
            Integer first = firstLine.putIfAbsent(price.creditNoteLineId(), i);
            if (first != null) {
                throw invalid(field + ": the same line as lines[" + first + "]; list each line once");
            }
            CreditLineRow line = lines.get(price.creditNoteLineId());
            if (line == null) {
                throw invalid(field + ": credit note line not found");
            }
            if (price.unitPrice() < 0 || price.unitPrice() > ProductRules.PRICE_MAX) {
                throw invalid(field + ": unitPrice must be between 0 and " + ProductRules.PRICE_MAX + " paise");
            }
            LineAmounts amounts;
            try {
                amounts = OrderMoney.line(price.unitPrice(), line.baseQuantity(), line.priceFactor(),
                        line.discountPercent(), line.taxRate());
            } catch (ArithmeticException e) {
                throw invalid(field + ": amount is too large");
            }
            repository.updateCreditLinePrice(line.id(), price.unitPrice(), amounts.amount(), amounts.discount(),
                    amounts.tax());
            lines.put(line.id(), new CreditLineRow(line.id(), line.creditNoteId(), line.lineNo(), line.invoiceLineId(),
                    line.returnLineId(), line.productId(), line.sku(), line.productName(), line.quantity(), line.unit(),
                    line.baseQuantity(), price.unitPrice(), line.priceUnit(), line.priceFactor(),
                    line.discountPercent(), line.taxRate(), amounts.amount(), amounts.discount(), amounts.tax()));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("creditNoteLineId", line.id());
            entry.put("unitPrice", new AuditChange(line.unitPrice(), price.unitPrice()));
            changed.add(entry);
        }
        long amount = lines.values().stream().mapToLong(CreditLineRow::total).sum();
        if (amount <= 0) {
            throw invalid("The credit note amount must be greater than 0");
        }
        if (credit.invoiceId() != null) {
            requireWithinOutstanding(receivables.lockedInvoice(businessId, credit.invoiceId()), amount);
        }
        repository.updateCreditNoteAmount(id, amount, credit.invoiceId());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("lines", new AuditChange(null, changed));
        changes.put("amount", new AuditChange(credit.amount(), amount));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "credit-note.reprice",
                CreditKind.CREDIT_NOTE.resource, id, changes));
        return view(businessId, CreditKind.CREDIT_NOTE, repository.findCredit(CreditTable.CREDIT_NOTE, businessId, id)
                .orElseThrow());
    }

    // --- read -------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public CreditView get(BusinessAccess access, CreditKind kind, UUID id) {
        access.require(Permission.INVOICE_READ);
        return view(access.businessId(), kind, repository.findCredit(kind.table, access.businessId(), id)
                .orElseThrow(() -> notFound(kind)));
    }

    /** Newest first, a cursor page at a time; {@code null} filters do not filter. */
    @Transactional(readOnly = true)
    public CursorPage<CreditView> list(BusinessAccess access, CreditKind kind, UUID customerId, UUID invoiceId,
            ApprovalStatus status, String cursor, int size) {
        access.require(Permission.INVOICE_READ);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        Position after = cursor == null || cursor.isBlank() ? null : InvoiceService.decodeCursor(cursor);
        List<CreditRow> rows = repository.searchCredits(kind.table, access.businessId(), customerId, invoiceId,
                status, after, size + 1);
        boolean more = rows.size() > size;
        List<CreditRow> page = more ? rows.subList(0, size) : rows;
        String next = more ? InvoiceService.encode(page.getLast().createdAt(), page.getLast().id()) : null;
        Map<UUID, List<CreditLineRow>> lines = kind == CreditKind.CREDIT_NOTE
                ? repository.findCreditLines(access.businessId(), page.stream().map(CreditRow::id).toList())
                : Map.of();
        return new CursorPage<>(page.stream()
                .map(row -> view(kind, row, lines.getOrDefault(row.id(), List.of())))
                .toList(), next);
    }

    // --- helpers ----------------------------------------------------------------------------------

    private CreditView view(UUID businessId, CreditKind kind, CreditRow row) {
        return view(kind, row, kind == CreditKind.CREDIT_NOTE
                ? repository.findCreditLines(businessId, List.of(row.id())).getOrDefault(row.id(), List.of())
                : List.of());
    }

    private static CreditView view(CreditKind kind, CreditRow row, List<CreditLineRow> lines) {
        return new CreditView(row.id(), kind, row.number(), new CustomerView(row.customerId(), row.customerName()),
                row.invoiceId(), row.invoiceNumber(), row.returnId(), row.type(), row.amount(), row.date(), row.note(),
                row.status(), row.source(), lines.stream()
                        .map(line -> new CreditLineView(line.lineNo(), line.id(), line.invoiceLineId(),
                                line.returnLineId(), line.productId(), line.sku(), line.productName(),
                                ProductRules.plain(line.quantity()), line.unit(), ProductRules.plain(line.baseQuantity()),
                                line.unitPrice(), line.priceUnit(), line.discountPercent(), line.taxRate(),
                                line.amount(), line.discountAmount(), line.taxAmount(), line.total()))
                        .toList(),
                row.createdByMembershipId(), row.createdAt(), row.decidedByMembershipId(), row.decidedAt(),
                row.decisionNote(), row.version());
    }

    /** The invoice, locked; of {@code customerId} when given. */
    private InvoiceRow lockedInvoiceOf(UUID businessId, UUID invoiceId, UUID customerId) {
        if (!repository.lockInvoice(businessId, invoiceId)) {
            throw invalid("invoiceId: invoice not found");
        }
        InvoiceRow invoice = repository.findInvoice(businessId, invoiceId).orElseThrow();
        if (customerId != null && !invoice.customerId().equals(customerId)) {
            throw invalid("invoiceId: the invoice is of another customer");
        }
        return invoice;
    }

    private static void requireWithinOutstanding(InvoiceRow invoice, long amount) {
        if (amount > invoice.outstanding()) {
            String name = invoice.number() == null ? "The opening balance" : "Invoice " + invoice.number();
            throw new ApiException(ErrorCode.OVER_ADJUSTMENT, name + " has only " + invoice.outstanding()
                    + " paise outstanding; " + amount + " paise would take it below zero");
        }
    }

    private static long requiredAmount(Long amount) {
        if (amount == null) {
            throw invalid("amount is required");
        }
        return InvoiceService.amount("amount", amount, 1);
    }

    private LocalDate today(UUID businessId) {
        return LocalDate.ofInstant(clock.instant(), ZoneId.of(repository.businessTimezone(businessId)));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException invalid(String message) {
        return InvoiceService.invalid(message);
    }

    private static ApiException notFound(CreditKind kind) {
        return new ApiException(ErrorCode.NOT_FOUND, (kind == CreditKind.CREDIT_NOTE ? "Credit note" : "Adjustment")
                + " not found");
    }
}
