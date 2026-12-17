package org.myorg.dispatchpay.reminder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.reminder.ReminderRepository.AttemptRow;
import org.myorg.dispatchpay.reminder.ReminderRepository.DeliveryRow;
import org.myorg.dispatchpay.reminder.ReminderRepository.Position;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SMS reminder deliveries of the business with their attempts and provider status (M13.S04), for
 * members holding {@link Permission#REMINDER_MANAGE}.
 */
@Service
public class ReminderDeliveries {

    public enum DeliveryStatus {
        PLANNED, HELD, SENDING, RETRYING, SENT, DEAD, SKIPPED
    }

    public record AttemptView(int attempt, String outcome, String providerMessageId, String providerStatus,
            String error, Instant attemptedAt) {
    }

    /**
     * @param reason why it is HELD ({@code QUIET_HOURS}, {@code DAILY_LIMIT}) or SKIPPED ({@code PAID},
     *               {@code NO_CONSENT}, {@code NO_PERMISSION}, ...)
     */
    public record SmsDeliveryView(UUID id, UUID ruleId, String ruleName, UUID invoiceId, String invoiceNumber,
            UUID customerId, String customerName, int offsetDays, LocalDate plannedFor, DeliveryStatus status,
            String reason, int attempts, Instant nextAttemptAt, String phone, String providerMessageId,
            String providerStatus, String lastError, Instant sentAt, Instant createdAt, Instant updatedAt,
            List<AttemptView> attemptLog) {
    }

    private final ReminderRepository repository;

    public ReminderDeliveries(ReminderRepository repository) {
        this.repository = repository;
    }

    /** Newest first, a cursor page at a time; {@code null} filters do not filter. */
    @Transactional(readOnly = true)
    public CursorPage<SmsDeliveryView> list(BusinessAccess access, String status, UUID customerId, String cursor,
            int size) {
        access.require(Permission.REMINDER_MANAGE);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw ReminderService.invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        String state = null;
        if (status != null && !status.isBlank()) {
            try {
                state = DeliveryStatus.valueOf(status.strip().toUpperCase(Locale.ROOT)).name();
            } catch (IllegalArgumentException e) {
                throw ReminderService.invalid("status must be one of " + List.of(DeliveryStatus.values()));
            }
        }
        Position after = cursor == null || cursor.isBlank() ? null : decode(cursor);
        List<DeliveryRow> rows = repository.deliveries(access.businessId(), state, customerId, after, size + 1);
        boolean more = rows.size() > size;
        List<DeliveryRow> page = more ? rows.subList(0, size) : rows;
        Map<UUID, List<AttemptRow>> attempts = repository.attempts(page.stream().map(DeliveryRow::id).toList());
        List<SmsDeliveryView> items = page.stream()
                .map(row -> new SmsDeliveryView(row.id(), row.ruleId(), row.ruleName(), row.invoiceId(),
                        row.invoiceNumber(), row.customerId(), row.customerName(), row.offsetDays(), row.plannedFor(),
                        DeliveryStatus.valueOf(row.status()), row.reason(), row.attempts(), row.nextAttemptAt(),
                        row.phone(), row.providerMessageId(), row.providerStatus(), row.lastError(), row.sentAt(),
                        row.createdAt(), row.updatedAt(), attempts.getOrDefault(row.id(), List.of()).stream()
                                .map(attempt -> new AttemptView(attempt.attemptNo(), attempt.outcome(),
                                        attempt.providerMessageId(), attempt.providerStatus(), attempt.error(),
                                        attempt.attemptedAt()))
                                .toList()))
                .toList();
        return new CursorPage<>(items, more ? encode(page.getLast()) : null);
    }

    private static String encode(DeliveryRow last) {
        String raw = last.createdAt() + "|" + last.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static Position decode(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            return new Position(Instant.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | DateTimeParseException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "cursor is invalid");
        }
    }
}
