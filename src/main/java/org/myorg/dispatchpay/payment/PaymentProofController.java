package org.myorg.dispatchpay.payment;

import java.util.Optional;
import java.util.UUID;

import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.payment.PaymentProofRepository.Outcome;
import org.myorg.dispatchpay.payment.PaymentProofService.ProofDownload;
import org.myorg.dispatchpay.payment.PaymentProofService.ProofView;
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
 * Proof files of payment claims in the business selected with {@value BusinessAccess#HEADER}:
 * create one to get an upload URL, upload the file there, then complete it to have it checked.
 * Every change requires an {@code Idempotency-Key}.
 */
@RestController
public class PaymentProofController {

    /**
     * @param contentType one of image/jpeg, image/png, application/pdf
     * @param sizeBytes   the exact size of the file to be uploaded
     */
    public record CreateProofRequest(UUID claimId, String fileName, String contentType, Long sizeBytes) {
    }

    record CreatePayload(UUID businessId, CreateProofRequest request) {
    }

    record CompletePayload(UUID businessId, UUID id) {
    }

    private final PaymentProofService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public PaymentProofController(PaymentProofService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Attaches a proof to a submitted claim ({@code 201}) and returns its {@code upload}: send the file
     * with that method, URL and headers. Only the claim's submitter or the owner may;
     * {@code 409 PROOF_LIMIT_REACHED} when the claim has all its proofs.
     */
    @PostMapping("/v1/payment-proofs")
    ResponseEntity<ProofView> create(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @RequestBody CreateProofRequest body,
            BusinessAccess access) {
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "payment-proofs.create",
                idempotencyKey, new CreatePayload(access.businessId(), body));
        return idempotentExecutor
                .execute(request, ProofView.class, () -> service.create(access, body.claimId(), body.fileName(),
                        body.contentType(), body.sizeBytes()))
                .toResponse(HttpStatus.CREATED);
    }

    /**
     * Checks the uploaded file and makes the proof {@code AVAILABLE}, or {@code REJECTED} with a
     * reason (the file is then deleted). {@code 409 FILE_NOT_UPLOADED} before the upload.
     */
    @PostMapping("/v1/payment-proofs/{id}/complete")
    ResponseEntity<ProofView> complete(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, BusinessAccess access) {
        UUID proofId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "payment-proofs.complete",
                idempotencyKey, new CompletePayload(access.businessId(), proofId));
        Optional<Outcome> outcome = service.inspect(access, proofId);
        ResponseEntity<ProofView> response = idempotentExecutor
                .execute(request, ProofView.class, () -> service.complete(access, proofId, outcome))
                .toResponse(HttpStatus.OK);
        service.discardRejected(access, response.getBody());
        return response;
    }

    /** Returns a proof, for whoever may read its claim. */
    @GetMapping("/v1/payment-proofs/{id}")
    ProofView get(BusinessAccess access, @PathVariable String id) {
        return service.get(access, parse(id));
    }

    /** A short-lived link to download an available proof. */
    @GetMapping("/v1/payment-proofs/{id}/download")
    ProofDownload download(BusinessAccess access, @PathVariable String id) {
        return service.download(access, parse(id));
    }

    /** A path id; a malformed one is just another id that does not exist here. */
    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw PaymentProofService.notFound();
        }
    }
}
