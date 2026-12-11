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

/** The business's bank accounts, their imported statement lines, and the bank credits among them. */
@Repository
class BankRepository {

    record AccountRow(UUID id, String name, String bankName, String accountLast4, boolean archived,
            UUID createdByMembershipId, Instant createdAt, Instant updatedAt, long version) {
    }

    record NewLine(UUID id, UUID bankAccountId, UUID importId, int rowNumber, LocalDate txnDate, LocalDate valueDate,
            String description, String reference, StatementDirection direction, long amount, Long balance,
            String fingerprint) {
    }

    /** An earlier line a new one may repeat. */
    record LineRef(UUID id, UUID bankAccountId, UUID importId, StatementDirection direction, String reference,
            String fingerprint, String creditNumber) {
    }

    record NewCredit(UUID id, String number, UUID bankAccountId, UUID statementLineId, long amount,
            LocalDate txnDate, String reference, String description, BankCreditStatus status, String reviewReason) {
    }

    record CreditRow(
            UUID id,
            String number,
            UUID bankAccountId,
            String bankAccountName,
            String accountLast4,
            UUID statementLineId,
            UUID importId,
            long amount,
            LocalDate txnDate,
            String reference,
            String description,
            BankCreditStatus status,
            String reviewReason,
            UUID duplicateOfId,
            UUID reviewedByMembershipId,
            Instant reviewedAt,
            String reviewNote,
            UUID customerId,
            String customerName,
            UUID paymentId,
            int assignments,
            Instant createdAt,
            long version) {
    }

    /** A payment a credit settled, standing or reversed. */
    record CreditPaymentRow(UUID creditId, UUID paymentId, String number, PaymentKind kind, PaymentStatus status,
            UUID customerId, LocalDate receivedOn, long allocated, Instant createdAt) {
    }

    /** Filters of {@link #searchCredits}; {@code null} fields do not filter. */
    record CreditFilter(UUID bankAccountId, BankCreditStatus status, UUID customerId, UUID importId) {
    }

    /** A settled cheque payment a credit can be linked to. */
    record ChequePaymentRef(UUID id, String number, long amount) {
    }

    record ImportCounts(long credits, long debits, long needsReview, long linked) {
    }

    private static final String CREDIT_SELECT = """
            SELECT k.id, k.number, k.bank_account_id, a.name AS account_name, a.account_last4, k.statement_line_id,
                   l.import_id, k.amount, k.txn_date, k.reference, k.description, k.status, k.review_reason,
                   k.duplicate_of_id, k.reviewed_by_membership_id, k.reviewed_at, k.review_note, k.customer_id,
                   c.name AS customer_name, k.payment_id, k.assignments, k.created_at, k.version
            FROM bank_credit k
            JOIN bank_account a ON a.business_id = k.business_id AND a.id = k.bank_account_id
            JOIN bank_statement_line l ON l.business_id = k.business_id AND l.id = k.statement_line_id
            LEFT JOIN customer c ON c.business_id = k.business_id AND c.id = k.customer_id
            WHERE k.business_id = :businessId
            """;

    private final JdbcClient jdbc;

    BankRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- accounts ---------------------------------------------------------------------------------

    /** Throws {@code DuplicateKeyException} when the name is taken. */
    void insertAccount(UUID businessId, UUID id, String name, String bankName, String accountLast4,
            UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO bank_account (id, business_id, name, bank_name, account_last4,
                                                  created_by_membership_id, created_at, updated_at)
                        VALUES (:id, :businessId, :name, :bankName, :last4, :membershipId, :now, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("name", name)
                .param("bankName", bankName)
                .param("last4", accountLast4)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<AccountRow> findAccount(UUID businessId, UUID id) {
        return jdbc.sql("SELECT * FROM bank_account WHERE business_id = :businessId AND id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(BankRepository::mapAccount)
                .optional();
    }

    Optional<AccountRow> lockAccount(UUID businessId, UUID id) {
        return jdbc.sql("SELECT * FROM bank_account WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", id)
                .query(BankRepository::mapAccount)
                .optional();
    }

    List<AccountRow> accounts(UUID businessId, boolean includeArchived) {
        return jdbc.sql("""
                        SELECT * FROM bank_account
                        WHERE business_id = :businessId AND (:includeArchived OR NOT archived)
                        ORDER BY lower(name), id
                        """)
                .param("businessId", businessId)
                .param("includeArchived", includeArchived)
                .query(BankRepository::mapAccount)
                .list();
    }

    void archiveAccount(UUID id, Instant now) {
        jdbc.sql("""
                        UPDATE bank_account SET archived = TRUE, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("now", Timestamp.from(now))
                .update();
    }

    // --- statement lines --------------------------------------------------------------------------

    /**
     * Lines of the business that a new line may repeat: on this account with one of the references
     * or fingerprints, and credits on other accounts with one of the references (all compared
     * ignoring case).
     */
    List<LineRef> possibleRepeats(UUID businessId, UUID bankAccountId, Collection<String> references,
            Collection<String> fingerprints) {
        List<String> upper = references.stream().map(reference -> reference.toUpperCase(Locale.ROOT))
                .toList();
        return jdbc.sql("""
                        SELECT l.id, l.bank_account_id, l.import_id, l.direction, l.reference, l.fingerprint,
                               k.number AS credit_number
                        FROM bank_statement_line l
                        LEFT JOIN bank_credit k ON k.statement_line_id = l.id
                        WHERE l.business_id = :businessId
                          AND ((upper(l.reference) IN (:references)
                                AND (l.bank_account_id = :accountId OR l.direction = 'CREDIT'))
                               OR (l.bank_account_id = :accountId AND l.fingerprint IN (:fingerprints)))
                        """)
                .param("businessId", businessId)
                .param("accountId", bankAccountId)
                // An empty IN list is invalid SQL; a value no reference or fingerprint can have stands in.
                .param("references", upper.isEmpty() ? List.of("") : upper)
                .param("fingerprints", fingerprints.isEmpty() ? List.of("") : fingerprints)
                .query((rs, rowNum) -> new LineRef(rs.getObject("id", UUID.class),
                        rs.getObject("bank_account_id", UUID.class), rs.getObject("import_id", UUID.class),
                        StatementDirection.valueOf(rs.getString("direction")), rs.getString("reference"),
                        rs.getString("fingerprint"), rs.getString("credit_number")))
                .list();
    }

    void insertLine(UUID businessId, NewLine line, Instant now) {
        jdbc.sql("""
                        INSERT INTO bank_statement_line (id, business_id, bank_account_id, import_id, row_number,
                                                         txn_date, value_date, description, reference, direction,
                                                         amount, balance, fingerprint, created_at)
                        VALUES (:id, :businessId, :accountId, :importId, :rowNumber, :txnDate, :valueDate,
                                :description, :reference, :direction, :amount, :balance, :fingerprint, :now)
                        """)
                .param("id", line.id())
                .param("businessId", businessId)
                .param("accountId", line.bankAccountId())
                .param("importId", line.importId())
                .param("rowNumber", line.rowNumber())
                .param("txnDate", line.txnDate())
                .param("valueDate", line.valueDate())
                .param("description", line.description())
                .param("reference", line.reference())
                .param("direction", line.direction().name())
                .param("amount", line.amount())
                .param("balance", line.balance())
                .param("fingerprint", line.fingerprint())
                .param("now", Timestamp.from(now))
                .update();
    }

    ImportCounts importCounts(UUID businessId, UUID importId) {
        return jdbc.sql("""
                        SELECT count(*) FILTER (WHERE l.direction = 'CREDIT') AS credits,
                               count(*) FILTER (WHERE l.direction = 'DEBIT') AS debits,
                               count(*) FILTER (WHERE k.status = 'NEEDS_REVIEW') AS needs_review,
                               count(*) FILTER (WHERE k.status = 'LINKED') AS linked
                        FROM bank_statement_line l LEFT JOIN bank_credit k ON k.statement_line_id = l.id
                        WHERE l.business_id = :businessId AND l.import_id = :importId
                        """)
                .param("businessId", businessId)
                .param("importId", importId)
                .query((rs, rowNum) -> new ImportCounts(rs.getLong("credits"), rs.getLong("debits"),
                        rs.getLong("needs_review"), rs.getLong("linked")))
                .single();
    }

    // --- credits ----------------------------------------------------------------------------------

    void insertCredit(UUID businessId, NewCredit credit, Instant now) {
        jdbc.sql("""
                        INSERT INTO bank_credit (id, business_id, number, bank_account_id, statement_line_id, amount,
                                                 txn_date, reference, description, status, review_reason, created_at,
                                                 updated_at)
                        VALUES (:id, :businessId, :number, :accountId, :lineId, :amount, :txnDate, :reference,
                                :description, :status, :reviewReason, :now, :now)
                        """)
                .param("id", credit.id())
                .param("businessId", businessId)
                .param("number", credit.number())
                .param("accountId", credit.bankAccountId())
                .param("lineId", credit.statementLineId())
                .param("amount", credit.amount())
                .param("txnDate", credit.txnDate())
                .param("reference", credit.reference())
                .param("description", credit.description())
                .param("status", credit.status().name())
                .param("reviewReason", credit.reviewReason())
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<CreditRow> findCredit(UUID businessId, UUID id) {
        return jdbc.sql(CREDIT_SELECT + " AND k.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(BankRepository::mapCredit)
                .optional();
    }

    Optional<CreditRow> lockCredit(UUID businessId, UUID id) {
        boolean found = jdbc.sql("SELECT id FROM bank_credit WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", id)
                .query(UUID.class)
                .optional()
                .isPresent();
        return found ? findCredit(businessId, id) : Optional.empty();
    }

    /** Credits with this reference (ignoring case), locked, oldest first. */
    List<CreditRow> lockCreditsByReference(UUID businessId, String reference) {
        List<UUID> ids = jdbc.sql("""
                        SELECT id FROM bank_credit
                        WHERE business_id = :businessId AND upper(reference) = upper(:reference)
                        ORDER BY created_at, id
                        FOR UPDATE
                        """)
                .param("businessId", businessId)
                .param("reference", reference)
                .query(UUID.class)
                .list();
        return ids.stream().map(id -> findCredit(businessId, id).orElseThrow()).toList();
    }

    List<CreditRow> searchCredits(UUID businessId, CreditFilter filter, PaymentRepository.Position after,
            int limit) {
        StringBuilder sql = new StringBuilder(CREDIT_SELECT);
        if (filter.bankAccountId() != null) {
            sql.append(" AND k.bank_account_id = :accountId");
        }
        if (filter.status() != null) {
            sql.append(" AND k.status = :status");
        }
        if (filter.customerId() != null) {
            sql.append(" AND k.customer_id = :customerId");
        }
        if (filter.importId() != null) {
            sql.append(" AND l.import_id = :importId");
        }
        if (after != null) {
            sql.append(" AND (k.created_at, k.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY k.created_at DESC, k.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (filter.bankAccountId() != null) {
            spec = spec.param("accountId", filter.bankAccountId());
        }
        if (filter.status() != null) {
            spec = spec.param("status", filter.status().name());
        }
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.importId() != null) {
            spec = spec.param("importId", filter.importId());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(BankRepository::mapCredit).list();
    }

    void review(UUID id, BankCreditStatus status, UUID duplicateOfId, String note, UUID membershipId, Instant now) {
        jdbc.sql("""
                        UPDATE bank_credit
                        SET status = :status, duplicate_of_id = :duplicateOf, review_note = :note,
                            reviewed_by_membership_id = :membershipId, reviewed_at = :now, updated_at = :now,
                            version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("status", status.name())
                .param("duplicateOf", duplicateOfId)
                .param("note", note)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** ASSIGNED to the customer with the payment, counting the assignment. */
    void markAssigned(UUID id, UUID customerId, UUID paymentId, Instant now) {
        jdbc.sql("""
                        UPDATE bank_credit
                        SET status = 'ASSIGNED', customer_id = :customerId, payment_id = :paymentId,
                            assignments = assignments + 1, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("customerId", customerId)
                .param("paymentId", paymentId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void markUnassigned(UUID id, Instant now) {
        jdbc.sql("""
                        UPDATE bank_credit
                        SET status = 'UNASSIGNED', customer_id = NULL, payment_id = NULL, updated_at = :now,
                            version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** LINKED to a cleared cheque's payment, which records the credit that settled it. */
    void link(UUID creditId, UUID paymentId, Instant now) {
        jdbc.sql("""
                        UPDATE bank_credit
                        SET status = 'LINKED', payment_id = :paymentId, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", creditId)
                .param("paymentId", paymentId)
                .param("now", Timestamp.from(now))
                .update();
        setPaymentCredit(paymentId, creditId);
    }

    /** Records on a payment the bank credit that settled it. */
    void setPaymentCredit(UUID paymentId, UUID creditId) {
        jdbc.sql("UPDATE payment SET bank_credit_id = :creditId WHERE id = :paymentId")
                .param("paymentId", paymentId)
                .param("creditId", creditId)
                .update();
    }

    /** A settled cheque payment with this bank reference (ignoring case) and no credit yet, locked. */
    Optional<ChequePaymentRef> lockUnlinkedChequePayment(UUID businessId, String bankReference) {
        return jdbc.sql("""
                        SELECT id, number, amount FROM payment
                        WHERE business_id = :businessId AND kind = 'CHEQUE' AND status = 'SETTLED'
                          AND bank_credit_id IS NULL AND upper(bank_reference) = upper(:reference)
                        FOR UPDATE
                        """)
                .param("businessId", businessId)
                .param("reference", bankReference)
                .query((rs, rowNum) -> new ChequePaymentRef(rs.getObject("id", UUID.class), rs.getString("number"),
                        rs.getLong("amount")))
                .optional();
    }

    /** Every payment each credit settled, oldest first. */
    Map<UUID, List<CreditPaymentRow>> findCreditPayments(UUID businessId, Collection<UUID> creditIds) {
        if (creditIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT p.bank_credit_id, p.id, p.number, p.kind, p.status, p.customer_id, p.received_on,
                               p.created_at,
                               COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                         WHERE l.payment_id = p.id AND l.status = 'ACTIVE'), 0) AS allocated
                        FROM payment p
                        WHERE p.business_id = :businessId AND p.bank_credit_id IN (:ids)
                        ORDER BY p.created_at, p.id
                        """)
                .param("businessId", businessId)
                .param("ids", creditIds)
                .query((rs, rowNum) -> new CreditPaymentRow(rs.getObject("bank_credit_id", UUID.class),
                        rs.getObject("id", UUID.class), rs.getString("number"),
                        PaymentKind.valueOf(rs.getString("kind")), PaymentStatus.valueOf(rs.getString("status")),
                        rs.getObject("customer_id", UUID.class), rs.getObject("received_on", LocalDate.class),
                        rs.getLong("allocated"), instant(rs, "created_at")))
                .list().stream()
                .collect(Collectors.groupingBy(CreditPaymentRow::creditId));
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static AccountRow mapAccount(ResultSet rs, int rowNum) throws SQLException {
        return new AccountRow(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("bank_name"),
                rs.getString("account_last4"), rs.getBoolean("archived"),
                rs.getObject("created_by_membership_id", UUID.class), instant(rs, "created_at"),
                instant(rs, "updated_at"), rs.getLong("version"));
    }

    private static CreditRow mapCredit(ResultSet rs, int rowNum) throws SQLException {
        return new CreditRow(
                rs.getObject("id", UUID.class),
                rs.getString("number"),
                rs.getObject("bank_account_id", UUID.class),
                rs.getString("account_name"),
                rs.getString("account_last4"),
                rs.getObject("statement_line_id", UUID.class),
                rs.getObject("import_id", UUID.class),
                rs.getLong("amount"),
                rs.getObject("txn_date", LocalDate.class),
                rs.getString("reference"),
                rs.getString("description"),
                BankCreditStatus.valueOf(rs.getString("status")),
                rs.getString("review_reason"),
                rs.getObject("duplicate_of_id", UUID.class),
                rs.getObject("reviewed_by_membership_id", UUID.class),
                instant(rs, "reviewed_at"),
                rs.getString("review_note"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getObject("payment_id", UUID.class),
                rs.getInt("assignments"),
                instant(rs, "created_at"),
                rs.getLong("version"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
