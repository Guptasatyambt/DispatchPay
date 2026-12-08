package org.myorg.dispatchpay.iam.access;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.AccessService.MembershipSummary;
import org.myorg.dispatchpay.iam.access.BusinessAccess.GodownScope;
import org.myorg.dispatchpay.iam.access.BusinessAccess.Role;
import org.myorg.dispatchpay.iam.auth.MobileNumber;
import org.myorg.dispatchpay.iam.user.UserAccount;
import org.myorg.dispatchpay.iam.user.UserAccountRepository;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The caller's own identity, profile and access. {@code /me} lists the businesses to choose from;
 * {@code /permissions} reports what the caller may do in the business selected with
 * {@value BusinessAccess#HEADER}. Both are informational: every operation re-evaluates access.
 */
@RestController
@RequestMapping("/v1/iam")
public class AccessController {

    private static final Logger log = LoggerFactory.getLogger(AccessController.class);

    /**
     * @param mobile          the profile mobile (E.164), not verified; null until added
     * @param profileComplete false until a mobile is added; business use is refused until then
     */
    public record MeResponse(
            UUID userId,
            String email,
            String mobile,
            boolean profileComplete,
            List<MembershipSummary> memberships) {
    }

    public record UpdateMobileRequest(@NotBlank @Size(max = 32) String mobile) {
    }

    public record PermissionsResponse(
            UUID businessId,
            UUID membershipId,
            Role role,
            List<Permission> permissions,
            GodownScope godownScope) {
    }

    private final AccessService accessService;
    private final UserAccountRepository users;

    public AccessController(AccessService accessService, UserAccountRepository users) {
        this.accessService = accessService;
        this.users = users;
    }

    /** Returns the signed-in user, whether their profile is complete, and the businesses they belong to. */
    @GetMapping("/me")
    MeResponse me(@AuthenticationPrincipal Jwt jwt) {
        return me(UUID.fromString(jwt.getSubject()));
    }

    /**
     * Sets or changes the caller's mobile (an Indian mobile number). Required after sign-up before any
     * business use. It is not verified and other accounts may use the same number. Returns {@code /me}.
     */
    @PutMapping("/me/mobile")
    MeResponse updateMobile(@Valid @RequestBody UpdateMobileRequest body, @AuthenticationPrincipal Jwt jwt) {
        UUID userId = UUID.fromString(jwt.getSubject());
        MobileNumber mobile = MobileNumber.parse(body.mobile());
        users.updateMobile(userId, mobile.e164());
        log.info("User {} set profile mobile {}", userId, mobile.masked());
        return me(userId);
    }

    /** Returns the caller's role, permissions and godown scope in the selected business. */
    @GetMapping("/permissions")
    PermissionsResponse permissions(BusinessAccess access) {
        List<Permission> permissions = access.permissions().stream().sorted().toList();
        return new PermissionsResponse(access.businessId(), access.membershipId(), access.role(), permissions,
                access.godownScope());
    }

    private MeResponse me(UUID userId) {
        UserAccount user = users.findById(userId)
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED, "Authentication is required"));
        return new MeResponse(userId, user.email(), user.mobile(), user.isProfileComplete(),
                accessService.memberships(userId));
    }
}
