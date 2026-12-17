package org.myorg.dispatchpay.dispatch;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.myorg.dispatchpay.iam.access.BusinessAccess;

/**
 * What receivables does when goods leave or come back, called inside the dispatch or return
 * transaction so the money side commits or rolls back with the goods. Implemented by the receivable
 * module, which depends on dispatches and not the other way around.
 */
public interface DispatchBilling {

    /** Quantities in {@code unit} except {@code baseQuantity}. */
    record ConfirmedLine(UUID dispatchLineId, UUID productId, UUID orderLineId, BigDecimal quantity, String unit,
            BigDecimal unitFactor, BigDecimal baseQuantity) {
    }

    record ConfirmedDispatch(UUID id, String number, UUID customerId, UUID orderId, LocalDate dispatchDate,
            List<ConfirmedLine> lines) {
    }

    /** What came back of a dispatch line: {@code quantity} in {@code unit}. */
    record ReturnedLine(UUID returnLineId, UUID dispatchLineId, BigDecimal quantity, String unit,
            BigDecimal baseQuantity) {
    }

    record InspectedReturn(UUID id, String number, UUID dispatchId, String dispatchNumber, UUID customerId,
            LocalDate inspectedOn, List<ReturnedLine> lines) {
    }

    /** A dispatch was just confirmed: invoice it. */
    void dispatchConfirmed(BusinessAccess access, ConfirmedDispatch dispatch);

    /** A return was just inspected and needs a credit note. */
    void returnNeedsCredit(BusinessAccess access, InspectedReturn inspected);
}
