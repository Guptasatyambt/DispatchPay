package org.myorg.dispatchpay.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.myorg.dispatchpay.payment.PaymentRepository.AllocationSource;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationStatus;
import org.myorg.dispatchpay.payment.PaymentRepository.Position;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * M10: allocations of payments and of credit notes on account, read across both, and the open items
 * (advances) that still have something unapplied.
 */
@Repository
class AllocationRepository {

    /** What an allocation applies: a settled payment or an approved credit note on account. */
    enum FromType {
        PAYMENT, CREDIT_NOTE
    }

    /**
     * A payment or credit note on account, as an allocation source; amounts in paise.
     *
     * @param recordId the cash receipt, cheque or bank credit id of a payment ({@code /v1/payments/{id}});
     *                 the credit note's own id
     * @param status   a payment's {@code SETTLED}/{@code REVERSED}, a credit note's approval status
     * @param invoiceId a credit note's invoice; {@code null} when on account (always for payments)
     */
    record SourceRow(FromType type, UUID id, UUID recordId, String number, PaymentKind kind, UUID customerId,
            String customerName, long amount, long allocated, LocalDate date, String status, UUID invoiceId,
            Instant createdAt) {

        long unapplied() {
            return amount - allocated;
        }
    }

    record DetailRow(
            UUID id,
            FromType type,
            UUID paymentId,
            UUID creditNoteId,
            UUID recordId,
            String number,
            PaymentKind kind,
            UUID invoiceId,
            String invoiceNumber,
            UUID customerId,
            String customerName,
            long amount,
            AllocationStatus status,
            AllocationSource source,
            LocalDate allocatedOn,
            String note,
            UUID decisionId,
            UUID createdByMembershipId,
            Instant createdAt,
            UUID reversedByMembershipId,
            Instant reversedAt,
            LocalDate reversedOn,
            String reversalReason) {
    }

    /** Filters of {@link #search}; {@code null} fields do not filter. */
    record AllocationFilter(UUID recordId, UUID invoiceId, UUID customerId, AllocationStatus status) {
    }

    /** The money record a payment came from, as the payments feed identifies it. */
    private static final String RECORD_ID = """
            CASE p.kind WHEN 'CHEQUE' THEN (SELECT k.cheque_id FROM cheque_clearance k WHERE k.payment_id = p.id)
                        WHEN 'BANK_CREDIT' THEN p.bank_credit_id
                        ELSE p.id END""";

    private static final String PAYMENT_SOURCE = """
            SELECT 'PAYMENT' AS type, p.id, %s AS record_id, p.number, p.kind, p.customer_id, c.name AS customer_name,
                   p.amount, p.received_on AS date, p.status, NULL::uuid AS invoice_id, p.created_at,
                   COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                             WHERE l.payment_id = p.id AND l.status = 'ACTIVE'), 0) AS allocated
            FROM payment p
            JOIN customer c ON c.business_id = p.business_id AND c.id = p.customer_id
            WHERE p.business_id = :businessId
            """.formatted(RECORD_ID);

    private static final String CREDIT_NOTE_SOURCE = """
            SELECT 'CREDIT_NOTE' AS type, n.id, n.id AS record_id, n.number, NULL AS kind, n.customer_id,
                   c.name AS customer_name, n.amount, n.note_date AS date, n.status, n.invoice_id, n.created_at,
                   COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                             WHERE l.credit_note_id = n.id AND l.status = 'ACTIVE'), 0) AS allocated
            FROM credit_note n
            JOIN customer c ON c.business_id = n.business_id AND c.id = n.customer_id
            WHERE n.business_id = :businessId
            """;

    private static final String DETAIL = """
            SELECT l.id, l.payment_id, l.credit_note_id,
                   CASE WHEN l.payment_id IS NULL THEN 'CREDIT_NOTE' ELSE 'PAYMENT' END AS type,
                   CASE WHEN l.payment_id IS NULL THEN l.credit_note_id ELSE %s END AS record_id,
                   COALESCE(p.number, n.number) AS number, p.kind, l.invoice_id, i.number AS invoice_number,
                   l.customer_id, c.name AS customer_name, l.amount, l.status, l.source, l.allocated_on, l.note,
                   (SELECT d.id FROM matching_decision d WHERE d.allocation_id = l.id) AS decision_id,
                   l.created_by_membership_id, l.created_at, l.reversed_by_membership_id, l.reversed_at,
                   l.reversed_on, l.reversal_reason
            FROM receivable_allocation l
            JOIN invoice i ON i.business_id = l.business_id AND i.id = l.invoice_id
            JOIN customer c ON c.business_id = l.business_id AND c.id = l.customer_id
            LEFT JOIN payment p ON p.id = l.payment_id
            LEFT JOIN credit_note n ON n.id = l.credit_note_id
            WHERE l.business_id = :businessId
            """.formatted(RECORD_ID);

    private final JdbcClient jdbc;

    AllocationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- sources ----------------------------------------------------------------------------------

    /** Locks the payment until the transaction ends and reads it with its active allocations. */
    Optional<SourceRow> lockPayment(UUID businessId, UUID paymentId) {
        boolean found = jdbc.sql("SELECT id FROM payment WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", paymentId)
                .query(UUID.class)
                .optional()
                .isPresent();
        if (!found) {
            return Optional.empty();
        }
        return jdbc.sql(PAYMENT_SOURCE + " AND p.id = :id")
                .param("businessId", businessId)
                .param("id", paymentId)
                .query(AllocationRepository::mapSource)
                .optional();
    }

    Optional<SourceRow> findCreditNote(UUID businessId, UUID id) {
        return jdbc.sql(CREDIT_NOTE_SOURCE + " AND n.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(AllocationRepository::mapSource)
                .optional();
    }

    /** Locks the credit note until the transaction ends and reads it with its active allocations. */
    Optional<SourceRow> lockCreditNote(UUID businessId, UUID id) {
        boolean found = jdbc.sql("SELECT id FROM credit_note WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", id)
                .query(UUID.class)
                .optional()
                .isPresent();
        return found ? findCreditNote(businessId, id) : Optional.empty();
    }

    /**
     * Settled payments and approved credit notes on account with something unapplied, newest first.
     *
     * @param type {@code null} for both
     */
    List<SourceRow> advances(UUID businessId, UUID customerId, FromType type, Position after, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM (");
        if (type != FromType.CREDIT_NOTE) {
            sql.append(PAYMENT_SOURCE).append(" AND p.status = 'SETTLED'");
        }
        if (type == null) {
            sql.append(" UNION ALL ");
        }
        if (type != FromType.PAYMENT) {
            sql.append(CREDIT_NOTE_SOURCE).append(" AND n.status = 'APPROVED' AND n.invoice_id IS NULL");
        }
        sql.append(") a WHERE a.amount > a.allocated");
        if (customerId != null) {
            sql.append(" AND a.customer_id = :customerId");
        }
        if (after != null) {
            sql.append(" AND (a.created_at, a.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY a.created_at DESC, a.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (customerId != null) {
            spec = spec.param("customerId", customerId);
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(AllocationRepository::mapSource).list();
    }

    // --- allocations ------------------------------------------------------------------------------

    Optional<DetailRow> find(UUID businessId, UUID id) {
        return jdbc.sql(DETAIL + " AND l.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(AllocationRepository::mapDetail)
                .optional();
    }

    List<DetailRow> findAll(UUID businessId, List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.sql(DETAIL + " AND l.id IN (:ids) ORDER BY l.created_at, l.id")
                .param("businessId", businessId)
                .param("ids", ids)
                .query(AllocationRepository::mapDetail)
                .list();
    }

    List<DetailRow> search(UUID businessId, AllocationFilter filter, Position after, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM (").append(DETAIL).append(") x WHERE TRUE");
        if (filter.recordId() != null) {
            sql.append(" AND x.record_id = :recordId");
        }
        if (filter.invoiceId() != null) {
            sql.append(" AND x.invoice_id = :invoiceId");
        }
        if (filter.customerId() != null) {
            sql.append(" AND x.customer_id = :customerId");
        }
        if (filter.status() != null) {
            sql.append(" AND x.status = :status");
        }
        if (after != null) {
            sql.append(" AND (x.created_at, x.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY x.created_at DESC, x.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (filter.recordId() != null) {
            spec = spec.param("recordId", filter.recordId());
        }
        if (filter.invoiceId() != null) {
            spec = spec.param("invoiceId", filter.invoiceId());
        }
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.status() != null) {
            spec = spec.param("status", filter.status().name());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(AllocationRepository::mapDetail).list();
    }

    /**
     * Reverses the allocation if it is still active; {@code false} when it was already reversed (by
     * a concurrent request too: the row lock makes the second update see it reversed).
     */
    boolean reverse(UUID businessId, UUID id, String reason, LocalDate reversedOn, UUID membershipId, Instant now) {
        return jdbc.sql("""
                        UPDATE receivable_allocation
                        SET status = 'REVERSED', reversed_by_membership_id = :membershipId, reversed_at = :now,
                            reversed_on = :reversedOn, reversal_reason = :reason, version = version + 1
                        WHERE business_id = :businessId AND id = :id AND status = 'ACTIVE'
                        """)
                .param("businessId", businessId)
                .param("id", id)
                .param("reason", reason)
                .param("reversedOn", reversedOn)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update() == 1;
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static SourceRow mapSource(ResultSet rs, int rowNum) throws SQLException {
        String kind = rs.getString("kind");
        return new SourceRow(
                FromType.valueOf(rs.getString("type")),
                rs.getObject("id", UUID.class),
                rs.getObject("record_id", UUID.class),
                rs.getString("number"),
                kind == null ? null : PaymentKind.valueOf(kind),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getLong("amount"),
                rs.getLong("allocated"),
                rs.getObject("date", LocalDate.class),
                rs.getString("status"),
                rs.getObject("invoice_id", UUID.class),
                instant(rs, "created_at"));
    }

    private static DetailRow mapDetail(ResultSet rs, int rowNum) throws SQLException {
        String kind = rs.getString("kind");
        return new DetailRow(
                rs.getObject("id", UUID.class),
                FromType.valueOf(rs.getString("type")),
                rs.getObject("payment_id", UUID.class),
                rs.getObject("credit_note_id", UUID.class),
                rs.getObject("record_id", UUID.class),
                rs.getString("number"),
                kind == null ? null : PaymentKind.valueOf(kind),
                rs.getObject("invoice_id", UUID.class),
                rs.getString("invoice_number"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getLong("amount"),
                AllocationStatus.valueOf(rs.getString("status")),
                AllocationSource.valueOf(rs.getString("source")),
                rs.getObject("allocated_on", LocalDate.class),
                rs.getString("note"),
                rs.getObject("decision_id", UUID.class),
                rs.getObject("created_by_membership_id", UUID.class),
                instant(rs, "created_at"),
                rs.getObject("reversed_by_membership_id", UUID.class),
                instant(rs, "reversed_at"),
                rs.getObject("reversed_on", LocalDate.class),
                rs.getString("reversal_reason"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
