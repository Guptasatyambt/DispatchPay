package org.myorg.dispatchpay.report;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.order.OrderMoney;
import org.myorg.dispatchpay.report.DashboardRepository.DailyAmount;
import org.myorg.dispatchpay.report.DashboardRepository.OrderCharges;
import org.myorg.dispatchpay.report.DashboardRepository.OrderLineRow;
import org.myorg.dispatchpay.report.DashboardRepository.StockCounts;
import org.myorg.dispatchpay.report.ReportRepository.OpenInvoiceRow;
import org.myorg.dispatchpay.report.ReportRepository.UnappliedPaymentRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dashboards for the app's home, sales and payments screens over the last {@code days} days, today
 * included, in the business's time zone; {@code previous} figures cover the same number of days just
 * before. Each figure needs its own module's read permission and is {@code null} without it; orders,
 * dispatches, returns and stock take the caller's godown scope, money is business-wide. Money is in
 * rupees with two decimals.
 */
@Service
public class DashboardService {

    public static final int DAYS_MAX = 365;

    @Schema(name = "DashboardQueues")
    public record Queues(Integer ordersToConfirm, Integer invoicesDue, Integer pricePending, Integer overdueInvoices,
            Integer dispatchesPending, Integer returnsToInspect) {
    }

    @Schema(name = "DashboardInventory")
    public record Inventory(int godowns, int inStock, int outOfStock) {
    }

    @Schema(name = "DashboardCustomerPayments")
    public record CustomerPayments(BigDecimal totalOutstanding, BigDecimal notDue, BigDecimal receivedInPeriod) {
    }

    @Schema(name = "DashboardHome")
    public record Home(LocalDate asOf, LocalDate from, int days, Queues queues, Inventory inventory,
            CustomerPayments customerPayments) {
    }

    @Schema(name = "DashboardOrders")
    public record Orders(int current, int previous, BigDecimal value, BigDecimal previousValue) {
    }

    @Schema(name = "DashboardCount")
    public record Count(int current, int previous) {
    }

    @Schema(name = "DashboardSales")
    public record Sales(LocalDate asOf, LocalDate from, int days, Orders orders, Count dispatched, Count returns) {
    }

    @Schema(name = "DashboardDailyAmount")
    public record Daily(LocalDate date, BigDecimal amount) {
    }

    @Schema(name = "DashboardReceived")
    public record Received(BigDecimal current, BigDecimal previous, List<Daily> daily) {
    }

    @Schema(name = "DashboardOutstanding")
    public record Outstanding(BigDecimal total, BigDecimal overdue, int overdueInvoices) {
    }

    @Schema(name = "DashboardMostOverdue")
    public record MostOverdue(UUID customerId, String customerName, BigDecimal amount) {
    }

    @Schema(name = "DashboardPayments")
    public record Payments(LocalDate asOf, LocalDate from, int days, Received received, Outstanding outstanding,
            BigDecimal unappliedTotal, MostOverdue mostOverdue) {
    }

    /** The window ending today and the one just before it. */
    private record Window(String tz, LocalDate from, LocalDate to, LocalDate previousFrom, LocalDate previousTo) {
    }

    private final DashboardRepository repository;
    private final ReportRepository reports;
    private final Clock clock;

    public DashboardService(DashboardRepository repository, ReportRepository reports, Clock clock) {
        this.repository = repository;
        this.reports = reports;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Home home(BusinessAccess access, int days) {
        Window window = window(access.businessId(), days);
        UUID businessId = access.businessId();
        boolean all = access.godownScope().all();
        UUID membershipId = access.membershipId();
        boolean invoices = access.has(Permission.INVOICE_READ);
        boolean dispatches = access.has(Permission.DISPATCH_READ);
        List<OpenInvoiceRow> open = invoices ? reports.openInvoices(businessId, window.to()) : List.of();
        long overdueCount = open.stream().filter(row -> row.dueDate().isBefore(window.to())).count();
        Queues queues = new Queues(
                access.has(Permission.ORDER_READ)
                        ? repository.ordersWithStatus(businessId, all, membershipId, "DRAFT") : null,
                invoices ? open.size() : null,
                invoices ? repository.pricePendingInvoices(businessId) : null,
                invoices ? (int) overdueCount : null,
                dispatches ? repository.dispatchesWithStatus(businessId, all, membershipId, "DRAFT") : null,
                dispatches ? repository.returnsWithStatus(businessId, all, membershipId, "RECEIVED") : null);
        Inventory inventory = null;
        if (access.has(Permission.STOCK_READ)) {
            StockCounts stock = repository.stock(businessId, all, membershipId);
            inventory = new Inventory(stock.godowns(), stock.inStock(), stock.outOfStock());
        }
        long total = open.stream().mapToLong(OpenInvoiceRow::outstanding).sum();
        long notDue = open.stream().filter(row -> !row.dueDate().isBefore(window.to()))
                .mapToLong(OpenInvoiceRow::outstanding).sum();
        Long received = access.has(Permission.PAYMENT_READ)
                ? received(repository.receivedByDay(businessId, window.from(), window.to())) : null;
        CustomerPayments payments = new CustomerPayments(invoices ? rupees(total) : null,
                invoices ? rupees(notDue) : null, received == null ? null : rupees(received));
        return new Home(window.to(), window.from(), days, queues, inventory, payments);
    }

    @Transactional(readOnly = true)
    public Sales sales(BusinessAccess access, int days) {
        Window window = window(access.businessId(), days);
        UUID businessId = access.businessId();
        boolean all = access.godownScope().all();
        UUID membershipId = access.membershipId();
        Orders orders = null;
        if (access.has(Permission.ORDER_READ)) {
            OrderTotals current = orderTotals(access, window.tz(), window.from(), window.to());
            OrderTotals previous = orderTotals(access, window.tz(), window.previousFrom(), window.previousTo());
            orders = new Orders(current.count(), previous.count(), rupees(current.value()), rupees(previous.value()));
        }
        Count dispatched = null;
        Count returns = null;
        if (access.has(Permission.DISPATCH_READ)) {
            dispatched = new Count(repository.dispatched(businessId, all, membershipId, window.from(), window.to()),
                    repository.dispatched(businessId, all, membershipId, window.previousFrom(), window.previousTo()));
            returns = new Count(
                    repository.returns(businessId, all, membershipId, window.tz(), window.from(), window.to()),
                    repository.returns(businessId, all, membershipId, window.tz(), window.previousFrom(),
                            window.previousTo()));
        }
        return new Sales(window.to(), window.from(), days, orders, dispatched, returns);
    }

    @Transactional(readOnly = true)
    public Payments payments(BusinessAccess access, int days) {
        Window window = window(access.businessId(), days);
        UUID businessId = access.businessId();
        Received received = null;
        BigDecimal unapplied = null;
        if (access.has(Permission.PAYMENT_READ)) {
            List<DailyAmount> currentDays = repository.receivedByDay(businessId, window.from(), window.to());
            Map<LocalDate, Long> byDate = new HashMap<>();
            currentDays.forEach(day -> byDate.put(day.date(), day.amount()));
            List<Daily> daily = new ArrayList<>();
            for (LocalDate date = window.from(); !date.isAfter(window.to()); date = date.plusDays(1)) {
                daily.add(new Daily(date, rupees(byDate.getOrDefault(date, 0L))));
            }
            long previous = received(repository.receivedByDay(businessId, window.previousFrom(), window.previousTo()));
            received = new Received(rupees(received(currentDays)), rupees(previous), daily);
            unapplied = rupees(reports.unappliedPayments(businessId, window.to()).stream()
                    .mapToLong(UnappliedPaymentRow::unapplied).sum());
        }
        Outstanding outstanding = null;
        MostOverdue mostOverdue = null;
        if (access.has(Permission.INVOICE_READ)) {
            long total = 0;
            long overdue = 0;
            int overdueCount = 0;
            Map<UUID, Long> overdueByCustomer = new LinkedHashMap<>();
            Map<UUID, String> names = new HashMap<>();
            for (OpenInvoiceRow row : reports.openInvoices(businessId, window.to())) {
                total += row.outstanding();
                if (row.dueDate().isBefore(window.to())) {
                    overdue += row.outstanding();
                    overdueCount++;
                    overdueByCustomer.merge(row.customerId(), row.outstanding(), Long::sum);
                    names.put(row.customerId(), row.customerName());
                }
            }
            outstanding = new Outstanding(rupees(total), rupees(overdue), overdueCount);
            // Rows come by customer name and max keeps the first of equal amounts.
            mostOverdue = overdueByCustomer.entrySet().stream()
                    .max(Comparator.comparingLong(Map.Entry<UUID, Long>::getValue))
                    .map(entry -> new MostOverdue(entry.getKey(), names.get(entry.getKey()), rupees(entry.getValue())))
                    .orElse(null);
        }
        return new Payments(window.to(), window.from(), days, received, outstanding, unapplied, mostOverdue);
    }

    private record OrderTotals(int count, long value) {
    }

    /** Orders confirmed in the window, valued after discount, tax and charges, without cancelled quantities. */
    private OrderTotals orderTotals(BusinessAccess access, String tz, LocalDate from, LocalDate to) {
        boolean all = access.godownScope().all();
        List<OrderCharges> orders = repository.confirmedOrders(access.businessId(), all, access.membershipId(), tz,
                from, to);
        long value = orders.stream().mapToLong(OrderCharges::charges).sum();
        for (OrderLineRow line : repository.confirmedOrderLines(access.businessId(), all, access.membershipId(), tz,
                from, to)) {
            Long price = line.unitPrice() != null ? line.unitPrice()
                    : line.productPrice() != null ? OrderMoney.unitPrice(line.productPrice(), line.unitFactor()) : null;
            if (price != null) {
                value += OrderMoney.line(price, line.baseQuantity().subtract(line.cancelledQuantity()),
                        line.unitFactor(), line.discountPercent(), line.taxRate()).total();
            }
        }
        return new OrderTotals(orders.size(), value);
    }

    private Window window(UUID businessId, int days) {
        String tz = reports.businessTimezone(businessId);
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneId.of(tz));
        LocalDate from = today.minusDays(days - 1L);
        return new Window(tz, from, today, from.minusDays(days), from.minusDays(1));
    }

    private static long received(List<DailyAmount> days) {
        return days.stream().mapToLong(DailyAmount::amount).sum();
    }

    private static BigDecimal rupees(long paise) {
        return BigDecimal.valueOf(paise, 2);
    }
}
