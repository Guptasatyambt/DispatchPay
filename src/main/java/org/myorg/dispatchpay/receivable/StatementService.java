package org.myorg.dispatchpay.receivable;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.receivable.ReceivableRepository.CustomerRef;
import org.myorg.dispatchpay.receivable.ReceivableRepository.EntryRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A customer's account over a period: what they owed before it, every invoice (debit), approved
 * credit note or adjustment (credit), payment received (credit) and payment reversal (debit) in it
 * with the running balance, and what they owe at its end. Pending or rejected credits never appear.
 * Allocations only move amounts between invoices, so they are not entries. Needs
 * {@link Permission#CUSTOMER_RECEIVABLES_READ}.
 */
@Service
public class StatementService {

    /**
     * @param type    {@code OPENING_BALANCE}, {@code INVOICE}, {@code CREDIT_NOTE},
     *                {@code ADJUSTMENT_<type>} (for example {@code ADJUSTMENT_TDS}),
     *                {@code <kind>_RECEIPT} or {@code <kind>_RECEIPT_REVERSAL} (for example
     *                {@code CASH_RECEIPT}, {@code CHEQUE_RECEIPT} on the date a cheque cleared,
     *                {@code BANK_CREDIT_RECEIPT} on the credit's date); a reversal
     *                (a receipt reversed, a cleared cheque returned, a credit unassigned) carries its
     *                receipt's number
     * @param balance owed after this entry
     */
    public record StatementEntry(LocalDate date, String type, UUID id, String number, long debit, long credit,
            long balance) {
    }

    /**
     * Amounts in paise. {@code closingBalance = openingBalance + totalDebit - totalCredit}.
     *
     * @param from {@code null}: from the first entry
     */
    public record Statement(UUID customerId, String customerName, LocalDate from, LocalDate to, long openingBalance,
            List<StatementEntry> entries, long totalDebit, long totalCredit, long closingBalance) {
    }

    private final ReceivableRepository repository;
    private final Clock clock;

    public StatementService(ReceivableRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /**
     * @param from first date included; {@code null} for the whole history
     * @param to   last date included; today in the business's time zone when {@code null}
     */
    @Transactional(readOnly = true)
    public Statement statement(BusinessAccess access, UUID customerId, LocalDate from, LocalDate to) {
        access.require(Permission.CUSTOMER_RECEIVABLES_READ);
        UUID businessId = access.businessId();
        CustomerRef customer = repository.findCustomer(businessId, customerId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Customer not found"));
        LocalDate end = to != null
                ? to
                : LocalDate.ofInstant(clock.instant(), ZoneId.of(repository.businessTimezone(businessId)));
        if (from != null && from.isAfter(end)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "from must not be after to");
        }
        long opening = 0;
        long debit = 0;
        long credit = 0;
        List<StatementEntry> entries = new ArrayList<>();
        for (EntryRow row : repository.entries(businessId, customerId, end)) {
            if (from != null && row.date().isBefore(from)) {
                opening += row.debit() - row.credit();
                continue;
            }
            debit += row.debit();
            credit += row.credit();
            entries.add(new StatementEntry(row.date(), row.type(), row.id(), row.number(), row.debit(), row.credit(),
                    opening + debit - credit));
        }
        return new Statement(customer.id(), customer.name(), from, end, opening, entries, debit, credit,
                opening + debit - credit);
    }
}
