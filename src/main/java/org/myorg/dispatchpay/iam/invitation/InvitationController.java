package org.myorg.dispatchpay.iam.invitation;

import java.time.Instant;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.auth.MobileNumber;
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
 * The owner invites a worker by mobile and gets an invite link to copy and send themselves; the
 * invitee signs in with that mobile and pastes the link (or its token) to accept. Both require an
 * {@code Idempotency-Key}. The link is never stored: the idempotency record holds the invitation
 * without it, and a replay rebuilds it.
 */
@RestController
@RequestMapping("/v1/iam/invitations")
public class InvitationController {

    public record CreateInvitationRequest(@NotBlank @Size(max = 32) String mobile) {
    }

    /** {@code token} is the pasted invite link or just its token. */
    public record AcceptInvitationRequest(@NotBlank @Size(max = 512) String token) {
    }

    public record InvitationLinkResponse(
            UUID id,
            UUID businessId,
            String businessName,
            String mobile,
            String status,
            Instant createdAt,
            Instant expiresAt,
            String inviteLink) {

        static InvitationLinkResponse of(InvitationCreated invitation, String inviteLink) {
            return new InvitationLinkResponse(invitation.id(), invitation.businessId(), invitation.businessName(),
                    invitation.mobile(), invitation.status(), invitation.createdAt(), invitation.expiresAt(),
                    inviteLink);
        }
    }

    /** Idempotency payloads: the business is part of the content, and only a hash of the token is kept. */
    record CreatePayload(UUID businessId, String mobile) {
    }

    record AcceptPayload(String tokenHash) {
    }

    private final InvitationService invitationService;
    private final IdempotentCommandExecutor idempotentExecutor;

    public InvitationController(InvitationService invitationService, IdempotentCommandExecutor idempotentExecutor) {
        this.invitationService = invitationService;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Invites a mobile number to join the business as a worker and returns the invite link for the
     * owner to share. Owner only; a newer invitation supersedes an open one for the same number.
     * Takes an {@code Idempotency-Key}; answers {@code 201}, and a replay returns the same link.
     */
    @PostMapping
    ResponseEntity<InvitationLinkResponse> create(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreateInvitationRequest body,
            BusinessAccess access) {
        access.requireOwner();
        MobileNumber mobile = MobileNumber.parse(body.mobile());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "iam.invitations.create",
                idempotencyKey, new CreatePayload(access.businessId(), mobile.e164()));
        IdempotentResult<InvitationCreated> result = idempotentExecutor.execute(request, InvitationCreated.class,
                () -> invitationService.create(access, mobile));
        InvitationCreated invitation = result.body();
        return new IdempotentResult<>(
                InvitationLinkResponse.of(invitation, invitationService.linkFor(invitation.id())), result.replayed())
                .toResponse(HttpStatus.CREATED);
    }

    /**
     * Accepts an invitation with its pasted link or token, making the caller a worker of the business.
     * Answers {@code 201}; used, superseded and expired invitations are rejected. Takes an {@code Idempotency-Key}.
     */
    @PostMapping("/accept")
    ResponseEntity<InvitationAccepted> accept(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody AcceptInvitationRequest body,
            @AuthenticationPrincipal Jwt jwt) {
        UUID userId = UUID.fromString(jwt.getSubject());
        String token = InvitationService.extractToken(body.token());
        IdempotentRequest request = new IdempotentRequest("user:" + userId, "iam.invitations.accept",
                idempotencyKey, new AcceptPayload(InvitationService.sha256(token)));
        return idempotentExecutor
                .execute(request, InvitationAccepted.class, () -> invitationService.accept(userId, token))
                .toResponse(HttpStatus.CREATED);
    }
}
