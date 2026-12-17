package org.myorg.dispatchpay.dispatch;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.dispatch.ReturnService.InspectCommand;
import org.myorg.dispatchpay.dispatch.ReturnService.InspectionLineInput;
import org.myorg.dispatchpay.dispatch.ReturnService.LineInput;
import org.myorg.dispatchpay.dispatch.ReturnService.NewReturn;
import org.myorg.dispatchpay.dispatch.ReturnService.ReturnQuery;
import org.myorg.dispatchpay.dispatch.ReturnService.ReturnSummary;
import org.myorg.dispatchpay.dispatch.ReturnService.ReturnView;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Returns against confirmed dispatches of the business selected with {@value BusinessAccess#HEADER}:
 * recorded first, inspected later. Every change requires an {@code Idempotency-Key}; inspection also
 * requires the return's current {@code version}.
 */
@RestController
@RequestMapping("/v1/returns")
public class ReturnController {

    /** @param quantity in the dispatch line's unit */
    @Schema(name = "ReturnLineRequest")
    public record LineRequest(UUID dispatchLineId, BigDecimal quantity) {
    }

    /** @param creditNoteDecision one of {@link CreditNoteDecision}; {@code PENDING} when omitted */
    public record RecordReturnRequest(
            @NotNull UUID dispatchId,
            @Size(max = DispatchService.NOTE_MAX) String note,
            String creditNoteDecision,
            @Size(max = DispatchService.MAX_LINES) List<@NotNull LineRequest> lines,
            UUID id) {
    }

    /**
     * @param restockQuantity in the return line's unit
     * @param writeOffReason  one of {@link WriteOffReason}, for the quantity not restocked
     */
    public record InspectionLineRequest(UUID returnLineId, BigDecimal restockQuantity, String writeOffReason) {
    }

    /** @param creditNoteDecision one of {@link CreditNoteDecision}; unchanged when omitted */
    public record InspectRequest(
            @NotNull Long version,
            @Size(max = DispatchService.NOTE_MAX) String note,
            String creditNoteDecision,
            @Size(max = DispatchService.MAX_LINES) List<@NotNull InspectionLineRequest> lines) {
    }

    record RecordPayload(UUID businessId, UUID id, NewReturn command) {
    }

    record InspectPayload(UUID businessId, UUID returnId, InspectCommand command, long version) {
    }

    private final ReturnService returnService;
    private final IdempotentCommandExecutor idempotentExecutor;

    public ReturnController(ReturnService returnService, IdempotentCommandExecutor idempotentExecutor) {
        this.returnService = returnService;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Lists returns, newest first, with cursor pagination.
     *
     * @param status one or more {@link ReturnStatus}, comma-separated or repeated
     */
    @GetMapping
    CursorPage<ReturnSummary> list(
            @RequestParam(required = false) List<String> status,
            @RequestParam(required = false) String dispatchId,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String godownId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size,
            BusinessAccess access) {
        Set<ReturnStatus> statuses = EnumSet.noneOf(ReturnStatus.class);
        if (status != null) {
            status.stream().filter(value -> !value.isBlank())
                    .forEach(value -> statuses.add(DispatchController.constant(ReturnStatus.class, "status", value)));
        }
        ReturnQuery query = new ReturnQuery(statuses, DispatchController.uuid("dispatchId", dispatchId),
                DispatchController.uuid("customerId", customerId), DispatchController.uuid("godownId", godownId));
        return returnService.list(access, query, cursor, size);
    }

    /** Returns a return with its lines and inspection results. */
    @GetMapping("/{id}")
    ReturnView get(BusinessAccess access, @PathVariable String id) {
        return returnService.get(access, parse(id));
    }

    /**
     * Records goods received back against a confirmed dispatch ({@code 201}). Each quantity must be
     * within what its line has not had reversed or returned; no stock moves until inspection.
     */
    @PostMapping
    ResponseEntity<ReturnView> record(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody RecordReturnRequest body,
            BusinessAccess access) {
        NewReturn command = toNewReturn(body);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "returns.record",
                idempotencyKey, new RecordPayload(access.businessId(), body.id(), command));
        return idempotentExecutor
                .execute(request, ReturnView.class, () -> returnService.record(access, command, body.id()))
                .toResponse(HttpStatus.CREATED);
    }

    /** The command of a record request; offline sync parses its commands the same way (through a {@code *Requests} class: a public
     * non-endpoint method on a controller makes springdoc drop the summaries of all its endpoints). */
    static NewReturn toNewReturn(RecordReturnRequest body) {
        return new NewReturn(body.dispatchId(), body.note(), decision(body.creditNoteDecision()),
                body.lines() == null ? null : body.lines().stream()
                        .map(line -> line == null ? null : new LineInput(line.dispatchLineId(), line.quantity()))
                        .toList());
    }

    /** The command of an inspect request; offline sync parses its commands the same way (through a {@code *Requests} class: a public
     * non-endpoint method on a controller makes springdoc drop the summaries of all its endpoints). */
    static InspectCommand toInspectCommand(InspectRequest body) {
        return new InspectCommand(body.note(), decision(body.creditNoteDecision()),
                body.lines() == null ? null : body.lines().stream()
                        .map(line -> line == null ? null : new InspectionLineInput(line.returnLineId(),
                                line.restockQuantity(), line.writeOffReason() == null
                                        || line.writeOffReason().isBlank() ? null
                                        : DispatchController.constant(WriteOffReason.class, "writeOffReason",
                                                line.writeOffReason())))
                        .toList());
    }

    /**
     * Inspects a received return at its current {@code version}: per line, how much is restocked and
     * why the rest is written off. Restocked quantities post RETURN movements into the dispatch's godown.
     */
    @PostMapping("/{id}/inspect")
    ResponseEntity<ReturnView> inspect(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @Valid @RequestBody InspectRequest body,
            BusinessAccess access) {
        UUID returnId = parse(id);
        long version = body.version();
        InspectCommand command = toInspectCommand(body);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "returns.inspect",
                idempotencyKey, new InspectPayload(access.businessId(), returnId, command, version));
        return idempotentExecutor
                .execute(request, ReturnView.class, () -> returnService.inspect(access, returnId, command, version))
                .toResponse(HttpStatus.OK);
    }

    private static CreditNoteDecision decision(String value) {
        return value == null || value.isBlank() ? null
                : DispatchController.constant(CreditNoteDecision.class, "creditNoteDecision", value);
    }

    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw ReturnService.notFound();
        }
    }
}
