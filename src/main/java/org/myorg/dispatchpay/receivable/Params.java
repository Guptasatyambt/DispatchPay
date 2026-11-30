package org.myorg.dispatchpay.receivable;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

import org.myorg.dispatchpay.platform.error.ApiException;

/** Request parsing shared by the receivables controllers. */
final class Params {

    private Params() {
    }

    static UUID uuid(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw InvoiceService.invalid(name + " must be a UUID");
        }
    }

    static LocalDate date(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw InvoiceService.invalid(name + " must be a date like 2026-12-01");
        }
    }

    /** {@code null} for a blank value. */
    static <E extends Enum<E>> E constant(Class<E> type, String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw InvoiceService.invalid(name + " must be one of " + List.of(type.getEnumConstants()));
        }
    }

    /** A path id; a malformed one is just another id that does not exist here. */
    static UUID id(String value, Supplier<ApiException> notFound) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw notFound.get();
        }
    }
}
