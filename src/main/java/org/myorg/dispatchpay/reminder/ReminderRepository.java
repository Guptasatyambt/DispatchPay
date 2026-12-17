package org.myorg.dispatchpay.reminder;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ReminderRepository {

    record RuleRow(UUID id, UUID businessId, String name, List<Integer> offsets, String templateId, long minAmount,
            boolean active, UUID managedByMembershipId, Instant createdAt, Instant updatedAt, long version) {
    }

    record ConsentRow(UUID customerId, String customerName, String phone, String consent, String source, String note,
            Instant at, UUID byMembershipId) {
    }

    record QuietHours(LocalTime start, LocalTime end) {
    }

    /** Everything the sender needs to decide about one delivery, read under its lock. */
    record SendContext(UUID deliveryId, UUID businessId, String businessName, String timezone, String businessStatus,
            LocalTime quietStart, LocalTime quietEnd, UUID ruleId, boolean ruleActive, String templateId,
            long minAmount, UUID managedByMembershipId, UUID invoiceId, String invoiceNumber, String invoiceStatus,
            LocalDate dueDate, long outstanding, UUID customerId, String customerName, String phone, String consent,
            String status, int attempts) {
    }

    record DeliveryRow(UUID id, UUID ruleId, String ruleName, UUID invoiceId, String invoiceNumber, UUID customerId,
            String customerName, int offsetDays, LocalDate plannedFor, String status, String reason, int attempts,
            Instant nextAttemptAt, String phone, String providerMessageId, String providerStatus, String lastError,
            Instant sentAt, Instant createdAt, Instant updatedAt) {
    }

    record AttemptRow(UUID deliveryId, int attemptNo, String outcome, String providerMessageId, String providerStatus,
            String error, Instant attemptedAt) {
    }

    record Position(Instant createdAt, UUID id) {
    }

    private final JdbcClient jdbc;

    ReminderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- rules ------------------------------------------------------------------------------------

    void insertRule(UUID id, UUID businessId, String name, List<Integer> offsets, String templateId, long minAmount,
            boolean active, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO reminder_rule (id, business_id, name, offsets, template_id, min_amount, active,
                                                   managed_by_membership_id, created_at, updated_at)
                        VALUES (:id, :businessId, :name, CAST(:offsets AS integer[]), :templateId, :minAmount, :active,
                                :membershipId, :now, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("name", name)
                .param("offsets", arrayLiteral(offsets))
                .param("templateId", templateId)
                .param("minAmount", minAmount)
                .param("active", active)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void updateRule(UUID id, String name, List<Integer> offsets, String templateId, long minAmount, boolean active,
            UUID membershipId, Instant now) {
        jdbc.sql("""
                        UPDATE reminder_rule SET name = :name, offsets = CAST(:offsets AS integer[]),
                                                 template_id = :templateId, min_amount = :minAmount, active = :active,
                                                 managed_by_membership_id = :membershipId, updated_at = :now,
                                                 version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("name", name)
                .param("offsets", arrayLiteral(offsets))
                .param("templateId", templateId)
                .param("minAmount", minAmount)
                .param("active", active)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<RuleRow> findRule(UUID businessId, UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM reminder_rule WHERE business_id = :businessId AND id = :id"
                        + (lock ? " FOR UPDATE" : ""))
                .param("businessId", businessId)
                .param("id", id)
                .query(ReminderRepository::mapRule)
                .optional();
    }

    List<RuleRow> rules(UUID businessId) {
        return jdbc.sql("SELECT * FROM reminder_rule WHERE business_id = :businessId ORDER BY created_at, id")
                .param("businessId", businessId)
                .query(ReminderRepository::mapRule)
                .list();
    }

    // --- consent and quiet hours ------------------------------------------------------------------

    Optional<ConsentRow> consent(UUID businessId, UUID customerId, boolean lock) {
        return jdbc.sql("""
                        SELECT id, name, phone, sms_consent, sms_consent_source, sms_consent_note, sms_consent_at,
                               sms_consent_by_membership_id
                        FROM customer WHERE business_id = :businessId AND id = :id
                        """ + (lock ? " FOR UPDATE" : ""))
                .param("businessId", businessId)
                .param("id", customerId)
                .query((rs, rowNum) -> new ConsentRow(rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getString("phone"), rs.getString("sms_consent"), rs.getString("sms_consent_source"),
                        rs.getString("sms_consent_note"), instant(rs, "sms_consent_at"),
                        rs.getObject("sms_consent_by_membership_id", UUID.class)))
                .optional();
    }

    void setConsent(UUID customerId, String consent, String source, String note, UUID membershipId, Instant now) {
        jdbc.sql("""
                        UPDATE customer SET sms_consent = :consent, sms_consent_source = :source,
                                            sms_consent_note = :note, sms_consent_at = :now,
                                            sms_consent_by_membership_id = :membershipId
                        WHERE id = :id
                        """)
                .param("id", customerId)
                .param("consent", consent)
                .param("source", source)
                .param("note", note)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    QuietHours quietHours(UUID businessId) {
        return jdbc.sql("SELECT sms_quiet_start, sms_quiet_end FROM business WHERE id = :id")
                .param("id", businessId)
                .query((rs, rowNum) -> new QuietHours(rs.getObject("sms_quiet_start", LocalTime.class),
                        rs.getObject("sms_quiet_end", LocalTime.class)))
                .single();
    }

    void setQuietHours(UUID businessId, LocalTime start, LocalTime end) {
        jdbc.sql("UPDATE business SET sms_quiet_start = :start, sms_quiet_end = :end WHERE id = :id")
                .param("id", businessId)
                .param("start", start)
                .param("end", end)
                .update();
    }

    // --- planning ---------------------------------------------------------------------------------

    /**
     * Plans one delivery per active rule, open invoice and offset whose day (due date + offset) is
     * today or yesterday in the business's time zone and not before the rule existed, for consenting
     * customers still owing at least the rule's minimum. The unique key makes a replay plan nothing
     * twice. Returns how many were planned.
     */
    int plan(Instant now) {
        return jdbc.sql("""
                        INSERT INTO sms_delivery (id, business_id, rule_id, invoice_id, customer_id, offset_days,
                                                  planned_for, status, next_attempt_at, created_at, updated_at)
                        SELECT gen_random_uuid(), r.business_id, r.id, i.id, i.customer_id, o.days,
                               i.due_date + o.days, 'PLANNED', :now, :now, :now
                        FROM reminder_rule r
                        JOIN business b ON b.id = r.business_id AND b.status = 'ACTIVE'
                        CROSS JOIN LATERAL unnest(r.offsets) AS o(days)
                        JOIN invoice i ON i.business_id = r.business_id AND i.kind = 'INVOICE' AND i.status = 'OPEN'
                        JOIN customer c ON c.business_id = i.business_id AND c.id = i.customer_id
                        WHERE r.active
                          AND c.sms_consent = 'OPTED_IN'
                          AND i.due_date + o.days BETWEEN (:now AT TIME ZONE b.timezone)::date - 1
                                                      AND (:now AT TIME ZONE b.timezone)::date
                          AND i.due_date + o.days >= (r.created_at AT TIME ZONE b.timezone)::date
                          AND i.total_amount
                              - COALESCE((SELECT sum(n.amount) FROM credit_note n
                                          WHERE n.invoice_id = i.id AND n.status = 'APPROVED'), 0)
                              - COALESCE((SELECT sum(a.amount) FROM receivable_adjustment a
                                          WHERE a.invoice_id = i.id AND a.status = 'APPROVED'), 0)
                              - COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                          WHERE l.invoice_id = i.id AND l.status = 'ACTIVE'), 0) >= r.min_amount
                        ON CONFLICT (rule_id, invoice_id, offset_days) DO NOTHING
                        """)
                .param("now", now.atOffset(ZoneOffset.UTC))
                .update();
    }

    // --- sending ----------------------------------------------------------------------------------

    /** Locks the next delivery due to be tried (or one whose sender's lease ran out). */
    Optional<UUID> lockNextDue(Instant now) {
        return jdbc.sql("""
                        SELECT id FROM sms_delivery
                        WHERE (status IN ('PLANNED', 'HELD', 'RETRYING') AND next_attempt_at <= :now)
                           OR (status = 'SENDING' AND lease_until < :now)
                        ORDER BY next_attempt_at NULLS FIRST, created_at
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED
                        """)
                .param("now", Timestamp.from(now))
                .query(UUID.class)
                .optional();
    }

    /** Serializes deciding about one customer's reminders until the transaction ends. */
    void lockCustomer(UUID customerId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:id, 7))")
                .param("id", customerId.toString())
                .query((rs, rowNum) -> 1)
                .list();
    }

    SendContext context(UUID deliveryId) {
        return jdbc.sql("""
                        SELECT d.id AS delivery_id, d.business_id, b.name AS business_name, b.timezone,
                               b.status AS business_status, b.sms_quiet_start, b.sms_quiet_end, r.id AS rule_id,
                               r.active, r.template_id, r.min_amount, r.managed_by_membership_id, i.id AS invoice_id,
                               i.number AS invoice_number, i.status AS invoice_status, i.due_date,
                               i.total_amount
                               - COALESCE((SELECT sum(n.amount) FROM credit_note n
                                           WHERE n.invoice_id = i.id AND n.status = 'APPROVED'), 0)
                               - COALESCE((SELECT sum(a.amount) FROM receivable_adjustment a
                                           WHERE a.invoice_id = i.id AND a.status = 'APPROVED'), 0)
                               - COALESCE((SELECT sum(l.amount) FROM receivable_allocation l
                                           WHERE l.invoice_id = i.id AND l.status = 'ACTIVE'), 0) AS outstanding,
                               c.id AS customer_id, c.name AS customer_name, c.phone, c.sms_consent, d.status,
                               d.attempts
                        FROM sms_delivery d
                        JOIN business b ON b.id = d.business_id
                        JOIN reminder_rule r ON r.id = d.rule_id
                        JOIN invoice i ON i.id = d.invoice_id
                        JOIN customer c ON c.id = d.customer_id
                        WHERE d.id = :id
                        """)
                .param("id", deliveryId)
                .query((rs, rowNum) -> new SendContext(rs.getObject("delivery_id", UUID.class),
                        rs.getObject("business_id", UUID.class), rs.getString("business_name"), rs.getString("timezone"),
                        rs.getString("business_status"), rs.getObject("sms_quiet_start", LocalTime.class),
                        rs.getObject("sms_quiet_end", LocalTime.class), rs.getObject("rule_id", UUID.class),
                        rs.getBoolean("active"), rs.getString("template_id"), rs.getLong("min_amount"),
                        rs.getObject("managed_by_membership_id", UUID.class), rs.getObject("invoice_id", UUID.class),
                        rs.getString("invoice_number"), rs.getString("invoice_status"),
                        rs.getObject("due_date", LocalDate.class), rs.getLong("outstanding"),
                        rs.getObject("customer_id", UUID.class), rs.getString("customer_name"), rs.getString("phone"),
                        rs.getString("sms_consent"), rs.getString("status"), rs.getInt("attempts")))
                .single();
    }

    /** Whether another reminder to the customer went out (or is going out) since {@code since}. */
    boolean sentToCustomerSince(UUID customerId, UUID exceptDeliveryId, Instant since) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM sms_delivery
                                       WHERE customer_id = :customerId AND id <> :exceptId
                                         AND ((status = 'SENT' AND sent_at >= :since) OR status = 'SENDING'))
                        """)
                .param("customerId", customerId)
                .param("exceptId", exceptDeliveryId)
                .param("since", Timestamp.from(since))
                .query(Boolean.class)
                .single();
    }

    void skip(UUID id, String reason, Instant now) {
        jdbc.sql("""
                        UPDATE sms_delivery SET status = 'SKIPPED', reason = :reason, next_attempt_at = NULL,
                                                lease_owner = NULL, lease_until = NULL, updated_at = :now
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("reason", reason)
                .param("now", Timestamp.from(now))
                .update();
    }

    void hold(UUID id, String reason, Instant until, Instant now) {
        jdbc.sql("""
                        UPDATE sms_delivery SET status = 'HELD', reason = :reason, next_attempt_at = :until,
                                                lease_owner = NULL, lease_until = NULL, updated_at = :now
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("reason", reason)
                .param("until", Timestamp.from(until))
                .param("now", Timestamp.from(now))
                .update();
    }

    void startSending(UUID id, UUID owner, Instant leaseUntil, String phone, String variablesJson, Instant now) {
        jdbc.sql("""
                        UPDATE sms_delivery SET status = 'SENDING', reason = NULL, attempts = attempts + 1,
                                                lease_owner = :owner, lease_until = :leaseUntil, phone = :phone,
                                                variables = CAST(:variables AS jsonb), updated_at = :now
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("owner", owner)
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .param("phone", phone)
                .param("variables", variablesJson)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Records the provider's answer; {@code false} when this sender no longer holds the lease. */
    boolean finish(UUID id, UUID owner, String status, Instant nextAttemptAt, String providerMessageId,
            String providerStatus, String error, Instant sentAt, Instant now) {
        return jdbc.sql("""
                        UPDATE sms_delivery SET status = :status, next_attempt_at = :next,
                                                provider_message_id = COALESCE(:messageId, provider_message_id),
                                                provider_status = :providerStatus, last_error = :error,
                                                sent_at = :sentAt, lease_owner = NULL, lease_until = NULL,
                                                updated_at = :now
                        WHERE id = :id AND status = 'SENDING' AND lease_owner = :owner
                        """)
                .param("id", id)
                .param("owner", owner)
                .param("status", status)
                .param("next", nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt))
                .param("messageId", providerMessageId)
                .param("providerStatus", providerStatus)
                .param("error", error)
                .param("sentAt", sentAt == null ? null : Timestamp.from(sentAt))
                .param("now", Timestamp.from(now))
                .update() == 1;
    }

    /** Ends a delivery whose sender's lease ran out too often. */
    void markDead(UUID id, String error, Instant now) {
        jdbc.sql("""
                        UPDATE sms_delivery SET status = 'DEAD', last_error = :error, next_attempt_at = NULL,
                                                lease_owner = NULL, lease_until = NULL, updated_at = :now
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("error", error)
                .param("now", Timestamp.from(now))
                .update();
    }

    void insertAttempt(UUID businessId, UUID deliveryId, int attemptNo, String outcome, String providerMessageId,
            String providerStatus, String error, Instant now) {
        jdbc.sql("""
                        INSERT INTO sms_attempt (id, business_id, delivery_id, attempt_no, outcome, provider_message_id,
                                                 provider_status, error, attempted_at)
                        VALUES (:id, :businessId, :deliveryId, :attemptNo, :outcome, :messageId, :providerStatus,
                                :error, :now)
                        ON CONFLICT (delivery_id, attempt_no) DO NOTHING
                        """)
                .param("id", UUID.randomUUID())
                .param("businessId", businessId)
                .param("deliveryId", deliveryId)
                .param("attemptNo", attemptNo)
                .param("outcome", outcome)
                .param("messageId", providerMessageId)
                .param("providerStatus", providerStatus)
                .param("error", error)
                .param("now", Timestamp.from(now))
                .update();
    }

    // --- reading ----------------------------------------------------------------------------------

    List<DeliveryRow> deliveries(UUID businessId, String status, UUID customerId, Position after, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT d.*, r.name AS rule_name, i.number AS invoice_number, c.name AS customer_name
                FROM sms_delivery d
                JOIN reminder_rule r ON r.id = d.rule_id
                JOIN invoice i ON i.id = d.invoice_id
                JOIN customer c ON c.id = d.customer_id
                WHERE d.business_id = :businessId
                """);
        if (status != null) {
            sql.append(" AND d.status = :status");
        }
        if (customerId != null) {
            sql.append(" AND d.customer_id = :customerId");
        }
        if (after != null) {
            sql.append(" AND (d.created_at, d.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY d.created_at DESC, d.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("limit", limit);
        if (status != null) {
            spec = spec.param("status", status);
        }
        if (customerId != null) {
            spec = spec.param("customerId", customerId);
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query((rs, rowNum) -> new DeliveryRow(rs.getObject("id", UUID.class),
                rs.getObject("rule_id", UUID.class), rs.getString("rule_name"), rs.getObject("invoice_id", UUID.class),
                rs.getString("invoice_number"), rs.getObject("customer_id", UUID.class), rs.getString("customer_name"),
                rs.getInt("offset_days"), rs.getObject("planned_for", LocalDate.class), rs.getString("status"),
                rs.getString("reason"), rs.getInt("attempts"), instant(rs, "next_attempt_at"), rs.getString("phone"),
                rs.getString("provider_message_id"), rs.getString("provider_status"), rs.getString("last_error"),
                instant(rs, "sent_at"), instant(rs, "created_at"), instant(rs, "updated_at"))).list();
    }

    Map<UUID, List<AttemptRow>> attempts(Collection<UUID> deliveryIds) {
        if (deliveryIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT * FROM sms_attempt WHERE delivery_id IN (:ids) ORDER BY delivery_id, attempt_no
                        """)
                .param("ids", deliveryIds)
                .query((rs, rowNum) -> new AttemptRow(rs.getObject("delivery_id", UUID.class), rs.getInt("attempt_no"),
                        rs.getString("outcome"), rs.getString("provider_message_id"), rs.getString("provider_status"),
                        rs.getString("error"), instant(rs, "attempted_at")))
                .list().stream()
                .collect(Collectors.groupingBy(AttemptRow::deliveryId));
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static RuleRow mapRule(ResultSet rs, int rowNum) throws SQLException {
        Array offsets = rs.getArray("offsets");
        List<Integer> days = Arrays.stream((Integer[]) offsets.getArray()).toList();
        return new RuleRow(rs.getObject("id", UUID.class), rs.getObject("business_id", UUID.class),
                rs.getString("name"), days, rs.getString("template_id"), rs.getLong("min_amount"),
                rs.getBoolean("active"), rs.getObject("managed_by_membership_id", UUID.class),
                instant(rs, "created_at"), instant(rs, "updated_at"), rs.getLong("version"));
    }

    private static String arrayLiteral(List<Integer> values) {
        return values.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
