package org.myorg.dispatchpay.dispatch;

import static org.myorg.dispatchpay.dispatch.DispatchRepository.instant;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Returns of one business against confirmed dispatches, with their lines. */
@Repository
class ReturnRepository {

    record ReturnRow(
            UUID id,
            String number,
            ReturnStatus status,
            UUID dispatchId,
            String dispatchNumber,
            UUID customerId,
            String customerName,
            UUID godownId,
            String godownName,
            String note,
            CreditNoteDecision creditNoteDecision,
            UUID receivedByMembershipId,
            Instant receivedAt,
            String inspectionNote,
            UUID inspectedByMembershipId,
            Instant inspectedAt,
            Instant updatedAt,
            long version) {
    }

    /**
     * Quantities in the base unit except {@code quantity} (in {@code unit}); {@code restockedQuantity}
     * is {@code null} until inspected.
     */
    record ReturnLineRow(
            UUID id,
            UUID returnId,
            int lineNo,
            UUID dispatchLineId,
            UUID productId,
            String sku,
            String productName,
            String baseUnit,
            BigDecimal quantity,
            String unit,
            BigDecimal unitFactor,
            BigDecimal baseQuantity,
            BigDecimal restockedQuantity,
            WriteOffReason writeOffReason) {
    }

    record NewReturnLine(UUID id, int lineNo, UUID dispatchLineId, UUID productId, BigDecimal quantity, String unit,
            BigDecimal unitFactor, BigDecimal baseQuantity) {
    }

    /** Filters of {@link #search}; {@code null} fields do not filter. */
    record ReturnFilter(Set<ReturnStatus> statuses, UUID dispatchId, UUID customerId, UUID godownId) {
    }

    /** Where a page of {@link #search} ends: newest first by receipt, then id. */
    record ReturnPosition(Instant receivedAt, UUID id) {
    }

    private static final String SELECT = """
            SELECT r.id, r.number, r.status, r.dispatch_id, d.number AS dispatch_number, r.customer_id,
                   c.name AS customer_name, r.godown_id, g.name AS godown_name, r.note, r.credit_note_decision,
                   r.received_by_membership_id, r.received_at, r.inspection_note, r.inspected_by_membership_id,
                   r.inspected_at, r.updated_at, r.version
            FROM sales_return r
            JOIN dispatch d ON d.business_id = r.business_id AND d.id = r.dispatch_id
            JOIN customer c ON c.business_id = r.business_id AND c.id = r.customer_id
            JOIN godown g ON g.business_id = r.business_id AND g.id = r.godown_id
            """;

    private final JdbcClient jdbc;

    ReturnRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(UUID id, UUID businessId, String number, UUID dispatchId, UUID customerId, UUID godownId, String note,
            CreditNoteDecision decision, UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO sales_return (id, business_id, number, status, dispatch_id, customer_id, godown_id,
                                                  note, credit_note_decision, received_by_membership_id, received_at,
                                                  updated_at)
                        VALUES (:id, :businessId, :number, 'RECEIVED', :dispatchId, :customerId, :godownId, :note,
                                :decision, :membershipId, :now, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("number", number)
                .param("dispatchId", dispatchId)
                .param("customerId", customerId)
                .param("godownId", godownId)
                .param("note", note)
                .param("decision", decision.name())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void insertLines(UUID businessId, UUID returnId, List<NewReturnLine> lines) {
        for (NewReturnLine line : lines) {
            jdbc.sql("""
                            INSERT INTO sales_return_line (id, business_id, return_id, line_no, dispatch_line_id,
                                                           product_id, quantity, unit, unit_factor, base_quantity)
                            VALUES (:id, :businessId, :returnId, :lineNo, :dispatchLineId, :productId, :quantity,
                                    :unit, :unitFactor, :baseQuantity)
                            """)
                    .param("id", line.id())
                    .param("businessId", businessId)
                    .param("returnId", returnId)
                    .param("lineNo", line.lineNo())
                    .param("dispatchLineId", line.dispatchLineId())
                    .param("productId", line.productId())
                    .param("quantity", line.quantity())
                    .param("unit", line.unit())
                    .param("unitFactor", line.unitFactor())
                    .param("baseQuantity", line.baseQuantity())
                    .update();
        }
    }

    Optional<ReturnRow> find(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " WHERE r.business_id = :businessId AND r.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(ReturnRepository::mapReturn)
                .optional();
    }

    /** The return, locked until the transaction ends. */
    Optional<ReturnRow> lock(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " WHERE r.business_id = :businessId AND r.id = :id FOR UPDATE OF r")
                .param("businessId", businessId)
                .param("id", id)
                .query(ReturnRepository::mapReturn)
                .optional();
    }

    /** A page of returns, newest first, after {@code after} when given; at most {@code limit} rows. */
    List<ReturnRow> search(UUID businessId, boolean allGodowns, UUID membershipId, ReturnFilter filter,
            ReturnPosition after, int limit) {
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE r.business_id = :businessId")
                .append(" AND (:allGodowns OR r.godown_id IN (SELECT godown_id FROM membership_godown")
                .append(" WHERE business_id = :businessId AND membership_id = :membershipId))");
        boolean statuses = filter.statuses() != null && !filter.statuses().isEmpty();
        if (statuses) {
            sql.append(" AND r.status IN (:statuses)");
        }
        if (filter.dispatchId() != null) {
            sql.append(" AND r.dispatch_id = :dispatchId");
        }
        if (filter.customerId() != null) {
            sql.append(" AND r.customer_id = :customerId");
        }
        if (filter.godownId() != null) {
            sql.append(" AND r.godown_id = :godownId");
        }
        if (after != null) {
            sql.append(" AND (r.received_at, r.id) < (:afterAt, :afterId)");
        }
        sql.append(" ORDER BY r.received_at DESC, r.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("limit", limit);
        if (statuses) {
            spec = spec.param("statuses", filter.statuses().stream().map(Enum::name).toList());
        }
        if (filter.dispatchId() != null) {
            spec = spec.param("dispatchId", filter.dispatchId());
        }
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.godownId() != null) {
            spec = spec.param("godownId", filter.godownId());
        }
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.receivedAt())).param("afterId", after.id());
        }
        return spec.query(ReturnRepository::mapReturn).list();
    }

    /** Lines of the returns in line order, by return. */
    Map<UUID, List<ReturnLineRow>> findLines(UUID businessId, Collection<UUID> returnIds) {
        if (returnIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT l.id, l.return_id, l.line_no, l.dispatch_line_id, l.product_id, p.sku,
                               p.name AS product_name, p.base_unit, l.quantity, l.unit, l.unit_factor, l.base_quantity,
                               l.restocked_quantity, l.write_off_reason
                        FROM sales_return_line l
                        JOIN product p ON p.business_id = l.business_id AND p.id = l.product_id
                        WHERE l.business_id = :businessId AND l.return_id IN (:returnIds)
                        ORDER BY l.return_id, l.line_no
                        """)
                .param("businessId", businessId)
                .param("returnIds", returnIds)
                .query(ReturnRepository::mapLine)
                .list().stream()
                .collect(Collectors.groupingBy(ReturnLineRow::returnId, Collectors.toList()));
    }

    void inspectLine(UUID lineId, BigDecimal restockedQuantity, WriteOffReason reason) {
        jdbc.sql("""
                        UPDATE sales_return_line SET restocked_quantity = :restocked, write_off_reason = :reason
                        WHERE id = :id
                        """)
                .param("id", lineId)
                .param("restocked", restockedQuantity)
                .param("reason", reason == null ? null : reason.name())
                .update();
    }

    void markInspected(UUID id, CreditNoteDecision decision, String note, UUID membershipId, Instant now) {
        jdbc.sql("""
                        UPDATE sales_return
                        SET status = 'INSPECTED', credit_note_decision = :decision, inspection_note = :note,
                            inspected_by_membership_id = :membershipId, inspected_at = :now, updated_at = :now,
                            version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("decision", decision.name())
                .param("note", note)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** The next return number of the business, counting from 1. */
    long nextNumber(UUID businessId) {
        return jdbc.sql("""
                        INSERT INTO sales_return_number (business_id, last_number) VALUES (:businessId, 1)
                        ON CONFLICT (business_id) DO UPDATE SET last_number = sales_return_number.last_number + 1
                        RETURNING last_number
                        """)
                .param("businessId", businessId)
                .query(Long.class)
                .single();
    }

    private static ReturnRow mapReturn(ResultSet rs, int rowNum) throws SQLException {
        return new ReturnRow(
                rs.getObject("id", UUID.class),
                rs.getString("number"),
                ReturnStatus.valueOf(rs.getString("status")),
                rs.getObject("dispatch_id", UUID.class),
                rs.getString("dispatch_number"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getObject("godown_id", UUID.class),
                rs.getString("godown_name"),
                rs.getString("note"),
                CreditNoteDecision.valueOf(rs.getString("credit_note_decision")),
                rs.getObject("received_by_membership_id", UUID.class),
                instant(rs, "received_at"),
                rs.getString("inspection_note"),
                rs.getObject("inspected_by_membership_id", UUID.class),
                instant(rs, "inspected_at"),
                instant(rs, "updated_at"),
                rs.getLong("version"));
    }

    private static ReturnLineRow mapLine(ResultSet rs, int rowNum) throws SQLException {
        String reason = rs.getString("write_off_reason");
        return new ReturnLineRow(
                rs.getObject("id", UUID.class),
                rs.getObject("return_id", UUID.class),
                rs.getInt("line_no"),
                rs.getObject("dispatch_line_id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getString("sku"),
                rs.getString("product_name"),
                rs.getString("base_unit"),
                rs.getBigDecimal("quantity"),
                rs.getString("unit"),
                rs.getBigDecimal("unit_factor"),
                rs.getBigDecimal("base_quantity"),
                rs.getBigDecimal("restocked_quantity"),
                reason == null ? null : WriteOffReason.valueOf(reason));
    }

    /** The business a {@code sales_return} id belongs to, if the id is taken. */
    Optional<UUID> businessOf(UUID id) {
        return jdbc.sql("SELECT business_id FROM sales_return WHERE id = :id")
                .param("id", id)
                .query(UUID.class)
                .optional();
    }
}
