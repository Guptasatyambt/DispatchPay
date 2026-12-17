package org.myorg.dispatchpay.reminder;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.reminder.ReminderRepository.ConsentRow;
import org.myorg.dispatchpay.reminder.ReminderRepository.QuietHours;
import org.myorg.dispatchpay.reminder.ReminderRepository.RuleRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Payment reminder set-up (M13.S03): rules that remind customers of an invoice on days relative to
 * its due date, each customer's SMS consent, and the business's quiet hours. Everything needs
 * {@link Permission#REMINDER_MANAGE} (the owner holds it). Reminders go out for the member who last
 * saved a rule, and only while that member still holds the permission. Every change is audited.
 */
@Service
public class ReminderService {

    public static final int NAME_MAX = 100;
    public static final int NOTE_MAX = 300;
    public static final int MAX_OFFSETS = 10;
    public static final int OFFSET_MIN = -30;
    public static final int OFFSET_MAX = 365;
    static final String RULE_RESOURCE = "reminder_rule";

    private static final Pattern TEMPLATE_ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    public enum Consent {
        NONE, OPTED_IN, OPTED_OUT
    }

    public enum ConsentSource {
        VERBAL, WRITTEN, APP
    }

    /** {@code null} fields of an update leave the rule's value unchanged. */
    public record RuleInput(String name, List<Integer> offsets, String templateId, Long minAmount, Boolean active) {
    }

    /**
     * @param offsets   days relative to the due date: negative before it, 0 on it, positive after it
     * @param minAmount paise still owed for a reminder to go out
     */
    public record RuleView(UUID id, String name, List<Integer> offsets, String templateId, long minAmount,
            boolean active, UUID managedByMembershipId, Instant createdAt, Instant updatedAt, long version) {
    }

    /** Times are in the business's time zone; the window may span midnight. */
    @Schema(name = "ReminderSettingsView")
    public record Settings(LocalTime quietStart, LocalTime quietEnd) {
    }

    @Schema(name = "SmsConsentView")
    public record ConsentView(UUID customerId, String customerName, boolean hasPhone, Consent consent,
            ConsentSource source, String note, Instant recordedAt, UUID recordedByMembershipId) {
    }

    private final ReminderRepository repository;
    private final AuditWriter audit;
    private final Clock clock;

    public ReminderService(ReminderRepository repository, AuditWriter audit, Clock clock) {
        this.repository = repository;
        this.audit = audit;
        this.clock = clock;
    }

    // --- rules ------------------------------------------------------------------------------------

    /** Runs inside the idempotent command's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public RuleView createRule(BusinessAccess access, RuleInput input) {
        access.require(Permission.REMINDER_MANAGE);
        String name = name(input.name());
        List<Integer> offsets = offsets(input.offsets());
        String template = template(input.templateId());
        long minAmount = minAmount(input.minAmount() == null ? 1 : input.minAmount());
        boolean active = input.active() == null || input.active();
        UUID id = UUID.randomUUID();
        repository.insertRule(id, access.businessId(), name, offsets, template, minAmount, active,
                access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("name", new AuditChange(null, name));
        changes.put("offsets", new AuditChange(null, offsets));
        changes.put("templateId", new AuditChange(null, template));
        changes.put("minAmount", new AuditChange(null, minAmount));
        changes.put("active", new AuditChange(null, active));
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "reminder-rule.create",
                RULE_RESOURCE, id, changes));
        return view(repository.findRule(access.businessId(), id, false).orElseThrow());
    }

    /**
     * Changes a rule last read at {@code version}; the caller becomes the member it sends for. Runs
     * inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public RuleView updateRule(BusinessAccess access, UUID id, RuleInput input, Long version) {
        access.require(Permission.REMINDER_MANAGE);
        if (version == null) {
            throw invalid("version is required");
        }
        RuleRow rule = repository.findRule(access.businessId(), id, true).orElseThrow(ReminderService::ruleNotFound);
        if (rule.version() != version) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT, "This rule was changed by another request; reload and retry");
        }
        String name = input.name() == null ? rule.name() : name(input.name());
        List<Integer> offsets = input.offsets() == null ? rule.offsets() : offsets(input.offsets());
        String template = input.templateId() == null ? rule.templateId() : template(input.templateId());
        long minAmount = input.minAmount() == null ? rule.minAmount() : minAmount(input.minAmount());
        boolean active = input.active() == null ? rule.active() : input.active();
        repository.updateRule(id, name, offsets, template, minAmount, active, access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        diff(changes, "name", rule.name(), name);
        diff(changes, "offsets", rule.offsets(), offsets);
        diff(changes, "templateId", rule.templateId(), template);
        diff(changes, "minAmount", rule.minAmount(), minAmount);
        diff(changes, "active", rule.active(), active);
        diff(changes, "managedByMembershipId", rule.managedByMembershipId(), access.membershipId());
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "reminder-rule.update",
                RULE_RESOURCE, id, changes));
        return view(repository.findRule(access.businessId(), id, false).orElseThrow());
    }

    @Transactional(readOnly = true)
    public List<RuleView> rules(BusinessAccess access) {
        access.require(Permission.REMINDER_MANAGE);
        return repository.rules(access.businessId()).stream().map(ReminderService::view).toList();
    }

    @Transactional(readOnly = true)
    public RuleView rule(BusinessAccess access, UUID id) {
        access.require(Permission.REMINDER_MANAGE);
        return view(repository.findRule(access.businessId(), id, false).orElseThrow(ReminderService::ruleNotFound));
    }

    // --- quiet hours ------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Settings settings(BusinessAccess access) {
        access.require(Permission.REMINDER_MANAGE);
        QuietHours hours = repository.quietHours(access.businessId());
        return new Settings(hours.start(), hours.end());
    }

    /** Runs inside the idempotent command's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Settings updateSettings(BusinessAccess access, LocalTime quietStart, LocalTime quietEnd) {
        access.require(Permission.REMINDER_MANAGE);
        if (quietStart == null || quietEnd == null) {
            throw invalid("quietStart and quietEnd are required, like 21:00");
        }
        LocalTime start = quietStart.truncatedTo(ChronoUnit.MINUTES);
        LocalTime end = quietEnd.truncatedTo(ChronoUnit.MINUTES);
        QuietHours before = repository.quietHours(access.businessId());
        repository.setQuietHours(access.businessId(), start, end);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        diff(changes, "quietStart", before.start().toString(), start.toString());
        diff(changes, "quietEnd", before.end().toString(), end.toString());
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "reminder-settings.update",
                "business", access.businessId(), changes));
        return new Settings(start, end);
    }

    // --- consent ----------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public ConsentView consent(BusinessAccess access, UUID customerId) {
        access.require(Permission.REMINDER_MANAGE);
        return view(repository.consent(access.businessId(), customerId, false)
                .orElseThrow(ReminderService::customerNotFound));
    }

    /**
     * Records the customer's answer: {@code OPTED_IN} (needs a source: how they agreed) or
     * {@code OPTED_OUT}, which stops every reminder at once. Runs inside the idempotent command's
     * transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ConsentView setConsent(BusinessAccess access, UUID customerId, Consent consent, ConsentSource source,
            String note) {
        access.require(Permission.REMINDER_MANAGE);
        if (consent == null || consent == Consent.NONE) {
            throw invalid("consent must be OPTED_IN or OPTED_OUT");
        }
        if (consent == Consent.OPTED_IN && source == null) {
            throw invalid("source is required to opt a customer in (VERBAL, WRITTEN or APP)");
        }
        String text = note == null || note.isBlank() ? null : note.strip();
        if (text != null && text.length() > NOTE_MAX) {
            throw invalid("note must be at most " + NOTE_MAX + " characters");
        }
        ConsentRow before = repository.consent(access.businessId(), customerId, true)
                .orElseThrow(ReminderService::customerNotFound);
        repository.setConsent(customerId, consent.name(), source == null ? null : source.name(), text,
                access.membershipId(), now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("smsConsent", new AuditChange(before.consent(), consent.name()));
        changes.put("source", new AuditChange(before.source(), source == null ? null : source.name()));
        if (text != null) {
            changes.put("note", new AuditChange(before.note(), text));
        }
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "customer.sms-consent",
                "customer", customerId, changes));
        return view(repository.consent(access.businessId(), customerId, false).orElseThrow());
    }

    // --- validation -------------------------------------------------------------------------------

    private static String name(String value) {
        if (value == null || value.isBlank()) {
            throw invalid("name is required");
        }
        String name = value.strip();
        if (name.length() > NAME_MAX) {
            throw invalid("name must be at most " + NAME_MAX + " characters");
        }
        return name;
    }

    private static List<Integer> offsets(List<Integer> values) {
        if (values == null || values.isEmpty() || values.size() > MAX_OFFSETS) {
            throw invalid("offsets must have 1 to " + MAX_OFFSETS + " days");
        }
        Set<Integer> seen = new HashSet<>();
        for (Integer day : values) {
            if (day == null || day < OFFSET_MIN || day > OFFSET_MAX) {
                throw invalid("offsets must be days from " + OFFSET_MIN + " to " + OFFSET_MAX + " around the due date");
            }
            if (!seen.add(day)) {
                throw invalid("offsets must not repeat a day");
            }
        }
        return values.stream().sorted().toList();
    }

    private static String template(String value) {
        if (value == null || !TEMPLATE_ID.matcher(value.strip()).matches()) {
            throw invalid("templateId is required: the provider's template id (letters, digits, . _ -; up to 64)");
        }
        return value.strip();
    }

    private static long minAmount(long value) {
        if (value < 1) {
            throw invalid("minAmount must be at least 1 paisa");
        }
        return value;
    }

    private static void diff(Map<String, AuditChange> changes, String field, Object before, Object after) {
        if (!java.util.Objects.equals(before, after)) {
            changes.put(field, new AuditChange(before, after));
        }
    }

    private static RuleView view(RuleRow row) {
        return new RuleView(row.id(), row.name(), row.offsets(), row.templateId(), row.minAmount(), row.active(),
                row.managedByMembershipId(), row.createdAt(), row.updatedAt(), row.version());
    }

    private static ConsentView view(ConsentRow row) {
        return new ConsentView(row.customerId(), row.customerName(), row.phone() != null && !row.phone().isBlank(),
                Consent.valueOf(row.consent()), row.source() == null ? null : ConsentSource.valueOf(row.source()),
                row.note(), row.at(), row.byMembershipId());
    }

    static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

    public static ApiException ruleNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Reminder rule not found");
    }

    public static ApiException customerNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Customer not found");
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
