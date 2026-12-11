package org.myorg.dispatchpay.voice;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Voice commands, their proposal revisions and extraction attempts, and the tenant lookups they need. */
@Repository
class VoiceCommandRepository {

    record CommandRow(
            UUID id,
            UUID businessId,
            UUID membershipId,
            String clientOperationId,
            String transcript,
            String locale,
            String asrVersion,
            Instant capturedAt,
            Instant deviceCapturedAt,
            List<String> allowedIntents,
            VoiceStatus status,
            String intent,
            int currentRevision,
            List<String> detectedIntents,
            String unsupportedReason,
            String failureCode,
            String failureMessage,
            int attempts,
            Instant expiresAt,
            Integer executedRevision,
            String resultType,
            UUID resultId,
            Instant executedAt,
            Instant createdAt,
            Instant updatedAt,
            long version) {
    }

    record NewCommand(UUID id, UUID businessId, UUID membershipId, String clientOperationId, String transcript,
            String locale, String asrVersion, Instant capturedAt, Instant deviceCapturedAt,
            List<String> allowedIntents, VoiceStatus status, String failureCode, String failureMessage,
            Instant expiresAt) {
    }

    record RevisionRow(UUID commandId, int revision, String source, String proposal, String proposalHash,
            String provider, String modelVersion, String promptVersion, Integer latencyMs, Instant createdAt) {
    }

    record NewRevision(int revision, String source, String proposal, String proposalHash, String rawResponse,
            String schemaVersion, String provider, String modelVersion, String promptVersion, Integer latencyMs,
            UUID createdByMembershipId) {
    }

    /** The outcome of processing an extraction or a clarification. */
    record Outcome(VoiceStatus status, String intent, Integer currentRevision, List<String> detectedIntents,
            String unsupportedReason, String failureCode, String failureMessage, Instant expiresAt) {
    }

    /** A tenant entity a mention can name. */
    record Entity(UUID id, String name) {
    }

    record ProductEntity(UUID id, String name, String baseUnit, List<String> units) {
    }

    record OrderEntity(UUID id, String number, UUID customerId, String customerName, String status,
            LocalDate requestedDate) {
    }

    record HintRow(String name, List<String> aliases, String unit) {
    }

    /** What a mention resolves against. */
    enum EntityKind {
        CUSTOMER("customer", "customer_alias", "customer_id", ""),
        PRODUCT("product", "product_alias", "product_id", " AND e.status = 'ACTIVE'"),
        GODOWN("godown", null, null, "");

        final String table;
        final String aliasTable;
        final String aliasKey;
        final String activeFilter;

        EntityKind(String table, String aliasTable, String aliasKey, String activeFilter) {
            this.table = table;
            this.aliasTable = aliasTable;
            this.aliasKey = aliasKey;
            this.activeFilter = activeFilter;
        }
    }

    private static final String SELECT = """
            SELECT id, business_id, membership_id, client_operation_id, transcript, locale, asr_version, captured_at,
                   device_captured_at, allowed_intents, status, intent, current_revision, detected_intents,
                   unsupported_reason, failure_code, failure_message, attempts, expires_at, executed_revision,
                   result_type, result_id, executed_at, created_at, updated_at, version
            FROM voice_command
            """;

    private final JdbcClient jdbc;

    VoiceCommandRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- commands ---------------------------------------------------------------------------------

    /** Throws {@code DuplicateKeyException} when the member already submitted this client operation. */
    void insert(NewCommand command, Instant now) {
        boolean ended = command.status() != VoiceStatus.RECEIVED;
        jdbc.sql("""
                        INSERT INTO voice_command (id, business_id, membership_id, client_operation_id, transcript,
                                                   locale, asr_version, captured_at, device_captured_at,
                                                   allowed_intents, status, failure_code, failure_message,
                                                   next_attempt_at, expires_at, ended_at, created_at, updated_at)
                        VALUES (:id, :businessId, :membershipId, :operation, :transcript, :locale, :asrVersion,
                                :capturedAt, :deviceCapturedAt, :allowedIntents, :status, :failureCode,
                                :failureMessage, :now, :expiresAt, :endedAt, :now, :now)
                        """)
                .param("id", command.id())
                .param("businessId", command.businessId())
                .param("membershipId", command.membershipId())
                .param("operation", command.clientOperationId())
                .param("transcript", command.transcript())
                .param("locale", command.locale())
                .param("asrVersion", command.asrVersion())
                .param("capturedAt", Timestamp.from(command.capturedAt()))
                .param("deviceCapturedAt", command.deviceCapturedAt() == null ? null
                        : Timestamp.from(command.deviceCapturedAt()))
                .param("allowedIntents", String.join(",", command.allowedIntents()))
                .param("status", command.status().name())
                .param("failureCode", command.failureCode())
                .param("failureMessage", command.failureMessage())
                .param("expiresAt", Timestamp.from(command.expiresAt()))
                .param("endedAt", ended ? Timestamp.from(now) : null)
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<CommandRow> findByOperation(UUID businessId, UUID membershipId, String operation) {
        return jdbc.sql(SELECT + " WHERE business_id = :businessId AND membership_id = :membershipId"
                        + " AND client_operation_id = :operation")
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .param("operation", operation)
                .query(VoiceCommandRepository::map)
                .optional();
    }

    Optional<CommandRow> find(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " WHERE business_id = :businessId AND id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(VoiceCommandRepository::map)
                .optional();
    }

    Optional<CommandRow> lock(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", id)
                .query(VoiceCommandRepository::map)
                .optional();
    }

    /**
     * Claims the oldest waiting command whose backoff is over and that no live worker holds, counting
     * the attempt. Workers skip rows others have locked, so each command goes to one worker.
     */
    Optional<CommandRow> claimNext(UUID leaseOwner, Instant now, Instant leaseExpiresAt) {
        Optional<UUID> id = jdbc.sql("""
                        UPDATE voice_command
                        SET lease_owner = :leaseOwner, lease_expires_at = :leaseExpiresAt, attempts = attempts + 1,
                            updated_at = :now
                        WHERE id = (SELECT id FROM voice_command
                                    WHERE status = 'RECEIVED' AND next_attempt_at <= :now
                                      AND (lease_expires_at IS NULL OR lease_expires_at < :now)
                                    ORDER BY next_attempt_at, id
                                    LIMIT 1
                                    FOR UPDATE SKIP LOCKED)
                        RETURNING id
                        """)
                .param("leaseOwner", leaseOwner)
                .param("leaseExpiresAt", Timestamp.from(leaseExpiresAt))
                .param("now", Timestamp.from(now))
                .query(UUID.class)
                .optional();
        return id.flatMap(found -> jdbc.sql(SELECT + " WHERE id = :id").param("id", found)
                .query(VoiceCommandRepository::map).optional());
    }

    /** Locks the command while {@code leaseOwner} still holds it and it still waits for extraction. */
    Optional<CommandRow> lockLeased(UUID id, UUID leaseOwner) {
        return jdbc.sql(SELECT + " WHERE id = :id AND lease_owner = :leaseOwner AND status = 'RECEIVED' FOR UPDATE")
                .param("id", id)
                .param("leaseOwner", leaseOwner)
                .query(VoiceCommandRepository::map)
                .optional();
    }

    /** Gives the command back for a later attempt. */
    void retryAt(UUID id, Instant nextAttemptAt, Instant now) {
        jdbc.sql("""
                        UPDATE voice_command SET lease_owner = NULL, lease_expires_at = NULL,
                               next_attempt_at = :nextAttemptAt, updated_at = :now
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("nextAttemptAt", Timestamp.from(nextAttemptAt))
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Records an extraction or clarification outcome and frees the lease. */
    void applyOutcome(UUID id, Outcome outcome, Instant now) {
        jdbc.sql("""
                        UPDATE voice_command
                        SET status = :status, intent = COALESCE(:intent, intent),
                            current_revision = COALESCE(:revision, current_revision),
                            detected_intents = :detected, unsupported_reason = :unsupported,
                            failure_code = :failureCode, failure_message = :failureMessage,
                            expires_at = COALESCE(:expiresAt, expires_at),
                            ended_at = :endedAt,
                            lease_owner = NULL, lease_expires_at = NULL, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("status", outcome.status().name())
                .param("intent", outcome.intent())
                .param("revision", outcome.currentRevision())
                .param("detected", outcome.detectedIntents() == null || outcome.detectedIntents().isEmpty() ? null
                        : String.join(",", outcome.detectedIntents()))
                .param("unsupported", outcome.unsupportedReason())
                .param("failureCode", outcome.failureCode())
                .param("failureMessage", truncate(outcome.failureMessage(), 300))
                .param("expiresAt", outcome.expiresAt() == null ? null : Timestamp.from(outcome.expiresAt()))
                .param("endedAt", outcome.status().ended() ? Timestamp.from(now) : null)
                .param("now", Timestamp.from(now))
                .update();
    }

    void markExecuted(UUID id, int revision, String resultType, UUID resultId, Instant now) {
        jdbc.sql("""
                        UPDATE voice_command
                        SET status = 'EXECUTED', executed_revision = :revision, result_type = :resultType,
                            result_id = :resultId, executed_at = :now, ended_at = :now, updated_at = :now,
                            version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("revision", revision)
                .param("resultType", resultType)
                .param("resultId", resultId)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Ends every command whose extraction or proposal window passed; returns how many. */
    int expire(Instant now) {
        return jdbc.sql("""
                        UPDATE voice_command
                        SET status = 'EXPIRED', failure_code = CASE WHEN status = 'RECEIVED' THEN 'EXTRACTION_EXPIRED'
                                                                    ELSE failure_code END,
                            lease_owner = NULL, lease_expires_at = NULL, ended_at = :now, updated_at = :now,
                            version = version + 1
                        WHERE status IN ('RECEIVED', 'NEEDS_CLARIFICATION', 'READY_TO_CONFIRM') AND expires_at < :now
                        """)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Blanks transcripts and raw answers of commands that ended before {@code before}; returns how many. */
    int purge(Instant before, Instant now) {
        jdbc.sql("""
                        UPDATE voice_command_revision r SET raw_response = NULL
                        FROM voice_command c
                        WHERE c.id = r.command_id AND c.purged_at IS NULL AND c.ended_at < :before
                        """)
                .param("before", Timestamp.from(before))
                .update();
        return jdbc.sql("""
                        UPDATE voice_command SET transcript = NULL, purged_at = :now, updated_at = :now
                        WHERE purged_at IS NULL AND ended_at < :before
                        """)
                .param("before", Timestamp.from(before))
                .param("now", Timestamp.from(now))
                .update();
    }

    // --- revisions and attempts -------------------------------------------------------------------

    void insertRevision(UUID businessId, UUID commandId, NewRevision revision, Instant now) {
        jdbc.sql("""
                        INSERT INTO voice_command_revision (command_id, revision, business_id, source, proposal,
                                                            proposal_hash, raw_response, schema_version, provider,
                                                            model_version, prompt_version, latency_ms,
                                                            created_by_membership_id, created_at)
                        VALUES (:commandId, :revision, :businessId, :source, CAST(:proposal AS jsonb), :hash,
                                CAST(:raw AS jsonb), :schemaVersion, :provider, :modelVersion, :promptVersion,
                                :latencyMs, :createdBy, :now)
                        """)
                .param("commandId", commandId)
                .param("revision", revision.revision())
                .param("businessId", businessId)
                .param("source", revision.source())
                .param("proposal", revision.proposal())
                .param("hash", revision.proposalHash())
                .param("raw", revision.rawResponse())
                .param("schemaVersion", revision.schemaVersion())
                .param("provider", revision.provider())
                .param("modelVersion", revision.modelVersion())
                .param("promptVersion", revision.promptVersion())
                .param("latencyMs", revision.latencyMs())
                .param("createdBy", revision.createdByMembershipId())
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<RevisionRow> findRevision(UUID commandId, int revision) {
        return jdbc.sql("""
                        SELECT command_id, revision, source, proposal::text AS proposal, proposal_hash, provider,
                               model_version, prompt_version, latency_ms, created_at
                        FROM voice_command_revision WHERE command_id = :commandId AND revision = :revision
                        """)
                .param("commandId", commandId)
                .param("revision", revision)
                .query((rs, rowNum) -> new RevisionRow(rs.getObject("command_id", UUID.class), rs.getInt("revision"),
                        rs.getString("source"), rs.getString("proposal"), rs.getString("proposal_hash"),
                        rs.getString("provider"), rs.getString("model_version"), rs.getString("prompt_version"),
                        (Integer) rs.getObject("latency_ms"), rs.getTimestamp("created_at").toInstant()))
                .optional();
    }

    void insertAttempt(UUID commandId, int attempt, boolean ok, Integer httpStatus, String errorCode,
            Boolean retryable, long latencyMs, String correlationId, Instant now) {
        jdbc.sql("""
                        INSERT INTO voice_extraction_attempt (id, command_id, attempt, outcome, http_status, error_code,
                                                              retryable, latency_ms, correlation_id, created_at)
                        VALUES (:id, :commandId, :attempt, :outcome, :httpStatus, :errorCode, :retryable, :latencyMs,
                                :correlationId, :now)
                        """)
                .param("id", UUID.randomUUID())
                .param("commandId", commandId)
                .param("attempt", attempt)
                .param("outcome", ok ? "OK" : "ERROR")
                .param("httpStatus", httpStatus)
                .param("errorCode", errorCode)
                .param("retryable", retryable)
                .param("latencyMs", (int) Math.min(latencyMs, Integer.MAX_VALUE))
                .param("correlationId", correlationId)
                .param("now", Timestamp.from(now))
                .update();
    }

    String businessTimezone(UUID businessId) {
        return jdbc.sql("SELECT timezone FROM business WHERE id = :id")
                .param("id", businessId)
                .query(String.class)
                .single();
    }

    // --- entity resolution ------------------------------------------------------------------------

    /** Entities whose name equals {@code name}, ignoring case and spacing. */
    List<Entity> byName(EntityKind kind, UUID businessId, String normalized) {
        return jdbc.sql("SELECT e.id, e.name FROM " + kind.table + " e WHERE e.business_id = :businessId"
                        + kind.activeFilter + " AND regexp_replace(lower(btrim(e.name)), '\\s+', ' ', 'g') = :name"
                        + " ORDER BY e.name, e.id LIMIT 11")
                .param("businessId", businessId)
                .param("name", normalized)
                .query((rs, rowNum) -> new Entity(rs.getObject("id", UUID.class), rs.getString("name")))
                .list();
    }

    /** Entities with an approved alias equal to {@code normalized}. */
    List<Entity> byAlias(EntityKind kind, UUID businessId, String normalized) {
        if (kind.aliasTable == null) {
            return List.of();
        }
        return jdbc.sql("SELECT DISTINCT e.id, e.name FROM " + kind.aliasTable + " a JOIN " + kind.table
                        + " e ON e.id = a." + kind.aliasKey + " WHERE a.business_id = :businessId" + kind.activeFilter
                        + " AND a.normalized_alias = :alias ORDER BY e.name, e.id LIMIT 11")
                .param("businessId", businessId)
                .param("alias", normalized)
                .query((rs, rowNum) -> new Entity(rs.getObject("id", UUID.class), rs.getString("name")))
                .list();
    }

    /** Entities whose name or an alias contains {@code pattern} (a LIKE pattern), for picking. */
    List<Entity> containing(EntityKind kind, UUID businessId, String pattern, int limit) {
        String aliasMatch = kind.aliasTable == null ? "" : " OR EXISTS (SELECT 1 FROM " + kind.aliasTable
                + " a WHERE a." + kind.aliasKey + " = e.id AND a.normalized_alias LIKE :pattern ESCAPE '\\')";
        return jdbc.sql("SELECT e.id, e.name FROM " + kind.table + " e WHERE e.business_id = :businessId"
                        + kind.activeFilter + " AND (lower(e.name) LIKE :pattern ESCAPE '\\'" + aliasMatch + ")"
                        + " ORDER BY e.name, e.id LIMIT :limit")
                .param("businessId", businessId)
                .param("pattern", pattern)
                .param("limit", limit)
                .query((rs, rowNum) -> new Entity(rs.getObject("id", UUID.class), rs.getString("name")))
                .list();
    }

    /** The entity by id within the business (and active, for products). */
    Optional<Entity> entity(EntityKind kind, UUID businessId, UUID id) {
        return jdbc.sql("SELECT e.id, e.name FROM " + kind.table + " e WHERE e.business_id = :businessId"
                        + kind.activeFilter + " AND e.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query((rs, rowNum) -> new Entity(rs.getObject("id", UUID.class), rs.getString("name")))
                .optional();
    }

    /** The product with its base unit and every unit it can be counted in. */
    Optional<ProductEntity> product(UUID businessId, UUID id) {
        return jdbc.sql("""
                        SELECT p.id, p.name, p.base_unit,
                               COALESCE((SELECT string_agg(u.unit, ',' ORDER BY u.unit) FROM product_unit_conversion u
                                         WHERE u.product_id = p.id), '') AS units
                        FROM product p WHERE p.business_id = :businessId AND p.id = :id
                        """)
                .param("businessId", businessId)
                .param("id", id)
                .query((rs, rowNum) -> {
                    List<String> units = new ArrayList<>();
                    units.add(rs.getString("base_unit"));
                    String others = rs.getString("units");
                    if (!others.isEmpty()) {
                        units.addAll(Arrays.asList(others.split(",")));
                    }
                    return new ProductEntity(rs.getObject("id", UUID.class), rs.getString("name"),
                            rs.getString("base_unit"), units);
                })
                .optional();
    }

    // --- orders -----------------------------------------------------------------------------------

    private static final String ORDER_SELECT = """
            SELECT o.id, o.number, o.customer_id, c.name AS customer_name, o.status, o.requested_date
            FROM sales_order o JOIN customer c ON c.id = o.customer_id
            WHERE o.business_id = :businessId
            """;

    Optional<OrderEntity> orderByNumber(UUID businessId, String number) {
        return jdbc.sql(ORDER_SELECT + " AND upper(o.number) = upper(:number)")
                .param("businessId", businessId)
                .param("number", number)
                .query(VoiceCommandRepository::mapOrder)
                .optional();
    }

    Optional<OrderEntity> order(UUID businessId, UUID id) {
        return jdbc.sql(ORDER_SELECT + " AND o.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(VoiceCommandRepository::mapOrder)
                .optional();
    }

    /**
     * The customer's orders, newest first: placed on {@code placedOn} (business date) when given; only
     * open (confirmed, partly dispatched) ones when {@code openOnly}.
     */
    List<OrderEntity> ordersOf(UUID businessId, UUID customerId, LocalDate placedOn, String timezone,
            boolean openOnly) {
        StringBuilder sql = new StringBuilder(ORDER_SELECT).append(" AND o.customer_id = :customerId");
        if (placedOn != null) {
            sql.append(" AND (o.created_at AT TIME ZONE :zone)::date = :placedOn");
        }
        if (openOnly) {
            sql.append(" AND o.status IN ('CONFIRMED', 'PARTIALLY_DISPATCHED')");
        }
        sql.append(" ORDER BY o.created_at DESC, o.id LIMIT 11");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("customerId", customerId);
        if (placedOn != null) {
            spec = spec.param("zone", timezone).param("placedOn", placedOn);
        }
        return spec.query(VoiceCommandRepository::mapOrder).list();
    }

    /** The order's line of the product, if it has one. */
    Optional<UUID> orderLine(UUID orderId, UUID productId) {
        return jdbc.sql("SELECT id FROM sales_order_line WHERE order_id = :orderId AND product_id = :productId")
                .param("orderId", orderId)
                .param("productId", productId)
                .query(UUID.class)
                .optional();
    }

    // --- hints ------------------------------------------------------------------------------------

    /**
     * Up to {@code limit} names with their aliases: those sharing a word with the transcript first
     * (any of {@code patterns}), then the most recently updated.
     */
    List<HintRow> hints(EntityKind kind, UUID businessId, List<String> patterns, int limit, int aliasLimit) {
        StringBuilder match = new StringBuilder("FALSE");
        for (int i = 0; i < patterns.size(); i++) {
            match.append(" OR lower(e.name) LIKE :p").append(i).append(" ESCAPE '\\'");
            if (kind.aliasTable != null) {
                match.append(" OR EXISTS (SELECT 1 FROM ").append(kind.aliasTable).append(" a WHERE a.")
                        .append(kind.aliasKey).append(" = e.id AND a.normalized_alias LIKE :p").append(i)
                        .append(" ESCAPE '\\')");
            }
        }
        String unit = kind == EntityKind.PRODUCT ? "e.base_unit" : "NULL";
        JdbcClient.StatementSpec spec = jdbc.sql("SELECT e.id, e.name, " + unit + " AS unit FROM " + kind.table
                        + " e WHERE e.business_id = :businessId" + kind.activeFilter
                        + " ORDER BY CASE WHEN " + match + " THEN 0 ELSE 1 END, e.updated_at DESC, e.id LIMIT :limit")
                .param("businessId", businessId)
                .param("limit", limit);
        for (int i = 0; i < patterns.size(); i++) {
            spec = spec.param("p" + i, patterns.get(i));
        }
        Map<UUID, String[]> rows = new LinkedHashMap<>();
        spec.query((rs, rowNum) -> rows.put(rs.getObject("id", UUID.class),
                new String[] {rs.getString("name"), rs.getString("unit")})).list();
        Map<UUID, List<String>> aliases = new LinkedHashMap<>();
        if (kind.aliasTable != null && !rows.isEmpty()) {
            jdbc.sql("SELECT " + kind.aliasKey + " AS owner, alias FROM " + kind.aliasTable
                            + " WHERE " + kind.aliasKey + " IN (:ids) ORDER BY alias")
                    .param("ids", rows.keySet())
                    .query((rs, rowNum) -> aliases.computeIfAbsent(rs.getObject("owner", UUID.class),
                            key -> new ArrayList<>()).add(rs.getString("alias")))
                    .list();
        }
        List<HintRow> hints = new ArrayList<>();
        rows.forEach((id, row) -> {
            List<String> own = aliases.getOrDefault(id, List.of());
            hints.add(new HintRow(row[0], own.size() > aliasLimit ? own.subList(0, aliasLimit) : own, row[1]));
        });
        return hints;
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static OrderEntity mapOrder(ResultSet rs, int rowNum) throws SQLException {
        return new OrderEntity(rs.getObject("id", UUID.class), rs.getString("number"),
                rs.getObject("customer_id", UUID.class), rs.getString("customer_name"), rs.getString("status"),
                rs.getObject("requested_date", LocalDate.class));
    }

    private static CommandRow map(ResultSet rs, int rowNum) throws SQLException {
        return new CommandRow(
                rs.getObject("id", UUID.class),
                rs.getObject("business_id", UUID.class),
                rs.getObject("membership_id", UUID.class),
                rs.getString("client_operation_id"),
                rs.getString("transcript"),
                rs.getString("locale"),
                rs.getString("asr_version"),
                instant(rs, "captured_at"),
                instant(rs, "device_captured_at"),
                split(rs.getString("allowed_intents")),
                VoiceStatus.valueOf(rs.getString("status")),
                rs.getString("intent"),
                rs.getInt("current_revision"),
                split(rs.getString("detected_intents")),
                rs.getString("unsupported_reason"),
                rs.getString("failure_code"),
                rs.getString("failure_message"),
                rs.getInt("attempts"),
                instant(rs, "expires_at"),
                (Integer) rs.getObject("executed_revision"),
                rs.getString("result_type"),
                rs.getObject("result_id", UUID.class),
                instant(rs, "executed_at"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                rs.getLong("version"));
    }

    private static List<String> split(String value) {
        return value == null || value.isEmpty() ? List.of() : List.of(value.split(","));
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
