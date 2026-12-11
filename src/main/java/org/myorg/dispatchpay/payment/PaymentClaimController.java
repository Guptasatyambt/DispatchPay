package org.myorg.dispatchpay.payment;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.platform.pagination.CursorPage;
import org.myorg.dispatchpay.payment.PaymentClaimService.ClaimedInvoice;
import org.myorg.dispatchpay.payment.PaymentClaimService.NewPaymentClaim;
import org.myorg.dispatchpay.payment.PaymentClaimService.PaymentClaimView;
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
 * Payment claims of the business selected with {@value BusinessAccess#HEADER}: evidence of a payment
 * someone says was made. A claim never marks anything paid and leaves every outstanding amount
 * unchanged. Amounts are paise. Every change requires an {@code Idempotency-Key}.
 */
@RestController
public class PaymentClaimController {

    /**
     * @param method    one of {@link PaymentMethod}
     * @param paidOn    the date paid, like 2026-12-01; today when omitted
     * @param reference UTR, transaction id or cheque number; required for UPI, BANK_TRANSFER, CHEQUE
     * @param invoices  invoices of the customer this is meant to pay, as matching hints
     */
    public record PaymentClaimRequest(UUID customerId, String method, Long amount, String paidOn,
            @Size(max = PaymentClaimService.REFERENCE_MAX) String reference,
            @Size(max = PaymentClaimService.NOTE_MAX) String note,
            @Size(max = PaymentClaimService.INVOICES_MAX) List<ClaimedInvoiceRequest> invoices) {
    }

    /** @param amount paise of the claim meant for this invoice; omitted when not said */
    public record ClaimedInvoiceRequest(UUID invoiceId, Long amount) {
    }

    public record WithdrawRequest(@Size(max = PaymentClaimService.NOTE_MAX) String note) {
    }

    record SubmitPayload(UUID businessId, NewPaymentClaim command) {
    }

    record WithdrawPayload(UUID businessId, UUID id, String note) {
    }

    private final PaymentClaimService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public PaymentClaimController(PaymentClaimService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Submits a payment claim ({@code 201}). Requires {@code PAYMENT_CLAIM_SUBMIT}. A reference already
     * claimed for the same method fails with {@code 409 DUPLICATE_PAYMENT_REFERENCE}.
     */
    @PostMapping("/v1/payment-claims")
    ResponseEntity<PaymentClaimView> submit(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody PaymentClaimRequest body,
            BusinessAccess access) {
        List<ClaimedInvoice> invoices = body.invoices() == null ? List.of() : body.invoices().stream()
                .map(invoice -> invoice == null ? null : new ClaimedInvoice(invoice.invoiceId(), invoice.amount()))
                .toList();
        NewPaymentClaim command = new NewPaymentClaim(body.customerId(), method(body.method()), body.amount(),
                date("paidOn", body.paidOn()), body.reference(), body.note(), invoices);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "payment-claims.submit",
                idempotencyKey, new SubmitPayload(access.businessId(), command));
        return idempotentExecutor
                .execute(request, PaymentClaimView.class, () -> service.submit(access, command))
                .toResponse(HttpStatus.CREATED);
    }

    /**
     * Lists claims, newest first, with cursor pagination. With {@code PAYMENT_READ} every claim;
     * with only {@code PAYMENT_CLAIM_SUBMIT} the caller's own.
     */
    @GetMapping("/v1/payment-claims")
    CursorPage<PaymentClaimView> list(BusinessAccess access,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String method,
            @RequestParam(required = false) String invoiceId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + CursorPage.DEFAULT_SIZE) int size) {
        return service.list(access, uuid("customerId", customerId), constant(ClaimStatus.class, "status", status),
                method(method), uuid("invoiceId", invoiceId), cursor, size);
    }

    /** Returns a claim: any with {@code PAYMENT_READ}, otherwise only the caller's own. */
    @GetMapping("/v1/payment-claims/{id}")
    PaymentClaimView get(BusinessAccess access, @PathVariable String id) {
        return service.get(access, parse(id));
    }

    /**
     * Withdraws a submitted claim; its reference may then be claimed again. Only its submitter or the
     * owner may ({@code 409 INVALID_CLAIM_STATE} when already withdrawn).
     */
    @PostMapping("/v1/payment-claims/{id}/withdraw")
    ResponseEntity<PaymentClaimView> withdraw(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody(required = false) WithdrawRequest body,
            BusinessAccess access) {
        UUID claimId = parse(id);
        String note = body == null ? null : body.note();
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "payment-claims.withdraw",
                idempotencyKey, new WithdrawPayload(access.businessId(), claimId, note));
        return idempotentExecutor
                .execute(request, PaymentClaimView.class, () -> service.withdraw(access, claimId, note))
                .toResponse(HttpStatus.OK);
    }

    // --- parsing ----------------------------------------------------------------------------------

    private static PaymentMethod method(String value) {
        return constant(PaymentMethod.class, "method", value);
    }

    private static UUID uuid(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid(name + " must be a UUID");
        }
    }

    private static LocalDate date(String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw PaymentClaimService.invalid(name + " must be a date like 2026-12-01");
        }
    }

    /** {@code null} for a blank value. */
    private static <E extends Enum<E>> E constant(Class<E> type, String name, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.invalid(name + " must be one of " + List.of(type.getEnumConstants()));
        }
    }

    /** A path id; a malformed one is just another id that does not exist here. */
    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw PaymentClaimService.notFound();
        }
    }
}
