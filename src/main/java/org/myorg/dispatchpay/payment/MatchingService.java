package org.myorg.dispatchpay.payment;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.payment.AllocationRepository.SourceRow;
import org.myorg.dispatchpay.payment.AllocationService.AllocationCommand;
import org.myorg.dispatchpay.payment.AllocationService.AllocationDetailView;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationInput;
import org.myorg.dispatchpay.payment.MatchingRepository.DecisionRow;
import org.myorg.dispatchpay.payment.MatchingRepository.HintRow;
import org.myorg.dispatchpay.payment.MatchingRepository.MatchDecision;
import org.myorg.dispatchpay.payment.MatchingRepository.MatchStrength;
import org.myorg.dispatchpay.payment.MatchingRepository.NewDecision;
import org.myorg.dispatchpay.payment.MatchingRepository.OpenInvoiceRow;
import org.myorg.dispatchpay.payment.PaymentFeedRepository.FeedRow;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationSource;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * M10.S01/S04: deterministic matching candidates for a money record and the reviewer's decisions on
 * them.
 *
 * <p>Candidates are worked out on each read and never stored or applied: a reviewer decides. Strong
 * evidence is an invoice the payer's claim names, or an invoice number found in the record's
 * reference, bank narration or notes. Weak evidence is the customer alone (their oldest open
 * invoices, filled in order) or an outstanding equal to the amount; amount alone never closes an
 * invoice. Each candidate explains its rules; the rules carry {@link #RULES_VERSION}.
 *
 * <p>A decision ({@link Permission#ALLOCATION_MANAGE}) is appended, never edited. Approving one
 * allocates through {@link AllocationService} in the same transaction; rejecting one changes no
 * balance and leaves the candidate visible, marked rejected with the reason.
 */
@Service
public class MatchingService {

    public static final String RULES_VERSION = "m10-rules-v1";
    public static final int REASON_MAX = 500;
    static final String RESOURCE = "matching_decision";

    /** The rules that propose an invoice, strongest first. */
    public enum MatchRule {
        CLAIM_HINT(MatchStrength.STRONG),
        INVOICE_REFERENCE(MatchStrength.STRONG),
        OLDEST_OPEN(MatchStrength.WEAK),
        AMOUNT_EQUAL(MatchStrength.WEAK);

        final MatchStrength strength;

        MatchRule(MatchStrength strength) {
            this.strength = strength;
        }
    }

    public enum DecisionAction {
        APPROVE, REJECT
    }

    /**
     * @param amount      paise to allocate when approving; the candidate's suggested amount when {@code null}
     * @param reason      required when rejecting
     * @param allocatedOn when approving; today when {@code null}
     */
    public record DecisionCommand(UUID invoiceId, DecisionAction decision, Long amount, String reason,
            LocalDate allocatedOn) {
    }

    @Schema(name = "MatchingCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    /** The latest decision on the candidate when it rejected it. */
    public record RejectionView(UUID decisionId, String reason, UUID decidedByMembershipId, Instant decidedAt) {
    }

    /**
     * An open invoice proposed for the money; amounts in paise.
     *
     * @param invoiceNumber   {@code null} for an opening balance
     * @param suggestedAmount what the rules suggest allocating; never more than the outstanding or the
     *                        record's unapplied amount
     * @param rejection       {@code null} unless the latest decision on it rejected it
     */
    public record CandidateView(
            UUID invoiceId,
            String invoiceNumber,
            String invoiceKind,
            LocalDate invoiceDate,
            LocalDate dueDate,
            long totalAmount,
            long outstandingAmount,
            long suggestedAmount,
            MatchStrength strength,
            List<MatchRule> rules,
            List<String> reasons,
            RejectionView rejection) {
    }

    /**
     * The candidates of a money record; amounts in paise. Empty unless {@code allocatable}.
     *
     * @param id the cash receipt, cheque or bank credit ({@code /v1/payments/{id}})
     */
    public record CandidatesView(
            UUID id,
            PaymentSource source,
            String number,
            UUID paymentId,
            CustomerView customer,
            long amount,
            long allocatedAmount,
            long unappliedAmount,
            boolean allocatable,
            String rulesVersion,
            List<CandidateView> candidates) {
    }

    /**
     * A reviewer's decision on a candidate.
     *
     * @param amount     paise allocated when approved
     * @param allocation the allocation the approval made (its current state)
     */
    public record DecisionView(
            UUID id,
            UUID recordId,
            UUID paymentId,
            UUID invoiceId,
            String invoiceNumber,
            MatchDecision decision,
            List<String> rules,
            MatchStrength strength,
            String rulesVersion,
            String reason,
            Long amount,
            AllocationDetailView allocation,
            UUID decidedByMembershipId,
            Instant decidedAt) {
    }

    /** A candidate as the rules build it, before rejections are marked. */
    record Candidate(OpenInvoiceRow invoice, int position, long suggestedAmount, List<MatchRule> rules,
            List<String> reasons) {

        MatchStrength strength() {
            return rules.getFirst().strength;
        }
    }

    private final MatchingRepository matching;
    private final PaymentFeedRepository feed;
    private final AllocationRepository allocations;
    private final AllocationService allocationService;
    private final AuditWriter audit;
    private final Clock clock;

    public MatchingService(MatchingRepository matching, PaymentFeedRepository feed, AllocationRepository allocations,
            AllocationService allocationService, AuditWriter audit, Clock clock) {
        this.matching = matching;
        this.feed = feed;
        this.allocations = allocations;
        this.allocationService = allocationService;
        this.audit = audit;
        this.clock = clock;
    }

    // --- M10.S01 candidates -----------------------------------------------------------------------

    @Transactional(readOnly = true)
    public CandidatesView candidates(BusinessAccess access, UUID recordId) {
        requireRead(access);
        UUID businessId = access.businessId();
        FeedRow row = feed.find(businessId, recordId).orElseThrow(PaymentFeedService::notFound);
        long unapplied = row.allocatable() ? row.amount() - row.allocated() : 0;
        List<CandidateView> views = List.of();
        if (row.allocatable()) {
            Map<UUID, DecisionRow> latest = matching.latestDecisions(businessId, row.paymentId());
            views = build(businessId, row, unapplied).stream()
                    .map(candidate -> view(candidate, latest.get(candidate.invoice().id())))
                    .toList();
        }
        return new CandidatesView(row.id(), row.source(), row.number(), row.paymentId(),
                row.customerId() == null ? null : new CustomerView(row.customerId(), row.customerName()),
                row.amount(), row.allocated(), unapplied, row.allocatable(), RULES_VERSION, views);
    }

    // --- M10.S04 decisions ------------------------------------------------------------------------

    /**
     * Records a decision on a current candidate of the money record; an approval allocates in the same
     * transaction. Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public DecisionView decide(BusinessAccess access, UUID recordId, DecisionCommand command) {
        access.require(Permission.ALLOCATION_MANAGE);
        if (command.invoiceId() == null) {
            throw AllocationService.invalid("invoiceId is required");
        }
        if (command.decision() == null) {
            throw AllocationService.invalid("decision is required: APPROVE or REJECT");
        }
        String reason = CashReceiptService.text("reason", command.reason(), REASON_MAX);
        boolean approve = command.decision() == DecisionAction.APPROVE;
        if (!approve && reason == null) {
            throw AllocationService.invalid("reason is required to reject a candidate");
        }
        if (!approve && (command.amount() != null || command.allocatedOn() != null)) {
            throw AllocationService.invalid("amount and allocatedOn apply only to an approval");
        }
        UUID businessId = access.businessId();
        // Locks the payment first: decisions on one record are serialized and see current candidates.
        SourceRow payment = allocationService.lockAllocatablePayment(businessId, recordId);
        FeedRow row = feed.find(businessId, recordId).orElseThrow(PaymentFeedService::notFound);
        Candidate candidate = build(businessId, row, payment.unapplied()).stream()
                .filter(found -> found.invoice().id().equals(command.invoiceId()))
                .findFirst()
                .orElseThrow(() -> AllocationService.invalid("invoiceId: the invoice is not a current candidate of "
                        + row.number() + "; read the candidates again"));

        UUID decisionId = UUID.randomUUID();
        UUID allocationId = null;
        Long amount = null;
        if (approve) {
            amount = command.amount() != null ? command.amount() : candidate.suggestedAmount();
            allocationId = allocationService.allocateLines(access, payment,
                    new AllocationCommand(List.of(new AllocationInput(command.invoiceId(), amount)),
                            command.allocatedOn(), reason),
                    AllocationSource.MATCHING).getFirst();
        }
        List<String> rules = candidate.rules().stream().map(Enum::name).toList();
        MatchDecision decision = approve ? MatchDecision.APPROVED : MatchDecision.REJECTED;
        matching.insertDecision(businessId, new NewDecision(decisionId, recordId, payment.id(), command.invoiceId(),
                decision, rules, candidate.strength(), RULES_VERSION, reason, amount, allocationId),
                access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("decision", new AuditChange(null, decision.name()));
        changes.put("recordId", new AuditChange(null, recordId));
        changes.put("paymentId", new AuditChange(null, payment.id()));
        changes.put("invoiceId", new AuditChange(null, command.invoiceId()));
        changes.put("rules", new AuditChange(null, rules));
        changes.put("strength", new AuditChange(null, candidate.strength().name()));
        changes.put("rulesVersion", new AuditChange(null, RULES_VERSION));
        if (reason != null) {
            changes.put("reason", new AuditChange(null, reason));
        }
        if (approve) {
            changes.put("amount", new AuditChange(null, amount));
            changes.put("allocationId", new AuditChange(null, allocationId));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(),
                approve ? "matching-decision.approve" : "matching-decision.reject", RESOURCE, decisionId, changes));
        return view(businessId, matching.findDecision(businessId, decisionId));
    }

    /** Every decision on the money record, oldest first. */
    @Transactional(readOnly = true)
    public List<DecisionView> decisions(BusinessAccess access, UUID recordId) {
        requireRead(access);
        UUID businessId = access.businessId();
        feed.find(businessId, recordId).orElseThrow(PaymentFeedService::notFound);
        return matching.decisions(businessId, recordId).stream().map(row -> view(businessId, row)).toList();
    }

    // --- rules ------------------------------------------------------------------------------------

    private List<Candidate> build(UUID businessId, FeedRow row, long unapplied) {
        if (unapplied <= 0 || row.customerId() == null) {
            return List.of();
        }
        List<OpenInvoiceRow> open = matching.openInvoices(businessId, row.customerId());
        List<HintRow> hints = row.claimId() == null ? List.of() : matching.claimHints(row.claimId());
        List<String> texts = matching.texts(businessId, row.source(), row.id(), row.claimId());
        return candidates(open, hints, row.claimNumber(), texts, unapplied);
    }

    /**
     * The rules, applied in order to the customer's open invoices (oldest first). Pure: the same
     * inputs give the same candidates.
     */
    static List<Candidate> candidates(List<OpenInvoiceRow> open, List<HintRow> hints, String claimNumber,
            List<String> texts, long unapplied) {
        Map<UUID, Integer> positions = new LinkedHashMap<>();
        for (int i = 0; i < open.size(); i++) {
            positions.put(open.get(i).id(), i);
        }
        Map<UUID, Builder> found = new LinkedHashMap<>();

        for (HintRow hint : hints) {
            Integer position = positions.get(hint.invoiceId());
            if (position == null) {
                continue;
            }
            OpenInvoiceRow invoice = open.get(position);
            long wanted = hint.amount() != null ? hint.amount() : invoice.outstanding();
            found.computeIfAbsent(invoice.id(), id -> new Builder(invoice, position))
                    .add(MatchRule.CLAIM_HINT, Math.min(Math.min(wanted, invoice.outstanding()), unapplied),
                            "Named by claim " + claimNumber
                                    + (hint.amount() != null ? " for " + hint.amount() + " paise" : ""));
        }

        String haystack = String.join("\n", texts).toUpperCase(Locale.ROOT);
        for (int i = 0; i < open.size(); i++) {
            OpenInvoiceRow invoice = open.get(i);
            if (invoice.number() == null || invoice.number().length() < 3 || haystack.isEmpty()) {
                continue;
            }
            Pattern exact = Pattern.compile("(?<![A-Z0-9])" + Pattern.quote(invoice.number().toUpperCase(Locale.ROOT))
                    + "(?![A-Z0-9])");
            if (exact.matcher(haystack).find()) {
                int position = i;
                found.computeIfAbsent(invoice.id(), id -> new Builder(invoice, position))
                        .add(MatchRule.INVOICE_REFERENCE, Math.min(invoice.outstanding(), unapplied),
                                "Invoice number " + invoice.number() + " appears in the reference or notes");
            }
        }

        long remaining = unapplied;
        for (int i = 0; i < open.size() && remaining > 0; i++) {
            OpenInvoiceRow invoice = open.get(i);
            long fill = Math.min(invoice.outstanding(), remaining);
            remaining -= fill;
            int position = i;
            found.computeIfAbsent(invoice.id(), id -> new Builder(invoice, position))
                    .add(MatchRule.OLDEST_OPEN, fill,
                            "One of the customer's oldest open invoices (customer match only, weak evidence)");
        }

        for (int i = 0; i < open.size(); i++) {
            OpenInvoiceRow invoice = open.get(i);
            if (invoice.outstanding() == unapplied) {
                int position = i;
                found.computeIfAbsent(invoice.id(), id -> new Builder(invoice, position))
                        .add(MatchRule.AMOUNT_EQUAL, unapplied,
                                "Outstanding equals the unapplied amount (amount alone is not enough to settle it)");
            }
        }

        List<Candidate> strong = new ArrayList<>();
        List<Candidate> weak = new ArrayList<>();
        for (Builder builder : found.values()) {
            Candidate candidate = builder.build();
            (candidate.strength() == MatchStrength.STRONG ? strong : weak).add(candidate);
        }
        weak.sort(Comparator.comparingInt(Candidate::position));
        List<Candidate> all = new ArrayList<>(strong);
        all.addAll(weak);
        return all;
    }

    /** Collects the rules that proposed one invoice; the strongest rule's suggestion wins. */
    private static final class Builder {

        private final OpenInvoiceRow invoice;
        private final int position;
        private final List<MatchRule> rules = new ArrayList<>();
        private final List<String> reasons = new ArrayList<>();
        private long suggested;

        Builder(OpenInvoiceRow invoice, int position) {
            this.invoice = invoice;
            this.position = position;
        }

        void add(MatchRule rule, long amount, String reason) {
            if (rules.contains(rule)) {
                return;
            }
            if (rules.isEmpty() || rule.ordinal() < rules.getFirst().ordinal()) {
                suggested = amount;
            }
            rules.add(rule);
            rules.sort(Comparator.naturalOrder());
            reasons.add(reason);
        }

        Candidate build() {
            return new Candidate(invoice, position, suggested, List.copyOf(rules), List.copyOf(reasons));
        }
    }

    // --- helpers ----------------------------------------------------------------------------------

    private static void requireRead(BusinessAccess access) {
        if (!access.has(Permission.PAYMENT_READ)) {
            access.require(Permission.ALLOCATION_MANAGE);
        }
    }

    private static CandidateView view(Candidate candidate, DecisionRow latest) {
        OpenInvoiceRow invoice = candidate.invoice();
        RejectionView rejection = latest == null || latest.decision() != MatchDecision.REJECTED ? null
                : new RejectionView(latest.id(), latest.reason(), latest.decidedByMembershipId(), latest.createdAt());
        return new CandidateView(invoice.id(), invoice.number(), invoice.kind(), invoice.invoiceDate(),
                invoice.dueDate(), invoice.totalAmount(), invoice.outstanding(), candidate.suggestedAmount(),
                candidate.strength(), candidate.rules(), candidate.reasons(), rejection);
    }

    private DecisionView view(UUID businessId, DecisionRow row) {
        AllocationDetailView allocation = row.allocationId() == null ? null
                : allocations.find(businessId, row.allocationId()).map(AllocationService::view).orElse(null);
        return new DecisionView(row.id(), row.recordId(), row.paymentId(), row.invoiceId(), row.invoiceNumber(),
                row.decision(), row.ruleIds(), row.strength(), row.rulesVersion(), row.reason(), row.amount(),
                allocation, row.decidedByMembershipId(), row.createdAt());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
