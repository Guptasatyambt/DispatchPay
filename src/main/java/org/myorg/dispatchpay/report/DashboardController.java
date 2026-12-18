package org.myorg.dispatchpay.report;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.report.DashboardService.Home;
import org.myorg.dispatchpay.report.DashboardService.Payments;
import org.myorg.dispatchpay.report.DashboardService.Sales;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dashboards for the business selected with {@value BusinessAccess#HEADER} over the last {@code days}
 * days (1 to 365, default 30), today included. A figure is {@code null} when the caller lacks the
 * read permission of its module; money is rupees as a decimal string.
 */
@RestController
public class DashboardController {

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    /**
     * Returns work waiting (draft orders and dispatches, open, price-pending and overdue invoices, returns to
     * inspect), stock counts and what customers owe and paid in the period.
     */
    @GetMapping("/v1/dashboard/home")
    Home home(@RequestParam(required = false) String days, BusinessAccess access) {
        return dashboardService.home(access, days(days));
    }

    /** Returns orders confirmed (count and value), dispatches and returns in the period against the period before. */
    @GetMapping("/v1/dashboard/sales")
    Sales sales(@RequestParam(required = false) String days, BusinessAccess access) {
        return dashboardService.sales(access, days(days));
    }

    /**
     * Returns money received in the period (with the period before and per day), what is outstanding and
     * overdue, unapplied receipts and the customer most overdue.
     */
    @GetMapping("/v1/dashboard/payments")
    Payments payments(@RequestParam(required = false) String days, BusinessAccess access) {
        return dashboardService.payments(access, days(days));
    }

    private static int days(String value) {
        if (value == null || value.isBlank()) {
            return 30;
        }
        try {
            int days = Integer.parseInt(value.strip());
            if (days >= 1 && days <= DashboardService.DAYS_MAX) {
                return days;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new ApiException(ErrorCode.VALIDATION_FAILED,
                "days must be a whole number from 1 to " + DashboardService.DAYS_MAX);
    }
}
