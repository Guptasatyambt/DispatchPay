package org.myorg.dispatchpay.notification;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.notification.NotificationRepository.NotificationRow;
import org.myorg.dispatchpay.notification.NotificationRepository.Position;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * In-app notifications: other modules send them to the members who can act on something, in the
 * transaction that made it necessary; every member reads and marks read only their own, in the
 * selected business. Reading needs no permission.
 */
@Service
public class NotificationService {

    /** An issued invoice has lines without a price; it is not owed until they are priced. */
    public static final String INVOICE_PRICE_PENDING = "INVOICE_PRICE_PENDING";
    /** A confirmed dispatch was not invoiced automatically. */
    public static final String DISPATCH_NOT_INVOICED = "DISPATCH_NOT_INVOICED";

    public record NotificationView(UUID id, String type, String title, String body, String resourceType,
            UUID resourceId, Instant createdAt, Instant readAt) {
    }

    public record NotificationPage(List<NotificationView> items, String nextCursor, long unreadCount) {
    }

    private final NotificationRepository repository;
    private final Clock clock;

    public NotificationService(NotificationRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /**
     * Notifies the owner and every active member holding {@code permission}. Runs in the caller's
     * transaction, so nothing is sent for a change that rolls back.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyHolders(UUID businessId, Permission permission, String type, String title, String body,
            String resourceType, UUID resourceId) {
        Instant now = now();
        for (UUID membershipId : repository.recipients(businessId, permission.name())) {
            repository.insert(businessId, membershipId, type, title, body, resourceType, resourceId, now);
        }
    }

    /** Marks everyone's unread notifications of {@code type} about the resource read: it was dealt with. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void resolve(UUID businessId, String type, UUID resourceId) {
        repository.markResolved(businessId, type, resourceId, now());
    }

    /** The caller's notifications, newest first, with how many are unread. */
    @Transactional(readOnly = true)
    public NotificationPage list(BusinessAccess access, boolean unreadOnly, String cursor, int size) {
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        Position after = cursor == null || cursor.isBlank() ? null : decodeCursor(cursor);
        List<NotificationRow> rows = repository.search(access.businessId(), access.membershipId(), unreadOnly, after,
                size + 1);
        boolean more = rows.size() > size;
        List<NotificationRow> page = more ? rows.subList(0, size) : rows;
        return new NotificationPage(page.stream().map(NotificationService::view).toList(),
                more ? encodeCursor(page.getLast()) : null,
                repository.unreadCount(access.businessId(), access.membershipId()));
    }

    /** Marks one of the caller's notifications read; marking it again changes nothing. */
    @Transactional
    public NotificationView markRead(BusinessAccess access, UUID id) {
        repository.find(access.businessId(), access.membershipId(), id)
                .orElseThrow(NotificationService::notFound);
        repository.markRead(access.businessId(), access.membershipId(), id, now());
        return view(repository.find(access.businessId(), access.membershipId(), id).orElseThrow());
    }

    /** Marks all of the caller's notifications read; returns how many were unread. */
    @Transactional
    public int markAllRead(BusinessAccess access) {
        return repository.markRead(access.businessId(), access.membershipId(), null, now());
    }

    private static NotificationView view(NotificationRow row) {
        return new NotificationView(row.id(), row.type(), row.title(), row.body(), row.resourceType(),
                row.resourceId(), row.createdAt(), row.readAt());
    }

    public static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Notification not found");
    }

    private static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String encodeCursor(NotificationRow last) {
        String raw = last.createdAt() + "|" + last.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static Position decodeCursor(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            return new Position(Instant.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | DateTimeParseException e) {
            throw invalid("cursor is invalid");
        }
    }
}
