package org.myorg.dispatchpay.report;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.AccessService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.imports.Csv;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.storage.ObjectStorage;
import org.myorg.dispatchpay.platform.storage.ObjectStorage.PresignedUrl;
import org.myorg.dispatchpay.report.ExportRepository.ExportRow;
import org.myorg.dispatchpay.report.ReportService.Aging;
import org.myorg.dispatchpay.report.ReportService.AgingAmounts;
import org.myorg.dispatchpay.report.ReportService.AgingCustomer;
import org.myorg.dispatchpay.report.ReportService.OpenClaim;
import org.myorg.dispatchpay.report.ReportService.Summary;
import org.myorg.dispatchpay.report.ReportService.UnappliedPayment;
import org.myorg.dispatchpay.report.ReportService.UnassignedBankCredit;
import org.myorg.dispatchpay.report.ReportService.Unmatched;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Report exports (M13.S02): a member asks for a report as a CSV file and it is built in the
 * background. The worker builds it as that member, with their access as it is when the job runs, so
 * a member whose report or export permission was revoked in the meantime (or who was suspended) gets
 * a failed job, never a file. Cells are neutralized against spreadsheet formulas; the file stays in
 * private storage until it expires and is only handed out as a short-lived link, to the member who
 * asked or the owner. Amounts in files are rupees with two decimals.
 */
@Service
public class ExportService {

    public static final int MAX_ATTEMPTS = 3;

    private static final Logger log = LoggerFactory.getLogger(ExportService.class);
    private static final String CONTENT_TYPE = "text/csv; charset=utf-8";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    public enum ExportReport {
        SUMMARY, AGING, UNMATCHED
    }

    public enum ExportStatus {
        QUEUED, RUNNING, READY, FAILED, EXPIRED
    }

    /**
     * @param downloadUrl a short-lived link while READY; {@code null} otherwise
     */
    public record ExportView(UUID id, ExportReport report, LocalDate asOf, ExportStatus status, String fileName,
            Integer rowCount, String downloadUrl, Instant downloadUrlExpiresAt, String errorCode, String errorMessage,
            UUID requestedByMembershipId, Instant createdAt, Instant finishedAt, Instant expiresAt) {
    }

    private final ExportRepository repository;
    private final ReportService reports;
    private final AccessService accessService;
    private final ObjectStorage storage;
    private final AuditWriter audit;
    private final Clock clock;
    private final Duration retention;
    private final Duration downloadUrlTtl;
    private final Duration lease;
    private final UUID leaseOwner = UUID.randomUUID();

    public ExportService(ExportRepository repository, ReportService reports, AccessService accessService,
            ObjectStorage storage, AuditWriter audit, Clock clock,
            @Value("${dispatchpay.exports.retention:7d}") Duration retention,
            @Value("${dispatchpay.exports.download-url-ttl:5m}") Duration downloadUrlTtl,
            @Value("${dispatchpay.exports.lease:5m}") Duration lease) {
        this.repository = repository;
        this.reports = reports;
        this.accessService = accessService;
        this.storage = storage;
        this.audit = audit;
        this.clock = clock;
        this.retention = retention;
        this.downloadUrlTtl = downloadUrlTtl;
        this.lease = lease;
    }

    /**
     * Queues an export of {@code report} as of {@code asOf} (today when {@code null}). Needs
     * {@link Permission#EXPORT_CREATE} and {@link Permission#REPORT_READ}. Runs inside the idempotent
     * command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ExportView request(BusinessAccess access, ExportReport report, LocalDate asOf) {
        access.require(Permission.EXPORT_CREATE);
        access.require(Permission.REPORT_READ);
        if (report == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "report is required (" + List.of(ExportReport.values())
                    + ")");
        }
        LocalDate date = reports.asOf(access.businessId(), asOf);
        UUID id = UUID.randomUUID();
        repository.insert(id, access.businessId(), access.membershipId(), report.name(), date, now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("report", new AuditChange(null, report.name()));
        changes.put("asOf", new AuditChange(null, date));
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "export.create", "export", id,
                changes));
        return view(repository.find(access.businessId(), id).orElseThrow());
    }

    /** The export, with a fresh download link while READY; only its requester or the owner sees it. */
    public ExportView get(BusinessAccess access, UUID id) {
        ExportRow row = repository.find(access.businessId(), id)
                .filter(found -> access.isOwner() || found.requestedByMembershipId().equals(access.membershipId()))
                .orElseThrow(ExportService::notFound);
        return view(row);
    }

    // --- worker -----------------------------------------------------------------------------------

    /** Builds waiting exports one after another and expires old files; returns how many were built. */
    public int processPending() {
        expireOld();
        int processed = 0;
        Optional<ExportRow> next;
        while ((next = repository.claimNext(leaseOwner, now(), now().plus(lease))).isPresent()) {
            build(next.get());
            processed++;
        }
        return processed;
    }

    private void build(ExportRow job) {
        Optional<BusinessAccess> requester = accessService.resolveMembership(job.businessId(),
                job.requestedByMembershipId());
        if (requester.isEmpty() || !requester.get().has(Permission.EXPORT_CREATE)
                || !requester.get().has(Permission.REPORT_READ)) {
            repository.markFailed(job.id(), leaseOwner, ErrorCode.ACCESS_DENIED.name(),
                    "The member who asked for this export may no longer export reports", now());
            return;
        }
        try {
            ExportReport report = ExportReport.valueOf(job.report());
            List<List<String>> rows = rows(requester.get(), report, job.asOf());
            String key = "exports/" + job.businessId() + "/" + job.id() + ".csv";
            String fileName = report.name().toLowerCase() + "-" + job.asOf() + ".csv";
            storage.write(key, Csv.write(rows).getBytes(StandardCharsets.UTF_8), CONTENT_TYPE);
            Instant now = now();
            if (!repository.markReady(job.id(), leaseOwner, key, fileName, rows.size() - 1, now, now.plus(retention))) {
                storage.delete(key);
            }
        } catch (ApiException e) {
            repository.markFailed(job.id(), leaseOwner, e.code().name(), e.getMessage(), now());
        } catch (RuntimeException e) {
            log.warn("Export {} failed (attempt {})", job.id(), job.attempts(), e);
            if (job.attempts() >= MAX_ATTEMPTS) {
                repository.markFailed(job.id(), leaseOwner, ErrorCode.INTERNAL_ERROR.name(),
                        "The export could not be built; ask for it again", now());
            } else {
                repository.requeue(job.id(), leaseOwner, "Retrying after an error");
            }
        }
    }

    /** Deletes files past their retention and marks their exports EXPIRED. */
    void expireOld() {
        for (ExportRow row : repository.expired(now(), 100)) {
            try {
                storage.delete(row.objectKey());
                repository.markExpired(row.id());
            } catch (RuntimeException e) {
                log.warn("Could not delete expired export file {}", row.objectKey(), e);
            }
        }
    }

    /** The report as CSV rows, header first, read with the requester's access. */
    List<List<String>> rows(BusinessAccess access, ExportReport report, LocalDate asOf) {
        List<List<String>> rows = new ArrayList<>();
        switch (report) {
            case SUMMARY -> {
                Summary summary = reports.summary(access, asOf);
                rows.add(List.of("as_of", "total_outstanding_inr", "overdue_amount_inr", "open_invoices",
                        "overdue_invoices", "customers_owing"));
                rows.add(List.of(summary.asOf().toString(), rupees(summary.totalOutstanding()),
                        rupees(summary.overdueAmount()), String.valueOf(summary.openInvoices()),
                        String.valueOf(summary.overdueInvoices()), String.valueOf(summary.customersOwing())));
            }
            case AGING -> {
                Aging aging = reports.aging(access, asOf);
                rows.add(List.of("customer", "not_due_inr", "days_1_30_inr", "days_31_60_inr", "days_61_90_inr",
                        "days_over_90_inr", "total_inr", "open_invoices"));
                for (AgingCustomer customer : aging.customers()) {
                    rows.add(agingRow(customer.customerName(), customer.amounts(), customer.openInvoices()));
                }
                rows.add(agingRow("TOTAL", aging.total(),
                        aging.customers().stream().mapToInt(AgingCustomer::openInvoices).sum()));
            }
            case UNMATCHED -> {
                Unmatched unmatched = reports.unmatched(access, asOf);
                rows.add(List.of("type", "number", "date", "customer", "amount_inr", "unmatched_inr", "reference",
                        "detail"));
                for (UnappliedPayment payment : unmatched.unappliedPayments()) {
                    rows.add(List.of("UNAPPLIED_PAYMENT", payment.number(), payment.receivedOn().toString(),
                            payment.customerName(), rupees(payment.amount()), rupees(payment.unappliedAmount()), "",
                            payment.kind()));
                }
                for (UnassignedBankCredit credit : unmatched.unassignedBankCredits()) {
                    rows.add(List.of("UNASSIGNED_BANK_CREDIT", credit.number(), credit.txnDate().toString(), "",
                            rupees(credit.amount()), rupees(credit.amount()), nonNull(credit.reference()),
                            credit.status()));
                }
                for (OpenClaim claim : unmatched.openClaims()) {
                    rows.add(List.of("OPEN_CLAIM", claim.number(), claim.paidOn().toString(), claim.customerName(),
                            rupees(claim.amount()), rupees(claim.amount()), nonNull(claim.reference()),
                            claim.method()));
                }
            }
        }
        return rows;
    }

    private static List<String> agingRow(String name, AgingAmounts amounts, int openInvoices) {
        return List.of(name, rupees(amounts.notDue()), rupees(amounts.days1To30()), rupees(amounts.days31To60()),
                rupees(amounts.days61To90()), rupees(amounts.daysOver90()), rupees(amounts.total()),
                String.valueOf(openInvoices));
    }

    static String rupees(long paise) {
        return BigDecimal.valueOf(paise).divide(HUNDRED).setScale(2).toPlainString();
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private ExportView view(ExportRow row) {
        String url = null;
        Instant urlExpiresAt = null;
        if ("READY".equals(row.status()) && row.expiresAt().isAfter(now())) {
            PresignedUrl download = storage.presignDownload(row.objectKey(), row.fileName(), downloadUrlTtl);
            url = download.url();
            urlExpiresAt = download.expiresAt();
        }
        ExportStatus status = "READY".equals(row.status()) && !row.expiresAt().isAfter(now())
                ? ExportStatus.EXPIRED
                : ExportStatus.valueOf(row.status());
        return new ExportView(row.id(), ExportReport.valueOf(row.report()), row.asOf(), status, row.fileName(),
                row.rowCount(), url, urlExpiresAt, row.errorCode(), row.errorMessage(), row.requestedByMembershipId(),
                row.createdAt(), row.finishedAt(), row.expiresAt());
    }

    public static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Export not found");
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
