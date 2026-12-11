package org.myorg.dispatchpay.payment;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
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
import org.myorg.dispatchpay.payment.PaymentClaimRepository.ClaimRow;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationRow;
import org.myorg.dispatchpay.payment.PaymentRepository.NewPayment;
import org.myorg.dispatchpay.payment.PaymentRepository.PaymentFilter;
import org.myorg.dispatchpay.payment.PaymentRepository.PaymentRow;
import org.myorg.dispatchpay.payment.PaymentRepository.Position;
import org.myorg.dispatchpay.payment.PaymentRepository.ReversalRow;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.Receivables;
import org.myorg.dispatchpay.receivable.Receivables.InvoiceBalance;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cash receipts: cash a member actually received, recorded by that member (the receiver) with
 * {@link Permission#CASH_RECEIPT_RECORD}. A receipt lowers its customer's balance at once; it may
 * also allocate parts of itself to open invoices of the customer (with
 * {@link Permission#ALLOCATION_MANAGE}), never more than the receipt or what an invoice has
 * outstanding, checked under the invoices' locks so concurrent receipts cannot over-allocate. The
 * rest stays unapplied. It may answer a submitted cash claim of the customer, which becomes
 * {@code RECEIVED}.
 *
 * <p>Reversing ({@link Permission#CASH_RECEIPT_REVERSE}, with a reason) links a reversal to the
 * receipt and, in the same transaction, reverses its allocations (reopening the invoices) and returns
 * its claim to {@code SUBMITTED}. A receipt is reversed at most once. Nothing is deleted or edited
 * in place. {@link Permission#PAYMENT_READ} reads every receipt; a receiver without it reads their
 * own.
 */
@Service
public class CashReceiptService {

    public static final int NOTE_MAX = 500;
    public static final int ALLOCATIONS_MAX = 50;

    static final String RESOURCE = "payment";
    private static final String SERIES = "RCT";

    /** @param amount paise of the receipt applied to the invoice */
    public record AllocationInput(UUID invoiceId, Long amount) {
    }

    /**
     * @param receivedOn today when {@code null}; never in the future
     * @param claimId    a submitted cash claim of the customer this receipt answers
     */
    public record NewCashReceipt(UUID customerId, Long amount, LocalDate receivedOn, String note, UUID claimId,
            List<AllocationInput> allocations) {
    }

    @Schema(name = "CashReceiptCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    /** @param invoiceNumber {@code null} for an opening balance */
    public record AllocationView(UUID id, UUID invoiceId, String invoiceNumber, long amount, String status,
            LocalDate allocatedOn, Instant createdAt, Instant reversedAt) {
    }

    @Schema(name = "CashReceiptReversalView")
    public record ReversalView(String reason, LocalDate reversedOn, UUID reversedByMembershipId,
            Instant reversedAt) {
    }

    /**
     * A cash receipt; amounts in paise. {@code unappliedAmount = amount - allocatedAmount} while
     * {@code SETTLED}; nothing of a reversed receipt counts.
     *
     * @param reversal {@code null} unless reversed
     */
    public record CashReceiptView(
            UUID id,
            String number,
            PaymentStatus status,
            CustomerView customer,
            long amount,
            long allocatedAmount,
            long unappliedAmount,
            LocalDate receivedOn,
            UUID receivedByMembershipId,
            UUID claimId,
            String claimNumber,
            String note,
            List<AllocationView> allocations,
            ReversalView reversal,
            Instant createdAt,
            long version) {
    }

    private final PaymentRepository payments;
    private final PaymentClaimRepository claims;
    private final Receivables receivables;
    private final AuditWriter audit;
    private final Clock clock;

    public CashReceiptService(PaymentRepository payments, PaymentClaimRepository claims, Receivables receivables,
            AuditWriter audit, Clock clock) {
        this.payments = payments;
        this.claims = claims;
        this.receivables = receivables;
        this.audit = audit;
        this.clock = clock;
    }

    // --- M09.S03 record ---------------------------------------------------------------------------

    /** Runs inside the idempotent command's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public CashReceiptView record(BusinessAccess access, NewCashReceipt command) {
        access.require(Permission.CASH_RECEIPT_RECORD);
        List<AllocationInput> allocations = command.allocations() == null ? List.of() : command.allocations();
        if (!allocations.isEmpty()) {
            access.require(Permission.ALLOCATION_MANAGE);
        }
        UUID businessId = access.businessId();
        if (command.customerId() == null) {
            throw invalid("customerId is required");
        }
        if (!claims.customerExists(businessId, command.customerId())) {
            throw invalid("customerId: customer not found");
        }
        if (command.amount() == null) {
            throw invalid("amount is required");
        }
        long amount = command.amount();
        if (amount < 1 || amount > Receivables.AMOUNT_MAX) {
            throw invalid("amount must be between 1 and " + Receivables.AMOUNT_MAX + " paise");
        }
        LocalDate today = today(businessId);
        LocalDate receivedOn = command.receivedOn() != null ? command.receivedOn() : today;
        if (receivedOn.isAfter(today)) {
            throw invalid("receivedOn cannot be in the future");
        }
        String note = text("note", command.note(), NOTE_MAX);
        requireAllocationShape(allocations, amount);

        ClaimRow claim = command.claimId() == null ? null : answerableClaim(businessId, command);
        requireAllocatable(receivables, businessId, command.customerId(), allocations);

        UUID id = UUID.randomUUID();
        String number = "%s-%06d".formatted(SERIES, claims.nextNumber(businessId, SERIES));
        Instant now = now();
        payments.insert(businessId, new NewPayment(id, number, PaymentKind.CASH, command.customerId(), amount,
                receivedOn, access.membershipId(), command.claimId(), note, null), now);
        List<Map<String, Object>> allocated = new ArrayList<>();
        for (AllocationInput allocation : allocations) {
            UUID allocationId = UUID.randomUUID();
            payments.insertReceiptAllocation(allocationId, businessId, id, allocation.invoiceId(),
                    command.customerId(), allocation.amount(), receivedOn, access.membershipId(), now);
            allocated.add(Map.of("id", allocationId.toString(), "invoiceId", allocation.invoiceId().toString(),
                    "amount", allocation.amount()));
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, PaymentStatus.SETTLED.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("kind", new AuditChange(null, PaymentKind.CASH.name()));
        changes.put("customerId", new AuditChange(null, command.customerId()));
        changes.put("amount", new AuditChange(null, amount));
        changes.put("receivedOn", new AuditChange(null, receivedOn));
        changes.put("receivedByMembershipId", new AuditChange(null, access.membershipId()));
        if (claim != null) {
            changes.put("claimId", new AuditChange(null, claim.id()));
        }
        if (note != null) {
            changes.put("note", new AuditChange(null, note));
        }
        if (!allocated.isEmpty()) {
            changes.put("allocations", new AuditChange(null, allocated));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "cash-receipt.record", RESOURCE, id,
                changes));
        if (claim != null) {
            claims.setStatus(claim.id(), ClaimStatus.RECEIVED, now);
            audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-claim.receive",
                    PaymentClaimService.RESOURCE, claim.id(), Map.of(
                            "status", new AuditChange(claim.status().name(), ClaimStatus.RECEIVED.name()),
                            "paymentId", new AuditChange(null, id))));
        }
        return view(businessId, payments.find(businessId, PaymentKind.CASH, id).orElseThrow());
    }

    // --- M09.S04 reverse --------------------------------------------------------------------------

    /**
     * Reverses a settled receipt: links a reversal dated today, reverses its allocations (reopening
     * those invoices) and returns its claim to {@code SUBMITTED}, all in this transaction. Runs inside
     * the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CashReceiptView reverse(BusinessAccess access, UUID id, String reason) {
        access.require(Permission.CASH_RECEIPT_REVERSE);
        String why = text("reason", reason, NOTE_MAX);
        if (why == null) {
            throw invalid("reason is required");
        }
        UUID businessId = access.businessId();
        PaymentRow payment = payments.lock(businessId, PaymentKind.CASH, id)
                .orElseThrow(CashReceiptService::notFound);
        if (payment.status() != PaymentStatus.SETTLED) {
            throw alreadyReversed(payment);
        }
        Instant now = now();
        LocalDate today = today(businessId);
        try {
            payments.insertReversal(UUID.randomUUID(), businessId, id, why, today, access.membershipId(), now);
        } catch (DuplicateKeyException concurrentReversal) {
            throw alreadyReversed(payment);
        }
        payments.markReversed(id, now);
        List<AllocationRow> unwound = payments.reverseAllocations(id, why, today, access.membershipId(), now);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(payment.status().name(), PaymentStatus.REVERSED.name()));
        changes.put("reason", new AuditChange(null, why));
        changes.put("reversedOn", new AuditChange(null, today));
        if (!unwound.isEmpty()) {
            changes.put("allocationsReversed", new AuditChange(null, unwound.stream()
                    .map(allocation -> Map.of("id", allocation.id().toString(),
                            "invoiceId", allocation.invoiceId().toString(), "amount", allocation.amount()))
                    .toList()));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "cash-receipt.reverse", RESOURCE, id,
                changes));
        if (payment.claimId() != null) {
            claims.find(businessId, payment.claimId())
                    .filter(claim -> claim.status() == ClaimStatus.RECEIVED)
                    .ifPresent(claim -> {
                        claims.setStatus(claim.id(), ClaimStatus.SUBMITTED, now);
                        audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-claim.reopen",
                                PaymentClaimService.RESOURCE, claim.id(), Map.of(
                                        "status", new AuditChange(claim.status().name(),
                                                ClaimStatus.SUBMITTED.name()),
                                        "paymentId", new AuditChange(id, null))));
                    });
        }
        return view(businessId, payments.find(businessId, PaymentKind.CASH, id).orElseThrow());
    }

    // --- read -------------------------------------------------------------------------------------

    /** With {@link Permission#PAYMENT_READ} any receipt; otherwise only one the caller received. */
    @Transactional(readOnly = true)
    public CashReceiptView get(BusinessAccess access, UUID id) {
        boolean readsAll = readsAll(access);
        PaymentRow payment = payments.find(access.businessId(), PaymentKind.CASH, id)
                .orElseThrow(CashReceiptService::notFound);
        if (!readsAll && !payment.receivedByMembershipId().equals(access.membershipId())) {
            throw notFound();
        }
        return view(access.businessId(), payment);
    }

    /** Newest first, a cursor page at a time; {@code null} filters do not filter. */
    @Transactional(readOnly = true)
    public CursorPage<CashReceiptView> list(BusinessAccess access, UUID customerId, PaymentStatus status,
            UUID invoiceId, String cursor, int size) {
        boolean readsAll = readsAll(access);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        Position after = cursor == null || cursor.isBlank() ? null : decodeCursor(cursor);
        PaymentFilter filter = new PaymentFilter(PaymentKind.CASH, customerId, status,
                readsAll ? null : access.membershipId(), invoiceId);
        List<PaymentRow> rows = payments.search(access.businessId(), filter, after, size + 1);
        boolean more = rows.size() > size;
        List<PaymentRow> page = more ? rows.subList(0, size) : rows;
        String next = more ? encodeCursor(page.getLast().createdAt(), page.getLast().id()) : null;
        List<UUID> ids = page.stream().map(PaymentRow::id).toList();
        Map<UUID, List<AllocationRow>> allocations = payments.findAllocations(access.businessId(), ids);
        Map<UUID, ReversalRow> reversals = payments.findReversals(access.businessId(), ids);
        return new CursorPage<>(page.stream()
                .map(row -> view(row, allocations.getOrDefault(row.id(), List.of()), reversals.get(row.id())))
                .toList(), next);
    }

    // --- helpers ----------------------------------------------------------------------------------

    private static boolean readsAll(BusinessAccess access) {
        if (access.has(Permission.PAYMENT_READ)) {
            return true;
        }
        access.require(Permission.CASH_RECEIPT_RECORD);
        return false;
    }

    /** The claim, locked: a submitted cash claim of the receipt's customer. */
    private ClaimRow answerableClaim(UUID businessId, NewCashReceipt command) {
        ClaimRow claim = claims.lock(businessId, command.claimId())
                .orElseThrow(() -> invalid("claimId: payment claim not found"));
        if (claim.method() != PaymentMethod.CASH) {
            throw invalid("claimId: " + claim.number() + " is a " + claim.method() + " claim, not CASH");
        }
        if (!claim.customerId().equals(command.customerId())) {
            throw invalid("claimId: " + claim.number() + " is of another customer");
        }
        if (claim.status() != ClaimStatus.SUBMITTED) {
            throw new ApiException(ErrorCode.INVALID_CLAIM_STATE, claim.number() + " is " + claim.status()
                    + "; only a SUBMITTED claim can be answered by a receipt");
        }
        return claim;
    }

    /**
     * Locks the allocations' invoices (in a stable order) and checks each is the customer's and has
     * enough outstanding.
     */
    static void requireAllocatable(Receivables receivables, UUID businessId, UUID customerId,
            List<AllocationInput> allocations) {
        Map<UUID, InvoiceBalance> invoices = receivables.lockInvoices(businessId,
                allocations.stream().map(AllocationInput::invoiceId).toList());
        for (int i = 0; i < allocations.size(); i++) {
            AllocationInput allocation = allocations.get(i);
            InvoiceBalance invoice = invoices.get(allocation.invoiceId());
            if (invoice == null) {
                throw invalid("allocations[" + i + "].invoiceId: invoice not found");
            }
            if (!invoice.customerId().equals(customerId)) {
                throw invalid("allocations[" + i + "].invoiceId: the invoice is of another customer");
            }
            if (allocation.amount() > invoice.outstanding()) {
                String name = invoice.number() == null ? "The opening balance" : "Invoice " + invoice.number();
                throw new ApiException(ErrorCode.OVER_ALLOCATION, name + " has only " + invoice.outstanding()
                        + " paise outstanding; " + allocation.amount() + " paise cannot be allocated to it");
            }
        }
    }

    /** Each invoice once, each amount positive, together within the receipt. */
    static void requireAllocationShape(List<AllocationInput> allocations, long amount) {
        if (allocations.size() > ALLOCATIONS_MAX) {
            throw invalid("allocations: at most " + ALLOCATIONS_MAX);
        }
        Set<UUID> invoices = new HashSet<>();
        long total = 0;
        for (int i = 0; i < allocations.size(); i++) {
            AllocationInput allocation = allocations.get(i);
            if (allocation == null || allocation.invoiceId() == null) {
                throw invalid("allocations[" + i + "].invoiceId is required");
            }
            if (!invoices.add(allocation.invoiceId())) {
                throw invalid("allocations[" + i + "]: the invoice is named twice");
            }
            if (allocation.amount() == null || allocation.amount() < 1) {
                throw invalid("allocations[" + i + "].amount must be at least 1 paise");
            }
            total += allocation.amount();
            if (total > amount) {
                throw invalid("allocations: they add up to more than the receipt's " + amount + " paise");
            }
        }
    }

    static List<AllocationView> allocationViews(List<AllocationRow> allocations) {
        return allocations.stream()
                .map(allocation -> new AllocationView(allocation.id(), allocation.invoiceId(),
                        allocation.invoiceNumber(), allocation.amount(), allocation.status().name(),
                        allocation.allocatedOn(), allocation.createdAt(), allocation.reversedAt()))
                .toList();
    }

    private CashReceiptView view(UUID businessId, PaymentRow row) {
        return view(row, payments.findAllocations(businessId, List.of(row.id())).getOrDefault(row.id(), List.of()),
                payments.findReversals(businessId, List.of(row.id())).get(row.id()));
    }

    private static CashReceiptView view(PaymentRow row, List<AllocationRow> allocations, ReversalRow reversal) {
        boolean settled = row.status() == PaymentStatus.SETTLED;
        return new CashReceiptView(row.id(), row.number(), row.status(),
                new CustomerView(row.customerId(), row.customerName()), row.amount(), row.allocated(),
                settled ? row.amount() - row.allocated() : 0, row.receivedOn(), row.receivedByMembershipId(),
                row.claimId(), row.claimNumber(), row.note(), allocationViews(allocations),
                reversal == null ? null : new ReversalView(reversal.reason(), reversal.reversedOn(),
                        reversal.reversedByMembershipId(), reversal.createdAt()),
                row.createdAt(), row.version());
    }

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

    private LocalDate today(UUID businessId) {
        return LocalDate.ofInstant(clock.instant(), ZoneId.of(claims.businessTimezone(businessId)));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static String encodeCursor(Instant createdAt, UUID id) {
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

    private static ApiException alreadyReversed(PaymentRow payment) {
        return new ApiException(ErrorCode.INVALID_PAYMENT_STATE, payment.number() + " is already reversed");
    }

    private static ApiException invalid(String message) {
        return PaymentClaimService.invalid(message);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Cash receipt not found");
    }
}
