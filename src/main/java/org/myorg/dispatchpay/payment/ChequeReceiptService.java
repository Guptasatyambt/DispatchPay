package org.myorg.dispatchpay.payment;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationInput;
import org.myorg.dispatchpay.payment.BankRepository.CreditRow;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationView;
import org.myorg.dispatchpay.payment.ChequeReceiptRepository.ChequeFilter;
import org.myorg.dispatchpay.payment.ChequeReceiptRepository.ChequeRow;
import org.myorg.dispatchpay.payment.ChequeReceiptRepository.ClearanceRow;
import org.myorg.dispatchpay.payment.ChequeReceiptRepository.NewCheque;
import org.myorg.dispatchpay.payment.ChequeReceiptRepository.ReturnRow;
import org.myorg.dispatchpay.payment.PaymentClaimRepository.ClaimRow;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationRow;
import org.myorg.dispatchpay.payment.PaymentRepository.NewPayment;
import org.myorg.dispatchpay.payment.PaymentRepository.Position;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.Receivables;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cheque receipts, all managed with {@link Permission#CHEQUE_MANAGE}. A cheque is recorded
 * {@code PENDING} and changes nothing a customer owes, even when post-dated. Clearing it, on or after
 * its cheque date, with the bank's reference for the credit, records a {@code CHEQUE} payment that
 * lowers the customer's balance and may allocate parts of itself to open invoices (with
 * {@link Permission#ALLOCATION_MANAGE}). A bank reference clears one cheque, ever.
 *
 * <p>Returning a cheque (with a reason) marks it {@code RETURNED}; a cleared one's payment is
 * reversed and its allocations are reversed (reopening the invoices) in the same transaction. A
 * returned cheque may be presented again: {@code PENDING} as its next presentation. A cheque may
 * answer a submitted {@code CHEQUE} claim of its customer, which is {@code RECEIVED} while the cheque
 * is not returned. {@link Permission#PAYMENT_READ} or {@code CHEQUE_MANAGE} reads every cheque.
 */
@Service
public class ChequeReceiptService {

    public static final int NOTE_MAX = 500;
    public static final int BANK_NAME_MAX = 100;
    public static final int BANK_REFERENCE_MAX = 64;
    /** A cheque is valid for three months from its date; a pending cheque past that is stale. */
    public static final int VALIDITY_MONTHS = 3;

    static final String RESOURCE = "cheque-receipt";
    private static final String SERIES = "CHQ";
    private static final Pattern CHEQUE_NUMBER = Pattern.compile("[0-9]{6}");

    /**
     * @param chequeDate the date printed on the cheque; may be in the future (post-dated)
     * @param receivedOn today when {@code null}; never in the future
     * @param claimId    a submitted cheque claim of the customer this cheque answers
     */
    public record NewChequeReceipt(UUID customerId, Long amount, String chequeNumber, LocalDate chequeDate,
            String bankName, String branch, LocalDate receivedOn, String note, UUID claimId) {
    }

    /**
     * @param clearedOn     the date the bank credited it; today when {@code null}
     * @param bankReference the bank's reference for the credit (statement transaction id)
     */
    public record Clearance(LocalDate clearedOn, String bankReference, List<AllocationInput> allocations) {
    }

    /** @param returnedOn the date the bank returned it; today when {@code null} */
    @Schema(name = "ChequeReturn")
    public record Return(String reason, LocalDate returnedOn) {
    }

    @Schema(name = "ChequeReceiptCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    /**
     * A clearance: its payment ({@code REVERSED} once the cheque came back after clearing) and the
     * payment's allocations.
     */
    public record ClearanceView(int presentation, UUID paymentId, String paymentNumber, PaymentStatus paymentStatus,
            LocalDate clearedOn, String bankReference, UUID clearedByMembershipId, List<AllocationView> allocations,
            Instant clearedAt) {
    }

    /** @param paymentId the reversed payment when the cheque had cleared, else {@code null} */
    @Schema(name = "ChequeReturnView")
    public record ReturnView(int presentation, String reason, LocalDate returnedOn, UUID paymentId,
            UUID returnedByMembershipId, Instant returnedAt) {
    }

    /**
     * A cheque; amounts in paise. Only a {@code CLEARED} cheque counts:
     * {@code unappliedAmount = amount - allocatedAmount} then, otherwise both are 0.
     *
     * @param stale        pending more than {@value #VALIDITY_MONTHS} months after its cheque date
     *                     (a warning; it can still be cleared)
     * @param presentation 1, plus one per re-presentation
     * @param paymentId    the payment of the current clearance while {@code CLEARED}
     */
    public record ChequeReceiptView(
            UUID id,
            String number,
            ChequeStatus status,
            CustomerView customer,
            long amount,
            long allocatedAmount,
            long unappliedAmount,
            String chequeNumber,
            LocalDate chequeDate,
            String bankName,
            String branch,
            boolean postDated,
            boolean stale,
            LocalDate receivedOn,
            UUID receivedByMembershipId,
            UUID claimId,
            String claimNumber,
            String note,
            int presentation,
            UUID paymentId,
            List<ClearanceView> clearances,
            List<ReturnView> returns,
            Instant createdAt,
            long version) {
    }

    private final ChequeReceiptRepository cheques;
    private final BankRepository bank;
    private final PaymentRepository payments;
    private final PaymentClaimRepository claims;
    private final Receivables receivables;
    private final AuditWriter audit;
    private final Clock clock;

    public ChequeReceiptService(ChequeReceiptRepository cheques, BankRepository bank, PaymentRepository payments,
            PaymentClaimRepository claims, Receivables receivables, AuditWriter audit, Clock clock) {
        this.cheques = cheques;
        this.bank = bank;
        this.payments = payments;
        this.claims = claims;
        this.receivables = receivables;
        this.audit = audit;
        this.clock = clock;
    }

    // --- M09.S05 record ---------------------------------------------------------------------------

    /** Records a pending cheque. Runs inside the idempotent command's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public ChequeReceiptView record(BusinessAccess access, NewChequeReceipt command) {
        access.require(Permission.CHEQUE_MANAGE);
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
        String chequeNumber = command.chequeNumber() == null ? null : command.chequeNumber().strip();
        if (chequeNumber == null || !CHEQUE_NUMBER.matcher(chequeNumber).matches()) {
            throw invalid("chequeNumber must be the 6 digits printed on the cheque");
        }
        if (command.chequeDate() == null) {
            throw invalid("chequeDate is required");
        }
        String bankName = CashReceiptService.text("bankName", command.bankName(), BANK_NAME_MAX);
        if (bankName == null) {
            throw invalid("bankName is required");
        }
        String branch = CashReceiptService.text("branch", command.branch(), BANK_NAME_MAX);
        LocalDate today = today(businessId);
        LocalDate receivedOn = command.receivedOn() != null ? command.receivedOn() : today;
        if (receivedOn.isAfter(today)) {
            throw invalid("receivedOn cannot be in the future");
        }
        String note = CashReceiptService.text("note", command.note(), NOTE_MAX);
        ClaimRow claim = command.claimId() == null ? null : answerableClaim(businessId, command.claimId(),
                command.customerId());
        cheques.recorded(businessId, command.customerId(), bankName, chequeNumber).ifPresent(number -> {
            throw duplicateCheque(chequeNumber, bankName, number);
        });

        UUID id = UUID.randomUUID();
        String number = "%s-%06d".formatted(SERIES, claims.nextNumber(businessId, SERIES));
        Instant now = now();
        try {
            cheques.insert(businessId, new NewCheque(id, number, command.customerId(), amount, chequeNumber,
                    command.chequeDate(), bankName, branch, receivedOn, access.membershipId(), command.claimId(),
                    note), now);
        } catch (DuplicateKeyException concurrentRecord) {
            throw duplicateCheque(chequeNumber, bankName, null);
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, ChequeStatus.PENDING.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("customerId", new AuditChange(null, command.customerId()));
        changes.put("amount", new AuditChange(null, amount));
        changes.put("chequeNumber", new AuditChange(null, chequeNumber));
        changes.put("chequeDate", new AuditChange(null, command.chequeDate()));
        changes.put("bankName", new AuditChange(null, bankName));
        if (branch != null) {
            changes.put("branch", new AuditChange(null, branch));
        }
        changes.put("receivedOn", new AuditChange(null, receivedOn));
        changes.put("receivedByMembershipId", new AuditChange(null, access.membershipId()));
        if (claim != null) {
            changes.put("claimId", new AuditChange(null, claim.id()));
        }
        if (note != null) {
            changes.put("note", new AuditChange(null, note));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "cheque-receipt.record", RESOURCE, id,
                changes));
        if (claim != null) {
            receiveClaim(access, claim, id, now);
        }
        return view(businessId, cheques.find(businessId, id).orElseThrow());
    }

    // --- M09.S06 outcomes -------------------------------------------------------------------------

    /**
     * Clears a pending cheque on or after its cheque date: records its payment (settling it) with the
     * bank reference and the requested allocations. Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ChequeReceiptView clear(BusinessAccess access, UUID id, Clearance command) {
        access.require(Permission.CHEQUE_MANAGE);
        List<AllocationInput> allocations = command.allocations() == null ? List.of() : command.allocations();
        if (!allocations.isEmpty()) {
            access.require(Permission.ALLOCATION_MANAGE);
        }
        String bankReference = CashReceiptService.text("bankReference", command.bankReference(),
                BANK_REFERENCE_MAX);
        if (bankReference == null) {
            throw invalid("bankReference is required: the bank's reference for the credit");
        }
        UUID businessId = access.businessId();
        ChequeRow cheque = cheques.lock(businessId, id).orElseThrow(ChequeReceiptService::notFound);
        if (cheque.status() != ChequeStatus.PENDING) {
            throw new ApiException(ErrorCode.INVALID_CHEQUE_STATE, cheque.number() + " is " + cheque.status()
                    + "; only a PENDING cheque can be cleared");
        }
        LocalDate today = today(businessId);
        LocalDate clearedOn = command.clearedOn() != null ? command.clearedOn() : today;
        if (clearedOn.isAfter(today)) {
            throw invalid("clearedOn cannot be in the future");
        }
        if (clearedOn.isBefore(cheque.receivedOn())) {
            throw invalid("clearedOn cannot be before the cheque was received on " + cheque.receivedOn());
        }
        if (clearedOn.isBefore(cheque.chequeDate())) {
            throw new ApiException(ErrorCode.INVALID_CHEQUE_STATE, cheque.number() + " is dated "
                    + cheque.chequeDate() + " and cannot clear before that date");
        }
        CashReceiptService.requireAllocationShape(allocations, cheque.amount());
        payments.settledBy(businessId, bankReference).ifPresent(number -> {
            throw duplicateBankReference(bankReference, number);
        });
        // An imported credit with this reference: the cheque's own (link it), or money assigned elsewhere.
        List<CreditRow> credits = bank.lockCreditsByReference(businessId, bankReference);
        credits.stream().filter(credit -> credit.status() == BankCreditStatus.ASSIGNED).findFirst()
                .ifPresent(credit -> {
                    throw duplicateBankReference(bankReference, credit.number() + ", assigned to a customer");
                });
        CreditRow credit = credits.stream()
                .filter(row -> row.status() == BankCreditStatus.UNASSIGNED && row.amount() == cheque.amount())
                .findFirst()
                .orElse(null);
        CashReceiptService.requireAllocatable(receivables, businessId, cheque.customerId(), allocations);

        UUID paymentId = UUID.randomUUID();
        String paymentNumber = cheque.presentation() == 1 ? cheque.number()
                : cheque.number() + "/" + cheque.presentation();
        Instant now = now();
        try {
            payments.insert(businessId, new NewPayment(paymentId, paymentNumber, PaymentKind.CHEQUE,
                    cheque.customerId(), cheque.amount(), clearedOn, cheque.receivedByMembershipId(), null, null,
                    bankReference), now);
        } catch (DuplicateKeyException concurrentClearance) {
            throw duplicateBankReference(bankReference, null);
        }
        List<Map<String, Object>> allocated = new ArrayList<>();
        for (AllocationInput allocation : allocations) {
            UUID allocationId = UUID.randomUUID();
            payments.insertReceiptAllocation(allocationId, businessId, paymentId, allocation.invoiceId(),
                    cheque.customerId(), allocation.amount(), clearedOn, access.membershipId(), now);
            allocated.add(Map.of("id", allocationId.toString(), "invoiceId", allocation.invoiceId().toString(),
                    "amount", allocation.amount()));
        }
        cheques.insertClearance(businessId, id, cheque.presentation(), paymentId, clearedOn, bankReference,
                access.membershipId(), now);
        cheques.markCleared(id, paymentId, now);
        if (credit != null) {
            bank.link(credit.id(), paymentId, now);
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(cheque.status().name(), ChequeStatus.CLEARED.name()));
        changes.put("presentation", new AuditChange(null, cheque.presentation()));
        changes.put("paymentId", new AuditChange(null, paymentId));
        changes.put("paymentNumber", new AuditChange(null, paymentNumber));
        changes.put("clearedOn", new AuditChange(null, clearedOn));
        changes.put("bankReference", new AuditChange(null, bankReference));
        if (credit != null) {
            changes.put("bankCreditId", new AuditChange(null, credit.id()));
        }
        if (!allocated.isEmpty()) {
            changes.put("allocations", new AuditChange(null, allocated));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "cheque-receipt.clear", RESOURCE, id,
                changes));
        return view(businessId, cheques.find(businessId, id).orElseThrow());
    }

    /**
     * Records that a pending or cleared cheque came back unpaid. A cleared one's payment is reversed
     * (dated the return date) and its allocations are reversed; its claim is submitted again. Runs
     * inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ChequeReceiptView returnCheque(BusinessAccess access, UUID id, Return command) {
        access.require(Permission.CHEQUE_MANAGE);
        String reason = CashReceiptService.text("reason", command.reason(), NOTE_MAX);
        if (reason == null) {
            throw invalid("reason is required, like the bank's return reason");
        }
        UUID businessId = access.businessId();
        ChequeRow cheque = cheques.lock(businessId, id).orElseThrow(ChequeReceiptService::notFound);
        if (cheque.status() == ChequeStatus.RETURNED) {
            throw new ApiException(ErrorCode.INVALID_CHEQUE_STATE, cheque.number() + " is already RETURNED");
        }
        LocalDate today = today(businessId);
        LocalDate returnedOn = command.returnedOn() != null ? command.returnedOn() : today;
        if (returnedOn.isAfter(today)) {
            throw invalid("returnedOn cannot be in the future");
        }
        if (returnedOn.isBefore(cheque.receivedOn())) {
            throw invalid("returnedOn cannot be before the cheque was received on " + cheque.receivedOn());
        }
        boolean cleared = cheque.status() == ChequeStatus.CLEARED;
        if (cleared) {
            LocalDate clearedOn = cheques.findClearances(businessId, List.of(id)).get(id).getLast().clearedOn();
            if (returnedOn.isBefore(clearedOn)) {
                throw invalid("returnedOn cannot be before the cheque cleared on " + clearedOn);
            }
        }

        Instant now = now();
        List<AllocationRow> unwound = List.of();
        if (cleared) {
            UUID paymentId = cheque.paymentId();
            payments.lock(businessId, PaymentKind.CHEQUE, paymentId).orElseThrow();
            payments.insertReversal(UUID.randomUUID(), businessId, paymentId, reason, returnedOn,
                    access.membershipId(), now);
            payments.markReversed(paymentId, now);
            unwound = payments.reverseAllocations(paymentId, reason, returnedOn, access.membershipId(), now);
        }
        cheques.insertReturn(businessId, id, cheque.presentation(), reason, returnedOn, cheque.paymentId(),
                access.membershipId(), now);
        cheques.markReturned(id, now);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(cheque.status().name(), ChequeStatus.RETURNED.name()));
        changes.put("presentation", new AuditChange(null, cheque.presentation()));
        changes.put("reason", new AuditChange(null, reason));
        changes.put("returnedOn", new AuditChange(null, returnedOn));
        if (cleared) {
            changes.put("paymentReversed", new AuditChange(null, cheque.paymentId()));
        }
        if (!unwound.isEmpty()) {
            changes.put("allocationsReversed", new AuditChange(null, unwound.stream()
                    .map(allocation -> Map.of("id", allocation.id().toString(),
                            "invoiceId", allocation.invoiceId().toString(), "amount", allocation.amount()))
                    .toList()));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "cheque-receipt.return", RESOURCE, id,
                changes));
        if (cheque.claimId() != null) {
            claims.lock(businessId, cheque.claimId())
                    .filter(claim -> claim.status() == ClaimStatus.RECEIVED)
                    .ifPresent(claim -> {
                        claims.setStatus(claim.id(), ClaimStatus.SUBMITTED, now);
                        audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-claim.reopen",
                                PaymentClaimService.RESOURCE, claim.id(), Map.of(
                                        "status", new AuditChange(claim.status().name(),
                                                ClaimStatus.SUBMITTED.name()),
                                        "chequeReceiptId", new AuditChange(id, null))));
                    });
        }
        return view(businessId, cheques.find(businessId, id).orElseThrow());
    }

    /**
     * Presents a returned cheque again: {@code PENDING} as its next presentation. Its claim, if still
     * submitted, is received again; a claim withdrawn or answered otherwise meanwhile is unlinked.
     * Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ChequeReceiptView represent(BusinessAccess access, UUID id) {
        access.require(Permission.CHEQUE_MANAGE);
        UUID businessId = access.businessId();
        ChequeRow cheque = cheques.lock(businessId, id).orElseThrow(ChequeReceiptService::notFound);
        if (cheque.status() != ChequeStatus.RETURNED) {
            throw new ApiException(ErrorCode.INVALID_CHEQUE_STATE, cheque.number() + " is " + cheque.status()
                    + "; only a RETURNED cheque can be presented again");
        }
        Instant now = now();
        ClaimRow claim = cheque.claimId() == null ? null : claims.lock(businessId, cheque.claimId())
                .filter(row -> row.status() == ClaimStatus.SUBMITTED)
                .orElse(null);
        cheques.markRepresented(id, claim == null ? null : claim.id(), now);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(cheque.status().name(), ChequeStatus.PENDING.name()));
        changes.put("presentation", new AuditChange(cheque.presentation(), cheque.presentation() + 1));
        if (cheque.claimId() != null && claim == null) {
            changes.put("claimId", new AuditChange(cheque.claimId(), null));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "cheque-receipt.represent", RESOURCE, id,
                changes));
        if (claim != null) {
            receiveClaim(access, claim, id, now);
        }
        return view(businessId, cheques.find(businessId, id).orElseThrow());
    }

    // --- read -------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public ChequeReceiptView get(BusinessAccess access, UUID id) {
        requireRead(access);
        return view(access.businessId(), cheques.find(access.businessId(), id)
                .orElseThrow(ChequeReceiptService::notFound));
    }

    /**
     * Newest first, a cursor page at a time; {@code null} filters do not filter.
     *
     * @param chequeDateTo only cheques dated on or before this date (due for deposit by then)
     */
    @Transactional(readOnly = true)
    public CursorPage<ChequeReceiptView> list(BusinessAccess access, UUID customerId, ChequeStatus status,
            LocalDate chequeDateTo, UUID invoiceId, String cursor, int size) {
        requireRead(access);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        Position after = cursor == null || cursor.isBlank() ? null : CashReceiptService.decodeCursor(cursor);
        List<ChequeRow> rows = cheques.search(access.businessId(),
                new ChequeFilter(customerId, status, chequeDateTo, invoiceId), after, size + 1);
        boolean more = rows.size() > size;
        List<ChequeRow> page = more ? rows.subList(0, size) : rows;
        String next = more ? CashReceiptService.encodeCursor(page.getLast().createdAt(), page.getLast().id()) : null;
        return new CursorPage<>(views(access.businessId(), page), next);
    }

    // --- helpers ----------------------------------------------------------------------------------

    private static void requireRead(BusinessAccess access) {
        if (!access.has(Permission.CHEQUE_MANAGE)) {
            access.require(Permission.PAYMENT_READ);
        }
    }

    /** The claim, locked: a submitted cheque claim of the customer. */
    private ClaimRow answerableClaim(UUID businessId, UUID claimId, UUID customerId) {
        ClaimRow claim = claims.lock(businessId, claimId)
                .orElseThrow(() -> invalid("claimId: payment claim not found"));
        if (claim.method() != PaymentMethod.CHEQUE) {
            throw invalid("claimId: " + claim.number() + " is a " + claim.method() + " claim, not CHEQUE");
        }
        if (!claim.customerId().equals(customerId)) {
            throw invalid("claimId: " + claim.number() + " is of another customer");
        }
        if (claim.status() != ClaimStatus.SUBMITTED) {
            throw new ApiException(ErrorCode.INVALID_CLAIM_STATE, claim.number() + " is " + claim.status()
                    + "; only a SUBMITTED claim can be answered by a cheque");
        }
        return claim;
    }

    private void receiveClaim(BusinessAccess access, ClaimRow claim, UUID chequeId, Instant now) {
        claims.setStatus(claim.id(), ClaimStatus.RECEIVED, now);
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "payment-claim.receive",
                PaymentClaimService.RESOURCE, claim.id(), Map.of(
                        "status", new AuditChange(claim.status().name(), ClaimStatus.RECEIVED.name()),
                        "chequeReceiptId", new AuditChange(null, chequeId))));
    }

    private ChequeReceiptView view(UUID businessId, ChequeRow row) {
        return views(businessId, List.of(row)).getFirst();
    }

    private List<ChequeReceiptView> views(UUID businessId, List<ChequeRow> rows) {
        List<UUID> ids = rows.stream().map(ChequeRow::id).toList();
        Map<UUID, List<ClearanceRow>> clearances = cheques.findClearances(businessId, ids);
        Map<UUID, List<ReturnRow>> returns = cheques.findReturns(businessId, ids);
        Map<UUID, List<AllocationRow>> allocations = payments.findAllocations(businessId, clearances.values().stream()
                .flatMap(List::stream).map(ClearanceRow::paymentId).toList());
        LocalDate today = rows.isEmpty() ? null : today(businessId);
        return rows.stream()
                .map(row -> view(row, clearances.getOrDefault(row.id(), List.of()),
                        returns.getOrDefault(row.id(), List.of()), allocations, today))
                .toList();
    }

    private static ChequeReceiptView view(ChequeRow row, List<ClearanceRow> clearances, List<ReturnRow> returns,
            Map<UUID, List<AllocationRow>> allocations, LocalDate today) {
        long allocated = row.status() != ChequeStatus.CLEARED ? 0 : clearances.stream()
                .filter(clearance -> clearance.paymentId().equals(row.paymentId()))
                .mapToLong(ClearanceRow::allocated)
                .sum();
        boolean pending = row.status() == ChequeStatus.PENDING;
        return new ChequeReceiptView(row.id(), row.number(), row.status(),
                new CustomerView(row.customerId(), row.customerName()), row.amount(), allocated,
                row.status() == ChequeStatus.CLEARED ? row.amount() - allocated : 0,
                row.chequeNumber(), row.chequeDate(), row.bankName(), row.branch(),
                pending && row.chequeDate().isAfter(today),
                pending && today.isAfter(row.chequeDate().plusMonths(VALIDITY_MONTHS)),
                row.receivedOn(), row.receivedByMembershipId(), row.claimId(), row.claimNumber(), row.note(),
                row.presentation(), row.paymentId(),
                clearances.stream()
                        .map(clearance -> new ClearanceView(clearance.presentation(), clearance.paymentId(),
                                clearance.paymentNumber(), clearance.paymentStatus(), clearance.clearedOn(),
                                clearance.bankReference(), clearance.clearedByMembershipId(),
                                CashReceiptService.allocationViews(
                                        allocations.getOrDefault(clearance.paymentId(), List.of())),
                                clearance.createdAt()))
                        .toList(),
                returns.stream()
                        .map(ret -> new ReturnView(ret.presentation(), ret.reason(), ret.returnedOn(),
                                ret.paymentId(), ret.returnedByMembershipId(), ret.createdAt()))
                        .toList(),
                row.createdAt(), row.version());
    }

    private LocalDate today(UUID businessId) {
        return LocalDate.ofInstant(clock.instant(), ZoneId.of(claims.businessTimezone(businessId)));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException duplicateCheque(String chequeNumber, String bankName, String existing) {
        return new ApiException(ErrorCode.DUPLICATE_CHEQUE, "Cheque " + chequeNumber + " of " + bankName
                + " is already recorded" + (existing == null ? "" : " as " + existing));
    }

    private static ApiException duplicateBankReference(String reference, String existing) {
        return new ApiException(ErrorCode.DUPLICATE_BANK_REFERENCE, "Bank reference " + reference
                + " already settled " + (existing == null ? "another payment" : existing));
    }

    private static ApiException invalid(String message) {
        return PaymentClaimService.invalid(message);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Cheque receipt not found");
    }
}
