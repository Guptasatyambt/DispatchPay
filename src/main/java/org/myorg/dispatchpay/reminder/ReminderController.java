package org.myorg.dispatchpay.reminder;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.reminder.ReminderService.Consent;
import org.myorg.dispatchpay.reminder.ReminderService.ConsentSource;
import org.myorg.dispatchpay.reminder.ReminderService.ConsentView;
import org.myorg.dispatchpay.reminder.ReminderService.RuleInput;
import org.myorg.dispatchpay.reminder.ReminderService.RuleView;
import org.myorg.dispatchpay.reminder.ReminderService.Settings;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * SMS payment reminder set-up for the business selected with {@value BusinessAccess#HEADER}: rules,
 * quiet hours and customer consent. Everything requires {@code REMINDER_MANAGE}; every change requires
 * an {@code Idempotency-Key}.
 */
@RestController
public class ReminderController {

    /**
     * @param offsets    days relative to the due date, e.g. {@code [-3, 0, 7, 15, 30]}
     * @param templateId the SMS provider's (DLT-registered) template; variables {@code customer},
     *                   {@code amount}, {@code invoice}, {@code dueDate}, {@code business}
     * @param minAmount  paise still owed for a reminder to go out; 1 when omitted
     */
    @Schema(name = "ReminderRuleRequest")
    public record RuleRequest(@Size(max = ReminderService.NAME_MAX) String name,
            @Size(max = ReminderService.MAX_OFFSETS) List<Integer> offsets, String templateId, Long minAmount,
            Boolean active) {
    }

    /** Omitted fields are unchanged; {@code version} is required. */
    @Schema(name = "ReminderRuleUpdateRequest")
    public record RuleUpdateRequest(Long version, @Size(max = ReminderService.NAME_MAX) String name,
            @Size(max = ReminderService.MAX_OFFSETS) List<Integer> offsets, String templateId, Long minAmount,
            Boolean active) {
    }

    /** @param quietStart e.g. {@code 21:00}; @param quietEnd e.g. {@code 09:00} (business time zone) */
    @Schema(name = "ReminderSettingsRequest")
    public record SettingsRequest(String quietStart, String quietEnd) {
    }

    /**
     * @param consent {@code OPTED_IN} or {@code OPTED_OUT}
     * @param source  how the customer agreed: {@code VERBAL}, {@code WRITTEN} or {@code APP}; required to opt in
     */
    @Schema(name = "SmsConsentRequest")
    public record ConsentRequest(String consent, String source,
            @Size(max = ReminderService.NOTE_MAX) String note) {
    }

    record RulePayload(UUID businessId, UUID ruleId, RuleInput input, Long version) {
    }

    record SettingsPayload(UUID businessId, LocalTime quietStart, LocalTime quietEnd) {
    }

    record ConsentPayload(UUID businessId, UUID customerId, Consent consent, ConsentSource source, String note) {
    }

    private final ReminderService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public ReminderController(ReminderService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /** Creates a reminder rule ({@code 201}); reminders go out for the caller while they hold the permission. */
    @PostMapping("/v1/reminder-rules")
    ResponseEntity<RuleView> createRule(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @RequestBody RuleRequest body, BusinessAccess access) {
        RuleInput input = new RuleInput(body.name(), body.offsets(), body.templateId(), body.minAmount(), body.active());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "reminder-rules.create",
                idempotencyKey, new RulePayload(access.businessId(), null, input, null));
        return idempotentExecutor.execute(request, RuleView.class, () -> service.createRule(access, input))
                .toResponse(HttpStatus.CREATED);
    }

    /** Lists the business's reminder rules, oldest first. */
    @GetMapping("/v1/reminder-rules")
    List<RuleView> listRules(BusinessAccess access) {
        return service.rules(access);
    }

    /** Returns a reminder rule. */
    @GetMapping("/v1/reminder-rules/{id}")
    RuleView getRule(BusinessAccess access, @PathVariable String id) {
        return service.rule(access, uuid(id, ReminderService::ruleNotFound));
    }

    /** Changes a rule (or turns it off) last read at {@code version}; the caller becomes the member it sends for. */
    @PatchMapping("/v1/reminder-rules/{id}")
    ResponseEntity<RuleView> updateRule(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @RequestBody RuleUpdateRequest body, BusinessAccess access) {
        UUID ruleId = uuid(id, ReminderService::ruleNotFound);
        RuleInput input = new RuleInput(body.name(), body.offsets(), body.templateId(), body.minAmount(), body.active());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "reminder-rules.update",
                idempotencyKey, new RulePayload(access.businessId(), ruleId, input, body.version()));
        return idempotentExecutor.execute(request, RuleView.class,
                () -> service.updateRule(access, ruleId, input, body.version())).toResponse(HttpStatus.OK);
    }

    /** Returns the quiet hours during which no reminder is sent. */
    @GetMapping("/v1/reminder-settings")
    Settings getSettings(BusinessAccess access) {
        return service.settings(access);
    }

    /** Sets the quiet hours; reminders due inside them wait until they end. */
    @PutMapping("/v1/reminder-settings")
    ResponseEntity<Settings> updateSettings(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @RequestBody SettingsRequest body, BusinessAccess access) {
        LocalTime start = time("quietStart", body.quietStart());
        LocalTime end = time("quietEnd", body.quietEnd());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "reminder-settings.update",
                idempotencyKey, new SettingsPayload(access.businessId(), start, end));
        return idempotentExecutor.execute(request, Settings.class, () -> service.updateSettings(access, start, end))
                .toResponse(HttpStatus.OK);
    }

    /** Returns the customer's SMS reminder consent. */
    @GetMapping("/v1/customers/{id}/sms-consent")
    ConsentView getConsent(BusinessAccess access, @PathVariable String id) {
        return service.consent(access, uuid(id, ReminderService::customerNotFound));
    }

    /** Records the customer's SMS reminder consent ({@code OPTED_IN} with its source) or opt-out. */
    @PutMapping("/v1/customers/{id}/sms-consent")
    ResponseEntity<ConsentView> setConsent(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @RequestBody ConsentRequest body, BusinessAccess access) {
        UUID customerId = uuid(id, ReminderService::customerNotFound);
        Consent consent = constant(Consent.class, "consent", body.consent());
        ConsentSource source = constant(ConsentSource.class, "source", body.source());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "customers.sms-consent",
                idempotencyKey, new ConsentPayload(access.businessId(), customerId, consent, source, body.note()));
        return idempotentExecutor.execute(request, ConsentView.class,
                () -> service.setConsent(access, customerId, consent, source, body.note())).toResponse(HttpStatus.OK);
    }

    private static UUID uuid(String value, Supplier<ApiException> notFound) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw notFound.get();
        }
    }

    private static LocalTime time(String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalTime.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, field + " must be a time like 21:00");
        }
    }

    private static <E extends Enum<E>> E constant(Class<E> type, String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, field + " must be one of "
                    + List.of(type.getEnumConstants()));
        }
    }
}
