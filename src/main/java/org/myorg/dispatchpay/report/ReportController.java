package org.myorg.dispatchpay.report;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.report.ExportService.ExportReport;
import org.myorg.dispatchpay.report.ExportService.ExportView;
import org.myorg.dispatchpay.report.ReportService.Aging;
import org.myorg.dispatchpay.report.ReportService.Summary;
import org.myorg.dispatchpay.report.ReportService.Unmatched;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reports and their CSV exports for the business selected with {@value BusinessAccess#HEADER}. Every
 * report is as of the end of {@code asOf} (today in the business's time zone when omitted); money is
 * integer paise. Creating an export requires an {@code Idempotency-Key}.
 */
@RestController
public class ReportController {

    /** @param report {@code SUMMARY}, {@code AGING} or {@code UNMATCHED} */
    @Schema(name = "ExportCreateRequest")
    public record ExportRequest(String report, String asOf) {
    }

    record ExportPayload(UUID businessId, ExportReport report, LocalDate asOf) {
    }

    private final ReportService reportService;
    private final ExportService exportService;
    private final IdempotentCommandExecutor idempotentExecutor;

    public ReportController(ReportService reportService, ExportService exportService,
            IdempotentCommandExecutor idempotentExecutor) {
        this.reportService = reportService;
        this.exportService = exportService;
        this.idempotentExecutor = idempotentExecutor;
    }

    /** Returns what customers owe as of the date: outstanding, overdue and counts. Requires {@code REPORT_READ}. */
    @GetMapping("/v1/reports/summary")
    Summary summary(@RequestParam(required = false) String asOf, BusinessAccess access) {
        return reportService.summary(access, date(asOf));
    }

    /**
     * Returns outstanding amounts per customer by days past due: not due, 1-30, 31-60, 61-90 and over 90.
     * Requires {@code REPORT_READ}.
     */
    @GetMapping("/v1/reports/aging")
    Aging aging(@RequestParam(required = false) String asOf, BusinessAccess access) {
        return reportService.aging(access, date(asOf));
    }

    /**
     * Returns money not yet matched to invoices: unapplied payments, unassigned bank credits and open
     * payment claims. Requires {@code REPORT_READ}.
     */
    @GetMapping("/v1/reports/unmatched")
    Unmatched unmatched(@RequestParam(required = false) String asOf, BusinessAccess access) {
        return reportService.unmatched(access, date(asOf));
    }

    /**
     * Queues a CSV export of a report ({@code 202}); poll {@code GET /v1/exports/{id}} for its link.
     * Requires {@code EXPORT_CREATE} and {@code REPORT_READ}, checked again when the file is built.
     */
    @PostMapping("/v1/exports")
    ResponseEntity<ExportView> createExport(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @RequestBody ExportRequest body,
            BusinessAccess access) {
        ExportReport report = report(body.report());
        LocalDate asOf = date(body.asOf());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "exports.create",
                idempotencyKey, new ExportPayload(access.businessId(), report, asOf));
        return idempotentExecutor
                .execute(request, ExportView.class, () -> exportService.request(access, report, asOf))
                .toResponse(HttpStatus.ACCEPTED);
    }

    /** Returns an export with a short-lived download link once ready; only its requester or the owner sees it. */
    @GetMapping("/v1/exports/{id}")
    ExportView getExport(BusinessAccess access, @PathVariable String id) {
        UUID exportId;
        try {
            exportId = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw ExportService.notFound();
        }
        return exportService.get(access, exportId);
    }

    private static ExportReport report(String value) {
        if (value == null || value.isBlank()) {
            throw invalid("report is required (" + List.of(ExportReport.values()) + ")");
        }
        try {
            return ExportReport.valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw invalid("report must be one of " + List.of(ExportReport.values()));
        }
    }

    private static LocalDate date(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw invalid("asOf must be a date like 2026-12-01");
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
