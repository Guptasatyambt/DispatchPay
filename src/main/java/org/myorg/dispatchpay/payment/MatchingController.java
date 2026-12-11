package org.myorg.dispatchpay.payment;

import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.payment.MatchingService.CandidatesView;
import org.myorg.dispatchpay.payment.MatchingService.DecisionAction;
import org.myorg.dispatchpay.payment.MatchingService.DecisionCommand;
import org.myorg.dispatchpay.payment.MatchingService.DecisionView;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * M10.S01/S04: matching candidates of a money record of the business selected with
 * {@value BusinessAccess#HEADER} ({@code id} as in {@code /v1/payments/{id}}) and reviewers'
 * decisions on them. Candidates are suggestions: nothing changes a balance until a decision approves
 * one. Amounts are paise. Every change requires an {@code Idempotency-Key}.
 */
@RestController
public class MatchingController {

    /**
     * @param decision    {@code APPROVE} (allocates) or {@code REJECT}
     * @param amount      paise to allocate when approving; the suggested amount when omitted
     * @param reason      required when rejecting
     * @param allocatedOn when approving, like 2026-12-01; today when omitted
     */
    @Schema(name = "MatchingDecisionRequest")
    public record DecisionRequest(UUID invoiceId, String decision, Long amount,
            @Size(max = MatchingService.REASON_MAX) String reason, String allocatedOn) {
    }

    record DecisionPayload(UUID businessId, UUID id, DecisionCommand command) {
    }

    private final MatchingService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public MatchingController(MatchingService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Returns the open invoices proposed for the money, strongest evidence first, each with its rules
     * and reasons. Requires {@code PAYMENT_READ} or {@code ALLOCATION_MANAGE}. Never applies anything.
     */
    @GetMapping("/v1/payments/{id}/candidates")
    CandidatesView candidates(BusinessAccess access, @PathVariable String id) {
        return service.candidates(access, AllocationController.parse(id, PaymentFeedService.notFound()));
    }

    /**
     * Approves (allocating in the same step) or rejects a current candidate ({@code 201}). Requires
     * {@code ALLOCATION_MANAGE}; {@code 422} when the invoice is not a current candidate.
     */
    @PostMapping("/v1/payments/{id}/matching-decisions")
    ResponseEntity<DecisionView> decide(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody DecisionRequest body,
            BusinessAccess access) {
        UUID recordId = AllocationController.parse(id, PaymentFeedService.notFound());
        DecisionCommand command = new DecisionCommand(body.invoiceId(),
                AllocationController.parse("decision", body.decision(), DecisionAction.class), body.amount(),
                body.reason(), AllocationController.date("allocatedOn", body.allocatedOn()));
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "payments.matching-decide",
                idempotencyKey, new DecisionPayload(access.businessId(), recordId, command));
        return idempotentExecutor
                .execute(request, DecisionView.class, () -> service.decide(access, recordId, command))
                .toResponse(HttpStatus.CREATED);
    }

    /** Lists every decision on the money record, oldest first. Requires {@code PAYMENT_READ} or {@code ALLOCATION_MANAGE}. */
    @GetMapping("/v1/payments/{id}/matching-decisions")
    List<DecisionView> decisions(BusinessAccess access, @PathVariable String id) {
        return service.decisions(access, AllocationController.parse(id, PaymentFeedService.notFound()));
    }
}
