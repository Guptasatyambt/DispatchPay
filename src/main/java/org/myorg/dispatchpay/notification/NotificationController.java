package org.myorg.dispatchpay.notification;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.notification.NotificationService.NotificationPage;
import org.myorg.dispatchpay.notification.NotificationService.NotificationView;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.reminder.ReminderDeliveries;
import org.myorg.dispatchpay.reminder.ReminderDeliveries.SmsDeliveryView;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Notifications in the business selected with {@value BusinessAccess#HEADER}: the caller's in-app
 * messages (channel {@code IN_APP}, the default), or the business's SMS reminder deliveries with
 * their attempts and provider status (channel {@code SMS}, requires {@code REMINDER_MANAGE}).
 * Marking read is naturally idempotent, so it needs no {@code Idempotency-Key}.
 */
@RestController
public class NotificationController {

    public enum Channel {
        IN_APP, SMS
    }

    public record ReadAllResponse(int marked) {
    }

    /**
     * One page of a channel: {@code items} and {@code unreadCount} for {@code IN_APP},
     * {@code deliveries} for {@code SMS}.
     */
    public record NotificationFeed(Channel channel, List<NotificationView> items, List<SmsDeliveryView> deliveries,
            String nextCursor, Long unreadCount) {
    }

    private final NotificationService notificationService;
    private final ReminderDeliveries deliveries;

    public NotificationController(NotificationService notificationService, ReminderDeliveries deliveries) {
        this.notificationService = notificationService;
        this.deliveries = deliveries;
    }

    /**
     * Lists notifications newest first with cursor pagination: the caller's in-app messages with the
     * unread count, or with {@code channel=SMS} the business's reminder deliveries.
     *
     * @param unread     in-app only: unread messages only
     * @param status     SMS only: one delivery status (PLANNED, HELD, SENDING, RETRYING, SENT, DEAD, SKIPPED)
     * @param customerId SMS only: one customer's deliveries
     */
    @GetMapping("/v1/notifications")
    NotificationFeed list(
            @RequestParam(required = false) String channel,
            @RequestParam(defaultValue = "false") boolean unread,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size,
            BusinessAccess access) {
        if (channel(channel) == Channel.SMS) {
            CursorPage<SmsDeliveryView> page = deliveries.list(access, status, uuid("customerId", customerId), cursor,
                    size);
            return new NotificationFeed(Channel.SMS, null, page.items(), page.nextCursor(), null);
        }
        NotificationPage page = notificationService.list(access, unread, cursor, size);
        return new NotificationFeed(Channel.IN_APP, page.items(), null, page.nextCursor(), page.unreadCount());
    }

    /** Marks one of the caller's notifications read; marking it again changes nothing. */
    @PostMapping("/v1/notifications/{id}/read")
    NotificationView markRead(BusinessAccess access, @PathVariable String id) {
        UUID notificationId;
        try {
            notificationId = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw NotificationService.notFound();
        }
        return notificationService.markRead(access, notificationId);
    }

    /** Marks all of the caller's notifications read and returns how many were unread. */
    @PostMapping("/v1/notifications/read-all")
    ReadAllResponse markAllRead(BusinessAccess access) {
        return new ReadAllResponse(notificationService.markAllRead(access));
    }

    private static Channel channel(String value) {
        if (value == null || value.isBlank()) {
            return Channel.IN_APP;
        }
        try {
            return Channel.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "channel must be IN_APP or SMS");
        }
    }

    private static UUID uuid(String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, field + " must be a UUID");
        }
    }
}
