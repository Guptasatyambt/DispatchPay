package org.myorg.dispatchpay.notification;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** In-app notifications of members, one row per recipient. */
@Repository
class NotificationRepository {

    record NotificationRow(UUID id, String type, String title, String body, String resourceType, UUID resourceId,
            Instant createdAt, Instant readAt) {
    }

    /** Where a page ends: newest first by creation, then id. */
    record Position(Instant createdAt, UUID id) {
    }

    private static final String SELECT = """
            SELECT id, type, title, body, resource_type, resource_id, created_at, read_at
            FROM notification WHERE business_id = :businessId AND membership_id = :membershipId
            """;

    private final JdbcClient jdbc;

    NotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The owner and the active members holding {@code permission}. */
    List<UUID> recipients(UUID businessId, String permission) {
        return jdbc.sql("""
                        SELECT m.id FROM business_membership m
                        JOIN business b ON b.id = m.business_id
                        WHERE m.business_id = :businessId AND m.status = 'ACTIVE'
                          AND (b.owner_membership_id = m.id
                               OR EXISTS (SELECT 1 FROM membership_permission p
                                          WHERE p.membership_id = m.id AND p.permission = :permission))
                        ORDER BY m.created_at, m.id
                        """)
                .param("businessId", businessId)
                .param("permission", permission)
                .query(UUID.class)
                .list();
    }

    void insert(UUID businessId, UUID membershipId, String type, String title, String body, String resourceType,
            UUID resourceId, Instant now) {
        jdbc.sql("""
                        INSERT INTO notification (id, business_id, membership_id, type, title, body, resource_type,
                                                  resource_id, created_at)
                        VALUES (:id, :businessId, :membershipId, :type, :title, :body, :resourceType, :resourceId, :now)
                        """)
                .param("id", UUID.randomUUID())
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .param("type", type)
                .param("title", title)
                .param("body", body)
                .param("resourceType", resourceType)
                .param("resourceId", resourceId)
                .param("now", Timestamp.from(now))
                .update();
    }

    List<NotificationRow> search(UUID businessId, UUID membershipId, boolean unreadOnly, Position after, int limit) {
        StringBuilder sql = new StringBuilder(SELECT);
        if (unreadOnly) {
            sql.append(" AND read_at IS NULL");
        }
        if (after != null) {
            sql.append(" AND (created_at, id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .param("limit", limit);
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(NotificationRepository::map).list();
    }

    long unreadCount(UUID businessId, UUID membershipId) {
        return jdbc.sql("""
                        SELECT count(*) FROM notification
                        WHERE business_id = :businessId AND membership_id = :membershipId AND read_at IS NULL
                        """)
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .query(Long.class)
                .single();
    }

    Optional<NotificationRow> find(UUID businessId, UUID membershipId, UUID id) {
        return jdbc.sql(SELECT + " AND id = :id")
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .param("id", id)
                .query(NotificationRepository::map)
                .optional();
    }

    /** Marks the member's unread notifications read, one ({@code id}) or all ({@code null}). */
    int markRead(UUID businessId, UUID membershipId, UUID id, Instant now) {
        return jdbc.sql("""
                        UPDATE notification SET read_at = :now
                        WHERE business_id = :businessId AND membership_id = :membershipId AND read_at IS NULL
                          AND (CAST(:id AS uuid) IS NULL OR id = :id)
                        """)
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .param("id", id)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Marks every unread notification of {@code type} about the resource read, for everyone. */
    void markResolved(UUID businessId, String type, UUID resourceId, Instant now) {
        jdbc.sql("""
                        UPDATE notification SET read_at = :now
                        WHERE business_id = :businessId AND type = :type AND resource_id = :resourceId
                          AND read_at IS NULL
                        """)
                .param("businessId", businessId)
                .param("type", type)
                .param("resourceId", resourceId)
                .param("now", Timestamp.from(now))
                .update();
    }

    private static NotificationRow map(ResultSet rs, int rowNum) throws SQLException {
        Timestamp readAt = rs.getTimestamp("read_at");
        return new NotificationRow(rs.getObject("id", UUID.class), rs.getString("type"), rs.getString("title"),
                rs.getString("body"), rs.getString("resource_type"), rs.getObject("resource_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(), readAt == null ? null : readAt.toInstant());
    }
}
