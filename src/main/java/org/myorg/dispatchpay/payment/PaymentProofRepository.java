package org.myorg.dispatchpay.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Proof files of payment claims. */
@Repository
class PaymentProofRepository {

    record ProofRow(
            UUID id,
            UUID businessId,
            UUID claimId,
            ProofStatus status,
            String fileName,
            String contentType,
            long declaredSize,
            String objectKey,
            Instant uploadExpiresAt,
            Long fileSize,
            String fileSha256,
            String scannedBy,
            String rejectionReason,
            UUID uploadedByMembershipId,
            Instant createdAt,
            Instant completedAt,
            long version) {
    }

    /** An upload purged by {@link #expireAbandoned}. */
    record Expired(UUID id, UUID businessId, UUID uploadedByMembershipId, String objectKey) {
    }

    /** What checking the stored object found. */
    record Outcome(ProofStatus status, long fileSize, String fileSha256, String scannedBy, String rejectionReason) {
    }

    private static final String SELECT = """
            SELECT id, business_id, claim_id, status, file_name, content_type, declared_size, object_key,
                   upload_expires_at, file_size, file_sha256, scanned_by, rejection_reason,
                   uploaded_by_membership_id, created_at, completed_at, version
            FROM payment_proof
            """;

    private final JdbcClient jdbc;

    PaymentProofRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(UUID id, UUID businessId, UUID claimId, String fileName, String contentType, long declaredSize,
            String objectKey, Instant uploadExpiresAt, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO payment_proof (id, business_id, claim_id, status, file_name, content_type,
                                                   declared_size, object_key, upload_expires_at,
                                                   uploaded_by_membership_id, created_at, updated_at)
                        VALUES (:id, :businessId, :claimId, 'AWAITING_UPLOAD', :fileName, :contentType, :size,
                                :objectKey, :expiresAt, :membershipId, :now, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("claimId", claimId)
                .param("fileName", fileName)
                .param("contentType", contentType)
                .param("size", declaredSize)
                .param("objectKey", objectKey)
                .param("expiresAt", Timestamp.from(uploadExpiresAt))
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<ProofRow> find(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " WHERE business_id = :businessId AND id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(PaymentProofRepository::map)
                .optional();
    }

    Optional<ProofRow> lock(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " WHERE business_id = :businessId AND id = :id FOR UPDATE")
                .param("businessId", businessId)
                .param("id", id)
                .query(PaymentProofRepository::map)
                .optional();
    }

    /** Proofs that take one of the claim's places: kept or checked ones, and uploads still possible. */
    int countHeld(UUID claimId, Instant now) {
        return jdbc.sql("""
                        SELECT count(*) FROM payment_proof
                        WHERE claim_id = :claimId
                          AND (status IN ('PENDING_SCAN', 'AVAILABLE')
                               OR (status = 'AWAITING_UPLOAD' AND upload_expires_at > :now))
                        """)
                .param("claimId", claimId)
                .param("now", Timestamp.from(now))
                .query(Integer.class)
                .single();
    }

    /** The claims' proofs other than expired uploads, oldest first. */
    Map<UUID, List<ProofRow>> findOfClaims(UUID businessId, Collection<UUID> claimIds) {
        if (claimIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql(SELECT + """
                         WHERE business_id = :businessId AND claim_id IN (:ids) AND status <> 'EXPIRED'
                        ORDER BY created_at, id
                        """)
                .param("businessId", businessId)
                .param("ids", claimIds)
                .query(PaymentProofRepository::map)
                .list().stream()
                .collect(Collectors.groupingBy(ProofRow::claimId));
    }

    void complete(UUID id, Outcome outcome, Instant now) {
        jdbc.sql("""
                        UPDATE payment_proof SET status = :status, file_size = :size, file_sha256 = :sha256,
                                                 scanned_by = :scannedBy, rejection_reason = :reason,
                                                 completed_at = :now, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("status", outcome.status().name())
                .param("size", outcome.fileSize())
                .param("sha256", outcome.fileSha256())
                .param("scannedBy", outcome.scannedBy())
                .param("reason", outcome.rejectionReason())
                .param("now", Timestamp.from(now))
                .update();
    }

    /**
     * Marks uploads started before {@code cutoff} and never completed as expired, at most
     * {@code limit} of them.
     */
    List<Expired> expireAbandoned(Instant cutoff, int limit, Instant now) {
        return jdbc.sql("""
                        UPDATE payment_proof SET status = 'EXPIRED', updated_at = :now, version = version + 1
                        WHERE id IN (SELECT id FROM payment_proof
                                     WHERE status = 'AWAITING_UPLOAD' AND created_at < :cutoff
                                     ORDER BY created_at LIMIT :limit FOR UPDATE SKIP LOCKED)
                        RETURNING id, business_id, uploaded_by_membership_id, object_key
                        """)
                .param("cutoff", Timestamp.from(cutoff))
                .param("limit", limit)
                .param("now", Timestamp.from(now))
                .query((rs, rowNum) -> new Expired(rs.getObject("id", UUID.class),
                        rs.getObject("business_id", UUID.class),
                        rs.getObject("uploaded_by_membership_id", UUID.class), rs.getString("object_key")))
                .list();
    }

    private static ProofRow map(ResultSet rs, int rowNum) throws SQLException {
        long fileSize = rs.getLong("file_size");
        Long size = rs.wasNull() ? null : fileSize;
        return new ProofRow(
                rs.getObject("id", UUID.class),
                rs.getObject("business_id", UUID.class),
                rs.getObject("claim_id", UUID.class),
                ProofStatus.valueOf(rs.getString("status")),
                rs.getString("file_name"),
                rs.getString("content_type"),
                rs.getLong("declared_size"),
                rs.getString("object_key"),
                instant(rs, "upload_expires_at"),
                size,
                rs.getString("file_sha256"),
                rs.getString("scanned_by"),
                rs.getString("rejection_reason"),
                rs.getObject("uploaded_by_membership_id", UUID.class),
                instant(rs, "created_at"),
                instant(rs, "completed_at"),
                rs.getLong("version"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
