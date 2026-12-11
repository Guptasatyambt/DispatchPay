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

/** Cheques received, their clearances (each a CHEQUE payment) and their returns. */
@Repository
class ChequeReceiptRepository {

    record ChequeRow(
            UUID id,
            String number,
            UUID customerId,
            String customerName,
            long amount,
            String chequeNumber,
            LocalDate chequeDate,
            String bankName,
            String branch,
            LocalDate receivedOn,
            UUID receivedByMembershipId,
            UUID claimId,
            String claimNumber,
            String note,
            ChequeStatus status,
            int presentation,
            UUID paymentId,
            Instant createdAt,
            long version) {
    }

    record NewCheque(UUID id, String number, UUID customerId, long amount, String chequeNumber, LocalDate chequeDate,
            String bankName, String branch, LocalDate receivedOn, UUID receivedByMembershipId, UUID claimId,
            String note) {
    }

    /**
     * A clearance and the state of its payment; {@code allocated} is the sum of the payment's active
     * allocations.
     */
    record ClearanceRow(UUID chequeId, int presentation, UUID paymentId, String paymentNumber,
            PaymentStatus paymentStatus, long allocated, LocalDate clearedOn, String bankReference,
            UUID clearedByMembershipId, Instant createdAt) {
    }

    record ReturnRow(UUID chequeId, int presentation, String reason, LocalDate returnedOn, UUID paymentId,
            UUID returnedByMembershipId, Instant createdAt) {
    }

    /** Filters of {@link #search}; {@code null} fields do not filter. */
    record ChequeFilter(UUID customerId, ChequeStatus status, LocalDate chequeDateTo, UUID invoiceId) {
    }

    private static final String SELECT = """
            SELECT q.id, q.number, q.customer_id, c.name AS customer_name, q.amount, q.cheque_number, q.cheque_date,
                   q.bank_name, q.branch, q.received_on, q.received_by_membership_id, q.claim_id,
                   pc.number AS claim_number, q.note, q.status, q.presentation, q.payment_id, q.created_at, q.version
            FROM cheque_receipt q
            JOIN customer c ON c.business_id = q.business_id AND c.id = q.customer_id
            LEFT JOIN payment_claim pc ON pc.id = q.claim_id
            WHERE q.business_id = :businessId
            """;

    private final JdbcClient jdbc;

    ChequeReceiptRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- cheques ----------------------------------------------------------------------------------

    /** Throws {@code DuplicateKeyException} when the same cheque is already recorded. */
    void insert(UUID businessId, NewCheque cheque, Instant now) {
        jdbc.sql("""
                        INSERT INTO cheque_receipt (id, business_id, number, customer_id, amount, cheque_number,
                                                    cheque_date, bank_name, branch, received_on,
                                                    received_by_membership_id, claim_id, note, status, created_at,
                                                    updated_at)
                        VALUES (:id, :businessId, :number, :customerId, :amount, :chequeNumber, :chequeDate,
                                :bankName, :branch, :receivedOn, :receivedBy, :claimId, :note, 'PENDING', :now, :now)
                        """)
                .param("id", cheque.id())
                .param("businessId", businessId)
                .param("number", cheque.number())
                .param("customerId", cheque.customerId())
                .param("amount", cheque.amount())
                .param("chequeNumber", cheque.chequeNumber())
                .param("chequeDate", cheque.chequeDate())
                .param("bankName", cheque.bankName())
                .param("branch", cheque.branch())
                .param("receivedOn", cheque.receivedOn())
                .param("receivedBy", cheque.receivedByMembershipId())
                .param("claimId", cheque.claimId())
                .param("note", cheque.note())
                .param("now", Timestamp.from(now))
                .update();
    }

    /** The number of the customer's cheque with this bank (ignoring case) and cheque number, if recorded. */
    Optional<String> recorded(UUID businessId, UUID customerId, String bankName, String chequeNumber) {
        return jdbc.sql("""
                        SELECT number FROM cheque_receipt
                        WHERE business_id = :businessId AND customer_id = :customerId
                          AND lower(bank_name) = lower(:bankName) AND cheque_number = :chequeNumber
                        """)
                .param("businessId", businessId)
                .param("customerId", customerId)
                .param("bankName", bankName)
                .param("chequeNumber", chequeNumber)
                .query(String.class)
                .optional();
    }

    Optional<ChequeRow> find(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " AND q.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(ChequeReceiptRepository::map)
                .optional();
    }

    /** Locks the cheque until the transaction ends. */
    Optional<ChequeRow> lock(UUID businessId, UUID id) {
        boolean found = jdbc.sql("SELECT id FROM cheque_receipt WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", id)
                .query(UUID.class)
                .optional()
                .isPresent();
        return found ? find(businessId, id) : Optional.empty();
    }

    List<ChequeRow> search(UUID businessId, ChequeFilter filter, PaymentRepository.Position after, int limit) {
        StringBuilder sql = new StringBuilder(SELECT);
        if (filter.customerId() != null) {
            sql.append(" AND q.customer_id = :customerId");
        }
        if (filter.status() != null) {
            sql.append(" AND q.status = :status");
        }
        if (filter.chequeDateTo() != null) {
            sql.append(" AND q.cheque_date <= :chequeDateTo");
        }
        if (filter.invoiceId() != null) {
            sql.append("""
                     AND q.id IN (SELECT k.cheque_id FROM cheque_clearance k
                                  JOIN receivable_allocation l ON l.payment_id = k.payment_id
                                  WHERE l.invoice_id = :invoiceId)""");
        }
        if (after != null) {
            sql.append(" AND (q.created_at, q.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY q.created_at DESC, q.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.status() != null) {
            spec = spec.param("status", filter.status().name());
        }
        if (filter.chequeDateTo() != null) {
            spec = spec.param("chequeDateTo", filter.chequeDateTo());
        }
        if (filter.invoiceId() != null) {
            spec = spec.param("invoiceId", filter.invoiceId());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(ChequeReceiptRepository::map).list();
    }

    void markCleared(UUID id, UUID paymentId, Instant now) {
        jdbc.sql("""
                        UPDATE cheque_receipt
                        SET status = 'CLEARED', payment_id = :paymentId, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("paymentId", paymentId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void markReturned(UUID id, Instant now) {
        jdbc.sql("""
                        UPDATE cheque_receipt
                        SET status = 'RETURNED', payment_id = NULL, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** PENDING again as the next presentation, answering {@code claimId} (or no claim). */
    void markRepresented(UUID id, UUID claimId, Instant now) {
        jdbc.sql("""
                        UPDATE cheque_receipt
                        SET status = 'PENDING', presentation = presentation + 1, claim_id = :claimId,
                            updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("claimId", claimId)
                .param("now", Timestamp.from(now))
                .update();
    }

    // --- clearances and returns -------------------------------------------------------------------

    void insertClearance(UUID businessId, UUID chequeId, int presentation, UUID paymentId, LocalDate clearedOn,
            String bankReference, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO cheque_clearance (id, business_id, cheque_id, presentation, payment_id, cleared_on,
                                                      bank_reference, cleared_by_membership_id, created_at)
                        VALUES (:id, :businessId, :chequeId, :presentation, :paymentId, :clearedOn, :bankReference,
                                :membershipId, :now)
                        """)
                .param("id", UUID.randomUUID())
                .param("businessId", businessId)
                .param("chequeId", chequeId)
                .param("presentation", presentation)
                .param("paymentId", paymentId)
                .param("clearedOn", clearedOn)
                .param("bankReference", bankReference)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void insertReturn(UUID businessId, UUID chequeId, int presentation, String reason, LocalDate returnedOn,
            UUID paymentId, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO cheque_return (id, business_id, cheque_id, presentation, reason, returned_on,
                                                   payment_id, returned_by_membership_id, created_at)
                        VALUES (:id, :businessId, :chequeId, :presentation, :reason, :returnedOn, :paymentId,
                                :membershipId, :now)
                        """)
                .param("id", UUID.randomUUID())
                .param("businessId", businessId)
                .param("chequeId", chequeId)
                .param("presentation", presentation)
                .param("reason", reason)
                .param("returnedOn", returnedOn)
                .param("paymentId", paymentId)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Each cheque's clearances, oldest first. */
    Map<UUID, List<ClearanceRow>> findClearances(UUID businessId, Collection<UUID> chequeIds) {
        if (chequeIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT k.cheque_id, k.presentation, k.payment_id, p.number, p.status, k.cleared_on,
                               k.bank_reference, k.cleared_by_membership_id, k.created_at,
                               COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                         WHERE l.payment_id = p.id AND l.status = 'ACTIVE'), 0) AS allocated
                        FROM cheque_clearance k JOIN payment p ON p.id = k.payment_id
                        WHERE k.business_id = :businessId AND k.cheque_id IN (:ids)
                        ORDER BY k.presentation
                        """)
                .param("businessId", businessId)
                .param("ids", chequeIds)
                .query((rs, rowNum) -> new ClearanceRow(rs.getObject("cheque_id", UUID.class),
                        rs.getInt("presentation"), rs.getObject("payment_id", UUID.class), rs.getString("number"),
                        PaymentStatus.valueOf(rs.getString("status")), rs.getLong("allocated"),
                        rs.getObject("cleared_on", LocalDate.class), rs.getString("bank_reference"),
                        rs.getObject("cleared_by_membership_id", UUID.class), instant(rs, "created_at")))
                .list().stream()
                .collect(Collectors.groupingBy(ClearanceRow::chequeId));
    }

    /** Each cheque's returns, oldest first. */
    Map<UUID, List<ReturnRow>> findReturns(UUID businessId, Collection<UUID> chequeIds) {
        if (chequeIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT cheque_id, presentation, reason, returned_on, payment_id, returned_by_membership_id,
                               created_at
                        FROM cheque_return WHERE business_id = :businessId AND cheque_id IN (:ids)
                        ORDER BY presentation
                        """)
                .param("businessId", businessId)
                .param("ids", chequeIds)
                .query((rs, rowNum) -> new ReturnRow(rs.getObject("cheque_id", UUID.class),
                        rs.getInt("presentation"), rs.getString("reason"),
                        rs.getObject("returned_on", LocalDate.class), rs.getObject("payment_id", UUID.class),
                        rs.getObject("returned_by_membership_id", UUID.class), instant(rs, "created_at")))
                .list().stream()
                .collect(Collectors.groupingBy(ReturnRow::chequeId));
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static ChequeRow map(ResultSet rs, int rowNum) throws SQLException {
        return new ChequeRow(
                rs.getObject("id", UUID.class),
                rs.getString("number"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getLong("amount"),
                rs.getString("cheque_number"),
                rs.getObject("cheque_date", LocalDate.class),
                rs.getString("bank_name"),
                rs.getString("branch"),
                rs.getObject("received_on", LocalDate.class),
                rs.getObject("received_by_membership_id", UUID.class),
                rs.getObject("claim_id", UUID.class),
                rs.getString("claim_number"),
                rs.getString("note"),
                ChequeStatus.valueOf(rs.getString("status")),
                rs.getInt("presentation"),
                rs.getObject("payment_id", UUID.class),
                instant(rs, "created_at"),
                rs.getLong("version"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
