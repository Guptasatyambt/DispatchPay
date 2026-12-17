package org.myorg.dispatchpay.sync;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.myorg.dispatchpay.audit.SyncAuditContext;
import org.myorg.dispatchpay.dispatch.DispatchController.CreateDispatchRequest;
import org.myorg.dispatchpay.dispatch.DispatchRequests;
import org.myorg.dispatchpay.dispatch.DispatchService;
import org.myorg.dispatchpay.dispatch.ReturnController.InspectRequest;
import org.myorg.dispatchpay.dispatch.ReturnController.RecordReturnRequest;
import org.myorg.dispatchpay.dispatch.ReturnService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.order.OrderController.CreateOrderRequest;
import org.myorg.dispatchpay.order.OrderController.OrderUpdate;
import org.myorg.dispatchpay.order.OrderRequests;
import org.myorg.dispatchpay.order.OrderService;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.platform.idempotency.IdempotentResult;
import org.myorg.dispatchpay.stock.StockController.InwardRequest;
import org.myorg.dispatchpay.stock.StockRequests;
import org.myorg.dispatchpay.stock.StockService;
import org.myorg.dispatchpay.voice.VoiceCommandController.SubmitRequest;
import org.myorg.dispatchpay.voice.VoiceCommandService;
import org.myorg.dispatchpay.voice.VoiceRequests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Applies a batch of commands queued on an offline device (M12.S01). Each command runs on its own,
 * in its own transaction, through the same service as its REST endpoint, with the caller's
 * permissions, and is recorded under its {@code clientCommandId}: sending a batch again returns the
 * stored outcome of every command that already succeeded and applies nothing twice (a failed command
 * stores nothing and is tried again). One command failing never stops the batch, except that a later
 * command touching a record whose earlier command failed in the same batch is not tried
 * ({@code DEPENDENCY_FAILED}). Audit events of applied commands are marked SYNC with the time the
 * action happened on the device and the time the server received it.
 *
 * <p>Payloads are the REST request bodies of the same actions; records created offline carry the id
 * the device chose ({@code payload.id}), so later commands can refer to them before they sync.
 */
@Service
public class SyncCommandService {

    public static final int MAX_COMMANDS = 50;

    private static final Logger log = LoggerFactory.getLogger(SyncCommandService.class);
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9._:-]{8,128}");
    private static final String DEPENDENCY_FAILED = "DEPENDENCY_FAILED";

    /** What a queued command does; its payload is the body of the REST request named. */
    public enum CommandType {
        /** {@code POST /v1/orders}; payload {@code id} recommended. */
        ORDER_DRAFT_CREATE,
        /** {@code PATCH /v1/orders/{orderId}}; payload {@code orderId} + fields; {@code expectedVersion} required. */
        ORDER_DRAFT_UPDATE,
        /** {@code POST /v1/dispatches}; payload {@code id} recommended. */
        DISPATCH_DRAFT_CREATE,
        /** {@code POST /v1/dispatches/{dispatchId}/confirm}; payload {@code dispatchId}; {@code expectedVersion} required. */
        DISPATCH_CONFIRM,
        /** {@code POST /v1/stock/inwards}. */
        STOCK_INWARD,
        /** {@code POST /v1/returns}; payload {@code id} recommended. */
        RETURN_RECORD,
        /** {@code POST /v1/returns/{returnId}/inspect}; payload {@code returnId} + fields; {@code expectedVersion} required. */
        RETURN_INSPECT,
        /** {@code POST /v1/voice-commands}; confirming the proposal stays online. */
        VOICE_COMMAND_SUBMIT
    }

    /**
     * @param clientCommandId the device's id for this command: 8-128 letters, digits, {@code . _ : -}
     * @param occurredAt      when the action happened on the device
     * @param expectedVersion the version of the record the device last saw (updates, confirms, inspections)
     */
    public record SyncCommand(String clientCommandId, String type, Instant occurredAt, Long expectedVersion,
            JsonNode payload) {
    }

    public enum Outcome {
        /** Applied (now or by an earlier send of the same command). */
        ACCEPTED,
        /** Invalid or not permitted; sending it again unchanged fails the same way. */
        REJECTED,
        /** The server's state differs from what the device saw (version, stock, status); fix and resend. */
        CONFLICT
    }

    public record CommandError(String code, String message) {
    }

    /**
     * @param replayed    the outcome stored when the same command was applied before
     * @param resourceType {@code ORDER}, {@code DISPATCH}, {@code RETURN}, {@code STOCK_DOCUMENT} or {@code VOICE_COMMAND}
     * @param result      the record as its REST endpoint returns it, when accepted
     */
    public record CommandResult(String clientCommandId, String type, Outcome status, boolean replayed,
            String resourceType, UUID resourceId, JsonNode result, CommandError error) {
    }

    public record BatchResult(Instant receivedAt, List<CommandResult> results) {
    }

    /** What is stored under a command's id once it is applied. */
    record Applied(String resourceType, UUID resourceId, JsonNode result) {
    }

    /** Idempotency content of a command: the business and everything but its timing. */
    record CommandContent(UUID businessId, String type, Long expectedVersion, JsonNode payload) {
    }

    /** A parsed command: the record ids it touches, and how to apply it. */
    private record Plan(List<UUID> refs, Supplier<Applied> apply) {
    }

    private final IdempotentCommandExecutor executor;
    private final OrderRequests orderRequests;
    private final OrderService orders;
    private final DispatchService dispatches;
    private final ReturnService returns;
    private final StockService stock;
    private final VoiceCommandService voice;
    private final Validator validator;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public SyncCommandService(IdempotentCommandExecutor executor, OrderRequests orderRequests,
            OrderService orders, DispatchService dispatches, ReturnService returns, StockService stock,
            VoiceCommandService voice, Validator validator, JsonMapper jsonMapper, Clock clock) {
        this.executor = executor;
        this.orderRequests = orderRequests;
        this.orders = orders;
        this.dispatches = dispatches;
        this.returns = returns;
        this.stock = stock;
        this.voice = voice;
        this.validator = validator;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    /** Applies the commands in order; not one transaction, so each command commits or fails alone. */
    public BatchResult submit(BusinessAccess access, List<SyncCommand> commands) {
        if (commands == null || commands.isEmpty() || commands.size() > MAX_COMMANDS) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "commands must have between 1 and " + MAX_COMMANDS + " items");
        }
        Instant receivedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Set<String> seen = new HashSet<>();
        Set<UUID> failed = new HashSet<>();
        List<CommandResult> results = new ArrayList<>();
        for (int i = 0; i < commands.size(); i++) {
            SyncCommand command = commands.get(i);
            String id = command == null ? null : command.clientCommandId();
            String type = command == null ? null : command.type();
            if (id == null || !VALID_ID.matcher(id).matches()) {
                results.add(rejected(id, type, ErrorCode.VALIDATION_FAILED.name(), "commands[" + i
                        + "].clientCommandId must be 8-128 letters, digits, '.', '_', ':' or '-'"));
                continue;
            }
            if (!seen.add(id)) {
                results.add(rejected(id, type, ErrorCode.VALIDATION_FAILED.name(),
                        "commands[" + i + "]: clientCommandId is repeated in this batch"));
                continue;
            }
            Plan plan;
            try {
                plan = plan(access, command);
            } catch (ApiException e) {
                failed.addAll(rawRefs(command.payload()));
                results.add(outcome(id, type, e));
                continue;
            }
            List<UUID> refs = plan.refs().stream().filter(Objects::nonNull).toList();
            if (refs.stream().anyMatch(failed::contains)) {
                failed.addAll(refs);
                results.add(new CommandResult(id, type, Outcome.CONFLICT, false, null, null, null,
                        new CommandError(DEPENDENCY_FAILED,
                                "An earlier command of this batch on the same record failed")));
                continue;
            }
            CommandResult result = apply(access, command, plan, receivedAt);
            if (result.status() != Outcome.ACCEPTED) {
                failed.addAll(refs);
            }
            results.add(result);
        }
        return new BatchResult(receivedAt, results);
    }

    private CommandResult apply(BusinessAccess access, SyncCommand command, Plan plan, Instant receivedAt) {
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "sync.command",
                command.clientCommandId(), new CommandContent(access.businessId(), command.type(),
                        command.expectedVersion(), command.payload()));
        SyncAuditContext context = new SyncAuditContext(command.clientCommandId(),
                command.occurredAt() == null ? null : command.occurredAt().truncatedTo(ChronoUnit.MICROS), receivedAt);
        try {
            IdempotentResult<Applied> result = context.run(() -> executor.execute(request, Applied.class,
                    plan.apply()));
            Applied applied = result.body();
            return new CommandResult(command.clientCommandId(), command.type(), Outcome.ACCEPTED, result.replayed(),
                    applied.resourceType(), applied.resourceId(), applied.result(), null);
        } catch (ApiException e) {
            return outcome(command.clientCommandId(), command.type(), e);
        } catch (RuntimeException e) {
            log.error("Sync command {} ({}) failed", command.clientCommandId(), command.type(), e);
            return rejected(command.clientCommandId(), command.type(), ErrorCode.INTERNAL_ERROR.name(),
                    "The command could not be applied; try again later");
        }
    }

    // --- parsing ----------------------------------------------------------------------------------

    private Plan plan(BusinessAccess access, SyncCommand command) {
        CommandType type;
        try {
            type = CommandType.valueOf(command.type() == null ? "" : command.type().strip());
        } catch (IllegalArgumentException e) {
            throw invalid("type must be one of " + List.of(CommandType.values()));
        }
        JsonNode payload = command.payload();
        if (payload == null || !payload.isObject()) {
            throw invalid("payload must be a JSON object");
        }
        return switch (type) {
            case ORDER_DRAFT_CREATE -> {
                CreateOrderRequest body = body(payload, CreateOrderRequest.class);
                var order = orderRequests.toNewOrder(body);
                yield new Plan(nonNull(body.id()), () -> applied("ORDER",
                        orders.create(access, order, body.id())));
            }
            case ORDER_DRAFT_UPDATE -> {
                UUID orderId = uuid(payload, "orderId");
                ObjectNode patch = without(payload, "orderId");
                patch.put("version", version(command));
                OrderUpdate update = orderRequests.toOrderUpdate(patch);
                yield new Plan(List.of(orderId), () -> applied("ORDER",
                        orders.update(access, orderId, update.changes(), update.version())));
            }
            case DISPATCH_DRAFT_CREATE -> {
                CreateDispatchRequest body = body(payload, CreateDispatchRequest.class);
                var dispatch = DispatchRequests.toNewDispatch(body);
                yield new Plan(refs(body.id(), body.orderId()), () -> applied("DISPATCH",
                        dispatches.create(access, dispatch, body.id())));
            }
            case DISPATCH_CONFIRM -> {
                UUID dispatchId = uuid(payload, "dispatchId");
                long version = version(command);
                yield new Plan(List.of(dispatchId), () -> applied("DISPATCH",
                        dispatches.confirm(access, dispatchId, version)));
            }
            case STOCK_INWARD -> {
                InwardRequest body = body(payload, InwardRequest.class);
                var inward = StockRequests.toInwardCommand(body);
                yield new Plan(List.of(), () -> applied("STOCK_DOCUMENT", stock.inward(access, inward)));
            }
            case RETURN_RECORD -> {
                RecordReturnRequest body = body(payload, RecordReturnRequest.class);
                var record = DispatchRequests.toNewReturn(body);
                yield new Plan(refs(body.id(), body.dispatchId()), () -> applied("RETURN",
                        returns.record(access, record, body.id())));
            }
            case RETURN_INSPECT -> {
                UUID returnId = uuid(payload, "returnId");
                ObjectNode inspect = without(payload, "returnId");
                long version = version(command);
                inspect.put("version", version);
                var inspection = DispatchRequests.toInspectCommand(body(inspect, InspectRequest.class));
                yield new Plan(List.of(returnId), () -> applied("RETURN",
                        returns.inspect(access, returnId, inspection, version)));
            }
            case VOICE_COMMAND_SUBMIT -> {
                var submission = VoiceRequests.toNewVoiceCommand(body(payload, SubmitRequest.class));
                yield new Plan(List.of(), () -> applied("VOICE_COMMAND", voice.submit(access, submission)));
            }
        };
    }

    private Applied applied(String resourceType, Object view) {
        JsonNode tree = jsonMapper.valueToTree(view);
        JsonNode id = tree.get("id");
        return new Applied(resourceType, id == null || id.isNull() ? null : UUID.fromString(id.asString()), tree);
    }

    /** The payload as a REST request body, checked like one. */
    private <T> T body(JsonNode payload, Class<T> type) {
        T body;
        try {
            body = jsonMapper.treeToValue(payload, type);
        } catch (JacksonException e) {
            throw invalid("payload is not valid: " + e.getOriginalMessage());
        }
        Set<ConstraintViolation<T>> violations = validator.validate(body);
        if (!violations.isEmpty()) {
            ConstraintViolation<T> first = violations.stream()
                    .min((a, b) -> a.getPropertyPath().toString().compareTo(b.getPropertyPath().toString()))
                    .orElseThrow();
            throw invalid("payload." + first.getPropertyPath() + " " + first.getMessage());
        }
        return body;
    }

    private static UUID uuid(JsonNode payload, String field) {
        JsonNode node = payload.get(field);
        if (node == null || !node.isString()) {
            throw invalid("payload." + field + " is required");
        }
        try {
            return UUID.fromString(node.asString());
        } catch (IllegalArgumentException e) {
            throw invalid("payload." + field + " must be a UUID");
        }
    }

    private static ObjectNode without(JsonNode payload, String field) {
        ObjectNode copy = ((ObjectNode) payload).deepCopy();
        copy.remove(field);
        return copy;
    }

    private static long version(SyncCommand command) {
        if (command.expectedVersion() == null || command.expectedVersion() < 0) {
            throw invalid("expectedVersion is required");
        }
        return command.expectedVersion();
    }

    /** The record ids a payload names, read without parsing it (for a payload that does not parse). */
    private static List<UUID> rawRefs(JsonNode payload) {
        List<UUID> refs = new ArrayList<>();
        if (payload != null && payload.isObject()) {
            for (String field : List.of("id", "orderId", "dispatchId", "returnId")) {
                JsonNode node = payload.get(field);
                if (node != null && node.isString()) {
                    try {
                        refs.add(UUID.fromString(node.asString()));
                    } catch (IllegalArgumentException ignored) {
                        // not an id: nothing can depend on it
                    }
                }
            }
        }
        return refs;
    }

    private static List<UUID> nonNull(UUID id) {
        return id == null ? List.of() : List.of(id);
    }

    private static List<UUID> refs(UUID... ids) {
        List<UUID> refs = new ArrayList<>();
        for (UUID id : ids) {
            if (id != null) {
                refs.add(id);
            }
        }
        return refs;
    }

    // --- outcomes ---------------------------------------------------------------------------------

    /** A conflict (409) is about state and worth fixing; anything else is rejected as sent. */
    private static CommandResult outcome(String id, String type, ApiException e) {
        Outcome status = e.code().status() == HttpStatus.CONFLICT ? Outcome.CONFLICT : Outcome.REJECTED;
        return new CommandResult(id, type, status, false, null, null, null,
                new CommandError(e.code().name(), e.getMessage()));
    }

    private static CommandResult rejected(String id, String type, String code, String message) {
        return new CommandResult(id, type, Outcome.REJECTED, false, null, null, null, new CommandError(code, message));
    }

    private static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
