package org.myorg.dispatchpay.report;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Counts and sums behind the dashboards. Godown-held facts (orders, dispatches, returns, stock) take
 * the caller's godown scope; a date window is inclusive at both ends and an instant falls on its date
 * in the business's time zone {@code :tz}. Money is in paise.
 */
@Repository
class DashboardRepository {

    /** A line of an order, priced as {@code OrderService} prices it: on the quantity not cancelled. */
    record OrderLineRow(UUID orderId, Long unitPrice, Long productPrice, BigDecimal baseQuantity,
            BigDecimal cancelledQuantity, BigDecimal unitFactor, BigDecimal discountPercent, BigDecimal taxRate) {
    }

    record OrderCharges(UUID orderId, long charges) {
    }

    record DailyAmount(LocalDate date, long amount) {
    }

    record StockCounts(int godowns, int inStock, int outOfStock) {
    }

    private final JdbcClient jdbc;

    DashboardRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static String scoped(String alias) {
        return " AND (:allGodowns OR " + alias + ".godown_id IN (SELECT godown_id FROM membership_godown"
                + " WHERE business_id = :businessId AND membership_id = :membershipId))";
    }

    int ordersWithStatus(UUID businessId, boolean allGodowns, UUID membershipId, String status) {
        return jdbc.sql("SELECT count(*) FROM sales_order o WHERE o.business_id = :businessId AND o.status = :status"
                        + scoped("o"))
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("status", status)
                .query(Integer.class)
                .single();
    }

    int dispatchesWithStatus(UUID businessId, boolean allGodowns, UUID membershipId, String status) {
        return jdbc.sql("SELECT count(*) FROM dispatch d WHERE d.business_id = :businessId AND d.status = :status"
                        + scoped("d"))
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("status", status)
                .query(Integer.class)
                .single();
    }

    int returnsWithStatus(UUID businessId, boolean allGodowns, UUID membershipId, String status) {
        return jdbc.sql("SELECT count(*) FROM sales_return r WHERE r.business_id = :businessId AND r.status = :status"
                        + scoped("r"))
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("status", status)
                .query(Integer.class)
                .single();
    }

    int pricePendingInvoices(UUID businessId) {
        return jdbc.sql("SELECT count(*) FROM invoice WHERE business_id = :businessId AND status = 'PRICE_PENDING'")
                .param("businessId", businessId)
                .query(Integer.class)
                .single();
    }

    /** Godowns in scope; ACTIVE products in stock (quantity summed over those godowns above zero) or not. */
    StockCounts stock(UUID businessId, boolean allGodowns, UUID membershipId) {
        int godowns = jdbc.sql("""
                        SELECT count(*) FROM godown g
                        WHERE g.business_id = :businessId
                          AND (:allGodowns OR g.id IN (SELECT godown_id FROM membership_godown
                                                       WHERE business_id = :businessId
                                                         AND membership_id = :membershipId))
                        """)
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .query(Integer.class)
                .single();
        return jdbc.sql("""
                        SELECT count(*) FILTER (WHERE COALESCE(b.quantity, 0) > 0) AS in_stock,
                               count(*) FILTER (WHERE COALESCE(b.quantity, 0) <= 0) AS out_of_stock
                        FROM product p
                        LEFT JOIN (SELECT s.product_id, sum(s.quantity) AS quantity FROM stock_balance s
                                   WHERE s.business_id = :businessId %s
                                   GROUP BY s.product_id) b ON b.product_id = p.id
                        WHERE p.business_id = :businessId AND p.status = 'ACTIVE'
                        """.formatted(scoped("s")))
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .query((rs, rowNum) -> new StockCounts(godowns, rs.getInt("in_stock"), rs.getInt("out_of_stock")))
                .single();
    }

    /** Lines of orders confirmed in the window and not cancelled as a whole. */
    List<OrderLineRow> confirmedOrderLines(UUID businessId, boolean allGodowns, UUID membershipId, String tz,
            LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        SELECT o.id AS order_id, l.unit_price, p.price AS product_price, l.base_quantity,
                               l.cancelled_quantity, l.unit_factor, l.discount_percent, l.tax_rate
                        FROM sales_order o
                        JOIN sales_order_line l ON l.order_id = o.id
                        JOIN product p ON p.business_id = l.business_id AND p.id = l.product_id
                        WHERE o.business_id = :businessId AND o.status <> 'CANCELLED' AND o.confirmed_at IS NOT NULL
                          AND (o.confirmed_at AT TIME ZONE :tz)::date BETWEEN :from AND :to
                        """ + scoped("o"))
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("tz", tz)
                .param("from", from)
                .param("to", to)
                .query((rs, rowNum) -> new OrderLineRow(rs.getObject("order_id", UUID.class),
                        rs.getObject("unit_price", Long.class), rs.getObject("product_price", Long.class),
                        rs.getBigDecimal("base_quantity"), rs.getBigDecimal("cancelled_quantity"),
                        rs.getBigDecimal("unit_factor"), rs.getBigDecimal("discount_percent"),
                        rs.getBigDecimal("tax_rate")))
                .list();
    }

    /** Orders confirmed in the window and not cancelled as a whole, with their extra charges. */
    List<OrderCharges> confirmedOrders(UUID businessId, boolean allGodowns, UUID membershipId, String tz,
            LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        SELECT o.id, COALESCE((SELECT sum(c.amount) FROM sales_order_charge c
                                               WHERE c.order_id = o.id), 0) AS charges
                        FROM sales_order o
                        WHERE o.business_id = :businessId AND o.status <> 'CANCELLED' AND o.confirmed_at IS NOT NULL
                          AND (o.confirmed_at AT TIME ZONE :tz)::date BETWEEN :from AND :to
                        """ + scoped("o"))
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("tz", tz)
                .param("from", from)
                .param("to", to)
                .query((rs, rowNum) -> new OrderCharges(rs.getObject("id", UUID.class), rs.getLong("charges")))
                .list();
    }

    /** Dispatches confirmed (and not fully reversed) with a dispatch date in the window. */
    int dispatched(UUID businessId, boolean allGodowns, UUID membershipId, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        SELECT count(*) FROM dispatch d
                        WHERE d.business_id = :businessId AND d.status = 'CONFIRMED'
                          AND d.dispatch_date BETWEEN :from AND :to
                        """ + scoped("d"))
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("from", from)
                .param("to", to)
                .query(Integer.class)
                .single();
    }

    /** Returns received in the window. */
    int returns(UUID businessId, boolean allGodowns, UUID membershipId, String tz, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        SELECT count(*) FROM sales_return r
                        WHERE r.business_id = :businessId
                          AND (r.received_at AT TIME ZONE :tz)::date BETWEEN :from AND :to
                        """ + scoped("r"))
                .param("businessId", businessId)
                .param("allGodowns", allGodowns)
                .param("membershipId", membershipId)
                .param("tz", tz)
                .param("from", from)
                .param("to", to)
                .query(Integer.class)
                .single();
    }

    /** Receipts (cash, cheque, bank) received in the window and not reversed, summed per day received. */
    List<DailyAmount> receivedByDay(UUID businessId, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        SELECT received_on, sum(amount) AS amount FROM payment
                        WHERE business_id = :businessId AND status = 'SETTLED'
                          AND received_on BETWEEN :from AND :to
                        GROUP BY received_on
                        """)
                .param("businessId", businessId)
                .param("from", from)
                .param("to", to)
                .query((rs, rowNum) -> new DailyAmount(rs.getObject("received_on", LocalDate.class),
                        rs.getLong("amount")))
                .list();
    }
}
