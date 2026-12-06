package org.myorg.dispatchpay.iam.auth.firebase;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;

import org.myorg.dispatchpay.iam.auth.AuthProperties;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Verifies Firebase ID tokens as the Admin SDK does, without a service account: RS256 signature
 * against Google's published keys, issuer and audience of our project, a uid subject, and a phone
 * sign-in no older than {@code maxAuthAge}, so a leaked token cannot keep minting sessions.
 */
public class GoogleFirebaseTokenVerifier implements FirebaseTokenVerifier {

    private static final Logger log = LoggerFactory.getLogger(GoogleFirebaseTokenVerifier.class);

    private static final Duration CLOCK_SKEW = Duration.ofSeconds(60);
    private static final String ISSUER_PREFIX = "https://securetoken.google.com/";
    private static final String PHONE_PROVIDER = "phone";
    private static final String PHONE_NUMBER = "phone_number";
    private static final int MAX_UID_LENGTH = 128;

    private final NimbusJwtDecoder decoder;

    /** @param decoder RS256 decoder for Google's keys; its validator is replaced by Firebase's rules */
    public GoogleFirebaseTokenVerifier(NimbusJwtDecoder decoder, AuthProperties.Firebase properties, Clock clock) {
        decoder.setJwtValidator(validator(properties, clock));
        this.decoder = decoder;
    }

    @Override
    public FirebaseIdentity verify(String idToken) {
        Jwt jwt;
        try {
            jwt = decoder.decode(idToken);
        } catch (BadJwtException e) {
            log.debug("Firebase ID token rejected: {}", e.getMessage());
            throw new ApiException(ErrorCode.INVALID_FIREBASE_TOKEN, "The sign-in token is invalid or has expired");
        } catch (JwtException e) {
            // Not the token's fault, e.g. Google's keys could not be fetched.
            log.error("Firebase ID token could not be verified", e);
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "Sign-in is temporarily unavailable");
        }
        return new FirebaseIdentity(jwt.getSubject(), jwt.getClaimAsString(PHONE_NUMBER));
    }

    private static OAuth2TokenValidator<Jwt> validator(AuthProperties.Firebase properties, Clock clock) {
        JwtTimestampValidator timestamps = new JwtTimestampValidator(CLOCK_SKEW);
        timestamps.setClock(clock);
        String projectId = properties.projectId();
        return new DelegatingOAuth2TokenValidator<>(
                timestamps,
                new JwtIssuerValidator(ISSUER_PREFIX + projectId),
                new JwtClaimValidator<Object>(JwtClaimNames.AUD,
                        aud -> aud instanceof Collection<?> values && values.contains(projectId)),
                new JwtClaimValidator<Object>(JwtClaimNames.IAT,
                        iat -> iat instanceof Instant issued && !issued.isAfter(clock.instant().plus(CLOCK_SKEW))),
                new JwtClaimValidator<Object>(JwtClaimNames.SUB,
                        sub -> sub instanceof String uid && !uid.isBlank() && uid.length() <= MAX_UID_LENGTH),
                new JwtClaimValidator<Object>("auth_time",
                        authTime -> recentSignIn(authTime, clock, properties.maxAuthAge())),
                new JwtClaimValidator<Object>("firebase",
                        firebase -> firebase instanceof Map<?, ?> claims
                                && PHONE_PROVIDER.equals(claims.get("sign_in_provider"))),
                new JwtClaimValidator<Object>(PHONE_NUMBER,
                        phone -> phone instanceof String number && !number.isBlank()));
    }

    private static boolean recentSignIn(Object authTime, Clock clock, Duration maxAge) {
        Instant signedIn;
        if (authTime instanceof Number seconds) {
            signedIn = Instant.ofEpochSecond(seconds.longValue());
        } else if (authTime instanceof Instant instant) {
            signedIn = instant;
        } else {
            return false;
        }
        Instant now = clock.instant();
        return !signedIn.isAfter(now.plus(CLOCK_SKEW)) && !signedIn.isBefore(now.minus(maxAge));
    }
}
