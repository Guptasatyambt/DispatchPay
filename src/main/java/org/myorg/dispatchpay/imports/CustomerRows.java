package org.myorg.dispatchpay.imports;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.myorg.dispatchpay.customer.CustomerRules;
import org.myorg.dispatchpay.customer.CustomerService;
import org.myorg.dispatchpay.customer.CustomerService.NewCustomer;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.receivable.Receivables;
import org.myorg.dispatchpay.receivable.Receivables.OpeningBalance;
import org.springframework.stereotype.Component;

/**
 * Customer rows: {@code username, name} required; {@code contactPerson, phone, address,
 * paymentTermsDays, creditLimit} (paise), {@code aliases} ({@code a|b}) and the previous balance
 * ({@code openingBalance} in paise with {@code openingBalanceAsOf}) optional. Terms and credit
 * need {@link Permission#CUSTOMER_RECEIVABLES_READ}, as in the API. Imports only create customers: a
 * username that already exists, or appears twice in the file, is an error. Names are never matched
 * or merged.
 */
@Component
class CustomerRows implements RowRules {

    /**
     * @param username the row's username when that cell is valid, so duplicates are found whatever else
     *                 is wrong
     * @param customer the whole row, only when every cell is valid
     */
    private record Parsed(String username, NewCustomer customer, List<String> aliases) {
    }

    private final CustomerService customers;

    CustomerRows(CustomerService customers) {
        this.customers = customers;
    }

    @Override
    public ImportType type() {
        return ImportType.CUSTOMERS;
    }

    @Override
    public List<List<RowError>> validate(BusinessAccess access, Context context, List<Row> rows) {
        List<RowReader> readers = new ArrayList<>();
        List<Parsed> parsed = new ArrayList<>();
        for (Row row : rows) {
            RowReader reader = new RowReader(row.values());
            readers.add(reader);
            parsed.add(parse(reader, access));
        }

        List<String> usernames = parsed.stream().map(Parsed::username).filter(Objects::nonNull).toList();
        Set<String> taken = customers.takenUsernames(access.businessId(), usernames);
        Map<String, Integer> firstRow = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            String username = parsed.get(i).username();
            if (username == null) {
                continue;
            }
            Integer first = firstRow.putIfAbsent(username, rows.get(i).number());
            if (first != null) {
                readers.get(i).error("username", RowError.DUPLICATE_IN_FILE, "Same username as row " + first);
            } else if (taken.contains(username)) {
                readers.get(i).error("username", RowError.ALREADY_EXISTS,
                        "A customer with this username already exists");
            }
        }
        return readers.stream().map(RowReader::errors).toList();
    }

    @Override
    public List<UUID> commit(BusinessAccess access, Context context, List<Row> rows) {
        List<UUID> ids = new ArrayList<>();
        for (Row row : rows) {
            Parsed parsed = parse(new RowReader(row.values()), access);
            if (parsed.customer() == null) {
                throw new IllegalStateException("Row " + row.number() + " is not valid");
            }
            ids.add(customers.createImported(access.businessId(), access.membershipId(), parsed.customer(),
                    parsed.aliases()));
        }
        return ids;
    }

    /** What a row describes; invalid cells are recorded on the reader. */
    private static Parsed parse(RowReader row, BusinessAccess access) {
        String username = row.required("username", 60);
        if (username != null) {
            username = CustomerRules.username(username);
            if (username == null) {
                row.error("username", RowError.INVALID_FORMAT, CustomerRules.USERNAME_MESSAGE);
            }
        }
        String name = row.required("name", CustomerRules.NAME_MAX);
        String contactPerson = row.optional("contactPerson", CustomerRules.CONTACT_MAX);
        String phone = row.optional("phone", CustomerRules.PHONE_MAX);
        if (phone != null && !CustomerRules.PHONE_PATTERN.matcher(phone).matches()) {
            row.error("phone", RowError.INVALID_FORMAT, CustomerRules.PHONE_MESSAGE);
        }
        String address = row.optional("address", CustomerRules.ADDRESS_MAX);
        Long terms = receivable(row, access, "paymentTermsDays", CustomerRules.TERMS_MAX);
        Long creditLimit = receivable(row, access, "creditLimit", CustomerRules.CREDIT_LIMIT_MAX);
        List<String> aliases = row.aliases("aliases", CustomerRules.ALIAS_MAX);
        OpeningBalance opening = openingBalance(row, access);
        if (!row.valid()) {
            return new Parsed(username, null, aliases);
        }
        return new Parsed(username, new NewCustomer(username, name, contactPerson, phone, address,
                terms == null ? null : terms.intValue(), creditLimit, opening), aliases);
    }

    /**
     * The previous balance of the customer: {@code openingBalance} (paise) with {@code openingBalanceAsOf},
     * both or neither; needs {@link Permission#INVOICE_MANAGE}.
     */
    private static OpeningBalance openingBalance(RowReader row, BusinessAccess access) {
        Long amount = row.wholeNumber("openingBalance", 1, Receivables.AMOUNT_MAX);
        LocalDate asOf = row.date("openingBalanceAsOf");
        boolean given = row.text("openingBalance") != null || row.text("openingBalanceAsOf") != null;
        if (!given) {
            return null;
        }
        if (!access.has(Permission.INVOICE_MANAGE)) {
            row.error("openingBalance", RowError.PERMISSION_REQUIRED,
                    "Setting an opening balance needs the " + Permission.INVOICE_MANAGE + " permission");
            return null;
        }
        if (row.text("openingBalance") == null) {
            row.error("openingBalance", RowError.REQUIRED, "openingBalance is required with openingBalanceAsOf");
        }
        if (row.text("openingBalanceAsOf") == null) {
            row.error("openingBalanceAsOf", RowError.REQUIRED, "openingBalanceAsOf is required with openingBalance");
        }
        return amount == null || asOf == null ? null : new OpeningBalance(amount, asOf);
    }

    private static Long receivable(RowReader row, BusinessAccess access, String column, long max) {
        Long value = row.wholeNumber(column, 0, max);
        if (row.text(column) != null && !access.has(Permission.CUSTOMER_RECEIVABLES_READ)) {
            row.error(column, RowError.PERMISSION_REQUIRED,
                    "Setting " + column + " needs the " + Permission.CUSTOMER_RECEIVABLES_READ + " permission");
            return null;
        }
        return value;
    }
}
