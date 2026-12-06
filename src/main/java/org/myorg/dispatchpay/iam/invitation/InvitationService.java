package org.myorg.dispatchpay.iam.invitation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.auth.MobileNumber;
import org.myorg.dispatchpay.iam.invitation.InvitationRepository.LockedBusiness;
import org.myorg.dispatchpay.iam.invitation.InvitationRepository.LockedInvitation;
import org.myorg.dispatchpay.iam.membership.MembershipRepository;
import org.myorg.dispatchpay.iam.user.UserAccountRepository;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Owner-issued, mobile-bound, single-use worker invitations. The owner copies the invite link and
 * sends it themselves. Its token is an HMAC of the invitation id under a server-side secret, so the
 * link can be rebuilt (for example on an idempotent replay) while the database keeps only its SHA-256.
 */
@Service
public class InvitationService {

    private static final Logger log = LoggerFactory.getLogger(InvitationService.class);

    public record InvitationCreated(
            UUID id,
            UUID businessId,
            String businessName,
            String mobile,
            String status,
            Instant createdAt,
            Instant expiresAt) {
    }

    public record InvitationAccepted(
            UUID membershipId,
            UUID businessId,
            String businessName,
            BusinessAccess.Role role,
            String status) {
    }

    private final InvitationRepository invitations;
    private final MembershipRepository memberships;
    private final UserAccountRepository users;
    private final InvitationProperties properties;
    private final AuditWriter audit;
    private final Clock clock;

    public InvitationService(InvitationRepository invitations, MembershipRepository memberships,
            UserAccountRepository users, InvitationProperties properties, AuditWriter audit, Clock clock) {
        this.invitations = invitations;
        this.memberships = memberships;
        this.users = users;
        this.properties = properties;
        this.audit = audit;
        this.clock = clock;
    }

    /** The link the owner copies and sends to the invitee. Must never be logged or stored. */
    public String linkFor(UUID invitationId) {
        String base = properties.linkBaseUrl();
        return (base.endsWith("/") ? base : base + "/") + tokenFor(invitationId);
    }

    /** 256-bit URL-safe token; unguessable without the secret, and the same every time for one invitation. */
    String tokenFor(UUID invitationId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(properties.tokenSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(("invitation:" + invitationId).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }

    /**
     * The token in what the invitee pasted: the whole link or just the token. A token is base64url,
     * so it is the last path segment before any query or fragment.
     */
    public static String extractToken(String pasted) {
        String value = pasted.strip();
        int query = value.indexOf('?');
        if (query >= 0) {
            value = value.substring(0, query);
        }
        int fragment = value.indexOf('#');
        if (fragment >= 0) {
            value = value.substring(0, fragment);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.substring(value.lastIndexOf('/') + 1);
    }

    /**
     * Invites a mobile to the business. Any pending invitation for the same mobile is superseded,
     * so re-inviting is how an owner resends. Runs inside the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvitationCreated create(BusinessAccess access, MobileNumber mobile) {
        // Re-checked under the business lock so a concurrent ownership change cannot slip through.
        LockedBusiness business = invitations.lockActiveBusiness(access.businessId())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Business not found"));
        if (!business.ownerMembershipId().equals(access.membershipId())) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "Only the business owner can perform this action");
        }
        if (invitations.isMember(access.businessId(), mobile.e164())) {
            throw new ApiException(ErrorCode.ALREADY_MEMBER, "This mobile number is already a member of the business");
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.ttl());
        UUID id = UUID.randomUUID();
        invitations.supersedePending(access.businessId(), mobile.e164(), now);
        invitations.insert(id, access.businessId(), mobile.e164(), sha256(tokenFor(id)), access.membershipId(), now,
                expiresAt);
        // Only the masked mobile goes into history; the token never does.
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("mobile", new AuditChange(null, mobile.masked()));
        changes.put("status", new AuditChange(null, "PENDING"));
        changes.put("expiresAt", new AuditChange(null, expiresAt));
        audit.append(AuditEvent.manual(access.businessId(), access.membershipId(), "iam.invitation.create",
                "invitation", id, changes));
        log.info("Membership {} invited {} to business {}", access.membershipId(), mobile.masked(),
                access.businessId());
        return new InvitationCreated(id, access.businessId(), business.name(), mobile.e164(), "PENDING", now,
                expiresAt);
    }

    /**
     * Accepts an invitation for the signed-in user, whose mobile must be the invited one. Anyone
     * else is told the invitation does not exist, so a leaked token reveals nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public InvitationAccepted accept(UUID userId, String token) {
        String mobile = users.findById(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED, "Authentication is required"))
                .mobile();
        LockedInvitation invitation = invitations.lockByTokenHash(sha256(token))
                .filter(found -> found.mobile().equals(mobile))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Invitation not found"));

        Instant now = clock.instant();
        switch (invitation.status()) {
            case "ACCEPTED" -> throw new ApiException(ErrorCode.INVITATION_ALREADY_USED,
                    "This invitation has already been accepted");
            case "SUPERSEDED" -> throw new ApiException(ErrorCode.INVITATION_SUPERSEDED,
                    "This invitation was replaced by a newer one");
            default -> {
                if (!invitation.expiresAt().isAfter(now)) {
                    throw new ApiException(ErrorCode.INVITATION_EXPIRED, "This invitation has expired");
                }
            }
        }
        if (invitations.isUserMember(invitation.businessId(), userId)) {
            throw new ApiException(ErrorCode.ALREADY_MEMBER, "You are already a member of this business");
        }

        UUID membershipId = UUID.randomUUID();
        memberships.insert(membershipId, invitation.businessId(), userId, MembershipRepository.Status.ACTIVE, now);
        invitations.markAccepted(invitation.id(), membershipId, now);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange("PENDING", "ACCEPTED"));
        changes.put("membershipId", new AuditChange(null, membershipId));
        audit.append(AuditEvent.manual(invitation.businessId(), membershipId, "iam.invitation.accept", "invitation",
                invitation.id(), changes));
        log.info("User {} accepted invitation {} to business {}", userId, invitation.id(), invitation.businessId());
        return new InvitationAccepted(membershipId, invitation.businessId(), invitation.businessName(),
                BusinessAccess.Role.WORKER, MembershipRepository.Status.ACTIVE.name());
    }

    static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
