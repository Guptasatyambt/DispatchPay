package org.myorg.dispatchpay.imports;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.payment.BankStatements;
import org.myorg.dispatchpay.payment.BankStatements.StatementLine;
import org.myorg.dispatchpay.payment.StatementDirection;
import org.myorg.dispatchpay.receivable.Receivables;
import org.springframework.stereotype.Component;

/**
 * Lines of one bank account's statement in the DispatchPay template, oldest first: {@code txnDate},
 * {@code description}, and exactly one of {@code credit} or {@code debit} (paise) required;
 * {@code valueDate}, {@code reference} (the bank's transaction id, UTR or cheque number) and
 * {@code balance} (paise after the line, may be negative) optional. When the file has a balance
 * column every row needs one, and each must equal the previous balance plus the credit less the
 * debit. A reference may appear once per direction in a file; a line the account already has (same
 * reference and direction) is valid and skipped at commit, so replaying a statement adds nothing.
 */
@Component
class StatementRows implements RowRules {

    private static final Pattern SIGNED_WHOLE_NUMBER = Pattern.compile("-?[0-9]{1,18}");

    /** Each value is {@code null} when its cell is blank or invalid, so the others are still checked. */
    private record Parsed(LocalDate txnDate, LocalDate valueDate, String description, String reference, Long credit,
            Long debit, Long balance) {
    }

    private record Resolved(RowReader reader, StatementLine line) {
    }

    private final BankStatements statements;

    StatementRows(BankStatements statements) {
        this.statements = statements;
    }

    @Override
    public ImportType type() {
        return ImportType.BANK_STATEMENT;
    }

    @Override
    public List<List<RowError>> validate(BusinessAccess access, Context context, List<Row> rows) {
        return resolve(access, context, rows).stream().map(row -> row.reader().errors()).toList();
    }

    @Override
    public List<UUID> commit(BusinessAccess access, Context context, List<Row> rows) {
        List<StatementLine> lines = new ArrayList<>();
        List<Resolved> resolved = resolve(access, context, rows);
        for (int i = 0; i < rows.size(); i++) {
            if (resolved.get(i).line() == null) {
                throw new IllegalStateException("Row " + rows.get(i).number() + " is not valid");
            }
            lines.add(resolved.get(i).line());
        }
        return statements.importLines(access, context.importId(), context.bankAccountId(), lines);
    }

    private List<Resolved> resolve(BusinessAccess access, Context context, List<Row> rows) {
        boolean importable = statements.importable(access.businessId(), context.bankAccountId());
        boolean balances = !rows.isEmpty() && rows.getFirst().values().containsKey("balance");
        Map<String, Integer> firstRow = new HashMap<>();
        List<Resolved> resolved = new ArrayList<>();
        Parsed previous = null;
        for (Row row : rows) {
            RowReader reader = new RowReader(row.values());
            Parsed parsed = parse(reader, balances);
            if (!importable) {
                reader.error(null, RowError.BANK_ACCOUNT_UNAVAILABLE,
                        "The bank account is archived or no longer exists");
            }
            if (parsed.reference() != null && (parsed.credit() != null || parsed.debit() != null)) {
                String direction = parsed.credit() != null ? "CREDIT" : "DEBIT";
                String key = direction + "|" + parsed.reference().toUpperCase(Locale.ROOT);
                Integer first = firstRow.putIfAbsent(key, row.number());
                if (first != null) {
                    reader.error("reference", RowError.DUPLICATE_IN_FILE,
                            "Same reference and direction as row " + first);
                }
            }
            if (previous != null && previous.txnDate() != null && parsed.txnDate() != null
                    && parsed.txnDate().isBefore(previous.txnDate())) {
                reader.error("txnDate", RowError.OUT_OF_ORDER,
                        "Rows must be oldest first; this row is dated before the row above it");
            }
            if (previous != null && previous.balance() != null && parsed.balance() != null
                    && (parsed.credit() != null || parsed.debit() != null)) {
                long expected = previous.balance() + (parsed.credit() == null ? 0 : parsed.credit())
                        - (parsed.debit() == null ? 0 : parsed.debit());
                if (expected != parsed.balance()) {
                    reader.error("balance", RowError.BALANCE_MISMATCH, "balance should be " + expected
                            + ": the balance above plus credit less debit");
                }
            }
            previous = parsed;
            StatementLine line = reader.valid()
                    ? new StatementLine(row.number(), parsed.txnDate(), parsed.valueDate(), parsed.description(),
                            parsed.reference(),
                            parsed.credit() != null ? StatementDirection.CREDIT : StatementDirection.DEBIT,
                            parsed.credit() != null ? parsed.credit() : parsed.debit(), parsed.balance())
                    : null;
            resolved.add(new Resolved(reader, line));
        }
        return resolved;
    }

    private static Parsed parse(RowReader row, boolean balances) {
        LocalDate txnDate = null;
        if (row.text("txnDate") == null) {
            row.error("txnDate", RowError.REQUIRED, "txnDate is required");
        } else {
            txnDate = row.date("txnDate");
        }
        LocalDate valueDate = row.date("valueDate");
        String description = row.required("description", BankStatements.DESCRIPTION_MAX);
        String reference = row.optional("reference", BankStatements.REFERENCE_MAX);
        Long credit = row.wholeNumber("credit", 0, Receivables.AMOUNT_MAX);
        Long debit = row.wholeNumber("debit", 0, Receivables.AMOUNT_MAX);
        boolean hasCredit = credit != null && credit > 0;
        boolean hasDebit = debit != null && debit > 0;
        boolean amountsReadable = (row.text("credit") == null || credit != null)
                && (row.text("debit") == null || debit != null);
        if (hasCredit == hasDebit && amountsReadable) {
            row.error(null, RowError.INVALID_FORMAT, "Exactly one of credit and debit must be more than 0");
        }
        Long balance = null;
        String balanceText = row.text("balance");
        if (balances && balanceText == null) {
            row.error("balance", RowError.REQUIRED, "balance is required on every row when the file has the column");
        } else if (balanceText != null) {
            if (SIGNED_WHOLE_NUMBER.matcher(balanceText).matches()) {
                balance = Long.parseLong(balanceText);
            } else {
                row.error("balance", RowError.INVALID_NUMBER, "balance must be a whole number of paise, like -1500");
            }
        }
        return new Parsed(txnDate, valueDate, description, reference, hasCredit && !hasDebit ? credit : null,
                hasDebit && !hasCredit ? debit : null, balance);
    }
}
