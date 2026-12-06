package org.myorg.dispatchpay.iam.auth.firebase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.iam.auth.AuthProperties;
import org.myorg.dispatchpay.iam.auth.firebase.FirebaseTokenVerifier.FirebaseIdentity;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.ratelimit.RateLimitRule;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/** Firebase ID token rules, with locally signed tokens standing in for Google's. */
class GoogleFirebaseTokenVerifierTest {

    private static final String PROJECT = "dispatchpay-test";
    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");

    private final KeyPair googleKey = rsaKeyPair();
    private final GoogleFirebaseTokenVerifier verifier = new GoogleFirebaseTokenVerifier(
            NimbusJwtDecoder.withPublicKey((RSAPublicKey) googleKey.getPublic()).build(),
            new AuthProperties.Firebase(PROJECT, "unused", Duration.ofMinutes(5),
                    new RateLimitRule(60, Duration.ofHours(1))),
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void validPhoneTokenYieldsUidAndPhone() {
        FirebaseIdentity identity = verifier.verify(token(googleKey, claims -> { }));

        assertThat(identity).isEqualTo(new FirebaseIdentity("uid-1", "+919876543210"));
    }

    @Test
    void wrongAudienceIsRejected() {
        assertInvalid(token(googleKey, claims -> claims.audience(List.of("another-project"))));
    }

    @Test
    void wrongIssuerIsRejected() {
        assertInvalid(token(googleKey, claims -> claims.issuer("https://securetoken.google.com/another-project")));
    }

    @Test
    void expiredTokenIsRejected() {
        assertInvalid(token(googleKey, claims -> claims.issuedAt(NOW.minusSeconds(7200))
                .expiresAt(NOW.minusSeconds(3600))));
    }

    @Test
    void staleSignInIsRejected() {
        assertInvalid(token(googleKey, claims -> claims.claim("auth_time", NOW.minusSeconds(600).getEpochSecond())));
    }

    @Test
    void nonPhoneSignInIsRejected() {
        assertInvalid(token(googleKey, claims -> claims.claim("firebase", Map.of("sign_in_provider", "google.com"))));
    }

    @Test
    void missingPhoneNumberIsRejected() {
        assertInvalid(token(googleKey, claims -> claims.claims(all -> all.remove("phone_number"))));
    }

    @Test
    void tokenSignedByAnotherKeyIsRejected() {
        assertInvalid(token(rsaKeyPair(), claims -> { }));
    }

    @Test
    void garbageIsRejected() {
        assertInvalid("not.a.jwt");
    }

    private void assertInvalid(String token) {
        assertThatThrownBy(() -> verifier.verify(token))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_FIREBASE_TOKEN));
    }

    private static String token(KeyPair key, Consumer<JwtClaimsSet.Builder> customize) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer("https://securetoken.google.com/" + PROJECT)
                .audience(List.of(PROJECT))
                .subject("uid-1")
                .issuedAt(NOW.minusSeconds(30))
                .expiresAt(NOW.plusSeconds(3570))
                .claim("auth_time", NOW.minusSeconds(30).getEpochSecond())
                .claim("phone_number", "+919876543210")
                .claim("firebase", Map.of("sign_in_provider", "phone"));
        customize.accept(claims);
        RSAKey jwk = new RSAKey.Builder((RSAPublicKey) key.getPublic())
                .privateKey((RSAPrivateKey) key.getPrivate())
                .keyID("test-key")
                .build();
        NimbusJwtEncoder encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(jwk)));
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(),
                claims.build())).getTokenValue();
    }

    private static KeyPair rsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
