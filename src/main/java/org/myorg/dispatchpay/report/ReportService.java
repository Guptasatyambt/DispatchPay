package org.myorg.dispatchpay.report;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.report.ReportRepository.BankCreditRow;
import org.myorg.dispatchpay.report.ReportRepository.ClaimRow;
import org.myorg.dispatchpay.report.ReportRepository.OpenInvoiceRow;
import org.myorg.dispatchpay.report.ReportRepository.UnappliedPaymentRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Business reports (M13.S01), each as it stood at the end of an as-of date in the business's time
 * zone: what customers owe, how overdue it is, and the money not yet matched to invoices. All need
 * {@link Permission#REPORT_READ}; receivables belong to customers, so no godown scope applies. Money
 * is in paise. Each report is read in one transaction, so its parts agree.
 */
@Service
public class ReportService {

    /** Aging buckets by days past due at the as-of date. */
    public enum AgingBucket {
        NOT_DUE, DAYS_1_30, DAYS_31_60, DAYS_61_90, DAYS_OVER_90;

        static AgingBucket of(long daysPastDue) {
            if (daysPastDue <= 0) {
                return NOT_DUE;
            }
            if (daysPastDue <= 30) {
                return DAYS_1_30;
            }
            if (daysPastDue <= 60) {
                return DAYS_31_60;
            }
            return daysPastDue <= 90 ? DAYS_61_90 : DAYS_OVER_90;
        }
    }

    /**
     * @param overdueAmount  outstanding on invoices due before {@code asOf}
     * @param openInvoices   invoices with something outstanding
     */
    public record Summary(LocalDate asOf, long totalOutstanding, long overdueAmount, int openInvoices,
            int overdueInvoices, int customersOwing) {
    }

    /** Outstanding paise per bucket; {@code total} is their sum. */
    public record AgingAmounts(long notDue, long days1To30, long days31To60, long days61To90, long daysOver90,
            long total) {
    }

    @Schema(name = "AgingCustomerRow")
    public record AgingCustomer(UUID customerId, String customerName, AgingAmounts amounts, int openInvoices) {
    }

    public record Aging(LocalDate asOf, List<AgingCustomer> customers, AgingAmounts total) {
    }

    @Schema(name = "UnmatchedPaymentRow")
    public record UnappliedPayment(UUID id, String number, String kind, UUID customerId, String customerName,
            LocalDate receivedOn, long amount, long unappliedAmount) {
    }

    @Schema(name = "UnmatchedBankCreditRow")
    public record UnassignedBankCredit(UUID id, String number, LocalDate txnDate, long amount, String reference,
            String status) {
    }

    @Schema(name = "UnmatchedClaimRow")
    public record OpenClaim(UUID id, String number, UUID customerId, String customerName, String method,
            LocalDate paidOn, long amount, String reference) {
    }

    /**
     * Money not yet matched to invoices. Payments are as of the date (received and not reversed by
     * then, less what was allocated by then); bank credits and claims are those dated by then that
     * are still unassigned or unanswered now.
     */
    public record Unmatched(LocalDate asOf, List<UnappliedPayment> unappliedPayments, long unappliedTotal,
            List<UnassignedBankCredit> unassignedBankCredits, long unassignedTotal, List<OpenClaim> openClaims,
            long openClaimsTotal) {
    }

    private final ReportRepository repository;
    private final Clock clock;

    public ReportService(ReportRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Summary summary(BusinessAccess access, LocalDate asOf) {
        access.require(Permission.REPORT_READ);
        LocalDate date = asOf(access.businessId(), asOf);
        long total = 0;
        long overdue = 0;
        int overdueCount = 0;
        List<OpenInvoiceRow> rows = repository.openInvoices(access.businessId(), date);
        for (OpenInvoiceRow row : rows) {
            total += row.outstanding();
            if (row.dueDate().isBefore(date)) {
                overdue += row.outstanding();
                overdueCount++;
            }
        }
        int customers = (int) rows.stream().map(OpenInvoiceRow::customerId).distinct().count();
        return new Summary(date, total, overdue, rows.size(), overdueCount, customers);
    }

    @Transactional(readOnly = true)
    public Aging aging(BusinessAccess access, LocalDate asOf) {
        access.require(Permission.REPORT_READ);
        LocalDate date = asOf(access.businessId(), asOf);
        Map<UUID, long[]> byCustomer = new LinkedHashMap<>();
        Map<UUID, String> names = new LinkedHashMap<>();
        Map<UUID, Integer> counts = new LinkedHashMap<>();
        long[] total = new long[AgingBucket.values().length];
        for (OpenInvoiceRow row : repository.openInvoices(access.businessId(), date)) {
            int bucket = AgingBucket.of(ChronoUnit.DAYS.between(row.dueDate(), date)).ordinal();
            byCustomer.computeIfAbsent(row.customerId(), id -> new long[AgingBucket.values().length])[bucket]
                    += row.outstanding();
            names.put(row.customerId(), row.customerName());
            counts.merge(row.customerId(), 1, Integer::sum);
            total[bucket] += row.outstanding();
        }
        List<AgingCustomer> customers = new ArrayList<>();
        byCustomer.forEach((id, amounts) -> customers.add(new AgingCustomer(id, names.get(id), amounts(amounts),
                counts.get(id))));
        return new Aging(date, customers, amounts(total));
    }

    @Transactional(readOnly = true)
    public Unmatched unmatched(BusinessAccess access, LocalDate asOf) {
        access.require(Permission.REPORT_READ);
        LocalDate date = asOf(access.businessId(), asOf);
        UUID businessId = access.businessId();
        List<UnappliedPayment> payments = new ArrayList<>();
        long unapplied = 0;
        for (UnappliedPaymentRow row : repository.unappliedPayments(businessId, date)) {
            payments.add(new UnappliedPayment(row.id(), row.number(), row.kind(), row.customerId(), row.customerName(),
                    row.receivedOn(), row.amount(), row.unapplied()));
            unapplied += row.unapplied();
        }
        List<UnassignedBankCredit> credits = new ArrayList<>();
        long unassigned = 0;
        for (BankCreditRow row : repository.unassignedBankCredits(businessId, date)) {
            credits.add(new UnassignedBankCredit(row.id(), row.number(), row.txnDate(), row.amount(), row.reference(),
                    row.status()));
            unassigned += row.amount();
        }
        List<OpenClaim> claims = new ArrayList<>();
        long claimed = 0;
        for (ClaimRow row : repository.openClaims(businessId, date)) {
            claims.add(new OpenClaim(row.id(), row.number(), row.customerId(), row.customerName(), row.method(),
                    row.paidOn(), row.amount(), row.reference()));
            claimed += row.amount();
        }
        return new Unmatched(date, payments, unapplied, credits, unassigned, claims, claimed);
    }

    /** The as-of date: as given, else today in the business's time zone. */
    LocalDate asOf(UUID businessId, LocalDate asOf) {
        return asOf != null
                ? asOf
                : LocalDate.ofInstant(clock.instant(), ZoneId.of(repository.businessTimezone(businessId)));
    }

    private static AgingAmounts amounts(long[] buckets) {
        long sum = 0;
        for (long bucket : buckets) {
            sum += bucket;
        }
        return new AgingAmounts(buckets[0], buckets[1], buckets[2], buckets[3], buckets[4], sum);
    }
}
