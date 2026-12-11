package org.myorg.dispatchpay.payment;

import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.payment.BankRepository.CreditPaymentRow;
import org.myorg.dispatchpay.payment.CashReceiptService.AllocationView;
import org.myorg.dispatchpay.payment.PaymentFeedRepository.FeedFilter;
import org.myorg.dispatchpay.payment.PaymentFeedRepository.FeedRow;
import org.myorg.dispatchpay.payment.PaymentRepository.AllocationRow;
import org.myorg.dispatchpay.payment.PaymentRepository.Position;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * M09.S09: every money record of the business in one feed (cash receipts, cheques and bank credits),
 * each with four separate statuses: evidence (how far it is proven), capture (where the money is),
 * settlement (whether it counts toward a customer) and allocation (how much is applied to invoices).
 * An item is {@code allocatable} only when its evidence is {@code VERIFIED}, it is {@code SETTLED} and
 * something is unapplied; claims are evidence only and never appear as items.
 *
 * <p>{@link Permission#PAYMENT_READ} reads every item. A member without it reads the cash receipts
 * (with {@link Permission#CASH_RECEIPT_RECORD}) and cheques (with {@link Permission#CHEQUE_MANAGE})
 * they recorded; bank credits need {@code PAYMENT_READ}.
 */
@Service
public class PaymentFeedService {

    @Schema(name = "PaymentFeedCustomerView")
    public record CustomerView(UUID id, String name) {
    }

    /**
     * One money record; amounts in paise. {@code unappliedAmount = amount - allocatedAmount} while
     * settled (0 otherwise, and for a linked credit, whose money is its cheque's).
     *
     * @param date          the date received (cash, cheque) or credited (bank credit)
     * @param reference     the cheque number or the bank's reference
     * @param status        the record's own status (for example a cheque's {@code PENDING})
     * @param paymentId     the payment it currently settles
     * @param counterpartId a cheque's linked bank credit, or a linked credit's cheque: the same money
     */
    public record PaymentItemView(
            PaymentSource source,
            UUID id,
            String number,
            CustomerView customer,
            long amount,
            LocalDate date,
            String reference,
            String status,
            EvidenceStatus evidenceStatus,
            CaptureStatus captureStatus,
            SettlementStatus settlementStatus,
            AllocationState allocationStatus,
            long allocatedAmount,
            long unappliedAmount,
            boolean allocatable,
            UUID claimId,
            String claimNumber,
            UUID paymentId,
            UUID counterpartId,
            UUID recordedByMembershipId,
            Instant createdAt) {
    }

    /** A payment the item settled (reversed ones too) and its allocations. */
    public record SettlementView(UUID paymentId, String number, PaymentKind kind, PaymentStatus status,
            UUID customerId, LocalDate receivedOn, long allocatedAmount, List<AllocationView> allocations) {
    }

    public record PaymentDetailView(PaymentItemView item, List<SettlementView> settlements) {
    }

    private final PaymentFeedRepository feed;
    private final PaymentRepository payments;

    public PaymentFeedService(PaymentFeedRepository feed, PaymentRepository payments) {
        this.feed = feed;
        this.payments = payments;
    }

    /** Newest first, a cursor page at a time; {@code null} filters do not filter. */
    @Transactional(readOnly = true)
    public CursorPage<PaymentItemView> list(BusinessAccess access, PaymentSource source, UUID customerId,
            SettlementStatus settlement, Boolean allocatable, String cursor, int size) {
        Set<PaymentSource> own = ownSources(access);
        if (size < 1 || size > CursorPage.MAX_SIZE) {
            throw PaymentClaimService.invalid("size must be between 1 and " + CursorPage.MAX_SIZE);
        }
        Position after = cursor == null || cursor.isBlank() ? null : CashReceiptService.decodeCursor(cursor);
        FeedFilter filter = new FeedFilter(source, customerId, settlement, allocatable,
                own == null ? null : access.membershipId(), own);
        List<FeedRow> rows = feed.search(access.businessId(), filter, after, size + 1);
        boolean more = rows.size() > size;
        List<FeedRow> page = more ? rows.subList(0, size) : rows;
        String next = more ? CashReceiptService.encodeCursor(page.getLast().createdAt(), page.getLast().id()) : null;
        return new CursorPage<>(page.stream().map(PaymentFeedService::item).toList(), next);
    }

    /** One item, by the id of its cash receipt, cheque or bank credit, with every payment it settled. */
    @Transactional(readOnly = true)
    public PaymentDetailView get(BusinessAccess access, UUID id) {
        Set<PaymentSource> own = ownSources(access);
        FeedRow row = feed.find(access.businessId(), id)
                .filter(found -> own == null || (own.contains(found.source())
                        && access.membershipId().equals(found.recordedByMembershipId())))
                .orElseThrow(PaymentFeedService::notFound);
        List<CreditPaymentRow> settled = feed.settlements(access.businessId(), row.source(), id);
        Map<UUID, List<AllocationRow>> allocations = payments.findAllocations(access.businessId(),
                settled.stream().map(CreditPaymentRow::paymentId).toList());
        return new PaymentDetailView(item(row), settled.stream()
                .map(payment -> new SettlementView(payment.paymentId(), payment.number(), payment.kind(),
                        payment.status(), payment.customerId(), payment.receivedOn(), payment.allocated(),
                        CashReceiptService.allocationViews(allocations.getOrDefault(payment.paymentId(), List.of()))))
                .toList());
    }

    /** {@code null} when the member reads everything; else the sources whose own records they read. */
    private static Set<PaymentSource> ownSources(BusinessAccess access) {
        if (access.has(Permission.PAYMENT_READ)) {
            return null;
        }
        Set<PaymentSource> own = EnumSet.noneOf(PaymentSource.class);
        if (access.has(Permission.CASH_RECEIPT_RECORD)) {
            own.add(PaymentSource.CASH_RECEIPT);
        }
        if (access.has(Permission.CHEQUE_MANAGE)) {
            own.add(PaymentSource.CHEQUE);
        }
        if (own.isEmpty()) {
            access.require(Permission.PAYMENT_READ);
        }
        return own;
    }

    private static PaymentItemView item(FeedRow row) {
        boolean linkedCredit = row.source() == PaymentSource.BANK_CREDIT
                && BankCreditStatus.LINKED.name().equals(row.rawStatus());
        boolean settled = row.settlement() == SettlementStatus.SETTLED;
        AllocationState allocation = row.allocated() == 0 ? AllocationState.UNALLOCATED
                : row.allocated() >= row.amount() ? AllocationState.FULL : AllocationState.PARTIAL;
        return new PaymentItemView(row.source(), row.id(), row.number(),
                row.customerId() == null ? null : new CustomerView(row.customerId(), row.customerName()),
                row.amount(), row.date(), row.reference(), row.rawStatus(), row.evidence(), row.capture(),
                row.settlement(), allocation, row.allocated(),
                settled && !linkedCredit ? row.amount() - row.allocated() : 0, row.allocatable(), row.claimId(),
                row.claimNumber(), row.paymentId(), row.counterpartId(), row.recordedByMembershipId(),
                row.createdAt());
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Payment not found");
    }
}
