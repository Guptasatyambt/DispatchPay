package org.myorg.dispatchpay.payment;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.payment.AllocationRepository.AllocationFilter;
import org.myorg.dispatchpay.payment.AllocationRepository.DetailRow;
import org.myorg.dispatchpay.payment.AllocationRepository.FromType;
import org.myorg.dispatchpay.payment.AllocationRepository.SourceRow;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationInput;
import org.myorg.dispatchpay.payment.PaymentFeedRepository.FeedRow;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationSource;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationStatus;
import org.myorg.dispatchpay.payment.PaymentRepository.NewAllocation;
import org.myorg.dispatchpay.payment.PaymentRepository.Position;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.Receivables;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * M10.S02/S03/S05: applying settled payments and approved credit notes on account to open invoices of
 * the same customer, and reversing single allocations.
 *
 * <p>Only a payment whose evidence is {@code VERIFIED} and that is {@code SETTLED} can be allocated
 * (a cash receipt, a cleared cheque, an assigned bank credit); a credit note only when approved and on
 * account. Every allocation locks its source (payment or credit note) first and then its invoices in
 * a stable order, and checks under those locks that the source still has enough unapplied and each
 * invoice enough outstanding, so concurrent reviewers cannot over-allocate either side. An allocation
 * moves value between the customer's open items and never changes the customer's balance:
 * {@code amount = active allocations + unapplied} for every source.
 *
 * <p>Reversing one allocation ({@link Permission#ALLOCATION_MANAGE}, with a reason) marks it
 * {@code REVERSED} once; a repeated reversal is refused, so nothing is restored twice. Reallocating
 * is a reversal followed by a new allocation. {@link Permission#PAYMENT_READ} reads allocations and
 * advances.
 */
@Service
public class AllocationService {

    public static final int NOTE_MAX = 500;
    static final String RESOURCE = "allocation";

    /**
     * @param allocatedOn the business date the value is applied; today when {@code null}, never in
     *                    the future nor before the payment or credit note's own date
     */
    public record AllocationCommand(List<AllocationInput> allocations, LocalDate allocatedOn, String note) {
    }

    @Schema(name = "AllocationCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    @Schema(name = "AllocationReversalView")
    public record ReversalView(String reason, LocalDate reversedOn, UUID reversedByMembershipId, Instant reversedAt) {
    }

    /**
     * One allocation; amount in paise.
     *
     * @param fromId     the money record ({@code /v1/payments/{id}}) or the credit note applied
     * @param paymentId  the payment applied; {@code null} for a credit note
     * @param number     the payment's or credit note's number
     * @param kind       the payment's kind; {@code null} for a credit note
     * @param decisionId the matching decision that approved it, if any
     * @param reversal   {@code null} while active
     */
    public record AllocationDetailView(
            UUID id,
            FromType fromType,
            UUID fromId,
            UUID paymentId,
            String number,
            PaymentKind kind,
            UUID invoiceId,
            String invoiceNumber,
            CustomerView customer,
            long amount,
            AllocationStatus status,
            AllocationSource source,
            LocalDate allocatedOn,
            String note,
            UUID decisionId,
            UUID createdByMembershipId,
            Instant createdAt,
            ReversalView reversal) {
    }

    /**
     * A payment or credit note on account after allocating; amounts in paise.
     *
     * @param id          the money record ({@code /v1/payments/{id}}) or the credit note
     * @param allocations the allocations just made
     */
    public record AllocationOutcomeView(
            FromType fromType,
            UUID id,
            UUID paymentId,
            String number,
            PaymentKind kind,
            CustomerView customer,
            long amount,
            long allocatedAmount,
            long unappliedAmount,
            List<AllocationDetailView> allocations) {
    }

    /**
     * Value of a customer not yet applied to invoices: a settled payment or an approved credit note on
     * account. Amounts in paise; {@code amount = allocatedAmount + unappliedAmount}.
     *
     * @param id        the money record ({@code /v1/payments/{id}}) or the credit note; the id to allocate
     *                  with {@code POST /v1/customer-advances/{id}/allocations}
     * @param paymentId the payment; {@code null} for a credit note
     * @param kind      the payment's kind; {@code null} for a credit note
     */
    public record CustomerAdvanceView(
            FromType type,
            UUID id,
            UUID paymentId,
            String number,
            PaymentKind kind,
            CustomerView customer,
            LocalDate date,
            long amount,
            long allocatedAmount,
            long unappliedAmount,
            Instant createdAt) {
    }

    private final AllocationRepository allocations;
    private final PaymentRepository payments;
    private final PaymentFeedRepository feed;
    private final PaymentClaimRepository claims;
    private final Receivables receivables;
    private final AuditWriter audit;
    private final Clock clock;

    public AllocationService(AllocationRepository allocations, PaymentRepository payments, PaymentFeedRepository feed,
            PaymentClaimRepository claims, Receivables receivables, AuditWriter audit, Clock clock) {
        this.allocations = allocations;
        this.payments = payments;
        this.feed = feed;
        this.claims = claims;
        this.receivables = receivables;
        this.audit = audit;
        this.clock = clock;
    }

    // --- M10.S02 allocate -------------------------------------------------------------------------

    /**
     * Allocates parts of the money record's settled payment to invoices of its customer. Runs inside
     * the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public AllocationOutcomeView allocatePayment(BusinessAccess access, UUID recordId, AllocationCommand command) {
        access.require(Permission.ALLOCATION_MANAGE);
        SourceRow payment = lockAllocatablePayment(access.businessId(), recordId);
        return allocate(access, payment, command, AllocationSource.MANUAL);
    }

    /** M10.S05: allocates a payment's or an approved credit note's unapplied value. */
    @Transactional(propagation = Propagation.MANDATORY)
    public AllocationOutcomeView allocateAdvance(BusinessAccess access, UUID id, AllocationCommand command) {
        access.require(Permission.ALLOCATION_MANAGE);
        UUID businessId = access.businessId();
        if (allocations.findCreditNote(businessId, id).isEmpty()) {
            return allocate(access, lockAllocatablePayment(businessId, id), command, AllocationSource.MANUAL);
        }
        SourceRow note = allocations.lockCreditNote(businessId, id).orElseThrow(AllocationService::notFound);
        if (!"APPROVED".equals(note.status())) {
            throw new ApiException(ErrorCode.INVALID_APPROVAL_STATE, note.number() + " is " + note.status()
                    + "; only an APPROVED credit note can be allocated");
        }
        if (note.invoiceId() != null) {
            throw new ApiException(ErrorCode.INVALID_ALLOCATION_STATE, note.number()
                    + " is against an invoice already; only a credit note on account can be allocated");
        }
        return allocate(access, note, command, AllocationSource.MANUAL);
    }

    /**
     * The settled payment of the money record, locked: refused unless its evidence is verified and it
     * is settled. A linked bank credit is the cheque's money, allocated through the cheque.
     */
    SourceRow lockAllocatablePayment(UUID businessId, UUID recordId) {
        FeedRow row = feed.find(businessId, recordId).orElseThrow(PaymentFeedService::notFound);
        if (row.source() == PaymentSource.BANK_CREDIT && BankCreditStatus.LINKED.name().equals(row.rawStatus())) {
            throw new ApiException(ErrorCode.INVALID_PAYMENT_STATE, row.number()
                    + " is the bank's record of a cheque clearance; allocate the cheque instead");
        }
        if (row.evidence() != EvidenceStatus.VERIFIED || row.settlement() != SettlementStatus.SETTLED
                || row.paymentId() == null) {
            throw new ApiException(ErrorCode.INVALID_PAYMENT_STATE, row.number() + " is " + row.evidence() + " and "
                    + row.settlement() + "; only verified, settled money can be allocated");
        }
        SourceRow payment = allocations.lockPayment(businessId, row.paymentId())
                .orElseThrow(PaymentFeedService::notFound);
        if (!PaymentStatus.SETTLED.name().equals(payment.status())) {
            throw new ApiException(ErrorCode.INVALID_PAYMENT_STATE, payment.number() + " was reversed");
        }
        return payment;
    }

    /** Allocates from the locked source; the caller holds its lock. */
    AllocationOutcomeView allocate(BusinessAccess access, SourceRow from, AllocationCommand command,
            AllocationSource source) {
        List<UUID> created = allocateLines(access, from, command, source);
        return outcome(access.businessId(), from, created);
    }

    /** Checks and writes the allocations from the locked source; returns their ids. */
    List<UUID> allocateLines(BusinessAccess access, SourceRow from, AllocationCommand command,
            AllocationSource source) {
        UUID businessId = access.businessId();
        List<AllocationInput> lines = command.allocations() == null ? List.of() : command.allocations();
        requireShape(lines);
        String note = CashReceiptService.text("note", command.note(), NOTE_MAX);
        LocalDate today = today(businessId);
        LocalDate allocatedOn = command.allocatedOn() != null ? command.allocatedOn() : today;
        if (allocatedOn.isAfter(today)) {
            throw invalid("allocatedOn cannot be in the future");
        }
        if (allocatedOn.isBefore(from.date())) {
            throw invalid("allocatedOn cannot be before " + from.number() + " is dated " + from.date());
        }
        long total = lines.stream().mapToLong(AllocationInput::amount).sum();
        if (total > from.unapplied()) {
            throw new ApiException(ErrorCode.OVER_ALLOCATION, from.number() + " has only " + from.unapplied()
                    + " paise unapplied; " + total + " paise cannot be allocated from it");
        }
        CashReceiptService.requireAllocatable(receivables, businessId, from.customerId(), lines);

        Instant now = now();
        List<UUID> created = new ArrayList<>();
        for (AllocationInput line : lines) {
            UUID id = UUID.randomUUID();
            boolean payment = from.type() == FromType.PAYMENT;
            payments.insertAllocation(businessId, new NewAllocation(id, payment ? from.id() : null,
                    payment ? null : from.id(), line.invoiceId(), from.customerId(), line.amount(), source,
                    allocatedOn, note), access.membershipId(), now);
            Map<String, AuditChange> changes = new LinkedHashMap<>();
            changes.put("status", new AuditChange(null, AllocationStatus.ACTIVE.name()));
            changes.put(payment ? "paymentId" : "creditNoteId", new AuditChange(null, from.id()));
            changes.put("invoiceId", new AuditChange(null, line.invoiceId()));
            changes.put("amount", new AuditChange(null, line.amount()));
            changes.put("allocatedOn", new AuditChange(null, allocatedOn));
            changes.put("source", new AuditChange(null, source.name()));
            if (note != null) {
                changes.put("note", new AuditChange(null, note));
            }
            audit.append(AuditEvent.manual(businessId, access.membershipId(), "allocation.create", RESOURCE, id,
                    changes));
            created.add(id);
        }
        return created;
    }

    // --- M10.S03 reverse --------------------------------------------------------------------------

    /**
     * Reverses one active allocation, reopening its invoice and returning the value to its payment or
     * credit note. Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public AllocationDetailView reverse(BusinessAccess access, UUID id, String reason) {
        access.require(Permission.ALLOCATION_MANAGE);
        String why = CashReceiptService.text("reason", reason, NOTE_MAX);
        if (why == null) {
            throw invalid("reason is required");
        }
        UUID businessId = access.businessId();
        DetailRow allocation = allocations.find(businessId, id).orElseThrow(AllocationService::notFound);
        LocalDate today = today(businessId);
        if (allocation.status() != AllocationStatus.ACTIVE
                || !allocations.reverse(businessId, id, why, today, access.membershipId(), now())) {
            throw new ApiException(ErrorCode.INVALID_ALLOCATION_STATE, "The allocation is already reversed");
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(AllocationStatus.ACTIVE.name(), AllocationStatus.REVERSED.name()));
        changes.put("reason", new AuditChange(null, why));
        changes.put("reversedOn", new AuditChange(null, today));
        changes.put("invoiceId", new AuditChange(null, allocation.invoiceId()));
        changes.put("amount", new AuditChange(null, allocation.amount()));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "allocation.reverse", RESOURCE, id,
                changes));
        return view(allocations.find(businessId, id).orElseThrow());
    }

    // --- read -------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public AllocationDetailView get(BusinessAccess access, UUID id) {
        access.require(Permission.PAYMENT_READ);
        return view(allocations.find(access.businessId(), id).orElseThrow(AllocationService::notFound));
    }

    /**
     * Newest first, a cursor page at a time; {@code null} filters do not filter.
     *
     * @param fromId a money record ({@code /v1/payments/{id}}) or credit note
     */
    @Transactional(readOnly = true)
    public CursorPage<AllocationDetailView> list(BusinessAccess access, UUID fromId, UUID invoiceId,
            UUID customerId, AllocationStatus status, String cursor, int size) {
        access.require(Permission.PAYMENT_READ);
        requireSize(size);
        Position after = cursor == null || cursor.isBlank() ? null : CashReceiptService.decodeCursor(cursor);
        List<DetailRow> rows = allocations.search(access.businessId(),
                new AllocationFilter(fromId, invoiceId, customerId, status), after, size + 1);
        boolean more = rows.size() > size;
        List<DetailRow> page = more ? rows.subList(0, size) : rows;
        String next = more ? CashReceiptService.encodeCursor(page.getLast().createdAt(), page.getLast().id()) : null;
        return new CursorPage<>(page.stream().map(AllocationService::view).toList(), next);
    }

    /** M10.S05: settled payments and approved credit notes on account with something unapplied. */
    @Transactional(readOnly = true)
    public CursorPage<CustomerAdvanceView> advances(BusinessAccess access, UUID customerId, FromType type,
            String cursor, int size) {
        access.require(Permission.PAYMENT_READ);
        requireSize(size);
        Position after = cursor == null || cursor.isBlank() ? null : CashReceiptService.decodeCursor(cursor);
        List<SourceRow> rows = allocations.advances(access.businessId(), customerId, type, after, size + 1);
        boolean more = rows.size() > size;
        List<SourceRow> page = more ? rows.subList(0, size) : rows;
        String next = more ? CashReceiptService.encodeCursor(page.getLast().createdAt(), page.getLast().id()) : null;
        return new CursorPage<>(page.stream()
                .map(row -> new CustomerAdvanceView(row.type(), row.recordId(),
                        row.type() == FromType.PAYMENT ? row.id() : null, row.number(), row.kind(),
                        new CustomerView(row.customerId(), row.customerName()), row.date(), row.amount(),
                        row.allocated(), row.unapplied(), row.createdAt()))
                .toList(), next);
    }

    // --- helpers ----------------------------------------------------------------------------------

    AllocationOutcomeView outcome(UUID businessId, SourceRow from, List<UUID> created) {
        SourceRow now = from.type() == FromType.PAYMENT
                ? allocations.lockPayment(businessId, from.id()).orElseThrow()
                : allocations.findCreditNote(businessId, from.id()).orElseThrow();
        return new AllocationOutcomeView(now.type(), now.recordId(),
                now.type() == FromType.PAYMENT ? now.id() : null, now.number(), now.kind(),
                new CustomerView(now.customerId(), now.customerName()), now.amount(), now.allocated(),
                now.unapplied(), allocations.findAll(businessId, created).stream().map(AllocationService::view)
                        .toList());
    }

    /** At least one line, each invoice once, each amount positive. */
    private static void requireShape(List<AllocationInput> lines) {
        if (lines.isEmpty()) {
            throw invalid("allocations: at least one is required");
        }
        if (lines.size() > CashReceiptService.ALLOCATIONS_MAX) {
            throw invalid("allocations: at most " + CashReceiptService.ALLOCATIONS_MAX);
        }
        Set<UUID> invoices = new HashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            AllocationInput line = lines.get(i);
            if (line == null || line.invoiceId() == null) {
                throw invalid("allocations[" + i + "].invoiceId is required");
            }
            if (!invoices.add(line.invoiceId())) {
                throw invalid("allocations[" + i + "]: the invoice is named twice");
            }
            if (line.amount() == null || line.amount() < 1 || line.amount() > Receivables.AMOUNT_MAX) {
                throw invalid("allocations[" + i + "].amount must be between 1 and " + Receivables.AMOUNT_MAX
                        + " paise");
            }
        }
    }

    static AllocationDetailView view(DetailRow row) {
        return new AllocationDetailView(row.id(), row.type(), row.recordId(), row.paymentId(), row.number(),
                row.kind(), row.invoiceId(), row.invoiceNumber(), new CustomerView(row.customerId(), row.customerName()),
                row.amount(), row.status(), row.source(), row.allocatedOn(), row.note(), row.decisionId(),
                row.createdByMembershipId(), row.createdAt(),
                row.status() == AllocationStatus.REVERSED ? new ReversalView(row.reversalReason(), row.reversedOn(),
                        row.reversedByMembershipId(), row.reversedAt()) : null);
    }

    private static void requireSize(int size) {
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
    }

    LocalDate today(UUID businessId) {
        return LocalDate.ofInstant(clock.instant(), ZoneId.of(claims.businessTimezone(businessId)));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Allocation not found");
    }
}
