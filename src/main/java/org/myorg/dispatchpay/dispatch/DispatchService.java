package org.myorg.dispatchpay.dispatch;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditHistoryService;
import org.myorg.dispatchpay.audit.AuditHistoryService.AuditSummary;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.catalog.ProductRules;
import org.myorg.dispatchpay.catalog.ProductService;
import org.myorg.dispatchpay.catalog.ProductService.StockProduct;
import org.myorg.dispatchpay.catalog.Unit;
import org.myorg.dispatchpay.customer.CustomerService;
import org.myorg.dispatchpay.dispatch.DispatchDrafts.DispatchDetails;
import org.myorg.dispatchpay.dispatch.DispatchDrafts.DraftLine;
import org.myorg.dispatchpay.dispatch.DispatchQuantities.QuantityInput;
import org.myorg.dispatchpay.dispatch.DispatchQuantities.Taken;
import org.myorg.dispatchpay.dispatch.DispatchRepository.DispatchFilter;
import org.myorg.dispatchpay.dispatch.DispatchRepository.DispatchPosition;
import org.myorg.dispatchpay.dispatch.DispatchRepository.DispatchRow;
import org.myorg.dispatchpay.dispatch.DispatchRepository.LineRow;
import org.myorg.dispatchpay.dispatch.DispatchRepository.ReversalLineRow;
import org.myorg.dispatchpay.dispatch.DispatchRepository.ReversalRow;
import org.myorg.dispatchpay.dispatch.DispatchRepository.Settings;
import org.myorg.dispatchpay.godown.GodownService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.order.OrderService;
import org.myorg.dispatchpay.order.OrderService.DispatchTake;
import org.myorg.dispatchpay.order.OrderService.FulfilmentLine;
import org.myorg.dispatchpay.order.OrderService.FulfilmentOrder;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.outbox.OutboxWriter;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.platform.web.PatchRequest.Change;
import org.myorg.dispatchpay.stock.StockQuantity;
import org.myorg.dispatchpay.stock.StockQuantity.Converted;
import org.myorg.dispatchpay.stock.StockQuantity.Problem;
import org.myorg.dispatchpay.stock.StockService;
import org.myorg.dispatchpay.stock.StockService.DocumentLine;
import org.myorg.dispatchpay.stock.StockService.DocumentSource;
import org.myorg.dispatchpay.stock.StockService.PostedLine;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dispatches of the selected business: the documents that send goods to a customer, directly or
 * against a confirmed order. Each action needs its {@code DISPATCH_*} permission, and workers only
 * see and act on dispatches of godowns in their scope.
 *
 * <p>A draft has no stock effect. Confirming locks the dispatch, then its order, then the stock
 * keys in their global order; rechecks every order-linked line against what the order still has
 * remaining; and posts the stock movements, the order's fulfilment, audit and an outbox event in
 * one transaction. A confirmed dispatch is never edited: it is reversed, line by line and within
 * the owner's reversal window, which brings the stock back and reopens its order. Every change is
 * audited in its transaction. Confirming also invoices the dispatch ({@link DispatchBilling}).
 */
@Service
public class DispatchService {

    static final String RESOURCE = "dispatch";

    public static final int MAX_LINES = 100;
    public static final int NOTE_MAX = 500;
    public static final int VEHICLE_NUMBER_MAX = 20;
    public static final int DRIVER_NAME_MAX = 100;
    public static final int DRIVER_PHONE_MAX = 20;
    public static final int TRANSPORT_REFERENCE_MAX = 100;
    public static final int REVERSAL_WINDOW_MAX_DAYS = 3650;
    static final int HISTORY_LIMIT = 100;

    // --- commands ---------------------------------------------------------------------------------

    /**
     * A line of a direct dispatch ({@code productId}, {@code quantity} and an optional {@code unit})
     * or of an order's dispatch ({@code orderLineId} and {@code quantity} in the order line's unit).
     */
    public record LineInput(UUID productId, UUID orderLineId, BigDecimal quantity, String unit) {
    }

    public record DetailsInput(String note, LocalDate dispatchDate, String vehicleNumber, String driverName,
            String driverPhone, String transportReference) {
    }

    /**
     * With an {@code orderId} the dispatch fulfils that order: its customer and godown are the
     * order's, and omitted lines mean every remaining quantity. Otherwise it is direct.
     */
    public record NewDispatch(UUID orderId, UUID customerId, UUID godownId, DetailsInput details,
            List<LineInput> lines) {
    }

    /** {@code null} leaves a field unchanged; a {@link Change} of {@code null} clears it; {@code lines} replace all. */
    public record DispatchChanges(UUID customerId, UUID godownId, Change<String> note, Change<LocalDate> dispatchDate,
            Change<String> vehicleNumber, Change<String> driverName, Change<String> driverPhone,
            Change<String> transportReference, List<LineInput> lines) {
    }

    public record CancelCommand(DispatchCancelReason reason, String note) {
    }

    /** @param quantity in the dispatch line's unit */
    public record ReverseLineInput(UUID dispatchLineId, BigDecimal quantity) {
    }

    /** {@code lines} empty or {@code null}: everything not yet reversed or returned. */
    public record ReverseCommand(ReversalReason reason, String note, List<ReverseLineInput> lines) {
    }

    /** Filters of {@link #list}; {@code null} fields do not filter. Dates are inclusive. */
    public record DispatchQuery(Set<DispatchStatus> statuses, UUID customerId, UUID godownId, UUID orderId,
            LocalDate dateFrom, LocalDate dateTo, String number) {
    }

    // --- views ------------------------------------------------------------------------------------

    @Schema(name = "DispatchCustomerRef")
    public record CustomerRef(UUID id, String name) {
    }

    /**
     * Quantities are in {@code baseUnit} except {@code quantity} (in {@code unit}).
     *
     * @param outstandingQuantity dispatched and neither reversed nor returned
     */
    public record DispatchLineView(
            int line,
            UUID id,
            UUID orderLineId,
            UUID productId,
            String sku,
            String productName,
            BigDecimal quantity,
            String unit,
            BigDecimal unitFactor,
            BigDecimal baseQuantity,
            String baseUnit,
            BigDecimal reversedQuantity,
            BigDecimal returnedQuantity,
            BigDecimal outstandingQuantity) {
    }

    public record ReversalLineView(UUID dispatchLineId, BigDecimal quantity, String unit, BigDecimal baseQuantity) {
    }

    public record ReversalView(UUID id, ReversalReason reason, String note, UUID reversedByMembershipId,
            Instant reversedAt, List<ReversalLineView> lines) {
    }

    @Schema(name = "DispatchCancellationView")
    public record CancellationView(DispatchCancelReason reason, String note, UUID cancelledByMembershipId,
            Instant cancelledAt) {
    }

    public record ReturnRef(UUID id, String number, ReturnStatus status, Instant receivedAt) {
    }

    /**
     * @param number          assigned at confirmation
     * @param dispatchDate    the business date goods left; the confirmation date unless set
     * @param reversibleUntil when a confirmed dispatch stops being reversible; {@code null} without a window
     * @param history         who did what to the dispatch, oldest first
     */
    public record DispatchView(
            UUID id,
            String number,
            DispatchStatus status,
            UUID orderId,
            String orderNumber,
            CustomerRef customer,
            UUID godownId,
            String godownName,
            LocalDate dispatchDate,
            String vehicleNumber,
            String driverName,
            String driverPhone,
            String transportReference,
            String note,
            List<DispatchLineView> lines,
            List<ReversalView> reversals,
            List<ReturnRef> returns,
            CancellationView cancellation,
            Instant reversibleUntil,
            List<AuditSummary> history,
            UUID createdByMembershipId,
            UUID updatedByMembershipId,
            UUID confirmedByMembershipId,
            Instant createdAt,
            Instant updatedAt,
            Instant confirmedAt,
            long version) {
    }

    public record DispatchSummary(
            UUID id,
            String number,
            DispatchStatus status,
            UUID orderId,
            String orderNumber,
            CustomerRef customer,
            UUID godownId,
            String godownName,
            LocalDate dispatchDate,
            int lineCount,
            Instant createdAt,
            Instant confirmedAt,
            long version) {
    }

    /** @param reversalWindowDays days after confirmation a dispatch may be reversed; {@code null}: no limit */
    public record DispatchSettings(Integer reversalWindowDays) {
    }

    private final DispatchRepository dispatches;
    private final DispatchDrafts drafts;
    private final OrderService orders;
    private final StockService stock;
    private final ProductService products;
    private final CustomerService customers;
    private final GodownService godowns;
    private final AuditWriter audit;
    private final AuditHistoryService auditHistory;
    private final OutboxWriter outbox;
    private final DispatchBilling billing;
    private final Clock clock;

    public DispatchService(DispatchRepository dispatches, DispatchDrafts drafts, OrderService orders,
            StockService stock, ProductService products, CustomerService customers, GodownService godowns,
            AuditWriter audit, AuditHistoryService auditHistory, OutboxWriter outbox, DispatchBilling billing,
            Clock clock) {
        this.dispatches = dispatches;
        this.drafts = drafts;
        this.orders = orders;
        this.stock = stock;
        this.products = products;
        this.customers = customers;
        this.godowns = godowns;
        this.audit = audit;
        this.auditHistory = auditHistory;
        this.outbox = outbox;
        this.billing = billing;
        this.clock = clock;
    }

    // --- M07.S01 create ---------------------------------------------------------------------------

    /**
     * Creates a draft dispatch, direct or for an open order; no stock moves. Order-linked quantities
     * must be within what the order has remaining now (other drafts are not counted: confirmation
     * rechecks). Runs inside the idempotent command's transaction, so a duplicate request returns
     * the original draft.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchView create(BusinessAccess access, NewDispatch command) {
        return create(access, command, null);
    }

    /**
     * Creates a draft dispatch with the id the client chose ({@code null}: a new one). An id already
     * used for a dispatch of this business returns that dispatch unchanged; one used elsewhere conflicts.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchView create(BusinessAccess access, NewDispatch command, UUID requestedId) {
        access.require(Permission.DISPATCH_CREATE);
        if (requestedId != null) {
            Optional<UUID> owner = dispatches.businessOf(requestedId);
            if (owner.isPresent()) {
                if (!owner.get().equals(access.businessId())) {
                    throw new ApiException(ErrorCode.CONFLICT, "id is already used; choose another");
                }
                return get(access, requestedId);
            }
        }
        UUID newId = requestedId != null ? requestedId : UUID.randomUUID();
        DispatchDetails details = details(command.details());
        UUID businessId = access.businessId();
        UUID id;
        if (command.orderId() != null) {
            DispatchTake take = orders.takeForDispatch(access, command.orderId(), orderQuantities(command.lines()));
            if (command.customerId() != null && !command.customerId().equals(take.customerId())) {
                throw invalid("customerId must be the order's customer; omit it for an order's dispatch");
            }
            if (command.godownId() != null && !command.godownId().equals(take.godownId())) {
                throw invalid("godownId must be the order's godown; omit it for an order's dispatch");
            }
            id = drafts.create(newId, businessId, access.membershipId(), take.customerId(), take.godownId(),
                    command.orderId(), details, take.lines(), now());
        } else {
            requireGodown(access, command.godownId());
            requireCustomer(businessId, command.customerId());
            List<DraftLine> lines = directLines(businessId, command.lines());
            id = drafts.create(newId, businessId, access.membershipId(), command.customerId(), command.godownId(),
                    null, details, lines, now());
        }
        return describe(access, id);
    }

    // --- M07.S02 read -----------------------------------------------------------------------------

    /** A dispatch of a godown outside the member's scope is not found, like one of another business. */
    @Transactional(readOnly = true)
    public DispatchView get(BusinessAccess access, UUID id) {
        access.require(Permission.DISPATCH_READ);
        return view(access.businessId(), find(access, id));
    }

    /**
     * The dispatch as {@link #get} shows it, for a caller that just changed it and so may see it
     * without {@link Permission#DISPATCH_READ}. Runs inside the caller's transaction.
     */
    public DispatchView describe(BusinessAccess access, UUID id) {
        return view(access.businessId(), find(access, id));
    }

    /** Dispatches newest first, a cursor page at a time. Workers see only dispatches of their godowns. */
    @Transactional(readOnly = true)
    public CursorPage<DispatchSummary> list(BusinessAccess access, DispatchQuery query, String cursor, int size) {
        access.require(Permission.DISPATCH_READ);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        if (query.dateFrom() != null && query.dateTo() != null && query.dateFrom().isAfter(query.dateTo())) {
            throw invalid("dateFrom must not be after dateTo");
        }
        if (query.godownId() != null) {
            access.requireGodown(query.godownId());
        }
        DispatchPosition after = cursor == null || cursor.isBlank() ? null : decodeCursor(cursor);
        String number = query.number() == null || query.number().isBlank() ? null : query.number().strip();
        List<DispatchRow> rows = dispatches.search(access.businessId(), access.godownScope().all(),
                access.membershipId(), new DispatchFilter(query.statuses(), query.customerId(), query.godownId(),
                        query.orderId(), query.dateFrom(), query.dateTo(), number), after, size + 1);
        boolean more = rows.size() > size;
        List<DispatchRow> page = more ? rows.subList(0, size) : rows;
        Map<UUID, List<LineRow>> lines = dispatches.findLines(access.businessId(),
                page.stream().map(DispatchRow::id).toList());
        List<DispatchSummary> items = page.stream()
                .map(row -> new DispatchSummary(row.id(), row.number(), row.status(), row.orderId(),
                        row.orderNumber(), new CustomerRef(row.customerId(), row.customerName()), row.godownId(),
                        row.godownName(), row.details().dispatchDate(),
                        lines.getOrDefault(row.id(), List.of()).size(), row.createdAt(), row.confirmedAt(),
                        row.version()))
                .toList();
        return new CursorPage<>(items, more ? encodeCursor(page.getLast()) : null);
    }

    // --- M07.S03 edit -----------------------------------------------------------------------------

    /**
     * Edits a draft last read at {@code expectedVersion}; a stale version conflicts and a confirmed
     * or cancelled dispatch cannot be edited. The customer and godown of an order's dispatch follow
     * the order; its lines are rechecked against what the order has remaining. Runs inside the
     * idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchView update(BusinessAccess access, UUID id, DispatchChanges requested, long expectedVersion) {
        access.require(Permission.DISPATCH_EDIT);
        UUID businessId = access.businessId();
        DispatchRow row = lock(access, id);
        if (row.version() != expectedVersion) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT,
                    "This dispatch was changed by another request; reload and retry");
        }
        if (row.status() != DispatchStatus.DRAFT) {
            throw new ApiException(ErrorCode.INVALID_DISPATCH_STATE, "A " + row.status()
                    + " dispatch cannot be edited; only drafts can"
                    + (row.status() == DispatchStatus.CONFIRMED ? ". Reverse it instead" : ""));
        }
        UUID customerId = requested.customerId() == null ? row.customerId() : requested.customerId();
        UUID godownId = requested.godownId() == null ? row.godownId() : requested.godownId();
        if (row.orderId() != null && (!customerId.equals(row.customerId()) || !godownId.equals(row.godownId()))) {
            throw invalid("The customer and godown of an order's dispatch are the order's and cannot change");
        }
        if (!customerId.equals(row.customerId())) {
            requireCustomer(businessId, customerId);
        }
        if (!godownId.equals(row.godownId())) {
            requireGodown(access, godownId);
        }
        DispatchDetails current = row.details();
        DispatchDetails details = details(new DetailsInput(
                apply(requested.note(), current.note()),
                apply(requested.dispatchDate(), current.dispatchDate()),
                apply(requested.vehicleNumber(), current.vehicleNumber()),
                apply(requested.driverName(), current.driverName()),
                apply(requested.driverPhone(), current.driverPhone()),
                apply(requested.transportReference(), current.transportReference())));
        List<DraftLine> lines = null;
        if (requested.lines() != null) {
            if (requested.lines().isEmpty()) {
                throw invalid("lines must have 1 to " + MAX_LINES + " items");
            }
            lines = row.orderId() != null
                    ? orders.takeForDispatch(access, row.orderId(), orderQuantities(requested.lines())).lines()
                    : directLines(businessId, requested.lines());
        }

        Map<String, AuditChange> changes = new LinkedHashMap<>();
        diff(changes, "customerId", row.customerId(), customerId);
        diff(changes, "godownId", row.godownId(), godownId);
        DispatchDrafts.detailChanges(changes, current, details);
        if (lines != null) {
            List<Map<String, Object>> before = DispatchDrafts.auditLines(draftLines(
                    dispatches.findLines(businessId, List.of(id)).getOrDefault(id, List.of())));
            diff(changes, "lines", before, DispatchDrafts.auditLines(lines));
        }
        if (changes.isEmpty()) {
            return view(businessId, row);
        }
        dispatches.updateDraft(id, customerId, godownId, details, access.membershipId(), now());
        if (lines != null) {
            dispatches.deleteLines(id);
            drafts.insertLines(businessId, id, lines);
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "dispatch.update", RESOURCE, id, changes));
        return describe(access, id);
    }

    // --- M07.S04 confirm --------------------------------------------------------------------------

    /**
     * Confirms a draft last read at {@code expectedVersion}. Under locks on the dispatch, its order
     * and the stock keys (in that order), every order-linked line must still be within what the order
     * has remaining and every product must have the stock: otherwise nothing is posted. Posts one
     * DISPATCH movement per line, adds the quantities to the order, assigns the dispatch number,
     * audits and emits {@code dispatch.confirmed}. Confirming a confirmed dispatch returns it
     * unchanged, so retries post nothing twice. Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchView confirm(BusinessAccess access, UUID id, long expectedVersion) {
        access.require(Permission.DISPATCH_CONFIRM);
        UUID businessId = access.businessId();
        DispatchRow row = lock(access, id);
        if (row.status() == DispatchStatus.CONFIRMED || row.status() == DispatchStatus.REVERSED) {
            return view(businessId, row);
        }
        if (row.status() != DispatchStatus.DRAFT) {
            throw new ApiException(ErrorCode.INVALID_DISPATCH_STATE,
                    "A " + row.status() + " dispatch cannot be confirmed");
        }
        if (row.version() != expectedVersion) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT,
                    "This dispatch was changed by another request; reload and retry");
        }
        List<LineRow> lines = dispatches.findLines(businessId, List.of(id)).getOrDefault(id, List.of());
        if (lines.isEmpty()) {
            throw invalid("A dispatch needs at least one line");
        }
        if (row.orderId() != null) {
            FulfilmentOrder order = orders.lockForFulfilment(businessId, row.orderId());
            if (!order.status().open()) {
                throw new ApiException(ErrorCode.INVALID_ORDER_STATE, "Order " + order.number() + " is "
                        + order.status() + "; nothing more can be dispatched against it");
            }
            for (int i = 0; i < lines.size(); i++) {
                LineRow line = lines.get(i);
                FulfilmentLine orderLine = order.lines().get(line.orderLineId());
                if (line.baseQuantity().compareTo(orderLine.remainingQuantity()) > 0) {
                    throw new ApiException(ErrorCode.QUANTITY_EXCEEDS_REMAINING, "lines[" + i + "]: this dispatch"
                            + " takes " + ProductRules.plain(line.baseQuantity()).toPlainString() + " "
                            + line.baseUnit() + " of " + line.sku() + " but order " + order.number() + " has only "
                            + orderLine.remainingQuantity().toPlainString() + " " + line.baseUnit()
                            + " remaining (ordered " + orderLine.baseQuantity().toPlainString() + ", dispatched "
                            + orderLine.dispatchedQuantity().toPlainString() + ", cancelled "
                            + orderLine.cancelledQuantity().toPlainString() + "); edit the draft");
                }
            }
        }

        Instant now = now();
        List<DocumentLine> documentLines = lines.stream()
                .map(line -> new DocumentLine(line.productId(), line.sku(), line.lineNo(), new StockQuantity(
                        ProductRules.plain(line.quantity()), Unit.valueOf(line.unit()),
                        ProductRules.plain(line.unitFactor()), ProductRules.plain(line.baseQuantity()))))
                .toList();
        List<PostedLine> posted = stock.postDocument(businessId, access.membershipId(), DocumentSource.DISPATCH, id,
                row.godownId(), documentLines, now);
        if (row.orderId() != null) {
            Map<UUID, BigDecimal> fulfilled = new LinkedHashMap<>();
            lines.forEach(line -> fulfilled.put(line.orderLineId(), ProductRules.plain(line.baseQuantity())));
            orders.recordFulfilment(access, row.orderId(), OrderService.Fulfilment.DISPATCH, id, fulfilled);
        }
        String number = "DSP-%06d".formatted(dispatches.nextNumber(businessId));
        LocalDate dispatchDate = row.details().dispatchDate() != null
                ? row.details().dispatchDate()
                : LocalDate.ofInstant(now, ZoneId.of(dispatches.settings(businessId).timezone()));
        dispatches.markConfirmed(id, number, dispatchDate, access.membershipId(), now);

        List<Map<String, Object>> auditLines = new ArrayList<>();
        List<Map<String, Object>> eventLines = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            LineRow line = lines.get(i);
            PostedLine movement = posted.get(i);
            Map<String, Object> auditLine = new LinkedHashMap<>();
            auditLine.put("dispatchLineId", line.id());
            auditLine.put("orderLineId", line.orderLineId());
            auditLine.put("productId", line.productId());
            auditLine.put("baseQuantity", ProductRules.plain(line.baseQuantity()));
            auditLine.put("movementId", movement.movementId());
            auditLine.put("balanceBefore", movement.balanceBefore());
            auditLine.put("balanceAfter", movement.balanceAfter());
            auditLines.add(auditLine);
            eventLines.add(eventLine(line, ProductRules.plain(line.baseQuantity())));
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(DispatchStatus.DRAFT.name(), DispatchStatus.CONFIRMED.name()));
        changes.put("number", new AuditChange(null, number));
        diff(changes, "dispatchDate", row.details().dispatchDate(), dispatchDate);
        changes.put("lines", new AuditChange(null, auditLines));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "dispatch.confirm", RESOURCE, id, changes));

        Map<String, Object> event = event(businessId, row, number);
        event.put("dispatchDate", dispatchDate);
        event.put("lines", eventLines);
        outbox.append(RESOURCE, id.toString(), "dispatch.confirmed", event, businessId, attribution(access));
        billing.dispatchConfirmed(access, new DispatchBilling.ConfirmedDispatch(id, number, row.customerId(),
                row.orderId(), dispatchDate, lines.stream()
                        .map(line -> new DispatchBilling.ConfirmedLine(line.id(), line.productId(), line.orderLineId(),
                                ProductRules.plain(line.quantity()), line.unit(), ProductRules.plain(line.unitFactor()),
                                ProductRules.plain(line.baseQuantity())))
                        .toList()));
        return describe(access, id);
    }

    // --- M07.S05 cancel ---------------------------------------------------------------------------

    /**
     * Cancels a draft with a reason (and a note for {@link DispatchCancelReason#OTHER}); nothing was
     * posted, so nothing is unwound. A confirmed dispatch is reversed instead. Runs inside the
     * idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchView cancel(BusinessAccess access, UUID id, CancelCommand command) {
        access.require(Permission.DISPATCH_CANCEL);
        if (command.reason() == null) {
            throw invalid("reason is required");
        }
        String note = text("note", command.note(), NOTE_MAX);
        if (command.reason() == DispatchCancelReason.OTHER && note == null) {
            throw invalid("note is required when reason is OTHER");
        }
        DispatchRow row = lock(access, id);
        if (row.status() != DispatchStatus.DRAFT) {
            throw new ApiException(ErrorCode.INVALID_DISPATCH_STATE, switch (row.status()) {
                case CONFIRMED -> "A confirmed dispatch cannot be cancelled; reverse it instead";
                case CANCELLED -> "This dispatch is already cancelled";
                default -> "A " + row.status() + " dispatch cannot be cancelled";
            });
        }
        dispatches.markCancelled(id, command.reason(), note, access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(DispatchStatus.DRAFT.name(), DispatchStatus.CANCELLED.name()));
        changes.put("reason", new AuditChange(null, command.reason().name()));
        if (note != null) {
            changes.put("note", new AuditChange(null, note));
        }
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "dispatch.cancel", RESOURCE, id,
                changes));
        return describe(access, id);
    }

    // --- M07.S06 reverse --------------------------------------------------------------------------

    /**
     * Reverses part or all of a confirmed dispatch, within the business's reversal window: the given
     * quantities, or everything neither reversed nor returned yet. Nothing confirmed is edited; a
     * linked reversal is appended that brings the stock back into the godown, takes the quantities
     * off the order again (reopening it) and emits {@code dispatch.reversed}, so invoicing (M08) can
     * act on it explicitly. A dispatch reversed in full becomes REVERSED. Runs inside the idempotent
     * command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchView reverse(BusinessAccess access, UUID id, ReverseCommand command) {
        access.require(Permission.DISPATCH_REVERSE);
        if (command.reason() == null) {
            throw invalid("reason is required");
        }
        String note = text("note", command.note(), NOTE_MAX);
        if (command.reason() == ReversalReason.OTHER && note == null) {
            throw invalid("note is required when reason is OTHER");
        }
        UUID businessId = access.businessId();
        DispatchRow row = lock(access, id);
        if (row.status() != DispatchStatus.CONFIRMED) {
            throw new ApiException(ErrorCode.INVALID_DISPATCH_STATE, switch (row.status()) {
                case DRAFT -> "A draft dispatch has moved no stock; cancel it instead";
                case REVERSED -> "This dispatch is already reversed in full";
                default -> "A " + row.status() + " dispatch cannot be reversed";
            });
        }
        Instant now = now();
        Instant deadline = reversibleUntil(row, dispatches.settings(businessId));
        if (deadline != null && !now.isBefore(deadline)) {
            throw new ApiException(ErrorCode.REVERSAL_WINDOW_CLOSED, "Dispatch " + row.number()
                    + " was confirmed at " + row.confirmedAt() + "; this business allows reversing a dispatch only"
                    + " until " + deadline + ". Record a return instead");
        }
        List<LineRow> lines = dispatches.findLines(businessId, List.of(id)).getOrDefault(id, List.of());
        boolean all = command.lines() == null || command.lines().isEmpty();
        List<Taken> taken = all
                ? DispatchQuantities.everythingOutstanding(lines)
                : DispatchQuantities.taken(lines, command.lines().stream()
                        .map(line -> line == null ? null : new QuantityInput(line.dispatchLineId(), line.quantity()))
                        .toList(), "reverse");
        if (taken.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_DISPATCH_STATE,
                    "Nothing is left to reverse: every line was reversed or returned");
        }
        if (row.orderId() != null) {
            orders.lockForFulfilment(businessId, row.orderId());
        }

        UUID reversalId = UUID.randomUUID();
        dispatches.insertReversal(reversalId, businessId, id, command.reason(), note, access.membershipId(), now);
        for (Taken take : taken) {
            dispatches.addReversed(take.line().id(), take.baseQuantity());
            dispatches.insertReversalLine(reversalId, businessId, take.line().id(), take.quantity(), take.unit(),
                    take.baseQuantity());
        }
        List<PostedLine> posted = stock.postDocument(businessId, access.membershipId(),
                DocumentSource.DISPATCH_REVERSAL, reversalId, row.godownId(), taken.stream()
                        .map(take -> new DocumentLine(take.line().productId(), take.line().sku(),
                                take.line().lineNo(), take.stockQuantity()))
                        .toList(), now);
        if (row.orderId() != null) {
            Map<UUID, BigDecimal> reversed = new LinkedHashMap<>();
            taken.forEach(take -> reversed.put(take.line().orderLineId(), take.baseQuantity()));
            orders.recordFulfilment(access, row.orderId(), OrderService.Fulfilment.REVERSAL, reversalId, reversed);
        }
        List<LineRow> after = dispatches.findLines(businessId, List.of(id)).get(id);
        DispatchStatus status = after.stream()
                .allMatch(line -> line.reversedQuantity().compareTo(line.baseQuantity()) == 0)
                ? DispatchStatus.REVERSED
                : DispatchStatus.CONFIRMED;
        dispatches.touch(id, status, access.membershipId(), now);

        List<Map<String, Object>> auditLines = new ArrayList<>();
        List<Map<String, Object>> eventLines = new ArrayList<>();
        for (int i = 0; i < taken.size(); i++) {
            Taken take = taken.get(i);
            PostedLine movement = posted.get(i);
            Map<String, Object> auditLine = new LinkedHashMap<>();
            auditLine.put("dispatchLineId", take.line().id());
            auditLine.put("productId", take.line().productId());
            auditLine.put("quantity", take.quantity());
            auditLine.put("unit", take.unit());
            auditLine.put("baseQuantity", take.baseQuantity());
            auditLine.put("movementId", movement.movementId());
            auditLine.put("balanceBefore", movement.balanceBefore());
            auditLine.put("balanceAfter", movement.balanceAfter());
            auditLines.add(auditLine);
            eventLines.add(eventLine(take.line(), take.baseQuantity()));
        }
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        diff(changes, "status", row.status().name(), status.name());
        changes.put("reversalId", new AuditChange(null, reversalId));
        changes.put("reason", new AuditChange(null, command.reason().name()));
        if (note != null) {
            changes.put("note", new AuditChange(null, note));
        }
        changes.put("lines", new AuditChange(null, auditLines));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "dispatch.reverse", RESOURCE, id, changes));

        Map<String, Object> event = event(businessId, row, row.number());
        event.put("reversalId", reversalId);
        event.put("reason", command.reason().name());
        event.put("fullyReversed", status == DispatchStatus.REVERSED);
        event.put("lines", eventLines);
        outbox.append(RESOURCE, id.toString(), "dispatch.reversed", event, businessId, attribution(access));
        return describe(access, id);
    }

    // --- M08 invoicing ----------------------------------------------------------------------------

    /**
     * A dispatch as invoicing sees it. Quantities are in the base unit.
     *
     * @param outstandingByOrderLine what each order-linked line still holds: dispatched less reversed
     *                               and returned
     */
    public record InvoiceableDispatch(UUID id, String number, DispatchStatus status, UUID customerId, UUID orderId,
            Map<UUID, BigDecimal> outstandingByOrderLine) {
    }

    /**
     * Locks the dispatch until the caller's transaction ends, so linking it to an invoice and
     * reversing it happen one at a time. Another godown's dispatch is not found. Runs inside the
     * caller's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvoiceableDispatch lockForInvoicing(BusinessAccess access, UUID id) {
        DispatchRow row = lock(access, id);
        Map<UUID, BigDecimal> outstanding = new LinkedHashMap<>();
        for (LineRow line : dispatches.findLines(access.businessId(), List.of(id)).getOrDefault(id, List.of())) {
            if (line.orderLineId() != null) {
                outstanding.put(line.orderLineId(), ProductRules.plain(line.outstanding()));
            }
        }
        return new InvoiceableDispatch(row.id(), row.number(), row.status(), row.customerId(), row.orderId(),
                outstanding);
    }

    // --- settings ---------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public DispatchSettings settings(BusinessAccess access) {
        access.require(Permission.DISPATCH_READ);
        return new DispatchSettings(dispatches.settings(access.businessId()).reversalWindowDays());
    }

    /**
     * Sets how many days after confirmation a dispatch may still be reversed ({@code null}: no
     * limit, 0: never). Owner only; nobody can reverse outside the window. Runs inside the
     * idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchSettings updateSettings(BusinessAccess access, Integer reversalWindowDays) {
        access.requireOwner();
        if (reversalWindowDays != null && (reversalWindowDays < 0 || reversalWindowDays > REVERSAL_WINDOW_MAX_DAYS)) {
            throw invalid("reversalWindowDays must be between 0 and " + REVERSAL_WINDOW_MAX_DAYS + ", or null for no"
                    + " limit");
        }
        Integer before = dispatches.settings(access.businessId()).reversalWindowDays();
        if (!Objects.equals(before, reversalWindowDays)) {
            dispatches.updateReversalWindow(access.businessId(), reversalWindowDays, now());
            audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "business.dispatch-settings",
                    "business", access.businessId(),
                    Map.of("reversalWindowDays", new AuditChange(before, reversalWindowDays))));
        }
        return new DispatchSettings(reversalWindowDays);
    }

    // --- views ------------------------------------------------------------------------------------

    private DispatchView view(UUID businessId, DispatchRow row) {
        List<LineRow> lineRows = dispatches.findLines(businessId, List.of(row.id())).getOrDefault(row.id(), List.of());
        List<DispatchLineView> lines = lineRows.stream()
                .map(line -> new DispatchLineView(line.lineNo(), line.id(), line.orderLineId(), line.productId(),
                        line.sku(), line.productName(), ProductRules.plain(line.quantity()), line.unit(),
                        ProductRules.plain(line.unitFactor()), ProductRules.plain(line.baseQuantity()),
                        line.baseUnit(), ProductRules.plain(line.reversedQuantity()),
                        ProductRules.plain(line.returnedQuantity()), ProductRules.plain(line.outstanding())))
                .toList();
        Map<UUID, List<ReversalLineView>> reversedLines = new HashMap<>();
        for (ReversalLineRow line : dispatches.findReversalLines(businessId, row.id())) {
            reversedLines.computeIfAbsent(line.reversalId(), key -> new ArrayList<>())
                    .add(new ReversalLineView(line.dispatchLineId(), ProductRules.plain(line.quantity()), line.unit(),
                            ProductRules.plain(line.baseQuantity())));
        }
        List<ReversalView> reversals = new ArrayList<>();
        for (ReversalRow reversal : dispatches.findReversals(businessId, row.id())) {
            reversals.add(new ReversalView(reversal.id(), reversal.reason(), reversal.note(),
                    reversal.reversedByMembershipId(), reversal.reversedAt(),
                    reversedLines.getOrDefault(reversal.id(), List.of())));
        }
        List<ReturnRef> returns = dispatches.findReturns(businessId, row.id()).stream()
                .map(ref -> new ReturnRef(ref.id(), ref.number(), ref.status(), ref.receivedAt()))
                .toList();
        CancellationView cancellation = row.cancelReason() == null ? null : new CancellationView(row.cancelReason(),
                row.cancelNote(), row.cancelledByMembershipId(), row.cancelledAt());
        Instant reversibleUntil = row.status() == DispatchStatus.CONFIRMED
                ? reversibleUntil(row, dispatches.settings(businessId))
                : null;
        DispatchDetails details = row.details();
        return new DispatchView(row.id(), row.number(), row.status(), row.orderId(), row.orderNumber(),
                new CustomerRef(row.customerId(), row.customerName()), row.godownId(), row.godownName(),
                details.dispatchDate(), details.vehicleNumber(), details.driverName(), details.driverPhone(),
                details.transportReference(), details.note(), lines, reversals, returns, cancellation,
                reversibleUntil, auditHistory.summaries(businessId, RESOURCE, row.id(), HISTORY_LIMIT),
                row.createdByMembershipId(), row.updatedByMembershipId(), row.confirmedByMembershipId(),
                row.createdAt(), row.updatedAt(), row.confirmedAt(), row.version());
    }

    private static Instant reversibleUntil(DispatchRow row, Settings settings) {
        return settings.reversalWindowDays() == null || row.confirmedAt() == null
                ? null
                : row.confirmedAt().plus(Duration.ofDays(settings.reversalWindowDays()));
    }

    private static List<DraftLine> draftLines(List<LineRow> rows) {
        return rows.stream()
                .map(line -> new DraftLine(line.productId(), line.sku(), line.baseUnit(), line.orderLineId(),
                        ProductRules.plain(line.quantity()), line.unit(), ProductRules.plain(line.unitFactor()),
                        ProductRules.plain(line.baseQuantity())))
                .toList();
    }

    // --- events -----------------------------------------------------------------------------------

    private static Map<String, Object> event(UUID businessId, DispatchRow row, String number) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("businessId", businessId);
        event.put("dispatchId", row.id());
        event.put("number", number);
        event.put("orderId", row.orderId());
        event.put("customerId", row.customerId());
        event.put("godownId", row.godownId());
        return event;
    }

    private static Map<String, Object> eventLine(LineRow line, BigDecimal baseQuantity) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("dispatchLineId", line.id());
        entry.put("orderLineId", line.orderLineId());
        entry.put("productId", line.productId());
        entry.put("baseQuantity", baseQuantity);
        return entry;
    }

    static Map<String, String> attribution(BusinessAccess access) {
        return Map.of("actorMembershipId", access.membershipId().toString(),
                "initiatorMembershipId", access.membershipId().toString());
    }

    // --- validation -------------------------------------------------------------------------------

    /**
     * Checks direct lines: 1 to {@value #MAX_LINES}, each active product of this business at most
     * once, a unit it counts in and a positive quantity.
     */
    private List<DraftLine> directLines(UUID businessId, List<LineInput> inputs) {
        if (inputs == null || inputs.isEmpty() || inputs.size() > MAX_LINES) {
            throw invalid("lines must have 1 to " + MAX_LINES + " items");
        }
        Map<UUID, Integer> firstLine = new HashMap<>();
        for (int i = 0; i < inputs.size(); i++) {
            LineInput input = inputs.get(i);
            if (input == null || input.productId() == null || input.quantity() == null) {
                throw lineError(i, "productId and quantity are required");
            }
            if (input.orderLineId() != null) {
                throw lineError(i, "orderLineId is only for the dispatch of an order; set orderId");
            }
            Integer first = firstLine.putIfAbsent(input.productId(), i);
            if (first != null) {
                throw lineError(i, "the same product as lines[" + first + "]; list each product once");
            }
        }
        Map<UUID, StockProduct> found = products.findByIds(businessId, firstLine.keySet());
        List<DraftLine> lines = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            LineInput input = inputs.get(i);
            StockProduct product = found.get(input.productId());
            if (product == null) {
                throw lineError(i, "product not found");
            }
            if (product.status() != ProductService.Status.ACTIVE) {
                throw new ApiException(ErrorCode.PRODUCT_INACTIVE,
                        "lines[" + i + "]: product " + product.sku() + " is inactive and cannot be dispatched");
            }
            if (input.quantity().signum() <= 0) {
                throw lineError(i, "quantity must be greater than zero");
            }
            Unit unit = null;
            if (input.unit() != null && !input.unit().isBlank()) {
                unit = ProductRules.unit(input.unit());
                if (unit == null) {
                    throw lineError(i, "unit must be one of " + List.of(Unit.values()));
                }
            }
            StockQuantity quantity = switch (StockQuantity.convert(product, input.quantity(), unit)) {
                case Converted converted -> converted.quantity();
                case Problem problem -> throw lineError(i, problem.message());
            };
            lines.add(new DraftLine(product.id(), product.sku(), product.baseUnit().name(), null, quantity.entered(),
                    quantity.unit().name(), quantity.factor(), quantity.base()));
        }
        return lines;
    }

    /** Lines of an order's dispatch: {@code null} (every remaining quantity) when none are given. */
    private static List<OrderService.QuantityInput> orderQuantities(List<LineInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return null;
        }
        List<OrderService.QuantityInput> quantities = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            LineInput input = inputs.get(i);
            if (input != null && (input.productId() != null || (input.unit() != null && !input.unit().isBlank()))) {
                throw lineError(i, "a line of an order's dispatch takes orderLineId and quantity, in the order line's"
                        + " unit");
            }
            quantities.add(input == null ? null : new OrderService.QuantityInput(input.orderLineId(), input.quantity()));
        }
        return quantities;
    }

    private static DispatchDetails details(DetailsInput input) {
        if (input == null) {
            return DispatchDetails.withNote(null);
        }
        return new DispatchDetails(
                text("note", input.note(), NOTE_MAX),
                input.dispatchDate(),
                text("vehicleNumber", input.vehicleNumber(), VEHICLE_NUMBER_MAX),
                text("driverName", input.driverName(), DRIVER_NAME_MAX),
                text("driverPhone", input.driverPhone(), DRIVER_PHONE_MAX),
                text("transportReference", input.transportReference(), TRANSPORT_REFERENCE_MAX));
    }

    /** A godown of another business is not found; one of this business outside the scope is denied. */
    private void requireGodown(BusinessAccess access, UUID godownId) {
        if (godownId == null) {
            throw invalid("godownId is required");
        }
        if (godowns.findName(access.businessId(), godownId).isEmpty()) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Godown not found");
        }
        access.requireGodown(godownId);
    }

    private void requireCustomer(UUID businessId, UUID customerId) {
        if (customerId == null) {
            throw invalid("customerId is required");
        }
        if (customers.findForOrder(businessId, customerId).isEmpty()) {
            throw invalid("customerId: customer not found");
        }
    }

    /** The dispatch, if it exists in this business and its godown is in the member's scope. */
    private DispatchRow find(BusinessAccess access, UUID id) {
        return dispatches.find(access.businessId(), id)
                .filter(row -> access.godownScope().includes(row.godownId()))
                .orElseThrow(DispatchService::notFound);
    }

    /** {@link #find}, locked until the transaction ends. */
    private DispatchRow lock(BusinessAccess access, UUID id) {
        return dispatches.lock(access.businessId(), id)
                .filter(row -> access.godownScope().includes(row.godownId()))
                .orElseThrow(DispatchService::notFound);
    }

    /** Database precision, so a stored dispatch reads back exactly as returned. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static <T> T apply(Change<T> change, T current) {
        return change == null ? current : change.value();
    }

    static void diff(Map<String, AuditChange> changes, String field, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            changes.put(field, new AuditChange(before, after));
        }
    }

    /** Stripped text, {@code null} when blank. */
    static String text(String field, String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stripped = value.strip();
        if (stripped.length() > max) {
            throw invalid(field + " must be at most " + max + " characters");
        }
        return stripped;
    }

    public static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Dispatch not found");
    }

    static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

    static ApiException lineError(int index, String message) {
        return invalid("lines[" + index + "]: " + message);
    }

    // --- cursor -----------------------------------------------------------------------------------

    static String encodeCursor(DispatchRow last) {
        String raw = last.createdAt() + "|" + last.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static DispatchPosition decodeCursor(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            return new DispatchPosition(Instant.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | DateTimeParseException e) {
            throw invalid("cursor is invalid");
        }
    }
}
