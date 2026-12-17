package org.myorg.dispatchpay.sync;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The change log written by the {@code sync_change} triggers, and the ids a snapshot pages through.
 * Only committed, numbered changes are read.
 */
@Repository
class SyncRepository {

    /** A logged change; {@code type} is a {@link SyncEntity} name or {@code SCOPE}. */
    record ChangeRow(long seq, String type, UUID id, String op) {
    }

    /** Stand-in for an empty godown scope, so {@code IN (...)} stays valid SQL. */
    private static final UUID NO_GODOWN = new UUID(0, 0);

    private final JdbcClient jdbc;

    SyncRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The business's last committed change number; 0 before its first change. */
    long lastSeq(UUID businessId) {
        return jdbc.sql("SELECT last_seq FROM sync_counter WHERE business_id = :businessId")
                .param("businessId", businessId)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    /** Changes numbered up to here were pruned; 0 when nothing was. */
    long prunedThrough(UUID businessId) {
        return jdbc.sql("SELECT pruned_through FROM sync_counter WHERE business_id = :businessId")
                .param("businessId", businessId)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    /**
     * Changes after {@code afterSeq} and up to {@code throughSeq}, oldest first, of the given entity
     * types, within the godown scope (unscoped types always), plus the member's own SCOPE changes.
     */
    List<ChangeRow> changes(UUID businessId, UUID membershipId, long afterSeq, long throughSeq,
            Collection<String> types, Collection<String> unscopedTypes, boolean allGodowns, List<UUID> godownIds,
            int limit) {
        return jdbc.sql("""
                        SELECT seq, entity_type, entity_id, op FROM sync_change
                        WHERE business_id = :businessId AND seq > :afterSeq AND seq <= :throughSeq
                          AND ((entity_type = 'SCOPE' AND membership_id = :membershipId)
                               OR (entity_type IN (:types)
                                   AND (entity_type IN (:unscoped) OR :all OR godown_id IN (:godowns))))
                        ORDER BY seq
                        LIMIT :limit
                        """)
                .param("businessId", businessId)
                .param("membershipId", membershipId)
                .param("afterSeq", afterSeq)
                .param("throughSeq", throughSeq)
                .param("types", types.isEmpty() ? List.of("-") : types)
                .param("unscoped", unscopedTypes.isEmpty() ? List.of("-") : unscopedTypes)
                .param("all", allGodowns)
                .param("godowns", godownIds.isEmpty() ? List.of(NO_GODOWN) : godownIds)
                .param("limit", limit)
                .query((rs, rowNum) -> new ChangeRow(rs.getLong("seq"), rs.getString("entity_type"),
                        rs.getObject("entity_id", UUID.class), rs.getString("op")))
                .list();
    }

    /** Ids of one entity type the caller can see, after {@code afterId} in id order. */
    List<UUID> ids(SyncEntity type, UUID businessId, boolean allGodowns, List<UUID> godownIds, UUID afterId,
            int limit) {
        String scope = switch (type) {
            case GODOWN -> " AND (:all OR id IN (:godowns))";
            case ORDER, DISPATCH, RETURN -> " AND (:all OR godown_id IN (:godowns))";
            case PRODUCT, CUSTOMER -> "";
        };
        JdbcClient.StatementSpec spec = jdbc.sql("SELECT id FROM " + type.table + " WHERE business_id = :businessId"
                        + scope + (afterId == null ? "" : " AND id > :afterId") + " ORDER BY id LIMIT :limit")
                .param("businessId", businessId)
                .param("limit", limit);
        if (!scope.isEmpty()) {
            spec = spec.param("all", allGodowns)
                    .param("godowns", godownIds.isEmpty() ? List.of(NO_GODOWN) : godownIds);
        }
        if (afterId != null) {
            spec = spec.param("afterId", afterId);
        }
        return spec.query(UUID.class).list();
    }

    /**
     * Deletes numbered changes logged before {@code before} and records, per business, the highest
     * number deleted. Returns how many were deleted.
     */
    int prune(Instant before) {
        return jdbc.sql("""
                        WITH gone AS (
                            DELETE FROM sync_change WHERE changed_at < :before AND seq IS NOT NULL
                            RETURNING business_id, seq
                        ), top AS (
                            SELECT business_id, max(seq) AS max_seq, count(*) AS n FROM gone GROUP BY business_id
                        ), marked AS (
                            UPDATE sync_counter c SET pruned_through = GREATEST(c.pruned_through, top.max_seq)
                            FROM top WHERE c.business_id = top.business_id
                            RETURNING top.n
                        )
                        SELECT COALESCE(sum(n), 0) FROM marked
                        """)
                .param("before", Timestamp.from(before))
                .query(Integer.class)
                .single();
    }
}
