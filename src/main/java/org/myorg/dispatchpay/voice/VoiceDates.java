package org.myorg.dispatchpay.voice;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Locale;

import org.myorg.dispatchpay.voice.ExtractionContract.DateExpr;

/**
 * Resolves the contract's spoken date expressions against the capture date (in the business
 * timezone), with the rules dispatchpay-ai documents:
 * <ul>
 *   <li>{@code RELATIVE_DAY}: capture date + {@code offsetDays} ("kal" future +1, past -1);</li>
 *   <li>{@code WEEKDAY}: the coming occurrence strictly after the capture date, with or without a modifier;</li>
 *   <li>{@code ABSOLUTE}: {@code day} with optional {@code month}/{@code year}; missing parts are the
 *       nearest date on or after the capture date.</li>
 * </ul>
 */
final class VoiceDates {

    private VoiceDates() {
    }

    /** {@code null} when the expression names no real date. */
    static LocalDate resolve(DateExpr expr, LocalDate captureDate) {
        if (expr == null || expr.kind() == null) {
            return null;
        }
        return switch (expr.kind()) {
            case "RELATIVE_DAY" -> expr.offsetDays() == null ? null : captureDate.plusDays(expr.offsetDays());
            case "WEEKDAY" -> weekday(expr, captureDate);
            case "ABSOLUTE" -> absolute(expr, captureDate);
            default -> null;
        };
    }

    private static LocalDate weekday(DateExpr expr, LocalDate captureDate) {
        if (expr.weekday() == null) {
            return null;
        }
        DayOfWeek target = DayOfWeek.valueOf(expr.weekday().toUpperCase(Locale.ROOT));
        LocalDate date = captureDate.plusDays(1);
        while (date.getDayOfWeek() != target) {
            date = date.plusDays(1);
        }
        return date;
    }

    private static LocalDate absolute(DateExpr expr, LocalDate captureDate) {
        Integer day = expr.day();
        if (day == null) {
            return null;
        }
        if (expr.month() != null && expr.year() != null) {
            return valid(expr.year(), expr.month(), day);
        }
        if (expr.month() != null) {
            for (int year = captureDate.getYear(); year <= captureDate.getYear() + 4; year++) {
                LocalDate date = valid(year, expr.month(), day);
                if (date != null && !date.isBefore(captureDate)) {
                    return date;
                }
            }
            return null;
        }
        YearMonth month = YearMonth.from(captureDate);
        for (int i = 0; i < 13; i++, month = month.plusMonths(1)) {
            LocalDate date = valid(month.getYear(), month.getMonthValue(), day);
            if (date != null && !date.isBefore(captureDate)) {
                return date;
            }
        }
        return null;
    }

    private static LocalDate valid(int year, int month, int day) {
        YearMonth yearMonth = YearMonth.of(year, month);
        return day >= 1 && day <= yearMonth.lengthOfMonth() ? yearMonth.atDay(day) : null;
    }
}
