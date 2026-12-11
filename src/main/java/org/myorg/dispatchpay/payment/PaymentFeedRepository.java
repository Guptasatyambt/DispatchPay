package org.myorg.dispatchpay.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * One feed over every money record: cash receipts, cheques and bank credits, each with its
 * evidence, capture and settlement status worked out from its own table, and the active allocations
 * of the payment it currently settles.
 */
@Repository
class PaymentFeedRepository {

    record FeedRow(
            PaymentSource source,
            UUID id,
            String number,
            UUID customerId,
            String customerName,
            long amount,
            LocalDate date,
            String reference,
            UUID claimId,
            String claimNumber,
            UUID recordedByMembershipId,
            String rawStatus,
            UUID paymentId,
            EvidenceStatus evidence,
            CaptureStatus capture,
            SettlementStatus settlement,
            long allocated,
            boolean allocatable,
            UUID counterpartId,
            Instant createdAt) {
    }

    /**
     * Filters of {@link #search}; {@code null} fields do not filter.
     *
     * @param recordedBy only records this member recorded, of {@code recordedSources}
     */
    record FeedFilter(PaymentSource source, UUID customerId, SettlementStatus settlement, Boolean allocatable,
            UUID recordedBy, Set<PaymentSource> recordedSources) {
    }

    /*
     * A cheque returned after clearing has its last presentation's payment reversed; one returned
     * before clearing settled nothing. A LINKED credit is the bank's record of a cheque's clearance:
     * it is settled, but its money is the cheque's, so only the cheque item is allocatable.
     */
    private static final String FEED = """
            WITH feed AS (
                SELECT 'CASH_RECEIPT' AS source, p.id, p.number, p.customer_id, p.amount, p.received_on AS money_date,
                       NULL AS reference, p.claim_id, p.received_by_membership_id AS recorded_by,
                       p.status AS raw_status,
                       CASE WHEN p.status = 'SETTLED' THEN p.id END AS payment_id,
                       'VERIFIED' AS evidence, 'RECEIVED' AS capture,
                       CASE WHEN p.status = 'SETTLED' THEN 'SETTLED' ELSE 'REVERSED' END AS settlement,
                       NULL::uuid AS counterpart_id, p.created_at
                FROM payment p
                WHERE p.business_id = :businessId AND p.kind = 'CASH'
                UNION ALL
                SELECT 'CHEQUE', q.id, q.number, q.customer_id, q.amount, q.received_on, q.cheque_number, q.claim_id,
                       q.received_by_membership_id, q.status, q.payment_id,
                       CASE WHEN q.status = 'CLEARED' THEN 'VERIFIED'
                            WHEN q.claim_id IS NOT NULL THEN 'CLAIMED' ELSE 'NONE' END,
                       CASE WHEN q.status = 'PENDING' THEN 'PENDING_CLEARANCE' ELSE q.status END,
                       CASE WHEN q.status = 'CLEARED' THEN 'SETTLED'
                            WHEN q.status = 'RETURNED' AND EXISTS (
                                SELECT 1 FROM cheque_return r
                                WHERE r.cheque_id = q.id AND r.presentation = q.presentation
                                  AND r.payment_id IS NOT NULL) THEN 'REVERSED'
                            ELSE 'UNSETTLED' END,
                       (SELECT k.id FROM bank_credit k WHERE k.payment_id = q.payment_id AND k.status = 'LINKED'),
                       q.created_at
                FROM cheque_receipt q
                WHERE q.business_id = :businessId
                UNION ALL
                SELECT 'BANK_CREDIT', k.id, k.number, pp.customer_id, k.amount, k.txn_date, k.reference, pp.claim_id,
                       NULL, k.status, k.payment_id,
                       CASE WHEN k.status = 'DUPLICATE' THEN 'NONE' ELSE 'VERIFIED' END,
                       'CLEARED',
                       CASE WHEN k.status IN ('ASSIGNED', 'LINKED') THEN 'SETTLED' ELSE 'UNSETTLED' END,
                       (SELECT c.cheque_id FROM cheque_clearance c
                        WHERE c.payment_id = k.payment_id AND k.status = 'LINKED'),
                       k.created_at
                FROM bank_credit k
                LEFT JOIN payment pp ON pp.id = k.payment_id
                WHERE k.business_id = :businessId
            ), measured AS (
                SELECT f.*,
                       COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                 WHERE l.payment_id = f.payment_id AND l.status = 'ACTIVE'), 0) AS allocated
                FROM feed f
            )
            SELECT m.*, c.name AS customer_name, pc.number AS claim_number,
                   (m.evidence = 'VERIFIED' AND m.settlement = 'SETTLED' AND m.amount > m.allocated
                    AND NOT (m.source = 'BANK_CREDIT' AND m.raw_status = 'LINKED')) AS allocatable
            FROM measured m
            LEFT JOIN customer c ON c.business_id = :businessId AND c.id = m.customer_id
            LEFT JOIN payment_claim pc ON pc.id = m.claim_id
            WHERE TRUE
            """;

    private final JdbcClient jdbc;

    PaymentFeedRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<FeedRow> find(UUID businessId, UUID id) {
        return jdbc.sql(FEED + " AND m.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(PaymentFeedRepository::map)
                .optional();
    }

    List<FeedRow> search(UUID businessId, FeedFilter filter, PaymentRepository.Position after, int limit) {
        StringBuilder sql = new StringBuilder(FEED);
        if (filter.source() != null) {
            sql.append(" AND m.source = :source");
        }
        if (filter.customerId() != null) {
            sql.append(" AND m.customer_id = :customerId");
        }
        if (filter.settlement() != null) {
            sql.append(" AND m.settlement = :settlement");
        }
        if (filter.allocatable() != null) {
            sql.append(" AND (m.evidence = 'VERIFIED' AND m.settlement = 'SETTLED' AND m.amount > m.allocated"
                    + " AND NOT (m.source = 'BANK_CREDIT' AND m.raw_status = 'LINKED')) = :allocatable");
        }
        if (filter.recordedBy() != null) {
            sql.append(" AND m.recorded_by = :recordedBy AND m.source IN (:recordedSources)");
        }
        if (after != null) {
            sql.append(" AND (m.created_at, m.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY m.created_at DESC, m.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (filter.source() != null) {
            spec = spec.param("source", filter.source().name());
        }
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.settlement() != null) {
            spec = spec.param("settlement", filter.settlement().name());
        }
        if (filter.allocatable() != null) {
            spec = spec.param("allocatable", filter.allocatable());
        }
        if (filter.recordedBy() != null) {
            spec = spec.param("recordedBy", filter.recordedBy())
                    .param("recordedSources", filter.recordedSources().stream().map(Enum::name).toList());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(PaymentFeedRepository::map).list();
    }

    /** Every payment the record settled, reversed ones too, oldest first. */
    List<BankRepository.CreditPaymentRow> settlements(UUID businessId, PaymentSource source, UUID id) {
        String where = switch (source) {
            case CASH_RECEIPT -> "p.id = :id";
            case CHEQUE -> "p.id IN (SELECT payment_id FROM cheque_clearance WHERE cheque_id = :id)";
            case BANK_CREDIT -> "p.bank_credit_id = :id";
        };
        return jdbc.sql("""
                        SELECT p.id, p.number, p.kind, p.status, p.customer_id, p.received_on, p.created_at,
                               COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                         WHERE l.payment_id = p.id AND l.status = 'ACTIVE'), 0) AS allocated
                        FROM payment p
                        WHERE p.business_id = :businessId AND\s""" + where + " ORDER BY p.created_at, p.id")
                .param("businessId", businessId)
                .param("id", id)
                .query((rs, rowNum) -> new BankRepository.CreditPaymentRow(id, rs.getObject("id", UUID.class),
                        rs.getString("number"), PaymentKind.valueOf(rs.getString("kind")),
                        PaymentStatus.valueOf(rs.getString("status")), rs.getObject("customer_id", UUID.class),
                        rs.getObject("received_on", LocalDate.class), rs.getLong("allocated"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    private static FeedRow map(ResultSet rs, int rowNum) throws SQLException {
        return new FeedRow(
                PaymentSource.valueOf(rs.getString("source")),
                rs.getObject("id", UUID.class),
                rs.getString("number"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getLong("amount"),
                rs.getObject("money_date", LocalDate.class),
                rs.getString("reference"),
                rs.getObject("claim_id", UUID.class),
                rs.getString("claim_number"),
                rs.getObject("recorded_by", UUID.class),
                rs.getString("raw_status"),
                rs.getObject("payment_id", UUID.class),
                EvidenceStatus.valueOf(rs.getString("evidence")),
                CaptureStatus.valueOf(rs.getString("capture")),
                SettlementStatus.valueOf(rs.getString("settlement")),
                rs.getLong("allocated"),
                rs.getBoolean("allocatable"),
                rs.getObject("counterpart_id", UUID.class),
                rs.getTimestamp("created_at").toInstant());
    }
}
