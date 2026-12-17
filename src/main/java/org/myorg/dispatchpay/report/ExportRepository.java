package org.myorg.dispatchpay.report;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ExportRepository {

    record ExportRow(UUID id, UUID businessId, UUID requestedByMembershipId, String report, LocalDate asOf,
            String status, String objectKey, String fileName, Integer rowCount, String errorCode, String errorMessage,
            int attempts, Instant createdAt, Instant startedAt, Instant finishedAt, Instant expiresAt) {
    }

    private final JdbcClient jdbc;

    ExportRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(UUID id, UUID businessId, UUID membershipId, String report, LocalDate asOf, Instant now) {
        jdbc.sql("""
                        INSERT INTO export_job (id, business_id, requested_by_membership_id, report, as_of, status,
                                                created_at)
                        VALUES (:id, :businessId, :membershipId, :report, :asOf, 'QUEUED', :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .param("report", report)
                .param("asOf", asOf)
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<ExportRow> find(UUID businessId, UUID id) {
        return jdbc.sql("SELECT * FROM export_job WHERE business_id = :businessId AND id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(ExportRepository::map)
                .optional();
    }

    /** Leases the oldest queued export (or one whose worker's lease ran out) to {@code owner}. */
    Optional<ExportRow> claimNext(UUID owner, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                        UPDATE export_job SET status = 'RUNNING', lease_owner = :owner, lease_until = :leaseUntil,
                                              attempts = attempts + 1, started_at = :now
                        WHERE id = (SELECT id FROM export_job
                                    WHERE status = 'QUEUED' OR (status = 'RUNNING' AND lease_until < :now)
                                    ORDER BY created_at FOR UPDATE SKIP LOCKED LIMIT 1)
                        RETURNING *
                        """)
                .param("owner", owner)
                .param("now", Timestamp.from(now))
                .param("leaseUntil", Timestamp.from(leaseUntil))
                .query(ExportRepository::map)
                .optional();
    }

    /** Marks a leased export READY; {@code false} when the lease was lost meanwhile. */
    boolean markReady(UUID id, UUID owner, String objectKey, String fileName, int rows, Instant now,
            Instant expiresAt) {
        return jdbc.sql("""
                        UPDATE export_job SET status = 'READY', object_key = :objectKey, file_name = :fileName,
                                              row_count = :rows, finished_at = :now, expires_at = :expiresAt,
                                              lease_owner = NULL, lease_until = NULL
                        WHERE id = :id AND status = 'RUNNING' AND lease_owner = :owner
                        """)
                .param("id", id)
                .param("owner", owner)
                .param("objectKey", objectKey)
                .param("fileName", fileName)
                .param("rows", rows)
                .param("now", Timestamp.from(now))
                .param("expiresAt", Timestamp.from(expiresAt))
                .update() == 1;
    }

    void markFailed(UUID id, UUID owner, String code, String message, Instant now) {
        jdbc.sql("""
                        UPDATE export_job SET status = 'FAILED', error_code = :code, error_message = :message,
                                              finished_at = :now, lease_owner = NULL, lease_until = NULL
                        WHERE id = :id AND status = 'RUNNING' AND lease_owner = :owner
                        """)
                .param("id", id)
                .param("owner", owner)
                .param("code", code)
                .param("message", message)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Puts a leased export back in the queue after a failure worth retrying. */
    void requeue(UUID id, UUID owner, String message) {
        jdbc.sql("""
                        UPDATE export_job SET status = 'QUEUED', error_message = :message, lease_owner = NULL,
                                              lease_until = NULL
                        WHERE id = :id AND status = 'RUNNING' AND lease_owner = :owner
                        """)
                .param("id", id)
                .param("owner", owner)
                .param("message", message)
                .update();
    }

    List<ExportRow> expired(Instant now, int limit) {
        return jdbc.sql("SELECT * FROM export_job WHERE status = 'READY' AND expires_at < :now LIMIT :limit")
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .query(ExportRepository::map)
                .list();
    }

    void markExpired(UUID id) {
        jdbc.sql("UPDATE export_job SET status = 'EXPIRED' WHERE id = :id AND status = 'READY'")
                .param("id", id)
                .update();
    }

    private static ExportRow map(ResultSet rs, int rowNum) throws SQLException {
        int rows = rs.getInt("row_count");
        Integer rowCount = rs.wasNull() ? null : rows;
        return new ExportRow(rs.getObject("id", UUID.class), rs.getObject("business_id", UUID.class),
                rs.getObject("requested_by_membership_id", UUID.class), rs.getString("report"),
                rs.getObject("as_of", LocalDate.class), rs.getString("status"), rs.getString("object_key"),
                rs.getString("file_name"), rowCount, rs.getString("error_code"), rs.getString("error_message"),
                rs.getInt("attempts"), instant(rs, "created_at"), instant(rs, "started_at"),
                instant(rs, "finished_at"), instant(rs, "expires_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
