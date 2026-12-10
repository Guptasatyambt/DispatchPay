package org.myorg.dispatchpay.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Payment claims of one business and the invoices they say they pay. */
@Repository
class PaymentClaimRepository {

    /** Amounts in paise. */
    record ClaimRow(
            UUID id,
            String number,
            UUID customerId,
            String customerName,
            PaymentMethod method,
            long amount,
            LocalDate paidOn,
            String reference,
            String note,
            ClaimStatus status,
            UUID submittedByMembershipId,
            Instant createdAt,
            UUID withdrawnByMembershipId,
            Instant withdrawnAt,
            String withdrawalNote,
            long version) {
    }

    record NewClaim(UUID id, String number, UUID customerId, PaymentMethod method, long amount, LocalDate paidOn,
            String reference, String note, List<ClaimInvoiceRow> invoices) {
    }

    /** @param amount {@code null} when the payer did not say how much of the claim is for this invoice */
    record ClaimInvoiceRow(UUID invoiceId, String invoiceNumber, Long amount) {
    }

    /** An invoice a claim may name. */
    record InvoiceRef(UUID id, UUID customerId, String number) {
    }

    /** Filters of {@link #search}; {@code null} fields do not filter. */
    record ClaimFilter(UUID customerId, ClaimStatus status, PaymentMethod method, UUID submittedByMembershipId,
            UUID invoiceId) {
    }

    /** Where a page ends: newest first by creation, then id. */
    record Position(Instant createdAt, UUID id) {
    }

    private static final String CLAIM_SELECT = """
            SELECT p.id, p.number, p.customer_id, c.name AS customer_name, p.method, p.amount, p.paid_on,
                   p.reference, p.note, p.status, p.submitted_by_membership_id, p.created_at,
                   p.withdrawn_by_membership_id, p.withdrawn_at, p.withdrawal_note, p.version
            FROM payment_claim p
            JOIN customer c ON c.business_id = p.business_id AND c.id = p.customer_id
            WHERE p.business_id = :businessId
            """;

    private final JdbcClient jdbc;

    PaymentClaimRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- claims -----------------------------------------------------------------------------------

    /** Throws {@code DuplicateKeyException} when the reference is already claimed for the method. */
    void insert(UUID businessId, NewClaim claim, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO payment_claim (id, business_id, number, customer_id, method, amount, paid_on,
                                                   reference, note, status, submitted_by_membership_id, created_at,
                                                   updated_at)
                        VALUES (:id, :businessId, :number, :customerId, :method, :amount, :paidOn, :reference, :note,
                                'SUBMITTED', :membershipId, :now, :now)
                        """)
                .param("id", claim.id())
                .param("businessId", businessId)
                .param("number", claim.number())
                .param("customerId", claim.customerId())
                .param("method", claim.method().name())
                .param("amount", claim.amount())
                .param("paidOn", claim.paidOn())
                .param("reference", claim.reference())
                .param("note", claim.note())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
        List<ClaimInvoiceRow> invoices = claim.invoices();
        for (int i = 0; i < invoices.size(); i++) {
            ClaimInvoiceRow invoice = invoices.get(i);
            jdbc.sql("""
                            INSERT INTO payment_claim_invoice (claim_id, business_id, position, invoice_id, amount)
                            VALUES (:claimId, :businessId, :position, :invoiceId, :amount)
                            """)
                    .param("claimId", claim.id())
                    .param("businessId", businessId)
                    .param("position", i + 1)
                    .param("invoiceId", invoice.invoiceId())
                    .param("amount", invoice.amount())
                    .update();
        }
    }

    Optional<ClaimRow> find(UUID businessId, UUID id) {
        return jdbc.sql(CLAIM_SELECT + " AND p.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(PaymentClaimRepository::mapClaim)
                .optional();
    }

    /** Locks the claim until the transaction ends. */
    Optional<ClaimRow> lock(UUID businessId, UUID id) {
        if (jdbc.sql("SELECT id FROM payment_claim WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", id)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            return Optional.empty();
        }
        return find(businessId, id);
    }

    /** The live (not withdrawn) claim of the business already giving this reference for the method. */
    Optional<String> claimedReference(UUID businessId, PaymentMethod method, String reference) {
        return jdbc.sql("""
                        SELECT number FROM payment_claim
                        WHERE business_id = :businessId AND method = :method AND lower(reference) = :reference
                          AND status <> 'WITHDRAWN'
                        """)
                .param("businessId", businessId)
                .param("method", method.name())
                .param("reference", reference.toLowerCase(Locale.ROOT))
                .query(String.class)
                .optional();
    }

    List<ClaimRow> search(UUID businessId, ClaimFilter filter, Position after, int limit) {
        StringBuilder sql = new StringBuilder(CLAIM_SELECT);
        if (filter.customerId() != null) {
            sql.append(" AND p.customer_id = :customerId");
        }
        if (filter.status() != null) {
            sql.append(" AND p.status = :status");
        }
        if (filter.method() != null) {
            sql.append(" AND p.method = :method");
        }
        if (filter.submittedByMembershipId() != null) {
            sql.append(" AND p.submitted_by_membership_id = :submittedBy");
        }
        if (filter.invoiceId() != null) {
            sql.append(" AND p.id IN (SELECT claim_id FROM payment_claim_invoice WHERE invoice_id = :invoiceId)");
        }
        if (after != null) {
            sql.append(" AND (p.created_at, p.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY p.created_at DESC, p.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.status() != null) {
            spec = spec.param("status", filter.status().name());
        }
        if (filter.method() != null) {
            spec = spec.param("method", filter.method().name());
        }
        if (filter.submittedByMembershipId() != null) {
            spec = spec.param("submittedBy", filter.submittedByMembershipId());
        }
        if (filter.invoiceId() != null) {
            spec = spec.param("invoiceId", filter.invoiceId());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(PaymentClaimRepository::mapClaim).list();
    }

    Map<UUID, List<ClaimInvoiceRow>> findInvoices(UUID businessId, Collection<UUID> claimIds) {
        if (claimIds.isEmpty()) {
            return Map.of();
        }
        record Keyed(UUID claimId, ClaimInvoiceRow invoice) {
        }
        return jdbc.sql("""
                        SELECT l.claim_id, l.invoice_id, i.number, l.amount
                        FROM payment_claim_invoice l
                        JOIN invoice i ON i.business_id = l.business_id AND i.id = l.invoice_id
                        WHERE l.business_id = :businessId AND l.claim_id IN (:ids)
                        ORDER BY l.claim_id, l.position
                        """)
                .param("businessId", businessId)
                .param("ids", claimIds)
                .query((rs, rowNum) -> {
                    long value = rs.getLong("amount");
                    Long amount = rs.wasNull() ? null : value;
                    return new Keyed(rs.getObject("claim_id", UUID.class), new ClaimInvoiceRow(
                            rs.getObject("invoice_id", UUID.class), rs.getString("number"), amount));
                })
                .list().stream()
                .collect(Collectors.groupingBy(Keyed::claimId,
                        Collectors.mapping(Keyed::invoice, Collectors.toList())));
    }

    void withdraw(UUID id, String note, UUID membershipId, Instant now) {
        jdbc.sql("""
                        UPDATE payment_claim SET status = 'WITHDRAWN', withdrawn_by_membership_id = :membershipId,
                                                 withdrawn_at = :now, withdrawal_note = :note, updated_at = :now,
                                                 version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("membershipId", membershipId)
                .param("note", note)
                .param("now", Timestamp.from(now))
                .update();
    }

    void setStatus(UUID id, ClaimStatus status, Instant now) {
        jdbc.sql("""
                        UPDATE payment_claim SET status = :status, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("status", status.name())
                .param("now", Timestamp.from(now))
                .update();
    }

    /** The next number of the business in {@code series}, counting from 1. */
    long nextNumber(UUID businessId, String series) {
        return jdbc.sql("""
                        INSERT INTO payment_number (business_id, series, last_number) VALUES (:businessId, :series, 1)
                        ON CONFLICT (business_id, series) DO UPDATE SET last_number = payment_number.last_number + 1
                        RETURNING last_number
                        """)
                .param("businessId", businessId)
                .param("series", series)
                .query(Long.class)
                .single();
    }

    // --- lookups ----------------------------------------------------------------------------------

    boolean customerExists(UUID businessId, UUID customerId) {
        return jdbc.sql("SELECT count(*) FROM customer WHERE business_id = :businessId AND id = :id")
                .param("businessId", businessId)
                .param("id", customerId)
                .query(Long.class)
                .single() > 0;
    }

    /** Those of the given invoices that are of this business. */
    Map<UUID, InvoiceRef> findInvoiceRefs(UUID businessId, Collection<UUID> invoiceIds) {
        if (invoiceIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("SELECT id, customer_id, number FROM invoice WHERE business_id = :businessId AND id IN (:ids)")
                .param("businessId", businessId)
                .param("ids", invoiceIds)
                .query((rs, rowNum) -> new InvoiceRef(rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class), rs.getString("number")))
                .list().stream()
                .collect(Collectors.toMap(InvoiceRef::id, ref -> ref));
    }

    String businessTimezone(UUID businessId) {
        return jdbc.sql("SELECT timezone FROM business WHERE id = :businessId")
                .param("businessId", businessId)
                .query(String.class)
                .single();
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static ClaimRow mapClaim(ResultSet rs, int rowNum) throws SQLException {
        return new ClaimRow(
                rs.getObject("id", UUID.class),
                rs.getString("number"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                PaymentMethod.valueOf(rs.getString("method")),
                rs.getLong("amount"),
                rs.getObject("paid_on", LocalDate.class),
                rs.getString("reference"),
                rs.getString("note"),
                ClaimStatus.valueOf(rs.getString("status")),
                rs.getObject("submitted_by_membership_id", UUID.class),
                instant(rs, "created_at"),
                rs.getObject("withdrawn_by_membership_id", UUID.class),
                instant(rs, "withdrawn_at"),
                rs.getString("withdrawal_note"),
                rs.getLong("version"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
