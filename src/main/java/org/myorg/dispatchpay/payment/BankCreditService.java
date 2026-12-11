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
import java.util.Set;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.payment.BankRepository.ChequePaymentRef;
import org.myorg.dispatchpay.payment.BankRepository.CreditFilter;
import org.myorg.dispatchpay.payment.BankRepository.CreditPaymentRow;
import org.myorg.dispatchpay.payment.BankRepository.CreditRow;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationInput;
import org.myorg.dispatchpay.payment.PaymentClaimRepository.ClaimRow;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationRow;
import org.myorg.dispatchpay.payment.PaymentRepository.NewPayment;
import org.myorg.dispatchpay.payment.PaymentRepository.Position;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.Receivables;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Verified bank credits from imported statements. A credit that may repeat an earlier one is
 * reviewed with {@link Permission#STATEMENT_IMPORT}: confirmed (it becomes {@code UNASSIGNED}, or
 * {@code LINKED} to a cleared cheque carrying its reference and amount) or marked {@code DUPLICATE}.
 *
 * <p>With {@link Permission#ALLOCATION_MANAGE} an unassigned credit is assigned to a customer: a
 * {@code BANK_CREDIT} payment dated the credit's date lowers that customer's balance, and may answer
 * a submitted UPI, bank transfer or other claim of theirs. Unassigning (with a reason) reverses that
 * payment and its allocations in the same transaction and submits the claim again; the credit can
 * then be assigned anew. {@link Permission#PAYMENT_READ} reads credits.
 */
@Service
public class BankCreditService {

    public static final int NOTE_MAX = 500;

    private static final Set<PaymentMethod> ASSIGNABLE_CLAIMS =
            Set.of(PaymentMethod.UPI, PaymentMethod.BANK_TRANSFER, PaymentMethod.OTHER);

    /** @param claimId a submitted UPI, bank transfer or other claim of the customer this credit answers */
    /** @param allocations parts of the credit applied to the customer's open invoices at once */
    public record Assignment(UUID customerId, UUID claimId, List<AllocationInput> allocations) {
    }

    /** @param duplicateOfId the credit this one repeats, when known */
    public record DuplicateMark(UUID duplicateOfId, String note) {
    }

    @Schema(name = "BankCreditAccountView")
    public record AccountView(UUID id, String name, String accountLast4) {
    }

    @Schema(name = "BankCreditCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    /** A payment the credit settled: an assignment, or the cleared cheque it is linked to. */
    public record SettledPaymentView(UUID id, String number, PaymentKind kind, PaymentStatus status,
            UUID customerId, LocalDate receivedOn, long allocatedAmount) {
    }

    /**
     * A verified bank credit; amounts in paise.
     *
     * @param reviewReason why it needed review, if it did
     * @param customer     while {@code ASSIGNED}
     * @param paymentId    the payment it settles while {@code ASSIGNED} or {@code LINKED}
     * @param payments     every payment it settled, reversed ones too, oldest first
     */
    public record BankCreditView(
            UUID id,
            String number,
            BankCreditStatus status,
            AccountView bankAccount,
            long amount,
            LocalDate txnDate,
            String reference,
            String description,
            UUID importId,
            String reviewReason,
            UUID duplicateOfId,
            UUID reviewedByMembershipId,
            Instant reviewedAt,
            String reviewNote,
            CustomerView customer,
            UUID paymentId,
            List<SettledPaymentView> payments,
            Instant createdAt,
            long version) {
    }

    private final BankRepository bank;
    private final PaymentRepository payments;
    private final PaymentClaimRepository claims;
    private final Receivables receivables;
    private final AuditWriter audit;
    private final Clock clock;

    public BankCreditService(BankRepository bank, PaymentRepository payments, PaymentClaimRepository claims,
            Receivables receivables, AuditWriter audit, Clock clock) {
        this.receivables = receivables;
        this.bank = bank;
        this.payments = payments;
        this.claims = claims;
        this.audit = audit;
        this.clock = clock;
    }

    // --- review -----------------------------------------------------------------------------------

    /** Confirms a credit needing review as a credit of its own. Runs inside the idempotent command. */
    @Transactional(propagation = Propagation.MANDATORY)
    public BankCreditView confirm(BusinessAccess access, UUID id, String note) {
        access.require(Permission.STATEMENT_IMPORT);
        String why = CashReceiptService.text("note", note, NOTE_MAX);
        CreditRow credit = lockForReview(access, id);
        Instant now = now();
        bank.review(id, BankCreditStatus.UNASSIGNED, null, why, access.membershipId(), now);
        ChequePaymentRef cheque = credit.reference() == null ? null
                : bank.lockUnlinkedChequePayment(access.businessId(), credit.reference())
                        .filter(payment -> payment.amount() == credit.amount())
                        .orElse(null);
        if (cheque != null) {
            bank.link(id, cheque.id(), now);
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(credit.status().name(),
                (cheque != null ? BankCreditStatus.LINKED : BankCreditStatus.UNASSIGNED).name()));
        if (why != null) {
            changes.put("reviewNote", new AuditChange(null, why));
        }
        if (cheque != null) {
            changes.put("paymentId", new AuditChange(null, cheque.id()));
        }
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "bank-credit.confirm",
                BankStatements.CREDIT_RESOURCE, id, changes));
        return view(access.businessId(), bank.findCredit(access.businessId(), id).orElseThrow());
    }

    /** Marks a credit needing review as a repeat; it settles nothing. Runs inside the idempotent command. */
    @Transactional(propagation = Propagation.MANDATORY)
    public BankCreditView markDuplicate(BusinessAccess access, UUID id, DuplicateMark command) {
        access.require(Permission.STATEMENT_IMPORT);
        String why = CashReceiptService.text("note", command.note(), NOTE_MAX);
        if (command.duplicateOfId() != null) {
            if (command.duplicateOfId().equals(id)) {
                throw invalid("duplicateOfId: a credit cannot repeat itself");
            }
            if (bank.findCredit(access.businessId(), command.duplicateOfId()).isEmpty()) {
                throw invalid("duplicateOfId: bank credit not found");
            }
        }
        CreditRow credit = lockForReview(access, id);
        bank.review(id, BankCreditStatus.DUPLICATE, command.duplicateOfId(), why, access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(credit.status().name(), BankCreditStatus.DUPLICATE.name()));
        if (command.duplicateOfId() != null) {
            changes.put("duplicateOfId", new AuditChange(null, command.duplicateOfId()));
        }
        if (why != null) {
            changes.put("reviewNote", new AuditChange(null, why));
        }
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "bank-credit.mark-duplicate",
                BankStatements.CREDIT_RESOURCE, id, changes));
        return view(access.businessId(), bank.findCredit(access.businessId(), id).orElseThrow());
    }

    // --- assignment -------------------------------------------------------------------------------

    /**
     * Assigns an unassigned credit to a customer, recording its payment. Runs inside the idempotent
     * command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public BankCreditView assign(BusinessAccess access, UUID id, Assignment command) {
        access.require(Permission.ALLOCATION_MANAGE);
        List<AllocationInput> allocations = command.allocations() == null ? List.of() : command.allocations();
        UUID businessId = access.businessId();
        if (command.customerId() == null) {
            throw invalid("customerId is required");
        }
        if (!claims.customerExists(businessId, command.customerId())) {
            throw invalid("customerId: customer not found");
        }
        CreditRow credit = bank.lockCredit(businessId, id).orElseThrow(BankCreditService::notFound);
        if (credit.status() != BankCreditStatus.UNASSIGNED) {
            throw new ApiException(ErrorCode.INVALID_CREDIT_STATE, credit.number() + " is " + credit.status()
                    + "; only an UNASSIGNED credit can be assigned");
        }
        ClaimRow claim = command.claimId() == null ? null : answerableClaim(businessId, command);
        CashReceiptService.requireAllocationShape(allocations, credit.amount());
        CashReceiptService.requireAllocatable(receivables, businessId, command.customerId(), allocations);

        UUID paymentId = UUID.randomUUID();
        String paymentNumber = credit.assignments() == 0 ? credit.number()
                : credit.number() + "/" + (credit.assignments() + 1);
        Instant now = now();
        payments.insert(businessId, new NewPayment(paymentId, paymentNumber, PaymentKind.BANK_CREDIT,
                command.customerId(), credit.amount(), credit.txnDate(), access.membershipId(), command.claimId(),
                null, null), now);
        bank.setPaymentCredit(paymentId, id);
        bank.markAssigned(id, command.customerId(), paymentId, now);
        List<Map<String, Object>> allocated = new ArrayList<>();
        for (AllocationInput allocation : allocations) {
            UUID allocationId = UUID.randomUUID();
            payments.insertReceiptAllocation(allocationId, businessId, paymentId, allocation.invoiceId(),
                    command.customerId(), allocation.amount(), credit.txnDate(), access.membershipId(), now);
            allocated.add(Map.of("id", allocationId.toString(), "invoiceId", allocation.invoiceId().toString(),
                    "amount", allocation.amount()));
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(credit.status().name(), BankCreditStatus.ASSIGNED.name()));
        changes.put("customerId", new AuditChange(null, command.customerId()));
        changes.put("paymentId", new AuditChange(null, paymentId));
        changes.put("paymentNumber", new AuditChange(null, paymentNumber));
        if (claim != null) {
            changes.put("claimId", new AuditChange(null, claim.id()));
        }
        if (!allocated.isEmpty()) {
            changes.put("allocations", new AuditChange(null, allocated));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "bank-credit.assign",
                BankStatements.CREDIT_RESOURCE, id, changes));
        if (claim != null) {
            claims.setStatus(claim.id(), ClaimStatus.RECEIVED, now);
            audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-claim.receive",
                    PaymentClaimService.RESOURCE, claim.id(), Map.of(
                            "status", new AuditChange(claim.status().name(), ClaimStatus.RECEIVED.name()),
                            "paymentId", new AuditChange(null, paymentId))));
        }
        return view(businessId, bank.findCredit(businessId, id).orElseThrow());
    }

    /**
     * Takes an assigned credit back from its customer: reverses its payment (dated today) and the
     * payment's allocations, and submits its claim again. Runs inside the idempotent command.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public BankCreditView unassign(BusinessAccess access, UUID id, String reason) {
        access.require(Permission.ALLOCATION_MANAGE);
        String why = CashReceiptService.text("reason", reason, NOTE_MAX);
        if (why == null) {
            throw invalid("reason is required");
        }
        UUID businessId = access.businessId();
        CreditRow credit = bank.lockCredit(businessId, id).orElseThrow(BankCreditService::notFound);
        if (credit.status() != BankCreditStatus.ASSIGNED) {
            throw new ApiException(ErrorCode.INVALID_CREDIT_STATE, credit.number() + " is " + credit.status()
                    + "; only an ASSIGNED credit can be unassigned");
        }
        UUID paymentId = credit.paymentId();
        PaymentRepository.PaymentRow payment = payments.lock(businessId, PaymentKind.BANK_CREDIT, paymentId)
                .orElseThrow();
        Instant now = now();
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneId.of(claims.businessTimezone(businessId)));
        payments.insertReversal(UUID.randomUUID(), businessId, paymentId, why, today, access.membershipId(), now);
        payments.markReversed(paymentId, now);
        List<AllocationRow> unwound = payments.reverseAllocations(paymentId, why, today, access.membershipId(), now);
        bank.markUnassigned(id, now);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(credit.status().name(), BankCreditStatus.UNASSIGNED.name()));
        changes.put("customerId", new AuditChange(credit.customerId(), null));
        changes.put("paymentReversed", new AuditChange(null, paymentId));
        changes.put("reason", new AuditChange(null, why));
        if (!unwound.isEmpty()) {
            changes.put("allocationsReversed", new AuditChange(null, unwound.stream()
                    .map(allocation -> Map.of("id", allocation.id().toString(),
                            "invoiceId", allocation.invoiceId().toString(), "amount", allocation.amount()))
                    .toList()));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "bank-credit.unassign",
                BankStatements.CREDIT_RESOURCE, id, changes));
        if (payment.claimId() != null) {
            claims.lock(businessId, payment.claimId())
                    .filter(claim -> claim.status() == ClaimStatus.RECEIVED)
                    .ifPresent(claim -> {
                        claims.setStatus(claim.id(), ClaimStatus.SUBMITTED, now);
                        audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-claim.reopen",
                                PaymentClaimService.RESOURCE, claim.id(), Map.of(
                                        "status", new AuditChange(claim.status().name(),
                                                ClaimStatus.SUBMITTED.name()),
                                        "paymentId", new AuditChange(paymentId, null))));
                    });
        }
        return view(businessId, bank.findCredit(businessId, id).orElseThrow());
    }

    // --- read -------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public BankCreditView get(BusinessAccess access, UUID id) {
        access.require(Permission.PAYMENT_READ);
        return view(access.businessId(), bank.findCredit(access.businessId(), id)
                .orElseThrow(BankCreditService::notFound));
    }

    /** Newest first, a cursor page at a time; {@code null} filters do not filter. */
    @Transactional(readOnly = true)
    public CursorPage<BankCreditView> list(BusinessAccess access, UUID bankAccountId, BankCreditStatus status,
            UUID customerId, UUID importId, String cursor, int size) {
        access.require(Permission.PAYMENT_READ);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        Position after = cursor == null || cursor.isBlank() ? null : CashReceiptService.decodeCursor(cursor);
        List<CreditRow> rows = bank.searchCredits(access.businessId(),
                new CreditFilter(bankAccountId, status, customerId, importId), after, size + 1);
        boolean more = rows.size() > size;
        List<CreditRow> page = more ? rows.subList(0, size) : rows;
        String next = more ? CashReceiptService.encodeCursor(page.getLast().createdAt(), page.getLast().id()) : null;
        return new CursorPage<>(views(access.businessId(), page), next);
    }

    // --- helpers ----------------------------------------------------------------------------------

    private CreditRow lockForReview(BusinessAccess access, UUID id) {
        CreditRow credit = bank.lockCredit(access.businessId(), id).orElseThrow(BankCreditService::notFound);
        if (credit.status() != BankCreditStatus.NEEDS_REVIEW) {
            throw new ApiException(ErrorCode.INVALID_CREDIT_STATE, credit.number() + " is " + credit.status()
                    + "; only a credit that NEEDS_REVIEW can be reviewed");
        }
        return credit;
    }

    /** The claim, locked: a submitted UPI, bank transfer or other claim of the customer. */
    private ClaimRow answerableClaim(UUID businessId, Assignment command) {
        ClaimRow claim = claims.lock(businessId, command.claimId())
                .orElseThrow(() -> invalid("claimId: payment claim not found"));
        if (!ASSIGNABLE_CLAIMS.contains(claim.method())) {
            throw invalid("claimId: " + claim.number() + " is a " + claim.method()
                    + " claim; a bank credit answers a UPI, BANK_TRANSFER or OTHER claim");
        }
        if (!claim.customerId().equals(command.customerId())) {
            throw invalid("claimId: " + claim.number() + " is of another customer");
        }
        if (claim.status() != ClaimStatus.SUBMITTED) {
            throw new ApiException(ErrorCode.INVALID_CLAIM_STATE, claim.number() + " is " + claim.status()
                    + "; only a SUBMITTED claim can be answered by a bank credit");
        }
        return claim;
    }

    private BankCreditView view(UUID businessId, CreditRow row) {
        return views(businessId, List.of(row)).getFirst();
    }

    private List<BankCreditView> views(UUID businessId, List<CreditRow> rows) {
        Map<UUID, List<CreditPaymentRow>> settled = bank.findCreditPayments(businessId,
                rows.stream().map(CreditRow::id).toList());
        return rows.stream().map(row -> new BankCreditView(row.id(), row.number(), row.status(),
                        new AccountView(row.bankAccountId(), row.bankAccountName(), row.accountLast4()),
                        row.amount(), row.txnDate(), row.reference(), row.description(), row.importId(),
                        row.reviewReason(), row.duplicateOfId(), row.reviewedByMembershipId(), row.reviewedAt(),
                        row.reviewNote(),
                        row.customerId() == null ? null : new CustomerView(row.customerId(), row.customerName()),
                        row.paymentId(),
                        settled.getOrDefault(row.id(), List.of()).stream()
                                .map(payment -> new SettledPaymentView(payment.paymentId(), payment.number(),
                                        payment.kind(), payment.status(), payment.customerId(),
                                        payment.receivedOn(), payment.allocated()))
                                .toList(),
                        row.createdAt(), row.version()))
                .toList();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException invalid(String message) {
        return PaymentClaimService.invalid(message);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Bank credit not found");
    }
}
