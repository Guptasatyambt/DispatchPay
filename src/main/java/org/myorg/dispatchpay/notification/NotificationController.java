package org.myorg.dispatchpay.notification;

import java.util.UUID;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.notification.NotificationService.NotificationPage;
import org.myorg.dispatchpay.notification.NotificationService.NotificationView;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The caller's in-app notifications in the business selected with {@value BusinessAccess#HEADER}.
 * Marking read is naturally idempotent, so it needs no {@code Idempotency-Key}.
 */
@RestController
public class NotificationController {

    public record ReadAllResponse(int marked) {
    }

    private final NotificationService notificationService;

    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /** Lists the caller's notifications, newest first, with cursor pagination and the unread count. */
    @GetMapping("/v1/notifications")
    NotificationPage list(
            @RequestParam(defaultValue = "false") boolean unread,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size,
            BusinessAccess access) {
        return notificationService.list(access, unread, cursor, size);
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
}
