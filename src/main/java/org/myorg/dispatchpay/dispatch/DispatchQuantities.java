package org.myorg.dispatchpay.dispatch;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.myorg.dispatchpay.catalog.ProductRules;
import org.myorg.dispatchpay.catalog.Unit;
import org.myorg.dispatchpay.dispatch.DispatchRepository.LineRow;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.stock.StockQuantity;

/**
 * Quantities taken back off confirmed dispatch lines, by a reversal or a return. A line can give
 * back at most what it dispatched less what was already reversed or returned.
 */
final class DispatchQuantities {

    /** @param quantity in the dispatch line's unit */
    record QuantityInput(UUID dispatchLineId, BigDecimal quantity) {
    }

    /** A quantity taken off a dispatch line, as entered and in the base unit. */
    record Taken(LineRow line, BigDecimal quantity, String unit, BigDecimal factor, BigDecimal baseQuantity) {

        StockQuantity stockQuantity() {
            return new StockQuantity(quantity, Unit.valueOf(unit), factor, baseQuantity);
        }
    }

    private DispatchQuantities() {
    }

    /**
     * Everything still outstanding on each line that has some, in the line's unit, or in the base
     * unit when it is not a quantity of the line's unit with at most 6 decimals.
     */
    static List<Taken> everythingOutstanding(List<LineRow> lines) {
        List<Taken> taken = new ArrayList<>();
        for (LineRow line : lines) {
            BigDecimal outstanding = ProductRules.plain(line.outstanding());
            if (outstanding.signum() == 0) {
                continue;
            }
            BigDecimal inUnit = inLineUnit(outstanding, line.unitFactor());
            taken.add(inUnit != null
                    ? new Taken(line, inUnit, line.unit(), ProductRules.plain(line.unitFactor()), outstanding)
                    : new Taken(line, outstanding, line.baseUnit(), BigDecimal.ONE, outstanding));
        }
        return taken;
    }

    private static BigDecimal inLineUnit(BigDecimal base, BigDecimal factor) {
        try {
            BigDecimal quantity = ProductRules.plain(base.divide(factor));
            return ProductRules.fitsDecimal(quantity) ? quantity : null;
        } catch (ArithmeticException nonTerminating) {
            return null;
        }
    }

    /** The requested quantities, each in its line's unit and within what is outstanding on that line. */
    static List<Taken> taken(List<LineRow> lines, List<QuantityInput> inputs, String action) {
        if (inputs.isEmpty() || inputs.size() > DispatchService.MAX_LINES) {
            throw DispatchService.invalid("lines must have 1 to " + DispatchService.MAX_LINES + " items");
        }
        Map<UUID, LineRow> byId = new HashMap<>();
        lines.forEach(line -> byId.put(line.id(), line));
        Map<UUID, Integer> firstLine = new HashMap<>();
        List<Taken> taken = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            QuantityInput input = inputs.get(i);
            if (input == null || input.dispatchLineId() == null || input.quantity() == null) {
                throw DispatchService.lineError(i, "dispatchLineId and quantity are required");
            }
            Integer first = firstLine.putIfAbsent(input.dispatchLineId(), i);
            if (first != null) {
                throw DispatchService.lineError(i, "the same dispatch line as lines[" + first + "]; list each line once");
            }
            LineRow line = byId.get(input.dispatchLineId());
            if (line == null) {
                throw DispatchService.lineError(i, "dispatch line not found");
            }
            if (input.quantity().signum() <= 0) {
                throw DispatchService.lineError(i, "quantity must be greater than zero");
            }
            BigDecimal quantity = ProductRules.plain(input.quantity());
            BigDecimal base = ProductRules.plain(quantity.multiply(line.unitFactor()));
            if (!ProductRules.fitsDecimal(quantity) || !ProductRules.fitsDecimal(base)) {
                throw DispatchService.lineError(i, "quantity must have at most " + ProductRules.MAX_INTEGER_DIGITS
                        + " digits before and " + ProductRules.SCALE + " after the decimal point, also in "
                        + line.baseUnit());
            }
            if (base.compareTo(line.outstanding()) > 0) {
                throw new ApiException(ErrorCode.QUANTITY_EXCEEDS_REMAINING, "lines[" + i + "]: cannot " + action
                        + " " + quantity.toPlainString() + " " + line.unit() + " (" + base.toPlainString() + " "
                        + line.baseUnit() + ") of " + line.sku() + "; only "
                        + ProductRules.plain(line.outstanding()).toPlainString() + " " + line.baseUnit()
                        + " can still be reversed or returned (dispatched "
                        + ProductRules.plain(line.baseQuantity()).toPlainString() + ", reversed "
                        + ProductRules.plain(line.reversedQuantity()).toPlainString() + ", returned "
                        + ProductRules.plain(line.returnedQuantity()).toPlainString() + ")");
            }
            taken.add(new Taken(line, quantity, line.unit(), ProductRules.plain(line.unitFactor()), base));
        }
        return taken;
    }
}
