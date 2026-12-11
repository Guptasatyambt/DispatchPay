package org.myorg.dispatchpay.payment;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.payment.BankRepository.AccountRow;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The business's own bank accounts, which statements are imported into. Only the owner adds or
 * archives one; members with {@link Permission#STATEMENT_IMPORT} or {@link Permission#PAYMENT_READ}
 * read them. Only the last four digits of an account number are kept.
 */
@Service
public class BankAccountService {

    public static final int NAME_MAX = 60;
    public static final int BANK_NAME_MAX = 100;

    static final String RESOURCE = "bank-account";
    private static final Pattern LAST4 = Pattern.compile("[0-9]{4}");

    /** @param name what the business calls the account, like "HDFC current" */
    public record NewBankAccount(String name, String bankName, String accountLast4) {
    }

    public record BankAccountView(UUID id, String name, String bankName, String accountLast4, boolean archived,
            Instant createdAt, long version) {
    }

    private final BankRepository bank;
    private final AuditWriter audit;
    private final Clock clock;

    public BankAccountService(BankRepository bank, AuditWriter audit, Clock clock) {
        this.bank = bank;
        this.audit = audit;
        this.clock = clock;
    }

    /** Runs inside the idempotent command's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public BankAccountView create(BusinessAccess access, NewBankAccount command) {
        access.requireOwner();
        String name = CashReceiptService.text("name", command.name(), NAME_MAX);
        if (name == null) {
            throw invalid("name is required");
        }
        String bankName = CashReceiptService.text("bankName", command.bankName(), BANK_NAME_MAX);
        if (bankName == null) {
            throw invalid("bankName is required");
        }
        String last4 = command.accountLast4() == null ? null : command.accountLast4().strip();
        if (last4 == null || !LAST4.matcher(last4).matches()) {
            throw invalid("accountLast4 must be the last 4 digits of the account number");
        }
        UUID id = UUID.randomUUID();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try {
            bank.insertAccount(access.businessId(), id, name, bankName, last4, access.membershipId(), now);
        } catch (DuplicateKeyException taken) {
            throw new ApiException(ErrorCode.DUPLICATE_BANK_ACCOUNT, "A bank account named " + name
                    + " already exists");
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("name", new AuditChange(null, name));
        changes.put("bankName", new AuditChange(null, bankName));
        changes.put("accountLast4", new AuditChange(null, last4));
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "bank-account.create", RESOURCE,
                id, changes));
        return view(bank.findAccount(access.businessId(), id).orElseThrow());
    }

    /** Stops new imports into the account; its lines and credits stay. Runs inside the idempotent command. */
    @Transactional(propagation = Propagation.MANDATORY)
    public BankAccountView archive(BusinessAccess access, UUID id) {
        access.requireOwner();
        AccountRow account = bank.lockAccount(access.businessId(), id).orElseThrow(BankAccountService::notFound);
        if (!account.archived()) {
            bank.archiveAccount(id, clock.instant().truncatedTo(ChronoUnit.MICROS));
            audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "bank-account.archive",
                    RESOURCE, id, Map.of("archived", new AuditChange(false, true))));
        }
        return view(bank.findAccount(access.businessId(), id).orElseThrow());
    }

    @Transactional(readOnly = true)
    public List<BankAccountView> list(BusinessAccess access, boolean includeArchived) {
        requireRead(access);
        return bank.accounts(access.businessId(), includeArchived).stream().map(BankAccountService::view).toList();
    }

    @Transactional(readOnly = true)
    public BankAccountView get(BusinessAccess access, UUID id) {
        requireRead(access);
        return view(bank.findAccount(access.businessId(), id).orElseThrow(BankAccountService::notFound));
    }

    private static void requireRead(BusinessAccess access) {
        if (!access.isOwner() && !access.has(Permission.STATEMENT_IMPORT)) {
            access.require(Permission.PAYMENT_READ);
        }
    }

    private static BankAccountView view(AccountRow row) {
        return new BankAccountView(row.id(), row.name(), row.bankName(), row.accountLast4(), row.archived(),
                row.createdAt(), row.version());
    }

    private static ApiException invalid(String message) {
        return PaymentClaimService.invalid(message);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Bank account not found");
    }
}
