package org.myorg.dispatchpay.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Payments (money that arrived), their reversals, and their allocations to invoices. */
@Repository
class PaymentRepository {

    /** Amounts in paise; {@code allocated} is the sum of the active allocations. */
    record PaymentRow(
            UUID id,
            String number,
            PaymentKind kind,
            UUID customerId,
            String customerName,
            long amount,
            long allocated,
            LocalDate receivedOn,
            UUID receivedByMembershipId,
            UUID claimId,
            String claimNumber,
            String note,
            PaymentStatus status,
            Instant createdAt,
            long version) {
    }

    /** @param bankReference the bank credit's reference; for a cleared cheque */
    record NewPayment(UUID id, String number, PaymentKind kind, UUID customerId, long amount, LocalDate receivedOn,
            UUID receivedByMembershipId, UUID claimId, String note, String bankReference) {
    }

    /** @param invoiceNumber {@code null} for an opening balance */
    record AllocationRow(UUID id, UUID paymentId, UUID invoiceId, String invoiceNumber, long amount,
            AllocationStatus status, LocalDate allocatedOn, UUID createdByMembershipId, Instant createdAt,
            Instant reversedAt) {
    }

    /** How an allocation was made. */
    enum AllocationSource {
        /** With the receipt: cash receipt, cheque clearance or bank credit assignment. */
        RECEIPT,
        MANUAL,
        /** By approving a matching candidate. */
        MATCHING
    }

    /** One allocation to write; exactly one of {@code paymentId} and {@code creditNoteId} is set. */
    record NewAllocation(UUID id, UUID paymentId, UUID creditNoteId, UUID invoiceId, UUID customerId, long amount,
            AllocationSource source, LocalDate allocatedOn, String note) {
    }

    record ReversalRow(UUID id, UUID paymentId, String reason, LocalDate reversedOn, UUID reversedByMembershipId,
            Instant createdAt) {
    }

    /** Filters of {@link #search}; {@code null} fields do not filter. */
    record PaymentFilter(PaymentKind kind, UUID customerId, PaymentStatus status, UUID receivedByMembershipId,
            UUID invoiceId) {
    }

    record Position(Instant createdAt, UUID id) {
    }

    enum AllocationStatus {
        ACTIVE, REVERSED
    }

    private static final String SELECT = """
            SELECT p.id, p.number, p.kind, p.customer_id, c.name AS customer_name, p.amount, p.received_on,
                   p.received_by_membership_id, p.claim_id, pc.number AS claim_number, p.note, p.status,
                   p.created_at, p.version,
                   COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                             WHERE l.payment_id = p.id AND l.status = 'ACTIVE'), 0) AS allocated
            FROM payment p
            JOIN customer c ON c.business_id = p.business_id AND c.id = p.customer_id
            LEFT JOIN payment_claim pc ON pc.id = p.claim_id
            WHERE p.business_id = :businessId
            """;

    private final JdbcClient jdbc;

    PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- payments ---------------------------------------------------------------------------------

    /** Throws {@code DuplicateKeyException} when the bank reference already settled a payment. */
    void insert(UUID businessId, NewPayment payment, Instant now) {
        jdbc.sql("""
                        INSERT INTO payment (id, business_id, number, kind, customer_id, amount, received_on,
                                             received_by_membership_id, claim_id, note, bank_reference, status,
                                             created_at, updated_at)
                        VALUES (:id, :businessId, :number, :kind, :customerId, :amount, :receivedOn, :receivedBy,
                                :claimId, :note, :bankReference, 'SETTLED', :now, :now)
                        """)
                .param("id", payment.id())
                .param("businessId", businessId)
                .param("number", payment.number())
                .param("kind", payment.kind().name())
                .param("customerId", payment.customerId())
                .param("amount", payment.amount())
                .param("receivedOn", payment.receivedOn())
                .param("receivedBy", payment.receivedByMembershipId())
                .param("claimId", payment.claimId())
                .param("note", payment.note())
                .param("bankReference", payment.bankReference())
                .param("now", Timestamp.from(now))
                .update();
    }

    /** The number of the payment the bank reference settled, if any (compared ignoring case). */
    Optional<String> settledBy(UUID businessId, String bankReference) {
        return jdbc.sql("""
                        SELECT number FROM payment
                        WHERE business_id = :businessId AND upper(bank_reference) = upper(:reference)
                        """)
                .param("businessId", businessId)
                .param("reference", bankReference)
                .query(String.class)
                .optional();
    }

    Optional<PaymentRow> find(UUID businessId, PaymentKind kind, UUID id) {
        return jdbc.sql(SELECT + " AND p.kind = :kind AND p.id = :id")
                .param("businessId", businessId)
                .param("kind", kind.name())
                .param("id", id)
                .query(PaymentRepository::map)
                .optional();
    }

    /** Locks the payment until the transaction ends. */
    Optional<PaymentRow> lock(UUID businessId, PaymentKind kind, UUID id) {
        boolean found = jdbc.sql("""
                        SELECT id FROM payment WHERE business_id = :businessId AND kind = :kind AND id = :id
                        FOR UPDATE
                        """)
                .param("businessId", businessId)
                .param("kind", kind.name())
                .param("id", id)
                .query(UUID.class)
                .optional()
                .isPresent();
        return found ? find(businessId, kind, id) : Optional.empty();
    }

    List<PaymentRow> search(UUID businessId, PaymentFilter filter, Position after, int limit) {
        StringBuilder sql = new StringBuilder(SELECT);
        if (filter.kind() != null) {
            sql.append(" AND p.kind = :kind");
        }
        if (filter.customerId() != null) {
            sql.append(" AND p.customer_id = :customerId");
        }
        if (filter.status() != null) {
            sql.append(" AND p.status = :status");
        }
        if (filter.receivedByMembershipId() != null) {
            sql.append(" AND p.received_by_membership_id = :receivedBy");
        }
        if (filter.invoiceId() != null) {
            sql.append(" AND p.id IN (SELECT payment_id FROM receivable_allocation WHERE invoice_id = :invoiceId)");
        }
        if (after != null) {
            sql.append(" AND (p.created_at, p.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY p.created_at DESC, p.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (filter.kind() != null) {
            spec = spec.param("kind", filter.kind().name());
        }
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.status() != null) {
            spec = spec.param("status", filter.status().name());
        }
        if (filter.receivedByMembershipId() != null) {
            spec = spec.param("receivedBy", filter.receivedByMembershipId());
        }
        if (filter.invoiceId() != null) {
            spec = spec.param("invoiceId", filter.invoiceId());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(PaymentRepository::map).list();
    }

    void markReversed(UUID id, Instant now) {
        jdbc.sql("""
                        UPDATE payment SET status = 'REVERSED', updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Throws {@code DuplicateKeyException} when the payment already has a reversal. */
    void insertReversal(UUID id, UUID businessId, UUID paymentId, String reason, LocalDate reversedOn,
            UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO payment_reversal (id, business_id, payment_id, reason, reversed_on,
                                                      reversed_by_membership_id, created_at)
                        VALUES (:id, :businessId, :paymentId, :reason, :reversedOn, :membershipId, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("paymentId", paymentId)
                .param("reason", reason)
                .param("reversedOn", reversedOn)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    Map<UUID, ReversalRow> findReversals(UUID businessId, Collection<UUID> paymentIds) {
        if (paymentIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT id, payment_id, reason, reversed_on, reversed_by_membership_id, created_at
                        FROM payment_reversal WHERE business_id = :businessId AND payment_id IN (:ids)
                        """)
                .param("businessId", businessId)
                .param("ids", paymentIds)
                .query((rs, rowNum) -> new ReversalRow(rs.getObject("id", UUID.class),
                        rs.getObject("payment_id", UUID.class), rs.getString("reason"),
                        rs.getObject("reversed_on", LocalDate.class),
                        rs.getObject("reversed_by_membership_id", UUID.class), instant(rs, "created_at")))
                .list().stream()
                .collect(Collectors.toMap(ReversalRow::paymentId, row -> row));
    }

    // --- allocations ------------------------------------------------------------------------------

    void insertAllocation(UUID businessId, NewAllocation allocation, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO receivable_allocation (id, business_id, payment_id, credit_note_id, invoice_id,
                                                           customer_id, amount, status, source, allocated_on, note,
                                                           created_by_membership_id, created_at)
                        VALUES (:id, :businessId, :paymentId, :creditNoteId, :invoiceId, :customerId, :amount,
                                'ACTIVE', :source, :allocatedOn, :note, :membershipId, :now)
                        """)
                .param("id", allocation.id())
                .param("businessId", businessId)
                .param("paymentId", allocation.paymentId())
                .param("creditNoteId", allocation.creditNoteId())
                .param("invoiceId", allocation.invoiceId())
                .param("customerId", allocation.customerId())
                .param("amount", allocation.amount())
                .param("source", allocation.source().name())
                .param("allocatedOn", allocation.allocatedOn())
                .param("note", allocation.note())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** A receipt's allocation, made with the receipt and dated {@code allocatedOn}. */
    void insertReceiptAllocation(UUID id, UUID businessId, UUID paymentId, UUID invoiceId, UUID customerId,
            long amount, LocalDate allocatedOn, UUID membershipId, Instant now) {
        insertAllocation(businessId, new NewAllocation(id, paymentId, null, invoiceId, customerId, amount,
                AllocationSource.RECEIPT, allocatedOn, null), membershipId, now);
    }

    /** Reverses the payment's active allocations and returns them as they were. */
    List<AllocationRow> reverseAllocations(UUID paymentId, String reason, LocalDate reversedOn, UUID membershipId,
            Instant now) {
        return jdbc.sql("""
                        UPDATE receivable_allocation l
                        SET status = 'REVERSED', reversed_by_membership_id = :membershipId, reversed_at = :now,
                            reversed_on = :reversedOn, reversal_reason = :reason, version = l.version + 1
                        FROM invoice i
                        WHERE l.payment_id = :paymentId AND l.status = 'ACTIVE' AND i.id = l.invoice_id
                        RETURNING l.id, l.payment_id, l.invoice_id, i.number, l.amount, 'ACTIVE' AS status,
                                  l.allocated_on, l.created_by_membership_id, l.created_at,
                                  NULL::timestamptz AS reversed_at
                        """)
                .param("paymentId", paymentId)
                .param("reversedOn", reversedOn)
                .param("reason", reason)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .query(PaymentRepository::mapAllocation)
                .list();
    }

    Map<UUID, List<AllocationRow>> findAllocations(UUID businessId, Collection<UUID> paymentIds) {
        if (paymentIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT l.id, l.payment_id, l.invoice_id, i.number, l.amount, l.status, l.allocated_on,
                               l.created_by_membership_id, l.created_at, l.reversed_at
                        FROM receivable_allocation l
                        JOIN invoice i ON i.business_id = l.business_id AND i.id = l.invoice_id
                        WHERE l.business_id = :businessId AND l.payment_id IN (:ids)
                        ORDER BY l.created_at, l.id
                        """)
                .param("businessId", businessId)
                .param("ids", paymentIds)
                .query(PaymentRepository::mapAllocation)
                .list().stream()
                .collect(Collectors.groupingBy(AllocationRow::paymentId));
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static PaymentRow map(ResultSet rs, int rowNum) throws SQLException {
        return new PaymentRow(
                rs.getObject("id", UUID.class),
                rs.getString("number"),
                PaymentKind.valueOf(rs.getString("kind")),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getLong("amount"),
                rs.getLong("allocated"),
                rs.getObject("received_on", LocalDate.class),
                rs.getObject("received_by_membership_id", UUID.class),
                rs.getObject("claim_id", UUID.class),
                rs.getString("claim_number"),
                rs.getString("note"),
                PaymentStatus.valueOf(rs.getString("status")),
                instant(rs, "created_at"),
                rs.getLong("version"));
    }

    private static AllocationRow mapAllocation(ResultSet rs, int rowNum) throws SQLException {
        return new AllocationRow(
                rs.getObject("id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getObject("invoice_id", UUID.class),
                rs.getString("number"),
                rs.getLong("amount"),
                AllocationStatus.valueOf(rs.getString("status")),
                rs.getObject("allocated_on", LocalDate.class),
                rs.getObject("created_by_membership_id", UUID.class),
                instant(rs, "created_at"),
                instant(rs, "reversed_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
