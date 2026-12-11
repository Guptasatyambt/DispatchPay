package org.myorg.dispatchpay.payment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditSource;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.payment.BankRepository.AccountRow;
import org.myorg.dispatchpay.payment.BankRepository.ChequePaymentRef;
import org.myorg.dispatchpay.payment.BankRepository.ImportCounts;
import org.myorg.dispatchpay.payment.BankRepository.LineRef;
import org.myorg.dispatchpay.payment.BankRepository.NewCredit;
import org.myorg.dispatchpay.payment.BankRepository.NewLine;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What a bank statement import may do with the payment module (M09.S08). Each statement line is
 * stored once per account: a line whose reference the account already has in the same direction is
 * skipped, so importing an overlapping statement again adds nothing. Each new credit line becomes a
 * verified bank credit: {@code LINKED} when a cleared cheque carries its reference and amount,
 * {@code NEEDS_REVIEW} when it may repeat a credit already imported (no reference and the same date,
 * amount and description on this account, or its reference on another account), otherwise
 * {@code UNASSIGNED}.
 */
@Service
public class BankStatements {

    public static final int DESCRIPTION_MAX = 500;
    public static final int REFERENCE_MAX = 64;

    static final String CREDIT_RESOURCE = "bank-credit";
    static final String CREDIT_SERIES = "BC";

    /**
     * One validated statement row; amounts in paise.
     *
     * @param balance the account balance after the line, when the statement gives it
     */
    public record StatementLine(int rowNumber, LocalDate txnDate, LocalDate valueDate, String description,
            String reference, StatementDirection direction, long amount, Long balance) {
    }

    /** How the lines of one import landed. */
    public record ImportResult(long credits, long debits, long needsReview, long linkedToCheques) {
    }

    private final BankRepository bank;
    private final PaymentClaimRepository claims;
    private final AuditWriter audit;
    private final Clock clock;

    public BankStatements(BankRepository bank, PaymentClaimRepository claims, AuditWriter audit, Clock clock) {
        this.bank = bank;
        this.claims = claims;
        this.audit = audit;
        this.clock = clock;
    }

    /** Whether statements can be imported into the account: one of this business, not archived. */
    @Transactional(readOnly = true)
    public boolean importable(UUID businessId, UUID bankAccountId) {
        return bankAccountId != null && bank.findAccount(businessId, bankAccountId)
                .filter(account -> !account.archived())
                .isPresent();
    }

    /** {@code 422} unless statements can be imported into the account. */
    @Transactional(readOnly = true)
    public void requireImportable(BusinessAccess access, UUID bankAccountId) {
        if (bankAccountId == null) {
            throw PaymentClaimService.invalid("bankAccountId is required");
        }
        AccountRow account = bank.findAccount(access.businessId(), bankAccountId)
                .orElseThrow(() -> PaymentClaimService.invalid("bankAccountId: bank account not found"));
        if (account.archived()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Bank account " + account.name()
                    + " is archived; statements can no longer be imported into it");
        }
    }

    /**
     * Stores the import's lines and creates their credits. Runs in the import's commit transaction,
     * attributed to the committing member. Returns, in row order, each row's line: the new one, or
     * the account's existing line with its reference.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> importLines(BusinessAccess access, UUID importId, UUID bankAccountId,
            List<StatementLine> lines) {
        UUID businessId = access.businessId();
        AccountRow account = bank.lockAccount(businessId, bankAccountId)
                .filter(row -> !row.archived())
                .orElseThrow(() -> new IllegalStateException("Bank account " + bankAccountId + " is not importable"));
        List<String> fingerprints = lines.stream().map(BankStatements::fingerprint).toList();
        List<LineRef> earlier = bank.possibleRepeats(businessId, bankAccountId,
                lines.stream().map(StatementLine::reference).filter(Objects::nonNull).toList(),
                fingerprints.stream().distinct().toList());
        Map<String, LineRef> sameAccount = new LinkedHashMap<>();
        Map<String, LineRef> otherAccount = new LinkedHashMap<>();
        Map<String, LineRef> byFingerprint = new LinkedHashMap<>();
        for (LineRef line : earlier) {
            if (line.reference() != null && line.bankAccountId().equals(bankAccountId)) {
                sameAccount.putIfAbsent(key(line.direction(), line.reference()), line);
            } else if (line.reference() != null) {
                otherAccount.putIfAbsent(line.reference().toUpperCase(Locale.ROOT), line);
            }
            if (line.bankAccountId().equals(bankAccountId)) {
                byFingerprint.putIfAbsent(line.fingerprint(), line);
            }
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            StatementLine line = lines.get(i);
            if (line.reference() != null) {
                LineRef existing = sameAccount.get(key(line.direction(), line.reference()));
                if (existing != null) {
                    ids.add(existing.id());
                    continue;
                }
            }
            UUID lineId = UUID.randomUUID();
            bank.insertLine(businessId, new NewLine(lineId, bankAccountId, importId, line.rowNumber(), line.txnDate(),
                    line.valueDate(), line.description(), line.reference(), line.direction(), line.amount(),
                    line.balance(), fingerprints.get(i)), now);
            ids.add(lineId);
            if (line.direction() == StatementDirection.CREDIT) {
                createCredit(access, account, importId, lineId, line, fingerprints.get(i), otherAccount,
                        byFingerprint, now);
            }
        }
        return ids;
    }

    /** How the lines of a committed import landed. */
    @Transactional(readOnly = true)
    public ImportResult result(UUID businessId, UUID importId) {
        ImportCounts counts = bank.importCounts(businessId, importId);
        return new ImportResult(counts.credits(), counts.debits(), counts.needsReview(), counts.linked());
    }

    private void createCredit(BusinessAccess access, AccountRow account, UUID importId, UUID lineId,
            StatementLine line, String fingerprint, Map<String, LineRef> otherAccount,
            Map<String, LineRef> byFingerprint, Instant now) {
        UUID businessId = access.businessId();
        String reviewReason = null;
        if (line.reference() != null) {
            LineRef elsewhere = otherAccount.get(line.reference().toUpperCase(Locale.ROOT));
            if (elsewhere != null) {
                reviewReason = "Reference " + line.reference() + " was also imported on another bank account"
                        + (elsewhere.creditNumber() == null ? "" : " as " + elsewhere.creditNumber());
            }
        } else {
            LineRef same = byFingerprint.get(fingerprint);
            if (same != null) {
                reviewReason = "Same date, amount and description as a line imported earlier"
                        + (same.creditNumber() == null ? "" : " (" + same.creditNumber() + ")");
            }
        }
        ChequePaymentRef cheque = reviewReason != null || line.reference() == null ? null
                : bank.lockUnlinkedChequePayment(businessId, line.reference())
                        .filter(payment -> payment.amount() == line.amount())
                        .orElse(null);
        BankCreditStatus status = reviewReason != null ? BankCreditStatus.NEEDS_REVIEW
                : cheque != null ? BankCreditStatus.LINKED : BankCreditStatus.UNASSIGNED;

        UUID id = UUID.randomUUID();
        String number = "%s-%06d".formatted(CREDIT_SERIES, claims.nextNumber(businessId, CREDIT_SERIES));
        // Inserted unassigned, then linked: a linked credit needs its payment.
        bank.insertCredit(businessId, new NewCredit(id, number, account.id(), lineId, line.amount(), line.txnDate(),
                line.reference(), line.description(), cheque != null ? BankCreditStatus.UNASSIGNED : status,
                reviewReason), now);
        if (cheque != null) {
            bank.link(id, cheque.id(), now);
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, status.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("bankAccountId", new AuditChange(null, account.id()));
        changes.put("importId", new AuditChange(null, importId));
        changes.put("amount", new AuditChange(null, line.amount()));
        changes.put("txnDate", new AuditChange(null, line.txnDate()));
        if (line.reference() != null) {
            changes.put("reference", new AuditChange(null, line.reference()));
        }
        if (reviewReason != null) {
            changes.put("reviewReason", new AuditChange(null, reviewReason));
        }
        if (cheque != null) {
            changes.put("paymentId", new AuditChange(null, cheque.id()));
        }
        audit.append(AuditEvent.system(businessId, access.membershipId(), AuditSource.IMPORT, "bank-credit.import",
                CREDIT_RESOURCE, id, changes));
    }

    /** sha256 of the date, direction, amount and the description lower-cased with spacing collapsed. */
    static String fingerprint(StatementLine line) {
        String description = line.description().strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        String raw = line.txnDate() + "|" + line.direction() + "|" + line.amount() + "|" + description;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String key(StatementDirection direction, String reference) {
        return direction + "|" + reference.toUpperCase(Locale.ROOT);
    }
}
