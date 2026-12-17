package org.myorg.dispatchpay.dispatch;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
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
import org.myorg.dispatchpay.catalog.Unit;
import org.myorg.dispatchpay.dispatch.DispatchQuantities.QuantityInput;
import org.myorg.dispatchpay.dispatch.DispatchQuantities.Taken;
import org.myorg.dispatchpay.dispatch.DispatchRepository.DispatchRow;
import org.myorg.dispatchpay.dispatch.DispatchRepository.LineRow;
import org.myorg.dispatchpay.dispatch.ReturnRepository.NewReturnLine;
import org.myorg.dispatchpay.dispatch.ReturnRepository.ReturnFilter;
import org.myorg.dispatchpay.dispatch.ReturnRepository.ReturnLineRow;
import org.myorg.dispatchpay.dispatch.ReturnRepository.ReturnPosition;
import org.myorg.dispatchpay.dispatch.ReturnRepository.ReturnRow;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.outbox.OutboxWriter;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.stock.StockQuantity;
import org.myorg.dispatchpay.stock.StockService;
import org.myorg.dispatchpay.stock.StockService.DocumentLine;
import org.myorg.dispatchpay.stock.StockService.DocumentSource;
import org.myorg.dispatchpay.stock.StockService.PostedLine;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Goods a customer sent back against a confirmed dispatch, in two steps. Recording a return
 * ({@link Permission#RETURN_RECORD}) counts the quantities against the original dispatch lines,
 * which can give back at most what they dispatched less what was reversed or returned, and moves
 * no stock. Inspecting it decides, line by line, what goes back into stock (posted as RETURN
 * movements into the dispatch's godown) and why the rest is written off. A return never changes
 * the order's fulfilment or any invoice: it only records whether a credit note should follow
 * (M08). Reading needs {@link Permission#DISPATCH_READ}; workers see only their godowns.
 */
@Service
public class ReturnService {

    static final String RESOURCE = "sales_return";

    // --- commands ---------------------------------------------------------------------------------

    /** @param quantity in the dispatch line's unit */
    public record LineInput(UUID dispatchLineId, BigDecimal quantity) {
    }

    /** @param creditNoteDecision {@link CreditNoteDecision#PENDING} when {@code null} */
    public record NewReturn(UUID dispatchId, String note, CreditNoteDecision creditNoteDecision,
            List<LineInput> lines) {
    }

    /**
     * @param restockQuantity in the return line's unit, 0 up to the returned quantity
     * @param writeOffReason  why the rest was not restocked; only when something was not
     */
    public record InspectionLineInput(UUID returnLineId, BigDecimal restockQuantity, WriteOffReason writeOffReason) {
    }

    /** {@code lines} must list every line of the return once; a {@code null} decision keeps it. */
    public record InspectCommand(String note, CreditNoteDecision creditNoteDecision,
            List<InspectionLineInput> lines) {
    }

    /** Filters of {@link #list}; {@code null} fields do not filter. */
    public record ReturnQuery(Set<ReturnStatus> statuses, UUID dispatchId, UUID customerId, UUID godownId) {
    }

    // --- views ------------------------------------------------------------------------------------

    @Schema(name = "ReturnDispatchRef")
    public record DispatchRef(UUID id, String number) {
    }

    @Schema(name = "ReturnCustomerRef")
    public record CustomerRef(UUID id, String name) {
    }

    /**
     * Quantities are in {@code baseUnit} except {@code quantity} (in {@code unit}). Until inspected,
     * {@code restockedQuantity} and {@code writtenOffQuantity} are {@code null}.
     */
    public record ReturnLineView(
            int line,
            UUID id,
            UUID dispatchLineId,
            UUID productId,
            String sku,
            String productName,
            BigDecimal quantity,
            String unit,
            BigDecimal unitFactor,
            BigDecimal baseQuantity,
            String baseUnit,
            BigDecimal restockedQuantity,
            BigDecimal writtenOffQuantity,
            WriteOffReason writeOffReason) {
    }

    public record ReturnView(
            UUID id,
            String number,
            ReturnStatus status,
            DispatchRef dispatch,
            CustomerRef customer,
            UUID godownId,
            String godownName,
            String note,
            CreditNoteDecision creditNoteDecision,
            List<ReturnLineView> lines,
            UUID receivedByMembershipId,
            Instant receivedAt,
            String inspectionNote,
            UUID inspectedByMembershipId,
            Instant inspectedAt,
            List<AuditSummary> history,
            Instant updatedAt,
            long version) {
    }

    public record ReturnSummary(
            UUID id,
            String number,
            ReturnStatus status,
            DispatchRef dispatch,
            CustomerRef customer,
            UUID godownId,
            String godownName,
            CreditNoteDecision creditNoteDecision,
            int lineCount,
            Instant receivedAt,
            Instant inspectedAt,
            long version) {
    }

    private final ReturnRepository returns;
    private final DispatchRepository dispatches;
    private final StockService stock;
    private final AuditWriter audit;
    private final AuditHistoryService auditHistory;
    private final OutboxWriter outbox;
    private final DispatchBilling billing;
    private final Clock clock;

    public ReturnService(ReturnRepository returns, DispatchRepository dispatches, StockService stock,
            AuditWriter audit, AuditHistoryService auditHistory, OutboxWriter outbox, DispatchBilling billing,
            Clock clock) {
        this.returns = returns;
        this.dispatches = dispatches;
        this.stock = stock;
        this.audit = audit;
        this.auditHistory = auditHistory;
        this.outbox = outbox;
        this.billing = billing;
        this.clock = clock;
    }

    // --- M07.S07 record ---------------------------------------------------------------------------

    /**
     * Records goods received back against a confirmed dispatch. Each quantity must be within what
     * its dispatch line has not yet had reversed or returned, checked under the dispatch's lock so
     * concurrent returns and reversals cannot exceed it. Moves no stock until inspected. Emits
     * {@code return.recorded}. Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ReturnView record(BusinessAccess access, NewReturn command) {
        return record(access, command, null);
    }

    /**
     * Records a return with the id the client chose ({@code null}: a new one). An id already used for
     * a return of this business returns that return unchanged; one used elsewhere conflicts.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ReturnView record(BusinessAccess access, NewReturn command, UUID requestedId) {
        access.require(Permission.RETURN_RECORD);
        if (requestedId != null) {
            Optional<UUID> owner = returns.businessOf(requestedId);
            if (owner.isPresent()) {
                if (!owner.get().equals(access.businessId())) {
                    throw new ApiException(ErrorCode.CONFLICT, "id is already used; choose another");
                }
                return get(access, requestedId);
            }
        }
        if (command.dispatchId() == null) {
            throw DispatchService.invalid("dispatchId is required");
        }
        String note = DispatchService.text("note", command.note(), DispatchService.NOTE_MAX);
        CreditNoteDecision decision = command.creditNoteDecision() == null
                ? CreditNoteDecision.PENDING
                : command.creditNoteDecision();
        if (command.lines() == null) {
            throw DispatchService.invalid("lines must have 1 to " + DispatchService.MAX_LINES + " items");
        }
        UUID businessId = access.businessId();
        DispatchRow dispatch = dispatches.lock(businessId, command.dispatchId())
                .filter(row -> access.godownScope().includes(row.godownId()))
                .orElseThrow(() -> DispatchService.invalid("dispatchId: dispatch not found"));
        if (dispatch.status() != DispatchStatus.CONFIRMED) {
            throw new ApiException(ErrorCode.INVALID_DISPATCH_STATE, dispatch.status() == DispatchStatus.REVERSED
                    ? "Dispatch " + dispatch.number() + " was reversed in full; nothing can be returned"
                    : "Only a confirmed dispatch can have returns; this one is " + dispatch.status());
        }
        List<LineRow> lines = dispatches.findLines(businessId, List.of(dispatch.id()))
                .getOrDefault(dispatch.id(), List.of());
        List<Taken> taken = DispatchQuantities.taken(lines, command.lines().stream()
                .map(line -> line == null ? null : new QuantityInput(line.dispatchLineId(), line.quantity()))
                .toList(), "return");

        UUID id = requestedId != null ? requestedId : UUID.randomUUID();
        Instant now = now();
        String number = "RET-%06d".formatted(returns.nextNumber(businessId));
        returns.insert(id, businessId, number, dispatch.id(), dispatch.customerId(), dispatch.godownId(), note,
                decision, access.membershipId(), now);
        List<NewReturnLine> newLines = new ArrayList<>();
        List<Map<String, Object>> auditLines = new ArrayList<>();
        for (int i = 0; i < taken.size(); i++) {
            Taken take = taken.get(i);
            newLines.add(new NewReturnLine(UUID.randomUUID(), i + 1, take.line().id(), take.line().productId(),
                    take.quantity(), take.unit(), take.factor(), take.baseQuantity()));
            dispatches.addReturned(take.line().id(), take.baseQuantity());
            Map<String, Object> auditLine = new LinkedHashMap<>();
            auditLine.put("dispatchLineId", take.line().id());
            auditLine.put("productId", take.line().productId());
            auditLine.put("quantity", take.quantity());
            auditLine.put("unit", take.unit());
            auditLine.put("baseQuantity", take.baseQuantity());
            auditLines.add(auditLine);
        }
        returns.insertLines(businessId, id, newLines);
        dispatches.touch(dispatch.id(), dispatch.status(), access.membershipId(), now);

        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, ReturnStatus.RECEIVED.name()));
        changes.put("number", new AuditChange(null, number));
        changes.put("dispatchId", new AuditChange(null, dispatch.id()));
        changes.put("creditNoteDecision", new AuditChange(null, decision.name()));
        if (note != null) {
            changes.put("note", new AuditChange(null, note));
        }
        changes.put("lines", new AuditChange(null, auditLines));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "return.record", RESOURCE, id, changes));

        Map<String, Object> event = event(businessId, id, number, dispatch, decision);
        event.put("lines", auditLines);
        outbox.append(RESOURCE, id.toString(), "return.recorded", event, businessId,
                DispatchService.attribution(access));
        return describe(access, id);
    }

    // --- inspect ----------------------------------------------------------------------------------

    /**
     * Inspects a received return last read at {@code expectedVersion}: for every line, how much goes
     * back into stock and why the rest is written off (a note is needed for
     * {@link WriteOffReason#OTHER}). Restocked quantities post RETURN movements into the dispatch's
     * godown; nothing else moves. Emits {@code return.inspected}; a credit note REQUIRED builds one
     * from the dispatch's invoice ({@link DispatchBilling}). Runs inside the idempotent
     * command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ReturnView inspect(BusinessAccess access, UUID id, InspectCommand command, long expectedVersion) {
        access.require(Permission.RETURN_RECORD);
        String note = DispatchService.text("note", command.note(), DispatchService.NOTE_MAX);
        UUID businessId = access.businessId();
        ReturnRow row = lock(access, id);
        if (row.status() != ReturnStatus.RECEIVED) {
            throw new ApiException(ErrorCode.INVALID_RETURN_STATE, "Return " + row.number() + " is already inspected");
        }
        if (row.version() != expectedVersion) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT,
                    "This return was changed by another request; reload and retry");
        }
        List<ReturnLineRow> lines = returns.findLines(businessId, List.of(id)).getOrDefault(id, List.of());
        List<InspectionLineInput> inputs = command.lines() == null ? List.of() : command.lines();
        if (inputs.size() != lines.size()) {
            throw DispatchService.invalid("lines must list each of the return's " + lines.size() + " lines once");
        }
        Map<UUID, ReturnLineRow> byId = new HashMap<>();
        lines.forEach(line -> byId.put(line.id(), line));
        Map<UUID, Integer> firstLine = new HashMap<>();
        List<Inspected> inspected = new ArrayList<>();
        boolean other = false;
        for (int i = 0; i < inputs.size(); i++) {
            InspectionLineInput input = inputs.get(i);
            if (input == null || input.returnLineId() == null || input.restockQuantity() == null) {
                throw DispatchService.lineError(i, "returnLineId and restockQuantity are required");
            }
            Integer first = firstLine.putIfAbsent(input.returnLineId(), i);
            if (first != null) {
                throw DispatchService.lineError(i, "the same return line as lines[" + first + "]; list each line once");
            }
            ReturnLineRow line = byId.get(input.returnLineId());
            if (line == null) {
                throw DispatchService.lineError(i, "return line not found");
            }
            BigDecimal restock = ProductRules.plain(input.restockQuantity());
            if (restock.signum() < 0 || restock.compareTo(line.quantity()) > 0) {
                throw DispatchService.lineError(i, "restockQuantity must be between 0 and the returned "
                        + ProductRules.plain(line.quantity()).toPlainString() + " " + line.unit());
            }
            BigDecimal restockBase = ProductRules.plain(restock.multiply(line.unitFactor()));
            if (!ProductRules.fitsDecimal(restock) || !ProductRules.fitsDecimal(restockBase)) {
                throw DispatchService.lineError(i, "restockQuantity must have at most "
                        + ProductRules.MAX_INTEGER_DIGITS + " digits before and " + ProductRules.SCALE
                        + " after the decimal point, also in " + line.baseUnit());
            }
            boolean writtenOff = restockBase.compareTo(line.baseQuantity()) < 0;
            if (writtenOff && input.writeOffReason() == null) {
                throw DispatchService.lineError(i, "writeOffReason is required for the quantity not restocked");
            }
            if (!writtenOff && input.writeOffReason() != null) {
                throw DispatchService.lineError(i, "writeOffReason is only for a quantity that is not restocked");
            }
            other |= input.writeOffReason() == WriteOffReason.OTHER;
            inspected.add(new Inspected(line, restock, restockBase, input.writeOffReason()));
        }
        if (other && note == null) {
            throw DispatchService.invalid("note is required when a writeOffReason is OTHER");
        }
        CreditNoteDecision decision = command.creditNoteDecision() == null
                ? row.creditNoteDecision()
                : command.creditNoteDecision();

        Instant now = now();
        List<Inspected> restocked = inspected.stream().filter(line -> line.restockBase().signum() > 0).toList();
        List<PostedLine> posted = restocked.isEmpty() ? List.of() : stock.postDocument(businessId,
                access.membershipId(), DocumentSource.SALES_RETURN, id, row.godownId(), restocked.stream()
                        .map(line -> new DocumentLine(line.line().productId(), line.line().sku(), line.line().lineNo(),
                                new StockQuantity(line.restock(), Unit.valueOf(line.line().unit()),
                                        ProductRules.plain(line.line().unitFactor()), line.restockBase())))
                        .toList(), now);
        Map<UUID, PostedLine> movements = new HashMap<>();
        for (int i = 0; i < restocked.size(); i++) {
            movements.put(restocked.get(i).line().id(), posted.get(i));
        }
        List<Map<String, Object>> auditLines = new ArrayList<>();
        for (Inspected line : inspected) {
            returns.inspectLine(line.line().id(), line.restockBase(), line.reason());
            Map<String, Object> auditLine = new LinkedHashMap<>();
            auditLine.put("returnLineId", line.line().id());
            auditLine.put("productId", line.line().productId());
            auditLine.put("restockedQuantity", line.restockBase());
            auditLine.put("writtenOffQuantity", ProductRules.plain(line.line().baseQuantity()
                    .subtract(line.restockBase())));
            auditLine.put("writeOffReason", line.reason() == null ? null : line.reason().name());
            PostedLine movement = movements.get(line.line().id());
            if (movement != null) {
                auditLine.put("movementId", movement.movementId());
                auditLine.put("balanceBefore", movement.balanceBefore());
                auditLine.put("balanceAfter", movement.balanceAfter());
            }
            auditLines.add(auditLine);
        }
        returns.markInspected(id, decision, note, access.membershipId(), now);

        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(ReturnStatus.RECEIVED.name(), ReturnStatus.INSPECTED.name()));
        DispatchService.diff(changes, "creditNoteDecision", row.creditNoteDecision().name(), decision.name());
        if (note != null) {
            changes.put("inspectionNote", new AuditChange(null, note));
        }
        changes.put("lines", new AuditChange(null, auditLines));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "return.inspect", RESOURCE, id, changes));

        DispatchRow dispatch = dispatches.find(businessId, row.dispatchId()).orElseThrow();
        Map<String, Object> event = event(businessId, id, row.number(), dispatch, decision);
        event.put("lines", auditLines);
        outbox.append(RESOURCE, id.toString(), "return.inspected", event, businessId,
                DispatchService.attribution(access));
        if (decision == CreditNoteDecision.REQUIRED) {
            billing.returnNeedsCredit(access, new DispatchBilling.InspectedReturn(id, row.number(), dispatch.id(),
                    dispatch.number(), row.customerId(),
                    LocalDate.ofInstant(now, ZoneId.of(dispatches.settings(businessId).timezone())),
                    lines.stream()
                            .map(line -> new DispatchBilling.ReturnedLine(line.id(), line.dispatchLineId(),
                                    ProductRules.plain(line.quantity()), line.unit(),
                                    ProductRules.plain(line.baseQuantity())))
                            .toList()));
        }
        return describe(access, id);
    }

    /** An inspected line: the restocked quantity as entered and in the base unit. */
    private record Inspected(ReturnLineRow line, BigDecimal restock, BigDecimal restockBase, WriteOffReason reason) {
    }

    // --- read -------------------------------------------------------------------------------------

    /** A return of a godown outside the member's scope is not found, like one of another business. */
    @Transactional(readOnly = true)
    public ReturnView get(BusinessAccess access, UUID id) {
        access.require(Permission.DISPATCH_READ);
        return view(access.businessId(), find(access, id));
    }

    /** Returns newest first, a cursor page at a time. Workers see only returns of their godowns. */
    @Transactional(readOnly = true)
    public CursorPage<ReturnSummary> list(BusinessAccess access, ReturnQuery query, String cursor, int size) {
        access.require(Permission.DISPATCH_READ);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw DispatchService.invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        if (query.godownId() != null) {
            access.requireGodown(query.godownId());
        }
        ReturnPosition after = cursor == null || cursor.isBlank() ? null : decodeCursor(cursor);
        List<ReturnRow> rows = returns.search(access.businessId(), access.godownScope().all(), access.membershipId(),
                new ReturnFilter(query.statuses(), query.dispatchId(), query.customerId(), query.godownId()), after,
                size + 1);
        boolean more = rows.size() > size;
        List<ReturnRow> page = more ? rows.subList(0, size) : rows;
        Map<UUID, List<ReturnLineRow>> lines = returns.findLines(access.businessId(),
                page.stream().map(ReturnRow::id).toList());
        List<ReturnSummary> items = page.stream()
                .map(row -> new ReturnSummary(row.id(), row.number(), row.status(),
                        new DispatchRef(row.dispatchId(), row.dispatchNumber()),
                        new CustomerRef(row.customerId(), row.customerName()), row.godownId(), row.godownName(),
                        row.creditNoteDecision(), lines.getOrDefault(row.id(), List.of()).size(), row.receivedAt(),
                        row.inspectedAt(), row.version()))
                .toList();
        return new CursorPage<>(items, more ? encodeCursor(page.getLast()) : null);
    }

    private ReturnView describe(BusinessAccess access, UUID id) {
        return view(access.businessId(), find(access, id));
    }

    private ReturnView view(UUID businessId, ReturnRow row) {
        List<ReturnLineView> lines = returns.findLines(businessId, List.of(row.id()))
                .getOrDefault(row.id(), List.of()).stream()
                .map(line -> new ReturnLineView(line.lineNo(), line.id(), line.dispatchLineId(), line.productId(),
                        line.sku(), line.productName(), ProductRules.plain(line.quantity()), line.unit(),
                        ProductRules.plain(line.unitFactor()), ProductRules.plain(line.baseQuantity()),
                        line.baseUnit(),
                        line.restockedQuantity() == null ? null : ProductRules.plain(line.restockedQuantity()),
                        line.restockedQuantity() == null ? null
                                : ProductRules.plain(line.baseQuantity().subtract(line.restockedQuantity())),
                        line.writeOffReason()))
                .toList();
        return new ReturnView(row.id(), row.number(), row.status(), new DispatchRef(row.dispatchId(),
                row.dispatchNumber()), new CustomerRef(row.customerId(), row.customerName()), row.godownId(),
                row.godownName(), row.note(), row.creditNoteDecision(), lines, row.receivedByMembershipId(),
                row.receivedAt(), row.inspectionNote(), row.inspectedByMembershipId(), row.inspectedAt(),
                auditHistory.summaries(businessId, RESOURCE, row.id(), DispatchService.HISTORY_LIMIT),
                row.updatedAt(), row.version());
    }

    private static Map<String, Object> event(UUID businessId, UUID id, String number, DispatchRow dispatch,
            CreditNoteDecision decision) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("businessId", businessId);
        event.put("returnId", id);
        event.put("number", number);
        event.put("dispatchId", dispatch.id());
        event.put("dispatchNumber", dispatch.number());
        event.put("orderId", dispatch.orderId());
        event.put("customerId", dispatch.customerId());
        event.put("godownId", dispatch.godownId());
        event.put("creditNoteDecision", decision.name());
        return event;
    }

    private ReturnRow find(BusinessAccess access, UUID id) {
        return returns.find(access.businessId(), id)
                .filter(row -> access.godownScope().includes(row.godownId()))
                .orElseThrow(ReturnService::notFound);
    }

    private ReturnRow lock(BusinessAccess access, UUID id) {
        return returns.lock(access.businessId(), id)
                .filter(row -> access.godownScope().includes(row.godownId()))
                .orElseThrow(ReturnService::notFound);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    public static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Return not found");
    }

    // --- cursor -----------------------------------------------------------------------------------

    static String encodeCursor(ReturnRow last) {
        String raw = last.receivedAt() + "|" + last.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static ReturnPosition decodeCursor(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            return new ReturnPosition(Instant.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | DateTimeParseException e) {
            throw DispatchService.invalid("cursor is invalid");
        }
    }
}
