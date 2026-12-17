package org.myorg.dispatchpay.dispatch;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.myorg.dispatchpay.dispatch.DispatchDrafts.DispatchDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Dispatches of one business with their lines and reversals, and the business's dispatch settings. */
@Repository
class DispatchRepository {

    record DispatchRow(
            UUID id,
            String number,
            DispatchStatus status,
            UUID orderId,
            String orderNumber,
            UUID customerId,
            String customerName,
            UUID godownId,
            String godownName,
            DispatchDetails details,
            DispatchCancelReason cancelReason,
            String cancelNote,
            UUID cancelledByMembershipId,
            Instant cancelledAt,
            UUID createdByMembershipId,
            UUID updatedByMembershipId,
            UUID confirmedByMembershipId,
            Instant createdAt,
            Instant updatedAt,
            Instant confirmedAt,
            long version) {
    }

    /** Quantities in the base unit except {@code quantity} (in {@code unit}). */
    record LineRow(
            UUID id,
            UUID dispatchId,
            int lineNo,
            UUID productId,
            String sku,
            String productName,
            String baseUnit,
            UUID orderLineId,
            BigDecimal quantity,
            String unit,
            BigDecimal unitFactor,
            BigDecimal baseQuantity,
            BigDecimal reversedQuantity,
            BigDecimal returnedQuantity) {

        /** What can still be reversed or returned. */
        BigDecimal outstanding() {
            return baseQuantity.subtract(reversedQuantity).subtract(returnedQuantity);
        }
    }

    record ReversalRow(UUID id, ReversalReason reason, String note, UUID reversedByMembershipId, Instant reversedAt) {
    }

    record ReversalLineRow(UUID reversalId, UUID dispatchLineId, BigDecimal quantity, String unit,
            BigDecimal baseQuantity) {
    }

    record ReturnRef(UUID id, String number, ReturnStatus status, Instant receivedAt) {
    }

    /** @param reversalWindowDays {@code null}: reversals have no time limit */
    record Settings(String timezone, Integer reversalWindowDays) {
    }

    /** Filters of {@link #search}; {@code null} fields do not filter. Dates are inclusive. */
    record DispatchFilter(Set<DispatchStatus> statuses, UUID customerId, UUID godownId, UUID orderId,
            LocalDate dateFrom, LocalDate dateTo, String numberPrefix) {
    }

    /** Where a page of {@link #search} ends: newest first by creation, then id. */
    record DispatchPosition(Instant createdAt, UUID id) {
    }

    private static final String SELECT = """
            SELECT d.id, d.number, d.status, d.order_id, o.number AS order_number, d.customer_id,
                   c.name AS customer_name, d.godown_id, g.name AS godown_name, d.note, d.dispatch_date,
                   d.vehicle_number, d.driver_name, d.driver_phone, d.transport_reference, d.cancel_reason,
                   d.cancel_note, d.cancelled_by_membership_id, d.cancelled_at, d.created_by_membership_id,
                   d.updated_by_membership_id, d.confirmed_by_membership_id, d.created_at, d.updated_at,
                   d.confirmed_at, d.version
            FROM dispatch d
            JOIN customer c ON c.business_id = d.business_id AND c.id = d.customer_id
            JOIN godown g ON g.business_id = d.business_id AND g.id = d.godown_id
            LEFT JOIN sales_order o ON o.business_id = d.business_id AND o.id = d.order_id
            """;

    private final JdbcClient jdbc;

    DispatchRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- dispatches -------------------------------------------------------------------------------

    void insertDraft(UUID id, UUID businessId, UUID customerId, UUID godownId, UUID orderId, DispatchDetails details,
            UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO dispatch (id, business_id, status, customer_id, godown_id, order_id, note,
                                              dispatch_date, vehicle_number, driver_name, driver_phone,
                                              transport_reference, created_by_membership_id,
                                              updated_by_membership_id, created_at, updated_at)
                        VALUES (:id, :businessId, 'DRAFT', :customerId, :godownId, :orderId, :note, :dispatchDate,
                                :vehicleNumber, :driverName, :driverPhone, :transportReference, :membershipId,
                                :membershipId, :now, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("customerId", customerId)
                .param("godownId", godownId)
                .param("orderId", orderId)
                .param("note", details.note())
                .param("dispatchDate", details.dispatchDate())
                .param("vehicleNumber", details.vehicleNumber())
                .param("driverName", details.driverName())
                .param("driverPhone", details.driverPhone())
                .param("transportReference", details.transportReference())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<DispatchRow> find(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " WHERE d.business_id = :businessId AND d.id = :id")
                .param("businessId", businessId)
                .param("id", id)
                .query(DispatchRepository::mapDispatch)
                .optional();
    }

    /** The dispatch, locked until the transaction ends. */
    Optional<DispatchRow> lock(UUID businessId, UUID id) {
        return jdbc.sql(SELECT + " WHERE d.business_id = :businessId AND d.id = :id FOR UPDATE OF d")
                .param("businessId", businessId)
                .param("id", id)
                .query(DispatchRepository::mapDispatch)
                .optional();
    }

    /** A page of dispatches, newest first, after {@code after} when given; at most {@code limit} rows. */
    List<DispatchRow> search(UUID businessId, boolean allGodowns, UUID membershipId, DispatchFilter filter,
            DispatchPosition after, int limit) {
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE d.business_id = :businessId")
                .append(" AND (:allGodowns OR d.godown_id IN (SELECT godown_id FROM membership_godown")
                .append(" WHERE business_id = :businessId AND membership_id = :membershipId))");
        boolean statuses = filter.statuses() != null && !filter.statuses().isEmpty();
        if (statuses) {
            sql.append(" AND d.status IN (:statuses)");
        }
        if (filter.customerId() != null) {
            sql.append(" AND d.customer_id = :customerId");
        }
        if (filter.godownId() != null) {
            sql.append(" AND d.godown_id = :godownId");
        }
        if (filter.orderId() != null) {
            sql.append(" AND d.order_id = :orderId");
        }
        if (filter.dateFrom() != null) {
            sql.append(" AND d.dispatch_date >= :dateFrom");
        }
        if (filter.dateTo() != null) {
            sql.append(" AND d.dispatch_date <= :dateTo");
        }
        if (filter.numberPrefix() != null) {
            sql.append(" AND lower(d.number) LIKE :numberPrefix ESCAPE '\\'");
        }
        if (after != null) {
            sql.append(" AND (d.created_at, d.id) < (:afterCreatedAt, :afterId)");
        }
        sql.append(" ORDER BY d.created_at DESC, d.id DESC LIMIT :limit");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString())
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("limit", limit);
        if (statuses) {
            spec = spec.param("statuses", filter.statuses().stream().map(Enum::name).toList());
        }
        if (filter.customerId() != null) {
            spec = spec.param("customerId", filter.customerId());
        }
        if (filter.godownId() != null) {
            spec = spec.param("godownId", filter.godownId());
        }
        if (filter.orderId() != null) {
            spec = spec.param("orderId", filter.orderId());
        }
        if (filter.dateFrom() != null) {
            spec = spec.param("dateFrom", filter.dateFrom());
        }
        if (filter.dateTo() != null) {
            spec = spec.param("dateTo", filter.dateTo());
        }
        if (filter.numberPrefix() != null) {
            spec = spec.param("numberPrefix", filter.numberPrefix().toLowerCase(Locale.ROOT)
                    .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (after != null) {
            spec = spec.param("afterCreatedAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query(DispatchRepository::mapDispatch).list();
    }

    /** Replaces the header of a draft. */
    void updateDraft(UUID id, UUID customerId, UUID godownId, DispatchDetails details, UUID membershipId,
            Instant now) {
        jdbc.sql("""
                        UPDATE dispatch
                        SET customer_id = :customerId, godown_id = :godownId, note = :note,
                            dispatch_date = :dispatchDate, vehicle_number = :vehicleNumber,
                            driver_name = :driverName, driver_phone = :driverPhone,
                            transport_reference = :transportReference, updated_by_membership_id = :membershipId,
                            updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("customerId", customerId)
                .param("godownId", godownId)
                .param("note", details.note())
                .param("dispatchDate", details.dispatchDate())
                .param("vehicleNumber", details.vehicleNumber())
                .param("driverName", details.driverName())
                .param("driverPhone", details.driverPhone())
                .param("transportReference", details.transportReference())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void markConfirmed(UUID id, String number, LocalDate dispatchDate, UUID membershipId, Instant now) {
        jdbc.sql("""
                        UPDATE dispatch
                        SET status = 'CONFIRMED', number = :number, dispatch_date = :dispatchDate,
                            confirmed_by_membership_id = :membershipId, confirmed_at = :now,
                            updated_by_membership_id = :membershipId, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("number", number)
                .param("dispatchDate", dispatchDate)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void markCancelled(UUID id, DispatchCancelReason reason, String note, UUID membershipId, Instant now) {
        jdbc.sql("""
                        UPDATE dispatch
                        SET status = 'CANCELLED', cancel_reason = :reason, cancel_note = :note,
                            cancelled_by_membership_id = :membershipId, cancelled_at = :now,
                            updated_by_membership_id = :membershipId, updated_at = :now, version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("reason", reason.name())
                .param("note", note)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** Records a change to a confirmed dispatch (a reversal or a return), with its status after it. */
    void touch(UUID id, DispatchStatus status, UUID membershipId, Instant now) {
        jdbc.sql("""
                        UPDATE dispatch
                        SET status = :status, updated_by_membership_id = :membershipId, updated_at = :now,
                            version = version + 1
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("status", status.name())
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    /** The next dispatch number of the business, counting from 1. */
    long nextNumber(UUID businessId) {
        return jdbc.sql("""
                        INSERT INTO dispatch_number (business_id, last_number) VALUES (:businessId, 1)
                        ON CONFLICT (business_id) DO UPDATE SET last_number = dispatch_number.last_number + 1
                        RETURNING last_number
                        """)
                .param("businessId", businessId)
                .query(Long.class)
                .single();
    }

    // --- lines ------------------------------------------------------------------------------------

    void insertLine(UUID id, UUID businessId, UUID dispatchId, int lineNo, UUID productId, UUID orderLineId,
            BigDecimal quantity, String unit, BigDecimal unitFactor, BigDecimal baseQuantity) {
        jdbc.sql("""
                        INSERT INTO dispatch_line (id, business_id, dispatch_id, line_no, product_id, order_line_id,
                                                   quantity, unit, unit_factor, base_quantity)
                        VALUES (:id, :businessId, :dispatchId, :lineNo, :productId, :orderLineId, :quantity, :unit,
                                :unitFactor, :baseQuantity)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("dispatchId", dispatchId)
                .param("lineNo", lineNo)
                .param("productId", productId)
                .param("orderLineId", orderLineId)
                .param("quantity", quantity)
                .param("unit", unit)
                .param("unitFactor", unitFactor)
                .param("baseQuantity", baseQuantity)
                .update();
    }

    void deleteLines(UUID dispatchId) {
        jdbc.sql("DELETE FROM dispatch_line WHERE dispatch_id = :dispatchId")
                .param("dispatchId", dispatchId)
                .update();
    }

    /** Lines of the dispatches in line order, by dispatch. */
    Map<UUID, List<LineRow>> findLines(UUID businessId, Collection<UUID> dispatchIds) {
        if (dispatchIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql("""
                        SELECT l.id, l.dispatch_id, l.line_no, l.product_id, p.sku, p.name AS product_name,
                               p.base_unit, l.order_line_id, l.quantity, l.unit, l.unit_factor, l.base_quantity,
                               l.reversed_quantity, l.returned_quantity
                        FROM dispatch_line l
                        JOIN product p ON p.business_id = l.business_id AND p.id = l.product_id
                        WHERE l.business_id = :businessId AND l.dispatch_id IN (:dispatchIds)
                        ORDER BY l.dispatch_id, l.line_no
                        """)
                .param("businessId", businessId)
                .param("dispatchIds", dispatchIds)
                .query(DispatchRepository::mapLine)
                .list().stream()
                .collect(Collectors.groupingBy(LineRow::dispatchId, Collectors.toList()));
    }

    void addReversed(UUID lineId, BigDecimal baseQuantity) {
        jdbc.sql("UPDATE dispatch_line SET reversed_quantity = reversed_quantity + :quantity WHERE id = :id")
                .param("id", lineId)
                .param("quantity", baseQuantity)
                .update();
    }

    void addReturned(UUID lineId, BigDecimal baseQuantity) {
        jdbc.sql("UPDATE dispatch_line SET returned_quantity = returned_quantity + :quantity WHERE id = :id")
                .param("id", lineId)
                .param("quantity", baseQuantity)
                .update();
    }

    // --- reversals --------------------------------------------------------------------------------

    void insertReversal(UUID id, UUID businessId, UUID dispatchId, ReversalReason reason, String note,
            UUID membershipId, Instant now) {
        jdbc.sql("""
                        INSERT INTO dispatch_reversal (id, business_id, dispatch_id, reason, note,
                                                       reversed_by_membership_id, reversed_at)
                        VALUES (:id, :businessId, :dispatchId, :reason, :note, :membershipId, :now)
                        """)
                .param("id", id)
                .param("businessId", businessId)
                .param("dispatchId", dispatchId)
                .param("reason", reason.name())
                .param("note", note)
                .param("membershipId", membershipId)
                .param("now", Timestamp.from(now))
                .update();
    }

    void insertReversalLine(UUID reversalId, UUID businessId, UUID dispatchLineId, BigDecimal quantity, String unit,
            BigDecimal baseQuantity) {
        jdbc.sql("""
                        INSERT INTO dispatch_reversal_line (reversal_id, business_id, dispatch_line_id, quantity, unit,
                                                            base_quantity)
                        VALUES (:reversalId, :businessId, :dispatchLineId, :quantity, :unit, :baseQuantity)
                        """)
                .param("reversalId", reversalId)
                .param("businessId", businessId)
                .param("dispatchLineId", dispatchLineId)
                .param("quantity", quantity)
                .param("unit", unit)
                .param("baseQuantity", baseQuantity)
                .update();
    }

    /** Reversals of the dispatch, oldest first. */
    List<ReversalRow> findReversals(UUID businessId, UUID dispatchId) {
        return jdbc.sql("""
                        SELECT id, reason, note, reversed_by_membership_id, reversed_at FROM dispatch_reversal
                        WHERE business_id = :businessId AND dispatch_id = :dispatchId
                        ORDER BY reversed_at, id
                        """)
                .param("businessId", businessId)
                .param("dispatchId", dispatchId)
                .query((rs, rowNum) -> new ReversalRow(rs.getObject("id", UUID.class),
                        ReversalReason.valueOf(rs.getString("reason")), rs.getString("note"),
                        rs.getObject("reversed_by_membership_id", UUID.class), instant(rs, "reversed_at")))
                .list();
    }

    List<ReversalLineRow> findReversalLines(UUID businessId, UUID dispatchId) {
        return jdbc.sql("""
                        SELECT rl.reversal_id, rl.dispatch_line_id, rl.quantity, rl.unit, rl.base_quantity
                        FROM dispatch_reversal_line rl
                        JOIN dispatch_reversal r ON r.business_id = rl.business_id AND r.id = rl.reversal_id
                        JOIN dispatch_line l ON l.business_id = rl.business_id AND l.id = rl.dispatch_line_id
                        WHERE r.business_id = :businessId AND r.dispatch_id = :dispatchId
                        ORDER BY l.line_no
                        """)
                .param("businessId", businessId)
                .param("dispatchId", dispatchId)
                .query((rs, rowNum) -> new ReversalLineRow(rs.getObject("reversal_id", UUID.class),
                        rs.getObject("dispatch_line_id", UUID.class), rs.getBigDecimal("quantity"),
                        rs.getString("unit"), rs.getBigDecimal("base_quantity")))
                .list();
    }

    /** Returns recorded against the dispatch, oldest first. */
    List<ReturnRef> findReturns(UUID businessId, UUID dispatchId) {
        return jdbc.sql("""
                        SELECT id, number, status, received_at FROM sales_return
                        WHERE business_id = :businessId AND dispatch_id = :dispatchId
                        ORDER BY received_at, id
                        """)
                .param("businessId", businessId)
                .param("dispatchId", dispatchId)
                .query((rs, rowNum) -> new ReturnRef(rs.getObject("id", UUID.class), rs.getString("number"),
                        ReturnStatus.valueOf(rs.getString("status")), instant(rs, "received_at")))
                .list();
    }

    // --- settings ---------------------------------------------------------------------------------

    Settings settings(UUID businessId) {
        return jdbc.sql("SELECT timezone, dispatch_reversal_window_days FROM business WHERE id = :businessId")
                .param("businessId", businessId)
                .query((rs, rowNum) -> {
                    int days = rs.getInt("dispatch_reversal_window_days");
                    Integer window = rs.wasNull() ? null : days;
                    return new Settings(rs.getString("timezone"), window);
                })
                .single();
    }

    void updateReversalWindow(UUID businessId, Integer days, Instant now) {
        jdbc.sql("""
                        UPDATE business SET dispatch_reversal_window_days = :days, updated_at = :now,
                                            version = version + 1
                        WHERE id = :businessId
                        """)
                .param("businessId", businessId)
                .param("days", days)
                .param("now", Timestamp.from(now))
                .update();
    }

    // --- mapping ----------------------------------------------------------------------------------

    private static DispatchRow mapDispatch(ResultSet rs, int rowNum) throws SQLException {
        String cancelReason = rs.getString("cancel_reason");
        return new DispatchRow(
                rs.getObject("id", UUID.class),
                rs.getString("number"),
                DispatchStatus.valueOf(rs.getString("status")),
                rs.getObject("order_id", UUID.class),
                rs.getString("order_number"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("customer_name"),
                rs.getObject("godown_id", UUID.class),
                rs.getString("godown_name"),
                new DispatchDetails(rs.getString("note"), rs.getObject("dispatch_date", LocalDate.class),
                        rs.getString("vehicle_number"), rs.getString("driver_name"), rs.getString("driver_phone"),
                        rs.getString("transport_reference")),
                cancelReason == null ? null : DispatchCancelReason.valueOf(cancelReason),
                rs.getString("cancel_note"),
                rs.getObject("cancelled_by_membership_id", UUID.class),
                instant(rs, "cancelled_at"),
                rs.getObject("created_by_membership_id", UUID.class),
                rs.getObject("updated_by_membership_id", UUID.class),
                rs.getObject("confirmed_by_membership_id", UUID.class),
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                instant(rs, "confirmed_at"),
                rs.getLong("version"));
    }

    private static LineRow mapLine(ResultSet rs, int rowNum) throws SQLException {
        return new LineRow(
                rs.getObject("id", UUID.class),
                rs.getObject("dispatch_id", UUID.class),
                rs.getInt("line_no"),
                rs.getObject("product_id", UUID.class),
                rs.getString("sku"),
                rs.getString("product_name"),
                rs.getString("base_unit"),
                rs.getObject("order_line_id", UUID.class),
                rs.getBigDecimal("quantity"),
                rs.getString("unit"),
                rs.getBigDecimal("unit_factor"),
                rs.getBigDecimal("base_quantity"),
                rs.getBigDecimal("reversed_quantity"),
                rs.getBigDecimal("returned_quantity"));
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /** The business a {@code dispatch} id belongs to, if the id is taken. */
    Optional<UUID> businessOf(UUID id) {
        return jdbc.sql("SELECT business_id FROM dispatch WHERE id = :id")
                .param("id", id)
                .query(UUID.class)
                .optional();
    }
}
