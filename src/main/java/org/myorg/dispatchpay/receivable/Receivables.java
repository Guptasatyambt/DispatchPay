package org.myorg.dispatchpay.receivable;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditSource;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.receivable.ReceivableRepository.ChargeRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.InvoiceRow;
import org.myorg.dispatchpay.receivable.ReceivableRepository.NewInvoice;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What other modules need from receivables: a customer's balance (for the order credit check),
 * opening balances given with a customer, and invoices from an import. It depends on nothing but its
 * own tables, so customers, orders and imports can use it without depending on invoicing.
 *
 * <p>A customer's opening balance is what they owed when added, as of a date. It is recorded at most
 * once, and never together with an invoice of the same customer dated on or before that date, so
 * nothing is counted twice.
 */
@Component
public class Receivables {

    static final String RESOURCE = "invoice";

    /** The largest amount in paise, as for orders. */
    public static final long AMOUNT_MAX = 1_000_000_000_000_000L;

    /** @param amount paise owed, greater than zero */
    public record OpeningBalance(long amount, LocalDate asOfDate) {
    }

    /**
     * A validated invoice row of an import.
     *
     * @param dueDate {@code null}: the invoice date plus the customer's payment terms
     */
    public record ImportedInvoice(int rowNumber, UUID customerId, Integer paymentTermsDays, String number,
            LocalDate invoiceDate, LocalDate dueDate, long goodsAmount, long discountAmount, long taxAmount,
            long otherCharges, String note) {
    }

    private final ReceivableRepository repository;
    private final AuditWriter audit;
    private final Clock clock;

    Receivables(ReceivableRepository repository, AuditWriter audit, Clock clock) {
        this.repository = repository;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * What the customer owes in paise: every invoice less every approved credit note and adjustment and
     * every settled payment. Negative when they paid in advance.
     */
    @Transactional(readOnly = true)
    public long customerBalance(UUID businessId, UUID customerId) {
        return repository.customerBalance(businessId, customerId);
    }

    @Transactional(readOnly = true)
    public Optional<OpeningBalance> openingBalance(UUID businessId, UUID customerId) {
        LocalDate asOf = repository.openingDates(businessId, List.of(customerId)).get(customerId);
        if (asOf == null) {
            return Optional.empty();
        }
        return repository.searchInvoices(businessId, new ReceivableRepository.InvoiceFilter(customerId,
                        InvoiceKind.OPENING_BALANCE, null, false, null, null, null, null, null, null), null, 1)
                .stream().findFirst()
                .map(row -> new OpeningBalance(row.totalAmount(), row.invoiceDate()));
    }

    /** The as-of date of each given customer's opening balance, for those that have one. */
    @Transactional(readOnly = true)
    public Map<UUID, LocalDate> openingDates(UUID businessId, Collection<UUID> customerIds) {
        return repository.openingDates(businessId, customerIds);
    }

    /** A customer as invoicing needs it; {@code paymentTermsDays} {@code null} without terms. */
    public record InvoicingCustomer(UUID id, Integer paymentTermsDays) {
    }

    /** Customers of the business by their (lower-case) usernames, for those that exist. */
    @Transactional(readOnly = true)
    public Map<String, InvoicingCustomer> customersByUsername(UUID businessId, Collection<String> usernames) {
        Map<String, InvoicingCustomer> found = new LinkedHashMap<>();
        repository.findCustomersByUsername(businessId, usernames).forEach((username, customer) ->
                found.put(username, new InvoicingCustomer(customer.id(), customer.paymentTermsDays())));
        return found;
    }

    /** Which invoice numbers (compared ignoring case) are already used; returned lower-case. */
    @Transactional(readOnly = true)
    public Set<String> takenNumbers(UUID businessId, Collection<String> numbers) {
        return repository.takenNumbers(businessId, numbers);
    }

    /** The checks of an opening balance's own fields; {@code null} when it is valid. */
    public static String openingProblem(OpeningBalance opening) {
        if (opening.asOfDate() == null) {
            return "openingBalance.asOfDate is required";
        }
        if (opening.amount() <= 0 || opening.amount() > AMOUNT_MAX) {
            return "openingBalance.amount must be between 1 and " + AMOUNT_MAX + " paise";
        }
        return null;
    }

    /**
     * Records what a customer owed when added. {@code initiatorMembershipId} is the member who gave
     * it; {@code imported} marks a customer import, audited as system work. Refused when the customer
     * already has an opening balance or an invoice dated on or before {@code asOfDate}. Runs inside
     * the caller's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID recordOpeningBalance(UUID businessId, UUID initiatorMembershipId, boolean imported, UUID customerId,
            OpeningBalance opening) {
        String problem = openingProblem(opening);
        if (problem != null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, problem);
        }
        if (repository.openingDates(businessId, List.of(customerId)).containsKey(customerId)) {
            throw new ApiException(ErrorCode.CONFLICT, "This customer already has an opening balance");
        }
        Optional<LocalDate> covered = repository.invoiceOnOrBefore(businessId, customerId, opening.asOfDate());
        if (covered.isPresent()) {
            throw new ApiException(ErrorCode.CONFLICT, "This customer has an invoice dated " + covered.get()
                    + ", on or before " + opening.asOfDate() + "; an opening balance as of that date would count it"
                    + " twice");
        }
        UUID id = UUID.randomUUID();
        repository.insertInvoice(businessId, new NewInvoice(id, customerId, InvoiceKind.OPENING_BALANCE,
                imported ? InvoiceSource.IMPORTED : InvoiceSource.MANUAL, null, opening.asOfDate(),
                opening.asOfDate(), opening.amount(), 0, List.of(), null, null, null), initiatorMembershipId, now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("kind", new AuditChange(null, InvoiceKind.OPENING_BALANCE.name()));
        changes.put("customerId", new AuditChange(null, customerId));
        changes.put("asOfDate", new AuditChange(null, opening.asOfDate()));
        changes.put("totalAmount", new AuditChange(null, opening.amount()));
        audit.append(imported
                ? AuditEvent.system(businessId, initiatorMembershipId, AuditSource.IMPORT, "invoice.opening-balance",
                        RESOURCE, id, changes)
                : AuditEvent.manual(businessId, initiatorMembershipId, "invoice.opening-balance", RESOURCE, id,
                        changes));
        return id;
    }

    /**
     * Creates the invoices of a validated import, attributed to the system with the committing member
     * as initiator. A tax amount and other charges become the invoice's charges. Runs inside the
     * import's commit transaction; the unique number and import-row keys refuse duplicates there too.
     *
     * @return the created invoice ids, in the order given
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> createImportedInvoices(UUID businessId, UUID initiatorMembershipId, UUID importId,
            List<ImportedInvoice> invoices) {
        Instant now = now();
        List<UUID> ids = new ArrayList<>();
        for (ImportedInvoice invoice : invoices) {
            List<ChargeRow> charges = new ArrayList<>();
            if (invoice.taxAmount() > 0) {
                charges.add(new ChargeRow(ChargeType.TAX, "Tax", invoice.taxAmount()));
            }
            if (invoice.otherCharges() > 0) {
                charges.add(new ChargeRow(ChargeType.OTHER, "Other charges", invoice.otherCharges()));
            }
            UUID id = UUID.randomUUID();
            LocalDate dueDate = invoice.dueDate() != null
                    ? invoice.dueDate()
                    : dueDate(invoice.invoiceDate(), invoice.paymentTermsDays());
            NewInvoice row = new NewInvoice(id, invoice.customerId(), InvoiceKind.INVOICE, InvoiceSource.IMPORTED,
                    invoice.number(), invoice.invoiceDate(), dueDate, invoice.goodsAmount(), invoice.discountAmount(),
                    charges, invoice.note(), importId, invoice.rowNumber());
            repository.insertInvoice(businessId, row, initiatorMembershipId, now);
            Map<String, AuditChange> changes = new LinkedHashMap<>();
            changes.put("importId", new AuditChange(null, importId));
            changes.put("rowNumber", new AuditChange(null, invoice.rowNumber()));
            changes.put("customerId", new AuditChange(null, invoice.customerId()));
            changes.put("number", new AuditChange(null, invoice.number()));
            changes.put("invoiceDate", new AuditChange(null, invoice.invoiceDate()));
            changes.put("totalAmount", new AuditChange(null, row.totalAmount()));
            audit.append(AuditEvent.system(businessId, initiatorMembershipId, AuditSource.IMPORT, "invoice.import",
                    RESOURCE, id, changes));
            ids.add(id);
        }
        return ids;
    }

    /** The invoice date plus the payment terms; the invoice date itself without terms. */
    static LocalDate dueDate(LocalDate invoiceDate, Integer paymentTermsDays) {
        return paymentTermsDays == null ? invoiceDate : invoiceDate.plusDays(paymentTermsDays);
    }

    /**
     * An invoice's outstanding amount, for allocating payments to it.
     *
     * @param number {@code null} for an opening balance
     */
    public record InvoiceBalance(UUID id, UUID customerId, String number, long outstanding) {
    }

    /**
     * Locks the given invoices of the business until the transaction ends, in id order (the same order
     * every allocation uses, so concurrent allocations cannot deadlock), and returns what each has
     * outstanding under its lock. Invoices not of this business are left out.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<UUID, InvoiceBalance> lockInvoices(UUID businessId, Collection<UUID> invoiceIds) {
        Map<UUID, InvoiceBalance> locked = new LinkedHashMap<>();
        for (UUID invoiceId : invoiceIds.stream().sorted().distinct().toList()) {
            if (repository.lockInvoice(businessId, invoiceId)) {
                InvoiceRow row = repository.findInvoice(businessId, invoiceId).orElseThrow();
                locked.put(invoiceId, new InvoiceBalance(row.id(), row.customerId(), row.number(),
                        row.outstanding()));
            }
        }
        return locked;
    }

    /** The invoice's outstanding amount under its lock; for credit notes and adjustments. */
    InvoiceRow lockedInvoice(UUID businessId, UUID invoiceId) {
        if (!repository.lockInvoice(businessId, invoiceId)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Invoice not found");
        }
        return repository.findInvoice(businessId, invoiceId).orElseThrow();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
