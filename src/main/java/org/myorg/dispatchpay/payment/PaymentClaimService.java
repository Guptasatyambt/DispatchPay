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
import org.myorg.dispatchpay.payment.PaymentClaimRepository.ClaimFilter;
import org.myorg.dispatchpay.payment.PaymentClaimRepository.ClaimInvoiceRow;
import org.myorg.dispatchpay.payment.PaymentClaimRepository.ClaimRow;
import org.myorg.dispatchpay.payment.PaymentClaimRepository.InvoiceRef;
import org.myorg.dispatchpay.payment.PaymentClaimRepository.NewClaim;
import org.myorg.dispatchpay.payment.PaymentClaimRepository.Position;
import org.myorg.dispatchpay.payment.PaymentProofRepository.ProofRow;
import org.myorg.dispatchpay.payment.PaymentProofService.ProofView;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.receivable.Receivables;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Payment claims: what a customer or a field worker says was paid, by any method. A claim is
 * evidence only and never changes what a customer owes; nothing here touches receivables. It may
 * name the invoices it is meant to pay, as hints for matching later.
 *
 * <p>Submitting needs {@link Permission#PAYMENT_CLAIM_SUBMIT}. A UPI, bank transfer or cheque claim
 * needs a reference (UTR, transaction id, cheque number), and a reference is claimed once per method
 * in a business until that claim is withdrawn ({@code 409 DUPLICATE_PAYMENT_REFERENCE}), enforced by
 * a unique index so concurrent submissions cannot both pass. {@link Permission#PAYMENT_READ} reads
 * every claim; a submitter without it reads their own. The submitter or the owner may withdraw a
 * submitted claim.
 */
@Service
public class PaymentClaimService {

    public static final int NOTE_MAX = 500;
    public static final int REFERENCE_MAX = 64;
    public static final int INVOICES_MAX = 50;

    static final String RESOURCE = "payment_claim";
    private static final String SERIES = "PC";

    /**
     * @param invoiceId the invoice the payer says this is for, of the claim's customer
     * @param amount    paise of the claim meant for it; {@code null} when not said
     */
    public record ClaimedInvoice(UUID invoiceId, Long amount) {
    }

    /**
     * @param paidOn today when {@code null}; never in the future
     * @param reference required for UPI, BANK_TRANSFER and CHEQUE
     */
    public record NewPaymentClaim(UUID customerId, PaymentMethod method, Long amount, LocalDate paidOn,
            String reference, String note, List<ClaimedInvoice> invoices) {
    }

    @Schema(name = "PaymentClaimCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    /** @param amount {@code null} when the payer did not say */
    public record ClaimInvoiceView(UUID invoiceId, String invoiceNumber, Long amount) {
    }

    /**
     * A claim; {@code amount} in paise. It never counts toward what the customer owes.
     *
     * @param proofs its proof files, oldest first; expired uploads left out
     */
    public record PaymentClaimView(
            UUID id,
            String number,
            ClaimStatus status,
            CustomerView customer,
            PaymentMethod method,
            long amount,
            LocalDate paidOn,
            String reference,
            String note,
            List<ClaimInvoiceView> invoices,
            List<ProofView> proofs,
            UUID submittedByMembershipId,
            Instant createdAt,
            UUID withdrawnByMembershipId,
            Instant withdrawnAt,
            String withdrawalNote,
            long version) {
    }

    private final PaymentClaimRepository repository;
    private final PaymentProofRepository proofs;
    private final AuditWriter audit;
    private final Clock clock;

    public PaymentClaimService(PaymentClaimRepository repository, PaymentProofRepository proofs, AuditWriter audit,
            Clock clock) {
        this.repository = repository;
        this.proofs = proofs;
        this.audit = audit;
        this.clock = clock;
    }

    // --- submit -----------------------------------------------------------------------------------

    /** Runs inside the idempotent command's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentClaimView submit(BusinessAccess access, NewPaymentClaim command) {
        access.require(Permission.PAYMENT_CLAIM_SUBMIT);
        UUID businessId = access.businessId();
        if (command.customerId() == null) {
            throw invalid("customerId is required");
        }
        if (!repository.customerExists(businessId, command.customerId())) {
            throw invalid("customerId: customer not found");
        }
        PaymentMethod method = command.method();
        if (method == null) {
            throw invalid("method is required");
        }
        if (command.amount() == null) {
            throw invalid("amount is required");
        }
        long amount = command.amount();
        if (amount < 1 || amount > Receivables.AMOUNT_MAX) {
            throw invalid("amount must be between 1 and " + Receivables.AMOUNT_MAX + " paise");
        }
        LocalDate today = today(businessId);
        LocalDate paidOn = command.paidOn() != null ? command.paidOn() : today;
        if (paidOn.isAfter(today)) {
            throw invalid("paidOn cannot be in the future");
        }
        String reference = text("reference", command.reference(), REFERENCE_MAX);
        if (reference == null && method.needsReference()) {
            throw invalid("reference is required for " + method);
        }
        String note = text("note", command.note(), NOTE_MAX);
        List<ClaimInvoiceRow> invoices = invoices(businessId, command.customerId(), amount, command.invoices());

        if (reference != null) {
            repository.claimedReference(businessId, method, reference).ifPresent(number -> {
                throw duplicateReference(method, reference, number);
            });
        }
        UUID id = UUID.randomUUID();
        String number = "%s-%06d".formatted(SERIES, repository.nextNumber(businessId, SERIES));
        try {
            repository.insert(businessId, new NewClaim(id, number, command.customerId(), method, amount, paidOn,
                    reference, note, invoices), access.membershipId(), now());
        } catch (DuplicateKeyException concurrentClaim) {
            throw duplicateReference(method, reference, null);
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, ClaimStatus.SUBMITTED.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("customerId", new AuditChange(null, command.customerId()));
        changes.put("method", new AuditChange(null, method.name()));
        changes.put("amount", new AuditChange(null, amount));
        changes.put("paidOn", new AuditChange(null, paidOn));
        if (reference != null) {
            changes.put("reference", new AuditChange(null, reference));
        }
        if (note != null) {
            changes.put("note", new AuditChange(null, note));
        }
        if (!invoices.isEmpty()) {
            changes.put("invoiceIds", new AuditChange(null,
                    invoices.stream().map(invoice -> invoice.invoiceId().toString()).toList()));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-claim.submit", RESOURCE, id,
                changes));
        return view(businessId, repository.find(businessId, id).orElseThrow());
    }

    // --- withdraw ---------------------------------------------------------------------------------

    /**
     * Withdraws a submitted claim; its reference may then be claimed again. Only its submitter (still
     * holding {@link Permission#PAYMENT_CLAIM_SUBMIT}) or the owner may. Runs inside the idempotent
     * command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentClaimView withdraw(BusinessAccess access, UUID id, String note) {
        if (!access.isOwner()) {
            access.require(Permission.PAYMENT_CLAIM_SUBMIT);
        }
        String withdrawalNote = text("note", note, NOTE_MAX);
        UUID businessId = access.businessId();
        ClaimRow claim = repository.lock(businessId, id).orElseThrow(PaymentClaimService::notFound);
        if (!access.isOwner() && !claim.submittedByMembershipId().equals(access.membershipId())) {
            if (!access.has(Permission.PAYMENT_READ)) {
                throw notFound();
            }
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "Only the member who submitted " + claim.number() + " or the owner can withdraw it");
        }
        if (claim.status() != ClaimStatus.SUBMITTED) {
            throw new ApiException(ErrorCode.INVALID_CLAIM_STATE, claim.number() + " is already " + claim.status());
        }
        repository.withdraw(id, withdrawalNote, access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(claim.status().name(), ClaimStatus.WITHDRAWN.name()));
        if (withdrawalNote != null) {
            changes.put("withdrawalNote", new AuditChange(null, withdrawalNote));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-claim.withdraw", RESOURCE, id,
                changes));
        return view(businessId, repository.find(businessId, id).orElseThrow());
    }

    // --- read -------------------------------------------------------------------------------------

    /** With {@link Permission#PAYMENT_READ} any claim; otherwise only the caller's own. */
    @Transactional(readOnly = true)
    public PaymentClaimView get(BusinessAccess access, UUID id) {
        boolean readsAll = readsAll(access);
        ClaimRow claim = repository.find(access.businessId(), id).orElseThrow(PaymentClaimService::notFound);
        if (!readsAll && !claim.submittedByMembershipId().equals(access.membershipId())) {
            throw notFound();
        }
        return view(access.businessId(), claim);
    }

    /**
     * Newest first, a cursor page at a time; {@code null} filters do not filter. Without
     * {@link Permission#PAYMENT_READ} only the caller's own claims are listed.
     */
    @Transactional(readOnly = true)
    public CursorPage<PaymentClaimView> list(BusinessAccess access, UUID customerId, ClaimStatus status,
            PaymentMethod method, UUID invoiceId, String cursor, int size) {
        boolean readsAll = readsAll(access);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        Position after = cursor == null || cursor.isBlank() ? null : decodeCursor(cursor);
        ClaimFilter filter = new ClaimFilter(customerId, status, method, readsAll ? null : access.membershipId(),
                invoiceId);
        List<ClaimRow> rows = repository.search(access.businessId(), filter, after, size + 1);
        boolean more = rows.size() > size;
        List<ClaimRow> page = more ? rows.subList(0, size) : rows;
        String next = more ? encodeCursor(page.getLast().createdAt(), page.getLast().id()) : null;
        List<UUID> ids = page.stream().map(ClaimRow::id).toList();
        Map<UUID, List<ClaimInvoiceRow>> invoices = repository.findInvoices(access.businessId(), ids);
        Map<UUID, List<ProofRow>> proofsOf = proofs.findOfClaims(access.businessId(), ids);
        return new CursorPage<>(page.stream()
                .map(row -> view(row, invoices.getOrDefault(row.id(), List.of()),
                        proofsOf.getOrDefault(row.id(), List.of())))
                .toList(), next);
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** Whether the caller reads every claim; denied unless they read all or may submit (their own). */
    private static boolean readsAll(BusinessAccess access) {
        if (access.has(Permission.PAYMENT_READ)) {
            return true;
        }
        access.require(Permission.PAYMENT_CLAIM_SUBMIT);
        return false;
    }

    /** The named invoices, checked: each once, of the customer, their amounts within the claim's. */
    private List<ClaimInvoiceRow> invoices(UUID businessId, UUID customerId, long claimAmount,
            List<ClaimedInvoice> claimed) {
        if (claimed == null || claimed.isEmpty()) {
            return List.of();
        }
        if (claimed.size() > INVOICES_MAX) {
            throw invalid("invoices: at most " + INVOICES_MAX + " invoices");
        }
        Set<UUID> ids = new HashSet<>();
        for (int i = 0; i < claimed.size(); i++) {
            ClaimedInvoice invoice = claimed.get(i);
            if (invoice == null || invoice.invoiceId() == null) {
                throw invalid("invoices[" + i + "].invoiceId is required");
            }
            if (!ids.add(invoice.invoiceId())) {
                throw invalid("invoices[" + i + "]: the invoice is named twice");
            }
        }
        Map<UUID, InvoiceRef> found = repository.findInvoiceRefs(businessId, ids);
        List<ClaimInvoiceRow> rows = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < claimed.size(); i++) {
            ClaimedInvoice invoice = claimed.get(i);
            InvoiceRef ref = found.get(invoice.invoiceId());
            if (ref == null) {
                throw invalid("invoices[" + i + "].invoiceId: invoice not found");
            }
            if (!ref.customerId().equals(customerId)) {
                throw invalid("invoices[" + i + "].invoiceId: the invoice is of another customer");
            }
            if (invoice.amount() != null) {
                if (invoice.amount() < 1 || invoice.amount() > claimAmount) {
                    throw invalid("invoices[" + i + "].amount must be between 1 and the claim's " + claimAmount
                            + " paise");
                }
                total += invoice.amount();
            }
            rows.add(new ClaimInvoiceRow(ref.id(), ref.number(), invoice.amount()));
        }
        if (total > claimAmount) {
            throw invalid("invoices: their amounts add up to " + total + " paise, more than the claim's "
                    + claimAmount);
        }
        return rows;
    }

    private PaymentClaimView view(UUID businessId, ClaimRow row) {
        return view(row, repository.findInvoices(businessId, List.of(row.id())).getOrDefault(row.id(), List.of()),
                proofs.findOfClaims(businessId, List.of(row.id())).getOrDefault(row.id(), List.of()));
    }

    private static PaymentClaimView view(ClaimRow row, List<ClaimInvoiceRow> invoices, List<ProofRow> proofs) {
        return new PaymentClaimView(row.id(), row.number(), row.status(),
                new CustomerView(row.customerId(), row.customerName()), row.method(), row.amount(), row.paidOn(),
                row.reference(), row.note(),
                invoices.stream()
                        .map(invoice -> new ClaimInvoiceView(invoice.invoiceId(), invoice.invoiceNumber(),
                                invoice.amount()))
                        .toList(),
                proofs.stream().map(proof -> PaymentProofService.view(proof, null)).toList(),
                row.submittedByMembershipId(), row.createdAt(), row.withdrawnByMembershipId(), row.withdrawnAt(),
                row.withdrawalNote(), row.version());
    }

    /** Stripped text, {@code null} when blank. */
    private static String text(String field, String value, int max) {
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
        return LocalDate.ofInstant(clock.instant(), ZoneId.of(repository.businessTimezone(businessId)));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String encodeCursor(Instant createdAt, UUID id) {
        String raw = createdAt + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static Position decodeCursor(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            return new Position(Instant.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | DateTimeParseException e) {
            throw invalid("cursor is invalid");
        }
    }

    private static ApiException duplicateReference(PaymentMethod method, String reference, String number) {
        return new ApiException(ErrorCode.DUPLICATE_PAYMENT_REFERENCE, "Reference " + reference + " is already "
                + "claimed for " + method + (number == null ? "" : " by " + number));
    }

    static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Payment claim not found");
    }
}
