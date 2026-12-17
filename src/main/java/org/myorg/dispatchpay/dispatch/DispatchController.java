package org.myorg.dispatchpay.dispatch;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.dispatch.DispatchService.CancelCommand;
import org.myorg.dispatchpay.dispatch.DispatchService.DetailsInput;
import org.myorg.dispatchpay.dispatch.DispatchService.DispatchChanges;
import org.myorg.dispatchpay.dispatch.DispatchService.DispatchQuery;
import org.myorg.dispatchpay.dispatch.DispatchService.DispatchSettings;
import org.myorg.dispatchpay.dispatch.DispatchService.DispatchSummary;
import org.myorg.dispatchpay.dispatch.DispatchService.DispatchView;
import org.myorg.dispatchpay.dispatch.DispatchService.LineInput;
import org.myorg.dispatchpay.dispatch.DispatchService.NewDispatch;
import org.myorg.dispatchpay.dispatch.DispatchService.ReverseCommand;
import org.myorg.dispatchpay.dispatch.DispatchService.ReverseLineInput;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.platform.web.PatchRequest;
import org.myorg.dispatchpay.platform.web.PatchRequest.Change;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Dispatches of the business selected with {@value BusinessAccess#HEADER}, and the owner's dispatch
 * settings. Every change requires an {@code Idempotency-Key}; edits and confirmation also require
 * the dispatch's current {@code version}. Dates are ISO calendar dates ({@code 2026-11-30}).
 */
@RestController
public class DispatchController {

    private static final Set<String> PATCH_FIELDS = Set.of("customerId", "godownId", "note", "dispatchDate",
            "vehicleNumber", "driverName", "driverPhone", "transportReference", "lines", "version");

    /**
     * A direct line ({@code productId}, {@code quantity}, optional {@code unit}) or a line of an
     * order's dispatch ({@code orderLineId} and {@code quantity} in the order line's unit).
     */
    @Schema(name = "DispatchLineRequest")
    public record LineRequest(UUID productId, UUID orderLineId, BigDecimal quantity, @Size(max = 16) String unit) {
    }

    /**
     * @param orderId fulfils that confirmed order: customer and godown are the order's, and omitted
     *                lines mean every remaining quantity
     */
    public record CreateDispatchRequest(
            UUID orderId,
            UUID customerId,
            UUID godownId,
            @Size(max = DispatchService.NOTE_MAX) String note,
            String dispatchDate,
            @Size(max = DispatchService.VEHICLE_NUMBER_MAX) String vehicleNumber,
            @Size(max = DispatchService.DRIVER_NAME_MAX) String driverName,
            @Size(max = DispatchService.DRIVER_PHONE_MAX) String driverPhone,
            @Size(max = DispatchService.TRANSPORT_REFERENCE_MAX) String transportReference,
            @Size(max = DispatchService.MAX_LINES) List<@NotNull @Valid LineRequest> lines,
            UUID id) {
    }

    @Schema(name = "DispatchConfirmRequest")
    public record ConfirmRequest(@NotNull Long version) {
    }

    /** @param reason one of {@link DispatchCancelReason}; {@code OTHER} needs a note */
    @Schema(name = "DispatchCancelRequest")
    public record CancelRequest(String reason, @Size(max = DispatchService.NOTE_MAX) String note) {
    }

    /** @param quantity in the dispatch line's unit */
    public record ReverseLineRequest(UUID dispatchLineId, BigDecimal quantity) {
    }

    /**
     * @param reason one of {@link ReversalReason}; {@code OTHER} needs a note
     * @param lines  quantities to reverse; everything not yet reversed or returned when omitted
     */
    public record ReverseRequest(String reason, @Size(max = DispatchService.NOTE_MAX) String note,
            @Size(max = DispatchService.MAX_LINES) List<@NotNull ReverseLineRequest> lines) {
    }

    /** Idempotency payloads: the business (and dispatch) are part of the content. */
    record CreatePayload(UUID businessId, UUID id, NewDispatch dispatch) {
    }

    record UpdatePayload(UUID businessId, UUID dispatchId, DispatchChanges changes, long version) {
    }

    record ConfirmPayload(UUID businessId, UUID dispatchId, long version) {
    }

    record CancelPayload(UUID businessId, UUID dispatchId, CancelCommand command) {
    }

    record ReversePayload(UUID businessId, UUID dispatchId, ReverseCommand command) {
    }

    record SettingsPayload(UUID businessId, Integer reversalWindowDays) {
    }

    private final DispatchService dispatchService;
    private final IdempotentCommandExecutor idempotentExecutor;
    private final JsonMapper jsonMapper;

    public DispatchController(DispatchService dispatchService, IdempotentCommandExecutor idempotentExecutor,
            JsonMapper jsonMapper) {
        this.dispatchService = dispatchService;
        this.idempotentExecutor = idempotentExecutor;
        this.jsonMapper = jsonMapper;
    }

    /**
     * Lists dispatches, newest first, with cursor pagination.
     *
     * @param status   one or more {@link DispatchStatus}, comma-separated or repeated
     * @param dateFrom first dispatch date included
     * @param dateTo   last dispatch date included
     * @param q        dispatch number prefix, ignoring case
     * @param cursor   {@code nextCursor} of the previous page
     */
    @GetMapping("/v1/dispatches")
    CursorPage<DispatchSummary> list(
            @RequestParam(required = false) List<String> status,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String godownId,
            @RequestParam(required = false) String orderId,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size,
            BusinessAccess access) {
        Set<DispatchStatus> statuses = EnumSet.noneOf(DispatchStatus.class);
        if (status != null) {
            status.stream().filter(value -> !value.isBlank())
                    .forEach(value -> statuses.add(constant(DispatchStatus.class, "status", value)));
        }
        DispatchQuery query = new DispatchQuery(statuses, uuid("customerId", customerId), uuid("godownId", godownId),
                uuid("orderId", orderId), date("dateFrom", dateFrom), date("dateTo", dateTo), q);
        return dispatchService.list(access, query, cursor, size);
    }

    /** Returns a dispatch with its lines, reversals and returns. */
    @GetMapping("/v1/dispatches/{id}")
    DispatchView get(BusinessAccess access, @PathVariable String id) {
        return dispatchService.get(access, parse(id));
    }

    /**
     * Creates a draft dispatch ({@code 201}), direct or for an open order; no stock moves.
     * Order-linked quantities must be within what the order has remaining.
     */
    @PostMapping("/v1/dispatches")
    ResponseEntity<DispatchView> create(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreateDispatchRequest body,
            BusinessAccess access) {
        NewDispatch dispatch = toNewDispatch(body);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "dispatches.create",
                idempotencyKey, new CreatePayload(access.businessId(), body.id(), dispatch));
        return idempotentExecutor
                .execute(request, DispatchView.class, () -> dispatchService.create(access, dispatch, body.id()))
                .toResponse(HttpStatus.CREATED);
    }

    /** The command of a create request; offline sync parses its commands the same way (through a {@code *Requests} class: a public
     * non-endpoint method on a controller makes springdoc drop the summaries of all its endpoints). */
    static NewDispatch toNewDispatch(CreateDispatchRequest body) {
        return new NewDispatch(body.orderId(), body.customerId(), body.godownId(),
                new DetailsInput(body.note(), date("dispatchDate", body.dispatchDate()), body.vehicleNumber(),
                        body.driverName(), body.driverPhone(), body.transportReference()),
                lines(body.lines()));
    }

    /**
     * Drafts only. Omitted fields are left unchanged; {@code null} clears an optional detail.
     * {@code lines} replace all lines. {@code version} is required.
     */
    @PatchMapping("/v1/dispatches/{id}")
    ResponseEntity<DispatchView> update(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @RequestBody JsonNode body,
            BusinessAccess access) {
        UUID dispatchId = parse(id);
        PatchRequest patch = PatchRequest.of(body, PATCH_FIELDS);
        long version = patch.requiredWholeNumber("version", 0, Long.MAX_VALUE);
        Change<String> dispatchDate = patch.optionalText("dispatchDate", 10);
        DispatchChanges changes = new DispatchChanges(
                requiredUuid(body, "customerId"),
                requiredUuid(body, "godownId"),
                patch.optionalText("note", DispatchService.NOTE_MAX),
                dispatchDate == null ? null : new Change<>(date("dispatchDate", dispatchDate.value())),
                patch.optionalText("vehicleNumber", DispatchService.VEHICLE_NUMBER_MAX),
                patch.optionalText("driverName", DispatchService.DRIVER_NAME_MAX),
                patch.optionalText("driverPhone", DispatchService.DRIVER_PHONE_MAX),
                patch.optionalText("transportReference", DispatchService.TRANSPORT_REFERENCE_MAX),
                body.has("lines") ? lines(List.of(array(body, "lines", LineRequest[].class))) : null);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "dispatches.update",
                idempotencyKey, new UpdatePayload(access.businessId(), dispatchId, changes, version));
        return idempotentExecutor
                .execute(request, DispatchView.class,
                        () -> dispatchService.update(access, dispatchId, changes, version))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Confirms a draft at its current {@code version}: posts one DISPATCH stock movement per line,
     * adds the quantities to the order and assigns the dispatch number. Nothing is posted when stock or
     * the order's remaining quantity falls short. Confirming a confirmed dispatch returns it unchanged.
     */
    @PostMapping("/v1/dispatches/{id}/confirm")
    ResponseEntity<DispatchView> confirm(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @Valid @RequestBody ConfirmRequest body,
            BusinessAccess access) {
        UUID dispatchId = parse(id);
        long version = body.version();
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "dispatches.confirm",
                idempotencyKey, new ConfirmPayload(access.businessId(), dispatchId, version));
        return idempotentExecutor
                .execute(request, DispatchView.class, () -> dispatchService.confirm(access, dispatchId, version))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Cancels a draft with a reason (and a note for {@code OTHER}); a confirmed dispatch is reversed instead.
     */
    @PostMapping("/v1/dispatches/{id}/cancel")
    ResponseEntity<DispatchView> cancel(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @Valid @RequestBody CancelRequest body,
            BusinessAccess access) {
        UUID dispatchId = parse(id);
        CancelCommand command = new CancelCommand(reason(DispatchCancelReason.class, body.reason()), body.note());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "dispatches.cancel",
                idempotencyKey, new CancelPayload(access.businessId(), dispatchId, command));
        return idempotentExecutor
                .execute(request, DispatchView.class, () -> dispatchService.cancel(access, dispatchId, command))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Reverses the given quantities of a confirmed dispatch, or everything not yet reversed or returned,
     * within the business's reversal window. Stock comes back into the godown, the order reopens and
     * linked invoices are flagged for review.
     */
    @PostMapping("/v1/dispatches/{id}/reverse")
    ResponseEntity<DispatchView> reverse(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            @Valid @RequestBody ReverseRequest body,
            BusinessAccess access) {
        UUID dispatchId = parse(id);
        ReverseCommand command = new ReverseCommand(reason(ReversalReason.class, body.reason()), body.note(),
                body.lines() == null ? null : body.lines().stream()
                        .map(line -> new ReverseLineInput(line.dispatchLineId(), line.quantity()))
                        .toList());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "dispatches.reverse",
                idempotencyKey, new ReversePayload(access.businessId(), dispatchId, command));
        return idempotentExecutor
                .execute(request, DispatchView.class, () -> dispatchService.reverse(access, dispatchId, command))
                .toResponse(HttpStatus.OK);
    }

    // --- settings ---------------------------------------------------------------------------------

    /** Returns the business's dispatch settings, such as the reversal window. */
    @GetMapping("/v1/dispatch-settings")
    DispatchSettings settings(BusinessAccess access) {
        return dispatchService.settings(access);
    }

    /** Owner only. {@code reversalWindowDays} is required: 0 to 3650, or {@code null} for no limit. */
    @PutMapping("/v1/dispatch-settings")
    ResponseEntity<DispatchSettings> updateSettings(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @RequestBody JsonNode body,
            BusinessAccess access) {
        Change<Long> window = PatchRequest.of(body, Set.of("reversalWindowDays"))
                .optionalWholeNumber("reversalWindowDays", 0, DispatchService.REVERSAL_WINDOW_MAX_DAYS);
        if (window == null) {
            throw invalid("reversalWindowDays is required; null means no limit");
        }
        Integer days = window.value() == null ? null : window.value().intValue();
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "dispatch-settings.update",
                idempotencyKey, new SettingsPayload(access.businessId(), days));
        return idempotentExecutor
                .execute(request, DispatchSettings.class, () -> dispatchService.updateSettings(access, days))
                .toResponse(HttpStatus.OK);
    }

    // --- parsing ----------------------------------------------------------------------------------

    private static List<LineInput> lines(List<LineRequest> lines) {
        return lines == null ? null : lines.stream()
                .map(line -> line == null ? null
                        : new LineInput(line.productId(), line.orderLineId(), line.quantity(), line.unit()))
                .toList();
    }

    /** A JSON array field of a PATCH body; {@code null} is not allowed. */
    private <T> T[] array(JsonNode body, String field, Class<T[]> type) {
        JsonNode node = body.get(field);
        if (!node.isArray()) {
            throw invalid(field + " must be an array");
        }
        try {
            T[] items = jsonMapper.treeToValue(node, type);
            for (T item : items) {
                if (item == null) {
                    throw invalid(field + " must not contain null");
                }
            }
            return items;
        } catch (JacksonException e) {
            throw invalid(field + " is not valid: " + e.getOriginalMessage());
        }
    }

    /** A PATCH field that cannot be cleared: {@code null} when absent. */
    private static UUID requiredUuid(JsonNode body, String field) {
        if (!body.has(field)) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isString()) {
            throw invalid(field + " must be a UUID");
        }
        return uuid(field, node.asString());
    }

    static UUID uuid(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw invalid(name + " must be a UUID");
        }
    }

    private static LocalDate date(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw invalid(name + " must be a date like 2026-11-30");
        }
    }

    private static <E extends Enum<E>> E reason(Class<E> type, String value) {
        if (value == null || value.isBlank()) {
            throw invalid("reason is required");
        }
        return constant(type, "reason", value);
    }

    static <E extends Enum<E>> E constant(Class<E> type, String name, String value) {
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw invalid(name + " must be one of " + List.of(type.getEnumConstants()));
        }
    }

    /** A malformed id is just another id that does not exist here. */
    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw DispatchService.notFound();
        }
    }

    static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
