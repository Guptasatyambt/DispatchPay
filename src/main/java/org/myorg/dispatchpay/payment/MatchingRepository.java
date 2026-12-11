package org.myorg.dispatchpay.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** M10.S01/S04: what matching rules read (open invoices, claim hints, texts) and the decisions made. */
@Repository
class MatchingRepository {

    /** An open invoice of the customer; amounts in paise. {@code number} is {@code null} for an opening balance. */
    record OpenInvoiceRow(UUID id, String number, String kind, LocalDate invoiceDate, LocalDate dueDate,
            long totalAmount, long outstanding) {
    }

    /** @param amount paise the payer meant for the invoice, when they said */
    record HintRow(UUID invoiceId, Long amount) {
    }

    record DecisionRow(UUID id, UUID recordId, UUID paymentId, UUID invoiceId, String invoiceNumber,
            MatchDecision decision, List<String> ruleIds, MatchStrength strength, String rulesVersion, String reason,
            Long amount, UUID allocationId, UUID decidedByMembershipId, Instant createdAt) {
    }

    record NewDecision(UUID id, UUID recordId, UUID paymentId, UUID invoiceId, MatchDecision decision,
            List<String> ruleIds, MatchStrength strength, String rulesVersion, String reason, Long amount,
            UUID allocationId) {
    }

    enum MatchDecision {
        APPROVED, REJECTED
    }

    enum MatchStrength {
        STRONG, WEAK
    }

    /** At most this many open invoices are considered, oldest first. */
    static final int OPEN_INVOICES_MAX = 500;

    private static final String DECISION_SELECT = """
            SELECT d.id, d.record_id, d.payment_id, d.invoice_id, i.number AS invoice_number, d.decision, d.rule_ids,
                   d.strength, d.rules_version, d.reason, d.amount, d.allocation_id, d.decided_by_membership_id,
                   d.created_at
            FROM matching_decision d
            JOIN invoice i ON i.business_id = d.business_id AND i.id = d.invoice_id
            WHERE d.business_id = :businessId
            """;

    private final JdbcClient jdbc;

    MatchingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The customer's invoices with something outstanding, oldest first. */
    List<OpenInvoiceRow> openInvoices(UUID businessId, UUID customerId) {
        return jdbc.sql("""
                        SELECT * FROM (
                            SELECT i.id, i.number, i.kind, i.invoice_date, i.due_date, i.total_amount, i.created_at,
                                   i.total_amount
                                   - COALESCE((SELECT sum(n.amount) FROM credit_note n
                                               WHERE n.invoice_id = i.id AND n.status = 'APPROVED'), 0)
                                   - COALESCE((SELECT sum(a.amount) FROM receivable_adjustment a
                                               WHERE a.invoice_id = i.id AND a.status = 'APPROVED'), 0)
                                   - COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                               WHERE l.invoice_id = i.id AND l.status = 'ACTIVE'), 0) AS outstanding
                            FROM invoice i
                            WHERE i.business_id = :businessId AND i.customer_id = :customerId
                        ) x
                        WHERE x.outstanding > 0
                        ORDER BY x.invoice_date, x.created_at, x.id
                        LIMIT :limit
                        """)
                .param("businessId", businessId)
                .param("customerId", customerId)
                .param("limit", OPEN_INVOICES_MAX)
                .query((rs, rowNum) -> new OpenInvoiceRow(rs.getObject("id", UUID.class), rs.getString("number"),
                        rs.getString("kind"), rs.getObject("invoice_date", LocalDate.class),
                        rs.getObject("due_date", LocalDate.class), rs.getLong("total_amount"),
                        rs.getLong("outstanding")))
                .list();
    }

    /** The invoices the claim says it pays, in the claim's order. */
    List<HintRow> claimHints(UUID claimId) {
        return jdbc.sql("SELECT invoice_id, amount FROM payment_claim_invoice WHERE claim_id = :claimId ORDER BY position")
                .param("claimId", claimId)
                .query((rs, rowNum) -> new HintRow(rs.getObject("invoice_id", UUID.class),
                        (Long) rs.getObject("amount", Long.class)))
                .list();
    }

    /**
     * The free texts the payer or the bank wrote about the money: the record's note, reference and bank
     * narration, and its claim's reference and note.
     */
    List<String> texts(UUID businessId, PaymentSource source, UUID recordId, UUID claimId) {
        List<String> texts = new ArrayList<>();
        String sql = switch (source) {
            case CASH_RECEIPT -> "SELECT note AS a, NULL AS b FROM payment WHERE business_id = :businessId AND id = :id";
            case CHEQUE -> "SELECT note AS a, NULL AS b FROM cheque_receipt WHERE business_id = :businessId AND id = :id";
            case BANK_CREDIT -> "SELECT reference AS a, description AS b FROM bank_credit"
                    + " WHERE business_id = :businessId AND id = :id";
        };
        jdbc.sql(sql).param("businessId", businessId).param("id", recordId)
                .query((rs, rowNum) -> Arrays.asList(rs.getString("a"), rs.getString("b")))
                .optional()
                .ifPresent(texts::addAll);
        if (claimId != null) {
            jdbc.sql("SELECT reference AS a, note AS b FROM payment_claim WHERE business_id = :businessId AND id = :id")
                    .param("businessId", businessId).param("id", claimId)
                    .query((rs, rowNum) -> Arrays.asList(rs.getString("a"), rs.getString("b")))
                    .optional()
                    .ifPresent(texts::addAll);
        }
        return texts.stream().filter(Objects::nonNull).toList();
    }

    /** The latest decision on each invoice for the payment, by invoice. */
    Map<UUID, DecisionRow> latestDecisions(UUID businessId, UUID paymentId) {
        return jdbc.sql("""
                        SELECT DISTINCT ON (x.invoice_id) x.* FROM (""" + DECISION_SELECT + """
                         AND d.payment_id = :paymentId) x
                        ORDER BY x.invoice_id, x.created_at DESC, x.id DESC
                        """)
                .param("businessId", businessId)
                .param("paymentId", paymentId)
                .query(MatchingRepository::mapDecision)
                .list().stream()
                .collect(Collectors.toMap(DecisionRow::invoiceId, row -> row));
    }

    /** Every decision on the money record, oldest first. */
    List<DecisionRow> decisions(UUID businessId, UUID recordId) {
        return jdbc.sql(DECISION_SELECT + " AND d.record_id = :recordId ORDER BY d.created_at, d.id")
                .param("businessId", businessId)
                .param("recordId", recordId)
                .query(MatchingRepository::mapDecision)
                .list();
    }

    DecisionRow findDecision(UUID businessId, UUID id) {
        return jdbc.sql(DECISION_SELECT + " AND d.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(MatchingRepository::mapDecision)
                .single();
    }

    void insertDecision(UUID businessId, NewDecision decision, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO matching_decision (id, business_id, record_id, payment_id, invoice_id, decision,
                                                       rule_ids, strength, rules_version, reason, amount,
                                                       allocation_id, decided_by_membership_id, created_at)
                        VALUES (:id, :businessId, :recordId, :paymentId, :invoiceId, :decision, :ruleIds, :strength,
                                :rulesVersion, :reason, :amount, :allocationId, :membershipId, :now)
                        """)
                .param("id", decision.id())
                .param("businessId", businessId)
                .param("recordId", decision.recordId())
                .param("paymentId", decision.paymentId())
                .param("invoiceId", decision.invoiceId())
                .param("decision", decision.decision().name())
                .param("ruleIds", String.join(",", decision.ruleIds()))
                .param("strength", decision.strength().name())
                .param("rulesVersion", decision.rulesVersion())
                .param("reason", decision.reason())
                .param("amount", decision.amount())
                .param("allocationId", decision.allocationId())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    private static DecisionRow mapDecision(ResultSet rs, int rowNum) throws SQLException {
        return new DecisionRow(
                rs.getObject("id", UUID.class),
                rs.getObject("record_id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getObject("invoice_id", UUID.class),
                rs.getString("invoice_number"),
                MatchDecision.valueOf(rs.getString("decision")),
                List.of(rs.getString("rule_ids").split(",")),
                MatchStrength.valueOf(rs.getString("strength")),
                rs.getString("rules_version"),
                rs.getString("reason"),
                (Long) rs.getObject("amount", Long.class),
                rs.getObject("allocation_id", UUID.class),
                rs.getObject("decided_by_membership_id", UUID.class),
                rs.getTimestamp("created_at").toInstant());
    }
}
