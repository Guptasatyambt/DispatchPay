package org.myorg.dispatchpay.report;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Receivables facts as they stood at the end of an as-of date: each fact counts from its own business
 * date (invoice date, credit note and adjustment dates, allocation date, receipt date) and a reversal
 * counts from its reversal date. Invoices still waiting for prices are owed nowhere and left out.
 */
@Repository
class ReportRepository {

    /** An invoice with something still owed at the as-of date; money in paise. */
    record OpenInvoiceRow(UUID id, String number, UUID customerId, String customerName, LocalDate invoiceDate,
            LocalDate dueDate, long totalAmount, long outstanding) {
    }

    record UnappliedPaymentRow(UUID id, String number, String kind, UUID customerId, String customerName,
            LocalDate receivedOn, long amount, long unapplied) {
    }

    record BankCreditRow(UUID id, String number, LocalDate txnDate, long amount, String reference, String status) {
    }

    record ClaimRow(UUID id, String number, UUID customerId, String customerName, String method, LocalDate paidOn,
            long amount, String reference) {
    }

    /** An allocation that stood at the end of :asOf (made by then and not reversed by then). */
    private static final String STANDING_ALLOCATION =
            "l.allocated_on <= :asOf AND (l.status = 'ACTIVE' OR l.reversed_on > :asOf)";

    private final JdbcClient jdbc;

    ReportRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    String businessTimezone(UUID businessId) {
        return jdbc.sql("SELECT timezone FROM business WHERE id = :id")
                .param("id", businessId)
                .query(String.class)
                .single();
    }

    /** Invoices (and opening balances) with an amount outstanding at the end of {@code asOf}, by customer name. */
    List<OpenInvoiceRow> openInvoices(UUID businessId, LocalDate asOf) {
        return jdbc.sql("""
                        SELECT * FROM (
                            SELECT i.id, i.number, i.customer_id, c.name AS customer_name, i.invoice_date, i.due_date,
                                   i.total_amount,
                                   i.total_amount
                                   - COALESCE((SELECT sum(n.amount) FROM credit_note n
                                               WHERE n.invoice_id = i.id AND n.status = 'APPROVED'
                                                 AND n.note_date <= :asOf), 0)
                                   - COALESCE((SELECT sum(a.amount) FROM receivable_adjustment a
                                               WHERE a.invoice_id = i.id AND a.status = 'APPROVED'
                                                 AND a.adjustment_date <= :asOf), 0)
                                   - COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                               WHERE l.invoice_id = i.id AND %s), 0) AS outstanding
                            FROM invoice i
                            JOIN customer c ON c.business_id = i.business_id AND c.id = i.customer_id
                            WHERE i.business_id = :businessId AND i.status = 'OPEN' AND i.invoice_date <= :asOf
                        ) x
                        WHERE x.outstanding > 0
                        ORDER BY lower(x.customer_name), x.customer_id, x.due_date, x.number
                        """.formatted(STANDING_ALLOCATION))
                .param("businessId", businessId)
                .param("asOf", asOf)
                .query((rs, rowNum) -> new OpenInvoiceRow(rs.getObject("id", UUID.class), rs.getString("number"),
                        rs.getObject("customer_id", UUID.class), rs.getString("customer_name"),
                        rs.getObject("invoice_date", LocalDate.class), rs.getObject("due_date", LocalDate.class),
                        rs.getLong("total_amount"), rs.getLong("outstanding")))
                .list();
    }

    /** Receipts received by {@code asOf}, not reversed by then, with part not yet allocated then. */
    List<UnappliedPaymentRow> unappliedPayments(UUID businessId, LocalDate asOf) {
        return jdbc.sql("""
                        SELECT * FROM (
                            SELECT p.id, p.number, p.kind, p.customer_id, c.name AS customer_name, p.received_on,
                                   p.amount,
                                   p.amount - COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                                        WHERE l.payment_id = p.id AND %s), 0) AS unapplied
                            FROM payment p
                            JOIN customer c ON c.business_id = p.business_id AND c.id = p.customer_id
                            LEFT JOIN payment_reversal r ON r.payment_id = p.id
                            WHERE p.business_id = :businessId AND p.received_on <= :asOf
                              AND (r.id IS NULL OR r.reversed_on > :asOf)
                        ) x
                        WHERE x.unapplied > 0
                        ORDER BY x.received_on, x.number
                        """.formatted(STANDING_ALLOCATION))
                .param("businessId", businessId)
                .param("asOf", asOf)
                .query((rs, rowNum) -> new UnappliedPaymentRow(rs.getObject("id", UUID.class), rs.getString("number"),
                        rs.getString("kind"), rs.getObject("customer_id", UUID.class), rs.getString("customer_name"),
                        rs.getObject("received_on", LocalDate.class), rs.getLong("amount"), rs.getLong("unapplied")))
                .list();
    }

    /** Bank credits dated by {@code asOf} that are still not assigned to a customer (current status). */
    List<BankCreditRow> unassignedBankCredits(UUID businessId, LocalDate asOf) {
        return jdbc.sql("""
                        SELECT id, number, txn_date, amount, reference, status FROM bank_credit
                        WHERE business_id = :businessId AND status IN ('UNASSIGNED', 'NEEDS_REVIEW')
                          AND txn_date <= :asOf
                        ORDER BY txn_date, number
                        """)
                .param("businessId", businessId)
                .param("asOf", asOf)
                .query((rs, rowNum) -> new BankCreditRow(rs.getObject("id", UUID.class), rs.getString("number"),
                        rs.getObject("txn_date", LocalDate.class), rs.getLong("amount"), rs.getString("reference"),
                        rs.getString("status")))
                .list();
    }

    /** Payment claims said to be paid by {@code asOf} that no verified receipt answers yet (current status). */
    List<ClaimRow> openClaims(UUID businessId, LocalDate asOf) {
        return jdbc.sql("""
                        SELECT k.id, k.number, k.customer_id, c.name AS customer_name, k.method, k.paid_on, k.amount,
                               k.reference
                        FROM payment_claim k
                        JOIN customer c ON c.business_id = k.business_id AND c.id = k.customer_id
                        WHERE k.business_id = :businessId AND k.status = 'SUBMITTED' AND k.paid_on <= :asOf
                        ORDER BY k.paid_on, k.number
                        """)
                .param("businessId", businessId)
                .param("asOf", asOf)
                .query((rs, rowNum) -> new ClaimRow(rs.getObject("id", UUID.class), rs.getString("number"),
                        rs.getObject("customer_id", UUID.class), rs.getString("customer_name"), rs.getString("method"),
                        rs.getObject("paid_on", LocalDate.class), rs.getLong("amount"), rs.getString("reference")))
                .list();
    }
}
