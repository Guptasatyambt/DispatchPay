package org.myorg.dispatchpay.receivable;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Invoices, credit notes and receivable adjustments of one business. Outstanding amounts are always
 * computed from the rows, never stored, and include the payments and allocations kept by the payment
 * module (tables {@code payment}, {@code payment_reversal}, {@code receivable_allocation}).
 */
@Repository
class ReceivableRepository {

    /**
     * Amounts in paise. {@code credited} and {@code adjusted} are the approved credit notes and
     * adjustments against this invoice; {@code allocated} the active allocations of payments to it.
     * While {@code pricePending} every amount is 0: the invoice is owed nowhere yet.
     */
    record InvoiceRow(
            UUID id,
            UUID customerId,
            String customerName,
            InvoiceKind kind,
            InvoiceSource source,
            String number,
            LocalDate invoiceDate,
            LocalDate dueDate,
            long goodsAmount,
            long discountAmount,
            long taxAmount,
            long chargesAmount,
            long totalAmount,
            boolean pricePending,
            long credited,
            long adjusted,
            long allocated,
            String note,
            ReviewStatus reviewStatus,
            String reviewNote,
            UUID importId,
            UUID createdByMembershipId,
            Instant createdAt,
            Instant updatedAt,
            long version) {

        long outstanding() {
            return totalAmount - credited - adjusted - allocated;
        }
    }

    record NewInvoice(UUID id, UUID customerId, InvoiceKind kind, InvoiceSource source, String number,
            LocalDate invoiceDate, LocalDate dueDate, long goodsAmount, long discountAmount, List<ChargeRow> charges,
            String note, UUID importId, Integer importRow) {

        long chargesAmount() {
            return charges.stream().mapToLong(ChargeRow::amount).sum();
        }

        long totalAmount() {
            return goodsAmount - discountAmount + chargesAmount();
        }
    }

    record ChargeRow(ChargeType type, String label, long amount) {
    }

    record LinkRow(UUID invoiceId, UUID dispatchId, String dispatchNumber, UUID linkedByMembershipId,
            Instant linkedAt) {
    }

    /** A credit note or an adjustment: the fields their approval shares. */
    record CreditRow(
            UUID id,
            String number,
            UUID customerId,
            String customerName,
            UUID invoiceId,
            String invoiceNumber,
            UUID returnId,
            String source,
            String type,
            long amount,
            LocalDate date,
            String note,
            ApprovalStatus status,
            UUID createdByMembershipId,
            Instant createdAt,
            UUID decidedByMembershipId,
            Instant decidedAt,
            String decisionNote,
            long version) {
    }

    /** One line of a customer's account: a debit (invoice) or a credit (approved credit note or adjustment). */
    record EntryRow(String type, UUID id, String number, LocalDate date, long debit, long credit, Instant createdAt) {
    }

    /** Filters of {@link #searchInvoices}; {@code null} fields do not filter. Dates are inclusive. */
    /** @param status {@code PRICE_PENDING}, {@code OPEN} (owed) or {@code SETTLED} */
    record InvoiceFilter(UUID customerId, InvoiceKind kind, String status, boolean overdue, LocalDate today,
            Boolean needsReview, String numberPrefix, LocalDate dateFrom, LocalDate dateTo, UUID dispatchId) {
    }

    /** Where a page ends: newest first by creation, then id. */
    record Position(Instant createdAt, UUID id) {
    }

    /** Which credit table a {@link CreditRow} lives in. */
    enum CreditTable {
        CREDIT_NOTE("credit_note", "reason", "note_date", "CN"),
        ADJUSTMENT("receivable_adjustment", "type", "adjustment_date", "ADJ");

        final String table;
        final String typeColumn;
        final String dateColumn;
        final String series;

        CreditTable(String table, String typeColumn, String dateColumn, String series) {
            this.table = table;
            this.typeColumn = typeColumn;
            this.dateColumn = dateColumn;
            this.series = series;
        }
    }

    private static final String INVOICE_SELECT = """
            SELECT * FROM (
                SELECT i.id, i.business_id, i.customer_id, c.name AS customer_name, i.kind, i.source, i.number,
                       i.invoice_date, i.due_date, i.goods_amount, i.discount_amount, i.tax_amount,
                       i.charges_amount, i.total_amount, i.status, i.note, i.review_status, i.review_note, i.import_id,
                       i.created_by_membership_id, i.created_at, i.updated_at, i.version,
                       COALESCE((SELECT sum(n.amount) FROM credit_note n
                                 WHERE n.invoice_id = i.id AND n.status = 'APPROVED'), 0) AS credited,
                       COALESCE((SELECT sum(a.amount) FROM receivable_adjustment a
                                 WHERE a.invoice_id = i.id AND a.status = 'APPROVED'), 0) AS adjusted,
                       COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                 WHERE l.invoice_id = i.id AND l.status = 'ACTIVE'), 0) AS allocated
                FROM invoice i
                JOIN customer c ON c.business_id = i.business_id AND c.id = i.customer_id
                WHERE i.business_id = :businessId
            ) x
            """;

    private final JdbcClient jdbc;

    ReceivableRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- invoices ---------------------------------------------------------------------------------

    void insertInvoice(UUID businessId, NewInvoice invoice, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO invoice (id, business_id, customer_id, kind, source, number, invoice_date, due_date,
                                             goods_amount, discount_amount, charges_amount, total_amount, note,
                                             import_id, import_row, created_by_membership_id, created_at, updated_at)
                        VALUES (:id, :businessId, :customerId, :kind, :source, :number, :invoiceDate, :dueDate,
                                :goods, :discount, :charges, :total, :note, :importId, :importRow, :membershipId,
                                :now, :now)
                        """)
                .param("id", invoice.id())
                .param("businessId", businessId)
                .param("customerId", invoice.customerId())
                .param("kind", invoice.kind().name())
                .param("source", invoice.source().name())
                .param("number", invoice.number())
                .param("invoiceDate", invoice.invoiceDate())
                .param("dueDate", invoice.dueDate())
                .param("goods", invoice.goodsAmount())
                .param("discount", invoice.discountAmount())
                .param("charges", invoice.chargesAmount())
                .param("total", invoice.totalAmount())
                .param("note", invoice.note())
                .param("importId", invoice.importId())
                .param("importRow", invoice.importRow())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
        List<ChargeRow> charges = invoice.charges();
        for (int i = 0; i < charges.size(); i++) {
            ChargeRow charge = charges.get(i);
            jdbc.sql("""
                            INSERT INTO invoice_charge (invoice_id, business_id, position, type, label, amount)
                            VALUES (:invoiceId, :businessId, :position, :type, :label, :amount)
                            """)
                    .param("invoiceId", invoice.id())
                    .param("businessId", businessId)
                    .param("position", i + 1)
                    .param("type", charge.type().name())
                    .param("label", charge.label())
                    .param("amount", charge.amount())
                    .update();
        }
    }

    Optional<InvoiceRow> findInvoice(UUID businessId, UUID id) {
        return jdbc.sql(INVOICE_SELECT + " WHERE x.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(ReceivableRepository::mapInvoice)
                .optional();
    }

    Optional<InvoiceRow> findInvoiceByNumber(UUID businessId, String number) {
        return jdbc.sql(INVOICE_SELECT + " WHERE lower(x.number) = :number")
                .param("businessId", businessId)
                .param("number", number.toLowerCase(Locale.ROOT))
                .query(ReceivableRepository::mapInvoice)
                .optional();
    }

    /** Locks the invoice until the transaction ends; {@code false} when it does not exist. */
    boolean lockInvoice(UUID businessId, UUID id) {
        return jdbc.sql("SELECT id FROM invoice WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", id)
                .query(UUID.class)
                .optional()
                .isPresent();
    }

    List<InvoiceRow> searchInvoices(UUID businessId, InvoiceFilter filter, Position after, int limit) {
        StringBuilder sql = new StringBuilder(INVOICE_SELECT).append(" WHERE TRUE");
        if (filter.customerId() != null) {
            sql.append(" AND x.customer_id = :customerId");
        }
        if (filter.kind() != null) {
            sql.append(" AND x.kind = :kind");
        }
        if (filter.status() != null) {
            sql.append(switch (filter.status()) {
                case "PRICE_PENDING" -> " AND x.status = 'PRICE_PENDING'";
                case "SETTLED" -> " AND x.status = 'OPEN' AND x.total_amount - x.credited - x.adjusted - x.allocated = 0";
                default -> " AND x.status = 'OPEN' AND x.total_amount - x.credited - x.adjusted - x.allocated > 0";
            });
        }
        if (filter.overdue()) {
            sql.append(" AND x.due_date < :today AND x.total_amount - x.credited - x.adjusted - x.allocated > 0");
        }
        if (filter.needsReview() != null) {
            sql.append(filter.needsReview() ? " AND x.review_status = 'NEEDS_REVIEW'" : " AND x.review_status = 'NONE'");
        }
        if (filter.numberPrefix() != null) {
            sql.append(" AND lower(x.number) LIKE :numberPrefix ESCAPE '\\'");
        }
        if (filter.dateFrom() != null) {
            sql.append(" AND x.invoice_date >= :dateFrom");
        }
        if (filter.dateTo() != null) {
            sql.append(" AND x.invoice_date <= :dateTo");
        }
        if (filter.dispatchId() != null) {
            sql.append(" AND x.id IN (SELECT invoice_id FROM invoice_dispatch_link WHERE dispatch_id = :dispatchId)");
        }
        if (after != null) {
            sql.append(" AND (x.created_at, x.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY x.created_at DESC, x.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.kind() != null) {
            spec = spec.param("kind", filter.kind().name());
        }
        if (filter.overdue()) {
            spec = spec.param("today", filter.today());
        }
        if (filter.numberPrefix() != null) {
            spec = spec.param("numberPrefix", filter.numberPrefix().toLowerCase(Locale.ROOT)
                    .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (filter.dateFrom() != null) {
            spec = spec.param("dateFrom", filter.dateFrom());
        }
        if (filter.dateTo() != null) {
            spec = spec.param("dateTo", filter.dateTo());
        }
        if (filter.dispatchId() != null) {
            spec = spec.param("dispatchId", filter.dispatchId());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(ReceivableRepository::mapInvoice).list();
    }

    Map<UUID, List<ChargeRow>> findCharges(UUID businessId, Collection<UUID> invoiceIds) {
        if (invoiceIds.isEmpty()) {
            return Map.of();
        }
        record Keyed(UUID invoiceId, ChargeRow charge) {
        }
        return jdbc.sql("""
                        SELECT invoice_id, type, label, amount FROM invoice_charge
                        WHERE business_id = :businessId AND invoice_id IN (:ids)
                        ORDER BY invoice_id, position
                        """)
                .param("businessId", businessId)
                .param("ids", invoiceIds)
                .query((rs, rowNum) -> new Keyed(rs.getObject("invoice_id", UUID.class), new ChargeRow(
                        ChargeType.valueOf(rs.getString("type")), rs.getString("label"), rs.getLong("amount"))))
                .list().stream()
                .collect(Collectors.groupingBy(Keyed::invoiceId,
                        Collectors.mapping(Keyed::charge, Collectors.toList())));
    }

    void markNeedsReview(UUID invoiceId, String note, Instant now) {
        jdbc.sql("""
                        UPDATE invoice SET review_status = 'NEEDS_REVIEW', review_note = :note, updated_at = :now,
                                           version = version + 1
                        WHERE id = :id
                        """)
                .param("id", invoiceId)
                .param("note", note)
                .param("now", Timestamp.from(now))
                .update();
    }

    void clearReview(UUID invoiceId, String note, Instant now) {
        jdbc.sql("""
                        UPDATE invoice SET review_status = 'NONE', review_note = :note, updated_at = :now,
                                           version = version + 1
                        WHERE id = :id
                        """)
                .param("id", invoiceId)
                .param("note", note)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Which of the numbers (compared ignoring case) are already used; returned lower-case. */
    Set<String> takenNumbers(UUID businessId, Collection<String> numbers) {
        if (numbers.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.sql("""
                        SELECT lower(number) FROM invoice WHERE business_id = :businessId AND lower(number) IN (:numbers)
                        """)
                .param("businessId", businessId)
                .param("numbers", numbers.stream().map(number -> number.toLowerCase(Locale.ROOT)).toList())
                .query(String.class)
                .list());
    }

    /** The as-of date of each given customer's opening balance, for those that have one. */
    Map<UUID, LocalDate> openingDates(UUID businessId, Collection<UUID> customerIds) {
        if (customerIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, LocalDate> dates = new HashMap<>();
        jdbc.sql("""
                        SELECT customer_id, invoice_date FROM invoice
                        WHERE business_id = :businessId AND kind = 'OPENING_BALANCE' AND customer_id IN (:ids)
                        """)
                .param("businessId", businessId)
                .param("ids", customerIds)
                .query((rs, rowNum) -> dates.put(rs.getObject("customer_id", UUID.class),
                        rs.getObject("invoice_date", LocalDate.class)))
                .list();
        return dates;
    }

    /** The customer's latest invoice date on or before {@code date}, if any. */
    Optional<LocalDate> invoiceOnOrBefore(UUID businessId, UUID customerId, LocalDate date) {
        return jdbc.sql("""
                        SELECT invoice_date FROM invoice
                        WHERE business_id = :businessId AND customer_id = :customerId AND kind = 'INVOICE'
                          AND invoice_date <= :date
                        ORDER BY invoice_date DESC LIMIT 1
                        """)
                .param("businessId", businessId)
                .param("customerId", customerId)
                .param("date", date)
                .query(LocalDate.class)
                .optional();
    }

    /**
     * What the customer owes: every invoice less every approved credit note and adjustment and every
     * settled payment, allocated or not. Negative when they paid in advance.
     */
    long customerBalance(UUID businessId, UUID customerId) {
        return jdbc.sql("""
                        SELECT COALESCE((SELECT sum(total_amount) FROM invoice
                                         WHERE business_id = :businessId AND customer_id = :customerId), 0)
                             - COALESCE((SELECT sum(amount) FROM credit_note
                                         WHERE business_id = :businessId AND customer_id = :customerId
                                           AND status = 'APPROVED'), 0)
                             - COALESCE((SELECT sum(amount) FROM receivable_adjustment
                                         WHERE business_id = :businessId AND customer_id = :customerId
                                           AND status = 'APPROVED'), 0)
                             - COALESCE((SELECT sum(amount) FROM payment
                                         WHERE business_id = :businessId AND customer_id = :customerId
                                           AND status = 'SETTLED'), 0)
                        """)
                .param("businessId", businessId)
                .param("customerId", customerId)
                .query(Long.class)
                .single();
    }

    /** The customer's name and payment terms, if the customer is of this business. */
    Optional<CustomerRef> findCustomer(UUID businessId, UUID customerId) {
        return jdbc.sql("SELECT id, name, payment_terms_days FROM customer WHERE business_id = :businessId AND id = :id")
                .param("businessId", businessId)
                .param("id", customerId)
                .query((rs, rowNum) -> {
                    int terms = rs.getInt("payment_terms_days");
                    Integer paymentTermsDays = rs.wasNull() ? null : terms;
                    return new CustomerRef(rs.getObject("id", UUID.class), rs.getString("name"), paymentTermsDays);
                })
                .optional();
    }

    record CustomerRef(UUID id, String name, Integer paymentTermsDays) {
    }

    /** Ids and payment terms of the customers with the given (lower-case) usernames. */
    Map<String, CustomerRef> findCustomersByUsername(UUID businessId, Collection<String> usernames) {
        if (usernames.isEmpty()) {
            return Map.of();
        }
        Map<String, CustomerRef> found = new HashMap<>();
        jdbc.sql("""
                        SELECT id, username, name, payment_terms_days FROM customer
                        WHERE business_id = :businessId AND username IN (:usernames)
                        """)
                .param("businessId", businessId)
                .param("usernames", usernames)
                .query((rs, rowNum) -> {
                    int terms = rs.getInt("payment_terms_days");
                    Integer paymentTermsDays = rs.wasNull() ? null : terms;
                    return found.put(rs.getString("username"), new CustomerRef(rs.getObject("id", UUID.class),
                            rs.getString("name"), paymentTermsDays));
                })
                .list();
        return found;
    }

    /** The customer of a return of this business, if it exists. */
    Optional<UUID> returnCustomer(UUID businessId, UUID returnId) {
        return jdbc.sql("SELECT customer_id FROM sales_return WHERE business_id = :businessId AND id = :id")
                .param("businessId", businessId)
                .param("id", returnId)
                .query(UUID.class)
                .optional();
    }

    String businessTimezone(UUID businessId) {
        return jdbc.sql("SELECT timezone FROM business WHERE id = :businessId")
                .param("businessId", businessId)
                .query(String.class)
                .single();
    }

    // --- dispatch links ---------------------------------------------------------------------------

    /** Links the invoice to the dispatch; {@code false} when they were already linked. */
    boolean link(UUID businessId, UUID invoiceId, UUID dispatchId, UUID membershipId, Instant now) {
        return jdbc.sql("""
                        INSERT INTO invoice_dispatch_link (invoice_id, dispatch_id, business_id,
                                                           linked_by_membership_id, linked_at)
                        VALUES (:invoiceId, :dispatchId, :businessId, :membershipId, :now)
                        ON CONFLICT (invoice_id, dispatch_id) DO NOTHING
                        """)
                .param("invoiceId", invoiceId)
                .param("dispatchId", dispatchId)
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update() == 1;
    }

    List<LinkRow> findLinksOfInvoice(UUID businessId, UUID invoiceId) {
        return jdbc.sql("""
                        SELECT l.invoice_id, l.dispatch_id, d.number AS dispatch_number, l.linked_by_membership_id,
                               l.linked_at
                        FROM invoice_dispatch_link l
                        JOIN dispatch d ON d.business_id = l.business_id AND d.id = l.dispatch_id
                        WHERE l.business_id = :businessId AND l.invoice_id = :invoiceId
                        ORDER BY l.linked_at, d.number
                        """)
                .param("businessId", businessId)
                .param("invoiceId", invoiceId)
                .query(ReceivableRepository::mapLink)
                .list();
    }

    /** The invoices that bill the dispatch. */
    List<UUID> invoicesOfDispatch(UUID businessId, UUID dispatchId) {
        return jdbc.sql("""
                        SELECT invoice_id FROM invoice_dispatch_link
                        WHERE business_id = :businessId AND dispatch_id = :dispatchId
                        ORDER BY linked_at
                        """)
                .param("businessId", businessId)
                .param("dispatchId", dispatchId)
                .query(UUID.class)
                .list();
    }

    // --- credit notes and adjustments -------------------------------------------------------------

    void insertCreditNote(UUID id, UUID businessId, String number, UUID customerId, UUID invoiceId, UUID returnId,
            CreditNoteReason reason, long amount, LocalDate date, String note, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO credit_note (id, business_id, number, customer_id, invoice_id, return_id, reason,
                                                 amount, note_date, note, status, created_by_membership_id, created_at)
                        VALUES (:id, :businessId, :number, :customerId, :invoiceId, :returnId, :reason, :amount,
                                :date, :note, 'PENDING_APPROVAL', :membershipId, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("number", number)
                .param("customerId", customerId)
                .param("invoiceId", invoiceId)
                .param("returnId", returnId)
                .param("reason", reason.name())
                .param("amount", amount)
                .param("date", date)
                .param("note", note)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void insertAdjustment(UUID id, UUID businessId, String number, UUID customerId, UUID invoiceId,
            AdjustmentType type, long amount, LocalDate date, String note, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO receivable_adjustment (id, business_id, number, customer_id, invoice_id, type,
                                                           amount, adjustment_date, note, status,
                                                           created_by_membership_id, created_at)
                        VALUES (:id, :businessId, :number, :customerId, :invoiceId, :type, :amount, :date, :note,
                                'PENDING_APPROVAL', :membershipId, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("number", number)
                .param("customerId", customerId)
                .param("invoiceId", invoiceId)
                .param("type", type.name())
                .param("amount", amount)
                .param("date", date)
                .param("note", note)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    private static String creditSelect(CreditTable table) {
        return "SELECT t.id, t.number, t.customer_id, c.name AS customer_name, t.invoice_id, i.number AS invoice_number,"
                + (table == CreditTable.CREDIT_NOTE ? " t.return_id, t.source," : " NULL::uuid AS return_id, 'MANUAL' AS source,")
                + " t." + table.typeColumn + " AS type, t.amount, t." + table.dateColumn + " AS date, t.note, t.status,"
                + " t.created_by_membership_id, t.created_at, t.decided_by_membership_id, t.decided_at,"
                + " t.decision_note, t.version"
                + " FROM " + table.table + " t"
                + " JOIN customer c ON c.business_id = t.business_id AND c.id = t.customer_id"
                + " LEFT JOIN invoice i ON i.business_id = t.business_id AND i.id = t.invoice_id"
                + " WHERE t.business_id = :businessId";
    }

    Optional<CreditRow> findCredit(CreditTable table, UUID businessId, UUID id) {
        return jdbc.sql(creditSelect(table) + " AND t.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(ReceivableRepository::mapCredit)
                .optional();
    }

    Optional<CreditRow> lockCredit(CreditTable table, UUID businessId, UUID id) {
        return jdbc.sql(creditSelect(table) + " AND t.id = :id FOR UPDATE OF t")
                .param("businessId", businessId)
                .param("id", id)
                .query(ReceivableRepository::mapCredit)
                .optional();
    }

    List<CreditRow> searchCredits(CreditTable table, UUID businessId, UUID customerId, UUID invoiceId,
            ApprovalStatus status, Position after, int limit) {
        StringBuilder sql = new StringBuilder(creditSelect(table));
        if (customerId != null) {
            sql.append(" AND t.customer_id = :customerId");
        }
        if (invoiceId != null) {
            sql.append(" AND t.invoice_id = :invoiceId");
        }
        if (status != null) {
            sql.append(" AND t.status = :status");
        }
        if (after != null) {
            sql.append(" AND (t.created_at, t.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY t.created_at DESC, t.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (customerId != null) {
            spec = spec.param("customerId", customerId);
        }
        if (invoiceId != null) {
            spec = spec.param("invoiceId", invoiceId);
        }
        if (status != null) {
            spec = spec.param("status", status.name());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(ReceivableRepository::mapCredit).list();
    }

    void decide(CreditTable table, UUID id, ApprovalStatus status, String note, UUID membershipId, Instant now) {
        jdbc.sql("UPDATE " + table.table + """
                         SET status = :status, decided_by_membership_id = :membershipId, decided_at = :now,
                            decision_note = :note, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("status", status.name())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .param("note", note)
                .update();
    }

    /** The next number of the business in {@code series}, counting from 1. */
    long nextNumber(UUID businessId, String series) {
        return jdbc.sql("""
                        INSERT INTO receivable_number (business_id, series, last_number) VALUES (:businessId, :series, 1)
                        ON CONFLICT (business_id, series) DO UPDATE SET last_number = receivable_number.last_number + 1
                        RETURNING last_number
                        """)
                .param("businessId", businessId)
                .param("series", series)
                .query(Long.class)
                .single();
    }

    // --- issued invoices (DISPATCH and ISSUED) -----------------------------------------------------

    /**
     * A line of an issued invoice. Quantities in {@code unit} except {@code baseQuantity}; money in
     * paise, {@code null} while unpriced.
     */
    record InvoiceLineRow(
            UUID id,
            UUID invoiceId,
            int lineNo,
            UUID productId,
            String sku,
            String productName,
            String baseUnit,
            UUID dispatchLineId,
            BigDecimal quantity,
            String unit,
            BigDecimal unitFactor,
            BigDecimal baseQuantity,
            Long unitPrice,
            BigDecimal discountPercent,
            BigDecimal taxRate,
            Long amount,
            Long discountAmount,
            Long taxAmount) {
    }

    /** An issued invoice's header; its amounts are 0 while {@code pricePending}. */
    record NewIssuedInvoice(UUID id, UUID customerId, InvoiceSource source, String number, LocalDate invoiceDate,
            LocalDate dueDate, boolean pricePending, long goodsAmount, long discountAmount, long taxAmount,
            long chargesAmount, List<ChargeRow> charges, String note) {
    }

    /** A return inspected with a credit note REQUIRED that has none built yet. */
    record ReturnAwaitingCredit(UUID id, String number, UUID dispatchId, String dispatchNumber, UUID customerId,
            Instant inspectedAt) {
    }

    /** A returned line: {@code quantity} in {@code unit}. */
    record ReturnedLineRow(UUID returnLineId, UUID dispatchLineId, BigDecimal quantity, String unit,
            BigDecimal baseQuantity) {
    }

    /** A line of a credit note built from a return; money in paise. */
    record CreditLineRow(
            UUID id,
            UUID creditNoteId,
            int lineNo,
            UUID invoiceLineId,
            UUID returnLineId,
            UUID productId,
            String sku,
            String productName,
            BigDecimal quantity,
            String unit,
            BigDecimal baseQuantity,
            long unitPrice,
            String priceUnit,
            BigDecimal priceFactor,
            BigDecimal discountPercent,
            BigDecimal taxRate,
            long amount,
            long discountAmount,
            long taxAmount) {

        long total() {
            return amount - discountAmount + taxAmount;
        }
    }

    void insertIssuedInvoice(UUID businessId, NewIssuedInvoice invoice, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO invoice (id, business_id, customer_id, kind, source, number, invoice_date, due_date,
                                             goods_amount, discount_amount, tax_amount, charges_amount, total_amount,
                                             status, note, created_by_membership_id, created_at, updated_at)
                        VALUES (:id, :businessId, :customerId, 'INVOICE', :source, :number, :invoiceDate, :dueDate,
                                :goods, :discount, :tax, :charges, :total, :status, :note, :membershipId, :now, :now)
                        """)
                .param("id", invoice.id())
                .param("businessId", businessId)
                .param("customerId", invoice.customerId())
                .param("source", invoice.source().name())
                .param("number", invoice.number())
                .param("invoiceDate", invoice.invoiceDate())
                .param("dueDate", invoice.dueDate())
                .param("goods", invoice.goodsAmount())
                .param("discount", invoice.discountAmount())
                .param("tax", invoice.taxAmount())
                .param("charges", invoice.chargesAmount())
                .param("total", invoice.goodsAmount() - invoice.discountAmount() + invoice.taxAmount()
                        + invoice.chargesAmount())
                .param("status", invoice.pricePending() ? "PRICE_PENDING" : "OPEN")
                .param("note", invoice.note())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
        insertCharges(businessId, invoice.id(), invoice.charges());
    }

    void replaceCharges(UUID businessId, UUID invoiceId, List<ChargeRow> charges) {
        jdbc.sql("DELETE FROM invoice_charge WHERE business_id = :businessId AND invoice_id = :invoiceId")
                .param("businessId", businessId)
                .param("invoiceId", invoiceId)
                .update();
        insertCharges(businessId, invoiceId, charges);
    }

    private void insertCharges(UUID businessId, UUID invoiceId, List<ChargeRow> charges) {
        for (int i = 0; i < charges.size(); i++) {
            ChargeRow charge = charges.get(i);
            jdbc.sql("""
                            INSERT INTO invoice_charge (invoice_id, business_id, position, type, label, amount)
                            VALUES (:invoiceId, :businessId, :position, :type, :label, :amount)
                            """)
                    .param("invoiceId", invoiceId)
                    .param("businessId", businessId)
                    .param("position", i + 1)
                    .param("type", charge.type().name())
                    .param("label", charge.label())
                    .param("amount", charge.amount())
                    .update();
        }
    }

    void insertInvoiceLine(UUID businessId, InvoiceLineRow line) {
        jdbc.sql("""
                        INSERT INTO invoice_line (id, business_id, invoice_id, line_no, product_id, dispatch_line_id,
                                                  quantity, unit, unit_factor, base_quantity, unit_price,
                                                  discount_percent, tax_rate, amount, discount_amount, tax_amount)
                        VALUES (:id, :businessId, :invoiceId, :lineNo, :productId, :dispatchLineId, :quantity, :unit,
                                :unitFactor, :baseQuantity, :unitPrice, :discountPercent, :taxRate, :amount,
                                :discountAmount, :taxAmount)
                        """)
                .param("id", line.id())
                .param("businessId", businessId)
                .param("invoiceId", line.invoiceId())
                .param("lineNo", line.lineNo())
                .param("productId", line.productId())
                .param("dispatchLineId", line.dispatchLineId())
                .param("quantity", line.quantity())
                .param("unit", line.unit())
                .param("unitFactor", line.unitFactor())
                .param("baseQuantity", line.baseQuantity())
                .param("unitPrice", line.unitPrice())
                .param("discountPercent", line.discountPercent())
                .param("taxRate", line.taxRate())
                .param("amount", line.amount())
                .param("discountAmount", line.discountAmount())
                .param("taxAmount", line.taxAmount())
                .update();
    }

    /** Rewrites a line's quantities, price terms and amounts. */
    void updateInvoiceLine(InvoiceLineRow line) {
        jdbc.sql("""
                        UPDATE invoice_line SET quantity = :quantity, base_quantity = :baseQuantity,
                                                unit_price = :unitPrice, discount_percent = :discountPercent,
                                                tax_rate = :taxRate, amount = :amount,
                                                discount_amount = :discountAmount, tax_amount = :taxAmount
                        WHERE id = :id
                        """)
                .param("id", line.id())
                .param("quantity", line.quantity())
                .param("baseQuantity", line.baseQuantity())
                .param("unitPrice", line.unitPrice())
                .param("discountPercent", line.discountPercent())
                .param("taxRate", line.taxRate())
                .param("amount", line.amount())
                .param("discountAmount", line.discountAmount())
                .param("taxAmount", line.taxAmount())
                .update();
    }

    Map<UUID, List<InvoiceLineRow>> findInvoiceLines(UUID businessId, Collection<UUID> invoiceIds) {
        if (invoiceIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT l.*, p.sku, p.name AS product_name, p.base_unit
                        FROM invoice_line l
                        JOIN product p ON p.business_id = l.business_id AND p.id = l.product_id
                        WHERE l.business_id = :businessId AND l.invoice_id IN (:ids)
                        ORDER BY l.invoice_id, l.line_no
                        """)
                .param("businessId", businessId)
                .param("ids", invoiceIds)
                .query(ReceivableRepository::mapInvoiceLine)
                .list().stream()
                .collect(Collectors.groupingBy(InvoiceLineRow::invoiceId, LinkedHashMap::new, Collectors.toList()));
    }

    /** The issued invoice lines billing the given dispatch lines, by dispatch line id. */
    Map<UUID, InvoiceLineRow> invoiceLinesOfDispatchLines(UUID businessId, Collection<UUID> dispatchLineIds) {
        if (dispatchLineIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, InvoiceLineRow> found = new HashMap<>();
        jdbc.sql("""
                        SELECT l.*, p.sku, p.name AS product_name, p.base_unit
                        FROM invoice_line l
                        JOIN product p ON p.business_id = l.business_id AND p.id = l.product_id
                        WHERE l.business_id = :businessId AND l.dispatch_line_id IN (:ids)
                        """)
                .param("businessId", businessId)
                .param("ids", dispatchLineIds)
                .query(ReceivableRepository::mapInvoiceLine)
                .list()
                .forEach(line -> found.put(line.dispatchLineId(), line));
        return found;
    }

    /** The invoice DispatchPay issued for the dispatch, if any. */
    Optional<UUID> issuedInvoiceOfDispatch(UUID businessId, UUID dispatchId) {
        return jdbc.sql("""
                        SELECT DISTINCT l.invoice_id FROM invoice_line l
                        JOIN dispatch_line d ON d.id = l.dispatch_line_id
                        WHERE l.business_id = :businessId AND d.dispatch_id = :dispatchId
                        """)
                .param("businessId", businessId)
                .param("dispatchId", dispatchId)
                .query(UUID.class)
                .optional();
    }

    /** What each line of the dispatch still holds once reversals are taken off, by dispatch line id. */
    Map<UUID, BigDecimal> unreversedQuantities(UUID businessId, UUID dispatchId) {
        Map<UUID, BigDecimal> quantities = new HashMap<>();
        jdbc.sql("""
                        SELECT id, base_quantity - reversed_quantity AS quantity FROM dispatch_line
                        WHERE business_id = :businessId AND dispatch_id = :dispatchId
                        """)
                .param("businessId", businessId)
                .param("dispatchId", dispatchId)
                .query((rs, rowNum) -> quantities.put(rs.getObject("id", UUID.class), rs.getBigDecimal("quantity")))
                .list();
        return quantities;
    }

    /** Sets the header of an issued invoice: priced (OPEN, with amounts) or pending (all amounts 0). */
    void updateIssuedHeader(UUID invoiceId, boolean pricePending, long goods, long discount, long tax, long charges,
            LocalDate dueDate, String note, Instant now) {
        jdbc.sql("""
                        UPDATE invoice SET status = :status, goods_amount = :goods, discount_amount = :discount,
                                           tax_amount = :tax, charges_amount = :charges, total_amount = :total,
                                           due_date = :dueDate, note = :note, updated_at = :now,
                                           version = version + 1
                        WHERE id = :id
                        """)
                .param("id", invoiceId)
                .param("status", pricePending ? "PRICE_PENDING" : "OPEN")
                .param("goods", pricePending ? 0 : goods)
                .param("discount", pricePending ? 0 : discount)
                .param("tax", pricePending ? 0 : tax)
                .param("charges", pricePending ? 0 : charges)
                .param("total", pricePending ? 0 : goods - discount + tax + charges)
                .param("dueDate", dueDate)
                .param("note", note)
                .param("now", Timestamp.from(now))
                .update();
    }

    String businessName(UUID businessId) {
        return jdbc.sql("SELECT name FROM business WHERE id = :businessId")
                .param("businessId", businessId)
                .query(String.class)
                .single();
    }

    /** The price of one base unit of each priced product, in paise, by product id. */
    Map<UUID, Long> productPrices(UUID businessId, Collection<UUID> productIds) {
        if (productIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Long> prices = new HashMap<>();
        jdbc.sql("""
                        SELECT id, price FROM product
                        WHERE business_id = :businessId AND id IN (:ids) AND price IS NOT NULL
                        """)
                .param("businessId", businessId)
                .param("ids", productIds)
                .query((rs, rowNum) -> prices.put(rs.getObject("id", UUID.class), rs.getLong("price")))
                .list();
        return prices;
    }

    /** Returns of the invoice's dispatches inspected with a credit note REQUIRED and none built yet. */
    List<ReturnAwaitingCredit> returnsAwaitingCredit(UUID businessId, UUID invoiceId) {
        return jdbc.sql("""
                        SELECT r.id, r.number, r.dispatch_id, d.number AS dispatch_number, r.customer_id,
                               r.inspected_at
                        FROM sales_return r
                        JOIN dispatch d ON d.id = r.dispatch_id
                        WHERE r.business_id = :businessId AND r.status = 'INSPECTED'
                          AND r.credit_note_decision = 'REQUIRED'
                          AND r.dispatch_id IN (SELECT dispatch_id FROM invoice_dispatch_link WHERE invoice_id = :invoiceId)
                          AND NOT EXISTS (SELECT 1 FROM credit_note n WHERE n.return_id = r.id AND n.source = 'RETURN')
                        ORDER BY r.inspected_at, r.id
                        """)
                .param("businessId", businessId)
                .param("invoiceId", invoiceId)
                .query((rs, rowNum) -> new ReturnAwaitingCredit(rs.getObject("id", UUID.class), rs.getString("number"),
                        rs.getObject("dispatch_id", UUID.class), rs.getString("dispatch_number"),
                        rs.getObject("customer_id", UUID.class), instant(rs, "inspected_at")))
                .list();
    }

    List<ReturnedLineRow> returnedLines(UUID returnId) {
        return jdbc.sql("""
                        SELECT id, dispatch_line_id, quantity, unit, base_quantity FROM sales_return_line
                        WHERE return_id = :returnId ORDER BY line_no
                        """)
                .param("returnId", returnId)
                .query((rs, rowNum) -> new ReturnedLineRow(rs.getObject("id", UUID.class),
                        rs.getObject("dispatch_line_id", UUID.class), rs.getBigDecimal("quantity"), rs.getString("unit"),
                        rs.getBigDecimal("base_quantity")))
                .list();
    }

    boolean returnHasCreditNote(UUID returnId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM credit_note WHERE return_id = :returnId AND source = 'RETURN')")
                .param("returnId", returnId)
                .query(Boolean.class)
                .single();
    }

    /** Marks a just-inserted credit note as built from its return. */
    void markReturnSource(UUID creditNoteId) {
        jdbc.sql("UPDATE credit_note SET source = 'RETURN' WHERE id = :id")
                .param("id", creditNoteId)
                .update();
    }

    void insertCreditLine(UUID businessId, CreditLineRow line) {
        jdbc.sql("""
                        INSERT INTO credit_note_line (id, business_id, credit_note_id, line_no, invoice_line_id,
                                                      return_line_id, quantity, unit, base_quantity, unit_price,
                                                      price_factor, discount_percent, tax_rate, amount,
                                                      discount_amount, tax_amount)
                        VALUES (:id, :businessId, :creditNoteId, :lineNo, :invoiceLineId, :returnLineId, :quantity,
                                :unit, :baseQuantity, :unitPrice, :priceFactor, :discountPercent, :taxRate, :amount,
                                :discountAmount, :taxAmount)
                        """)
                .param("id", line.id())
                .param("businessId", businessId)
                .param("creditNoteId", line.creditNoteId())
                .param("lineNo", line.lineNo())
                .param("invoiceLineId", line.invoiceLineId())
                .param("returnLineId", line.returnLineId())
                .param("quantity", line.quantity())
                .param("unit", line.unit())
                .param("baseQuantity", line.baseQuantity())
                .param("unitPrice", line.unitPrice())
                .param("priceFactor", line.priceFactor())
                .param("discountPercent", line.discountPercent())
                .param("taxRate", line.taxRate())
                .param("amount", line.amount())
                .param("discountAmount", line.discountAmount())
                .param("taxAmount", line.taxAmount())
                .update();
    }

    Map<UUID, List<CreditLineRow>> findCreditLines(UUID businessId, Collection<UUID> creditNoteIds) {
        if (creditNoteIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT c.*, il.product_id, il.unit AS price_unit, p.sku, p.name AS product_name
                        FROM credit_note_line c
                        JOIN invoice_line il ON il.id = c.invoice_line_id
                        JOIN product p ON p.business_id = il.business_id AND p.id = il.product_id
                        WHERE c.business_id = :businessId AND c.credit_note_id IN (:ids)
                        ORDER BY c.credit_note_id, c.line_no
                        """)
                .param("businessId", businessId)
                .param("ids", creditNoteIds)
                .query((rs, rowNum) -> new CreditLineRow(rs.getObject("id", UUID.class),
                        rs.getObject("credit_note_id", UUID.class), rs.getInt("line_no"),
                        rs.getObject("invoice_line_id", UUID.class), rs.getObject("return_line_id", UUID.class),
                        rs.getObject("product_id", UUID.class), rs.getString("sku"), rs.getString("product_name"),
                        rs.getBigDecimal("quantity"), rs.getString("unit"), rs.getBigDecimal("base_quantity"),
                        rs.getLong("unit_price"), rs.getString("price_unit"), rs.getBigDecimal("price_factor"),
                        rs.getBigDecimal("discount_percent"), rs.getBigDecimal("tax_rate"), rs.getLong("amount"),
                        rs.getLong("discount_amount"), rs.getLong("tax_amount")))
                .list().stream()
                .collect(Collectors.groupingBy(CreditLineRow::creditNoteId, LinkedHashMap::new, Collectors.toList()));
    }

    void updateCreditLinePrice(UUID lineId, long unitPrice, long amount, long discount, long tax) {
        jdbc.sql("""
                        UPDATE credit_note_line SET unit_price = :unitPrice, amount = :amount,
                                                    discount_amount = :discount, tax_amount = :tax
                        WHERE id = :id
                        """)
                .param("id", lineId)
                .param("unitPrice", unitPrice)
                .param("amount", amount)
                .param("discount", discount)
                .param("tax", tax)
                .update();
    }

    /** Sets a pending credit note's amount and what it is against ({@code null}: on account). */
    void updateCreditNoteAmount(UUID creditNoteId, long amount, UUID invoiceId) {
        jdbc.sql("UPDATE credit_note SET amount = :amount, invoice_id = :invoiceId, version = version + 1 WHERE id = :id")
                .param("id", creditNoteId)
                .param("amount", amount)
                .param("invoiceId", invoiceId)
                .update();
    }

    // --- statements -------------------------------------------------------------------------------

    /**
     * Every debit and credit of the customer dated on or before {@code to}, oldest first: invoices,
     * approved credit notes and adjustments, payments received (reversed ones too) and, as debits,
     * their reversals.
     */
    List<EntryRow> entries(UUID businessId, UUID customerId, LocalDate to) {
        return jdbc.sql("""
                        SELECT kind AS type, id, number, invoice_date AS date, total_amount AS debit, 0 AS credit,
                               created_at
                        FROM invoice WHERE business_id = :businessId AND customer_id = :customerId
                                       AND status = 'OPEN' AND invoice_date <= :to
                        UNION ALL
                        SELECT 'CREDIT_NOTE', id, number, note_date, 0, amount, created_at
                        FROM credit_note WHERE business_id = :businessId AND customer_id = :customerId
                                           AND status = 'APPROVED' AND note_date <= :to
                        UNION ALL
                        SELECT 'ADJUSTMENT_' || type, id, number, adjustment_date, 0, amount, created_at
                        FROM receivable_adjustment WHERE business_id = :businessId AND customer_id = :customerId
                                                     AND status = 'APPROVED' AND adjustment_date <= :to
                        UNION ALL
                        SELECT kind || '_RECEIPT', id, number, received_on, 0, amount, created_at
                        FROM payment WHERE business_id = :businessId AND customer_id = :customerId
                                       AND received_on <= :to
                        UNION ALL
                        SELECT p.kind || '_RECEIPT_REVERSAL', r.id, p.number, r.reversed_on, p.amount, 0, r.created_at
                        FROM payment_reversal r JOIN payment p ON p.id = r.payment_id
                        WHERE r.business_id = :businessId AND p.customer_id = :customerId AND r.reversed_on <= :to
                        ORDER BY date, created_at, id
                        """)
                .param("businessId", businessId)
                .param("customerId", customerId)
                .param("to", to)
                .query((rs, rowNum) -> new EntryRow(rs.getString("type"), rs.getObject("id", UUID.class),
                        rs.getString("number"), rs.getObject("date", LocalDate.class), rs.getLong("debit"),
                        rs.getLong("credit"), instant(rs, "created_at")))
                .list();
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static InvoiceRow mapInvoice(ResultSet rs, int rowNum) throws SQLException {
        return new InvoiceRow(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                InvoiceKind.valueOf(rs.getString("kind")),
                InvoiceSource.valueOf(rs.getString("source")),
                rs.getString("number"),
                rs.getObject("invoice_date", LocalDate.class),
                rs.getObject("due_date", LocalDate.class),
                rs.getLong("goods_amount"),
                rs.getLong("discount_amount"),
                rs.getLong("tax_amount"),
                rs.getLong("charges_amount"),
                rs.getLong("total_amount"),
                "PRICE_PENDING".equals(rs.getString("status")),
                rs.getLong("credited"),
                rs.getLong("adjusted"),
                rs.getLong("allocated"),
                rs.getString("note"),
                ReviewStatus.valueOf(rs.getString("review_status")),
                rs.getString("review_note"),
                rs.getObject("import_id", UUID.class),
                rs.getObject("created_by_membership_id", UUID.class),
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                rs.getLong("version"));
    }

    private static InvoiceLineRow mapInvoiceLine(ResultSet rs, int rowNum) throws SQLException {
        long price = rs.getLong("unit_price");
        boolean priced = !rs.wasNull();
        return new InvoiceLineRow(
                rs.getObject("id", UUID.class),
                rs.getObject("invoice_id", UUID.class),
                rs.getInt("line_no"),
                rs.getObject("product_id", UUID.class),
                rs.getString("sku"),
                rs.getString("product_name"),
                rs.getString("base_unit"),
                rs.getObject("dispatch_line_id", UUID.class),
                rs.getBigDecimal("quantity"),
                rs.getString("unit"),
                rs.getBigDecimal("unit_factor"),
                rs.getBigDecimal("base_quantity"),
                priced ? price : null,
                rs.getBigDecimal("discount_percent"),
                rs.getBigDecimal("tax_rate"),
                priced ? rs.getLong("amount") : null,
                priced ? rs.getLong("discount_amount") : null,
                priced ? rs.getLong("tax_amount") : null);
    }

    private static LinkRow mapLink(ResultSet rs, int rowNum) throws SQLException {
        return new LinkRow(rs.getObject("invoice_id", UUID.class), rs.getObject("dispatch_id", UUID.class),
                rs.getString("dispatch_number"), rs.getObject("linked_by_membership_id", UUID.class),
                instant(rs, "linked_at"));
    }

    private static CreditRow mapCredit(ResultSet rs, int rowNum) throws SQLException {
        return new CreditRow(
                rs.getObject("id", UUID.class),
                rs.getString("number"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getObject("invoice_id", UUID.class),
                rs.getString("invoice_number"),
                rs.getObject("return_id", UUID.class),
                rs.getString("source"),
                rs.getString("type"),
                rs.getLong("amount"),
                rs.getObject("date", LocalDate.class),
                rs.getString("note"),
                ApprovalStatus.valueOf(rs.getString("status")),
                rs.getObject("created_by_membership_id", UUID.class),
                instant(rs, "created_at"),
                rs.getObject("decided_by_membership_id", UUID.class),
                instant(rs, "decided_at"),
                rs.getString("decision_note"),
                rs.getLong("version"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
