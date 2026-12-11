package org.myorg.dispatchpay.imports;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.myorg.dispatchpay.customer.CustomerRules;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.receivable.Receivables;
import org.myorg.dispatchpay.receivable.Receivables.ImportedInvoice;
import org.myorg.dispatchpay.receivable.Receivables.InvoicingCustomer;
import org.springframework.stereotype.Component;

/**
 * Invoice rows of the external accounting system: {@code customer} (username), {@code number},
 * {@code invoiceDate} and {@code goodsAmount} required; {@code dueDate} (the invoice date plus the
 * customer's payment terms by default), {@code discountAmount}, {@code taxAmount},
 * {@code otherCharges} and {@code note} optional. Amounts are paise; the invoice total is goods less
 * discount plus tax and other charges. Imports only create: a number that already exists, or
 * appears twice in the file, is an error, so importing the same file again adds nothing. An invoice
 * dated on or before its customer's opening balance is refused, because that balance already
 * counts it.
 */
@Component
class InvoiceRows implements RowRules {

    private static final int NOTE_MAX = 500;
    private static final int NUMBER_MAX = 40;

    /** Each value is {@code null} when its cell is blank or invalid, so the others are still checked. */
    private record Parsed(String customer, String number, LocalDate invoiceDate, LocalDate dueDate, Long goods,
            Long discount, Long tax, Long other, String note) {
    }

    private record Resolved(RowReader reader, ImportedInvoice invoice) {
    }

    private final Receivables receivables;

    InvoiceRows(Receivables receivables) {
        this.receivables = receivables;
    }

    @Override
    public ImportType type() {
        return ImportType.INVOICES;
    }

    @Override
    public List<List<RowError>> validate(BusinessAccess access, Context context, List<Row> rows) {
        return resolve(access, rows).stream().map(row -> row.reader().errors()).toList();
    }

    @Override
    public List<UUID> commit(BusinessAccess access, Context context, List<Row> rows) {
        List<ImportedInvoice> invoices = new ArrayList<>();
        List<Resolved> resolved = resolve(access, rows);
        for (int i = 0; i < rows.size(); i++) {
            if (resolved.get(i).invoice() == null) {
                throw new IllegalStateException("Row " + rows.get(i).number() + " is not valid");
            }
            invoices.add(resolved.get(i).invoice());
        }
        return receivables.createImportedInvoices(access.businessId(), access.membershipId(), context.importId(),
                invoices);
    }

    private List<Resolved> resolve(BusinessAccess access, List<Row> rows) {
        UUID businessId = access.businessId();
        List<RowReader> readers = new ArrayList<>();
        List<Parsed> parsed = new ArrayList<>();
        for (Row row : rows) {
            RowReader reader = new RowReader(row.values());
            readers.add(reader);
            parsed.add(parse(reader));
        }
        Map<String, InvoicingCustomer> byUsername = receivables.customersByUsername(businessId,
                parsed.stream().map(Parsed::customer).filter(Objects::nonNull).toList());
        Set<String> taken = receivables.takenNumbers(businessId,
                parsed.stream().map(Parsed::number).filter(Objects::nonNull).toList());
        Map<UUID, LocalDate> openings = receivables.openingDates(businessId,
                byUsername.values().stream().map(InvoicingCustomer::id).toList());

        Map<String, Integer> firstRow = new HashMap<>();
        List<Resolved> resolved = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Parsed row = parsed.get(i);
            RowReader reader = readers.get(i);
            InvoicingCustomer customer = row.customer() == null ? null : byUsername.get(row.customer());
            if (row.customer() != null && customer == null) {
                reader.error("customer", RowError.UNKNOWN_CUSTOMER, "No customer has this username");
            }
            if (row.number() != null) {
                String key = row.number().toLowerCase(Locale.ROOT);
                Integer first = firstRow.putIfAbsent(key, rows.get(i).number());
                if (first != null) {
                    reader.error("number", RowError.DUPLICATE_IN_FILE, "Same invoice number as row " + first);
                } else if (taken.contains(key)) {
                    reader.error("number", RowError.ALREADY_EXISTS, "An invoice with this number already exists");
                }
            }
            if (row.invoiceDate() != null && row.dueDate() != null && row.dueDate().isBefore(row.invoiceDate())) {
                reader.error("dueDate", RowError.OUT_OF_RANGE, "dueDate must not be before invoiceDate");
            }
            long goods = row.goods() == null ? 0 : row.goods();
            long discount = row.discount() == null ? 0 : row.discount();
            long tax = row.tax() == null ? 0 : row.tax();
            long other = row.other() == null ? 0 : row.other();
            if (row.goods() != null && discount > goods) {
                reader.error("discountAmount", RowError.OUT_OF_RANGE, "discountAmount must not exceed goodsAmount");
            }
            long total = goods - discount + tax + other;
            if (row.goods() != null && discount <= goods && (total <= 0 || total > Receivables.AMOUNT_MAX)) {
                reader.error(null, RowError.OUT_OF_RANGE, "The invoice total must be between 1 and "
                        + Receivables.AMOUNT_MAX + " paise");
            }
            LocalDate opening = customer == null ? null : openings.get(customer.id());
            if (opening != null && row.invoiceDate() != null && !row.invoiceDate().isAfter(opening)) {
                reader.error("invoiceDate", RowError.COVERED_BY_OPENING_BALANCE, "The opening balance of this"
                        + " customer as of " + opening + " already covers invoices dated on or before it");
            }
            ImportedInvoice invoice = reader.valid() && customer != null && row.goods() != null
                    ? new ImportedInvoice(rows.get(i).number(), customer.id(), customer.paymentTermsDays(),
                            row.number(), row.invoiceDate(), row.dueDate(), goods, discount, tax, other, row.note())
                    : null;
            resolved.add(new Resolved(reader, invoice));
        }
        return resolved;
    }

    private static Parsed parse(RowReader row) {
        String customer = row.required("customer", 60);
        if (customer != null) {
            customer = CustomerRules.username(customer);
            if (customer == null) {
                row.error("customer", RowError.INVALID_FORMAT, CustomerRules.USERNAME_MESSAGE);
            }
        }
        String number = row.required("number", NUMBER_MAX);
        LocalDate invoiceDate = null;
        if (row.text("invoiceDate") == null) {
            row.error("invoiceDate", RowError.REQUIRED, "invoiceDate is required");
        } else {
            invoiceDate = row.date("invoiceDate");
        }
        LocalDate dueDate = row.date("dueDate");
        Long goods = null;
        if (row.text("goodsAmount") == null) {
            row.error("goodsAmount", RowError.REQUIRED, "goodsAmount is required");
        } else {
            goods = row.wholeNumber("goodsAmount", 0, Receivables.AMOUNT_MAX);
        }
        Long discount = row.wholeNumber("discountAmount", 0, Receivables.AMOUNT_MAX);
        Long tax = row.wholeNumber("taxAmount", 0, Receivables.AMOUNT_MAX);
        Long other = row.wholeNumber("otherCharges", 0, Receivables.AMOUNT_MAX);
        String note = row.optional("note", NOTE_MAX);
        return new Parsed(customer, number, invoiceDate, dueDate, goods, discount, tax, other, note);
    }
}
