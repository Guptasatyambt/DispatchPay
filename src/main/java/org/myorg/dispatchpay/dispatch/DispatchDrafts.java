package org.myorg.dispatchpay.dispatch;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores new draft dispatches, for {@link DispatchService} and for orders (M06), which depend on it
 * rather than on the dispatch service so that confirming a dispatch can update its order. A draft
 * has no stock effect.
 */
@Component
public class DispatchDrafts {

    /**
     * A line of a new draft, already validated by the caller.
     *
     * @param orderLineId the order line it fulfils, or {@code null} for a direct dispatch
     * @param quantity    as entered, in {@code unit}
     * @param unitFactor  base units in one {@code unit}
     */
    public record DraftLine(UUID productId, String sku, String baseUnit, UUID orderLineId, BigDecimal quantity,
            String unit, BigDecimal unitFactor, BigDecimal baseQuantity) {
    }

    /**
     * The optional details of a dispatch, already validated.
     *
     * @param dispatchDate the business date goods leave; the confirmation date when {@code null}
     */
    public record DispatchDetails(String note, LocalDate dispatchDate, String vehicleNumber, String driverName,
            String driverPhone, String transportReference) {

        public static DispatchDetails withNote(String note) {
            return new DispatchDetails(note, null, null, null, null, null);
        }
    }

    private final DispatchRepository dispatches;
    private final AuditWriter audit;

    DispatchDrafts(DispatchRepository dispatches, AuditWriter audit) {
        this.dispatches = dispatches;
        this.audit = audit;
    }

    /**
     * Creates a draft, audited in the caller's transaction. The caller has checked the permission,
     * godown scope, customer and lines.
     *
     * @return the new dispatch's id
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID create(UUID businessId, UUID membershipId, UUID customerId, UUID godownId, UUID orderId,
            DispatchDetails details, List<DraftLine> lines, Instant now) {
        return create(UUID.randomUUID(), businessId, membershipId, customerId, godownId, orderId, details, lines, now);
    }

    /** As {@link #create(UUID, UUID, UUID, UUID, UUID, DispatchDetails, List, Instant)}, with the given id. */
    UUID create(UUID id, UUID businessId, UUID membershipId, UUID customerId, UUID godownId, UUID orderId,
            DispatchDetails details, List<DraftLine> lines, Instant now) {
        dispatches.insertDraft(id, businessId, customerId, godownId, orderId, details, membershipId, now);
        insertLines(businessId, id, lines);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, DispatchStatus.DRAFT.name()));
        changes.put("orderId", new AuditChange(null, orderId));
        changes.put("customerId", new AuditChange(null, customerId));
        changes.put("godownId", new AuditChange(null, godownId));
        detailChanges(changes, DispatchDetails.withNote(null), details);
        changes.put("lines", new AuditChange(null, auditLines(lines)));
        audit.append(AuditEvent.manual(businessId, membershipId, "dispatch.create", DispatchService.RESOURCE, id,
                changes));
        return id;
    }

    void insertLines(UUID businessId, UUID dispatchId, List<DraftLine> lines) {
        for (int i = 0; i < lines.size(); i++) {
            DraftLine line = lines.get(i);
            dispatches.insertLine(UUID.randomUUID(), businessId, dispatchId, i + 1, line.productId(),
                    line.orderLineId(), line.quantity(), line.unit(), line.unitFactor(), line.baseQuantity());
        }
    }

    static List<Map<String, Object>> auditLines(List<DraftLine> lines) {
        List<Map<String, Object>> audited = new ArrayList<>();
        for (DraftLine line : lines) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("orderLineId", line.orderLineId());
            entry.put("productId", line.productId());
            entry.put("quantity", line.quantity());
            entry.put("unit", line.unit());
            entry.put("baseQuantity", line.baseQuantity());
            audited.add(entry);
        }
        return audited;
    }

    /** Puts every detail that differs into {@code changes}. */
    static void detailChanges(Map<String, AuditChange> changes, DispatchDetails before, DispatchDetails after) {
        DispatchService.diff(changes, "note", before.note(), after.note());
        DispatchService.diff(changes, "dispatchDate", before.dispatchDate(), after.dispatchDate());
        DispatchService.diff(changes, "vehicleNumber", before.vehicleNumber(), after.vehicleNumber());
        DispatchService.diff(changes, "driverName", before.driverName(), after.driverName());
        DispatchService.diff(changes, "driverPhone", before.driverPhone(), after.driverPhone());
        DispatchService.diff(changes, "transportReference", before.transportReference(),
                after.transportReference());
    }
}
