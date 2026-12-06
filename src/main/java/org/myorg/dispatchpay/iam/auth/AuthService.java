package org.myorg.dispatchpay.iam.auth;

import org.myorg.dispatchpay.iam.auth.firebase.FirebaseTokenVerifier;
import org.myorg.dispatchpay.iam.auth.firebase.FirebaseTokenVerifier.FirebaseIdentity;
import org.myorg.dispatchpay.iam.auth.otp.OtpService;
import org.myorg.dispatchpay.iam.auth.session.SessionService;
import org.myorg.dispatchpay.iam.auth.session.SessionTokens;
import org.myorg.dispatchpay.iam.user.UserAccount;
import org.myorg.dispatchpay.iam.user.UserAccountRepository;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.ratelimit.RateLimiter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sign-in by server OTP or by a Firebase phone ID token: proving the mobile, creating the identity
 * on first use and opening a session. Both methods resolve to the same account per mobile.
 */
@Service
public class AuthService {

    private enum Rejection { INVALID_OTP, DISABLED }

    private record VerifyOutcome(SessionTokens tokens, Rejection rejection) {
    }

    private final ObjectProvider<OtpService> otpServiceProvider;
    private final FirebaseTokenVerifier firebaseTokenVerifier;
    private final SessionService sessionService;
    private final UserAccountRepository users;
    private final RateLimiter rateLimiter;
    private final AuthProperties properties;
    private final TransactionTemplate transactionTemplate;

    public AuthService(ObjectProvider<OtpService> otpServiceProvider, FirebaseTokenVerifier firebaseTokenVerifier,
            SessionService sessionService, UserAccountRepository users, RateLimiter rateLimiter,
            AuthProperties properties, PlatformTransactionManager transactionManager) {
        this.otpServiceProvider = otpServiceProvider;
        this.firebaseTokenVerifier = firebaseTokenVerifier;
        this.sessionService = sessionService;
        this.users = users;
        this.rateLimiter = rateLimiter;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * Code check, account creation and session issue commit together. A wrong code is reported
     * only after its failed-attempt count has committed, so retries cannot bypass the lockout.
     */
    public SessionTokens verifyOtp(MobileNumber mobile, String code, String deviceId, String deviceName,
            String clientIp) {
        rateLimiter.consume("otp-verify:ip", clientIp, properties.otp().limits().verifyPerIp());

        VerifyOutcome outcome = transactionTemplate.execute(status -> {
            if (!verify(mobile, code)) {
                return new VerifyOutcome(null, Rejection.INVALID_OTP);
            }
            UserAccount user = users.findOrCreateByMobile(mobile.e164());
            if (!user.isActive()) {
                return new VerifyOutcome(null, Rejection.DISABLED);
            }
            return new VerifyOutcome(sessionService.open(user, deviceId, deviceName), null);
        });
        return tokensOrThrow(outcome);
    }

    /**
     * Exchanges a Firebase ID token for a session. The token is verified before any transaction
     * (it may fetch Google's keys) and the mobile comes only from its {@code phone_number} claim.
     * The account records the token's Firebase uid.
     */
    public Boolean verify(MobileNumber mobile, String code){
        OtpService otpService = otpServiceProvider.getIfAvailable();

        if (otpService == null) {
            throw new IllegalStateException(
                    "Backend OTP authentication is disabled"
            );
        }

        return otpService.verify(mobile, code);
    }
    public SessionTokens signInWithFirebase(String idToken, String deviceId, String deviceName, String clientIp) {
        rateLimiter.consume("firebase-sign-in:ip", clientIp, properties.firebase().signInPerIp());
        FirebaseIdentity identity = firebaseTokenVerifier.verify(idToken);
        MobileNumber mobile = MobileNumber.parse(identity.phoneNumber());

        VerifyOutcome outcome = transactionTemplate.execute(status -> {
            UserAccount user = users.findOrCreateByMobile(mobile.e164());
            if (!user.isActive()) {
                return new VerifyOutcome(null, Rejection.DISABLED);
            }
            users.linkFirebaseUid(user.id(), identity.uid());
            return new VerifyOutcome(sessionService.open(user, deviceId, deviceName), null);
        });
        return tokensOrThrow(outcome);
    }

    private static SessionTokens tokensOrThrow(VerifyOutcome outcome) {
        if (outcome.rejection() == Rejection.INVALID_OTP) {
            throw new ApiException(ErrorCode.INVALID_OTP, "The code is invalid or has expired");
        }
        if (outcome.rejection() == Rejection.DISABLED) {
            throw new ApiException(ErrorCode.ACCOUNT_DISABLED, "This account is disabled");
        }
        return outcome.tokens();
    }
}
