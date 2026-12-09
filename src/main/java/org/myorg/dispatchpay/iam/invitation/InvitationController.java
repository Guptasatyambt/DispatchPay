package org.myorg.dispatchpay.iam.invitation;

import java.time.Instant;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.AccessService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.auth.EmailAddress;
import org.myorg.dispatchpay.iam.invitation.InvitationService.InvitationAccepted;
import org.myorg.dispatchpay.iam.invitation.InvitationService.InvitationCreated;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.platform.idempotency.IdempotentResult;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The owner invites a worker by email; the invite link is emailed to that address and also returned
 * to the owner to share directly. The invitee signs in with that email and opens or pastes the link (or its token) to
 * accept; no other account can. Both require an {@code Idempotency-Key}.
 */
@RestController
@RequestMapping("/v1/iam/invitations")
public class InvitationController {

    public record CreateInvitationRequest(@NotBlank @Size(max = 320) String email) {
    }

    /** {@code token} is the invite link from the email or just its token. */
    public record AcceptInvitationRequest(@NotBlank @Size(max = 512) String token) {
    }

    /**
     * The created invitation plus its invite link. The link is rebuilt from the id on every response,
     * replays included, so it is never kept in the idempotency record.
     */
    public record InvitationCreatedResponse(
            UUID id,
            UUID businessId,
            String businessName,
            String email,
            String status,
            Instant createdAt,
            Instant expiresAt,
            String inviteLink) {
    }

    /** Idempotency payloads: the business is part of the content, and only a hash of the token is kept. */
    record CreatePayload(UUID businessId, String email) {
    }

    record AcceptPayload(String tokenHash) {
    }

    private final InvitationService invitationService;
    private final AccessService accessService;
    private final IdempotentCommandExecutor idempotentExecutor;

    public InvitationController(InvitationService invitationService, AccessService accessService,
            IdempotentCommandExecutor idempotentExecutor) {
        this.invitationService = invitationService;
        this.accessService = accessService;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Invites an email to join the business as a worker, emails them the invite link and returns it to
     * the owner too. Owner only; a newer invitation supersedes an open one for the same email, which is
     * how to resend. Takes an {@code Idempotency-Key}; answers {@code 201}, and a replay neither re-sends
     * nor changes anything but returns the same link.
     */
    @PostMapping
    ResponseEntity<InvitationCreatedResponse> create(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreateInvitationRequest body,
            BusinessAccess access) {
        access.requireOwner();
        EmailAddress email = EmailAddress.parse(body.email());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "iam.invitations.create",
                idempotencyKey, new CreatePayload(access.businessId(), email.value()));
        IdempotentResult<InvitationCreated> result = idempotentExecutor
                .execute(request, InvitationCreated.class, () -> invitationService.create(access, email));
        InvitationCreated created = result.body();
        InvitationCreatedResponse response = new InvitationCreatedResponse(created.id(), created.businessId(),
                created.businessName(), created.email(), created.status(), created.createdAt(), created.expiresAt(),
                invitationService.linkFor(created.id()));
        return new IdempotentResult<>(response, result.replayed()).toResponse(HttpStatus.CREATED);
    }

    /**
     * Accepts an invitation with its link or token, making the caller a worker of the business. Only the
     * invited email's account can accept, and it must have a mobile on its profile ({@code 403
     * PROFILE_INCOMPLETE} otherwise). Answers {@code 201}; used, superseded and expired invitations are
     * rejected. Takes an {@code Idempotency-Key}.
     */
    @PostMapping("/accept")
    ResponseEntity<InvitationAccepted> accept(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody AcceptInvitationRequest body,
            @AuthenticationPrincipal Jwt jwt) {
        UUID userId = UUID.fromString(jwt.getSubject());
        accessService.requireCompleteProfile(userId);
        String token = InvitationService.extractToken(body.token());
        IdempotentRequest request = new IdempotentRequest("user:" + userId, "iam.invitations.accept",
                idempotencyKey, new AcceptPayload(InvitationService.sha256(token)));
        return idempotentExecutor
                .execute(request, InvitationAccepted.class, () -> invitationService.accept(userId, token))
                .toResponse(HttpStatus.CREATED);
    }
}
