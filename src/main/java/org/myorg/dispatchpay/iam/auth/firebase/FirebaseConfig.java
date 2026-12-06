package org.myorg.dispatchpay.iam.auth.firebase;

import java.time.Clock;

import org.myorg.dispatchpay.iam.auth.AuthProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Firebase ID token verification against Google's keys. Deliberately not a {@code JwtDecoder}
 * bean, so it never replaces the decoder for our own access tokens. Tests supply a fake.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!test")
class FirebaseConfig {

    @Bean
    FirebaseTokenVerifier firebaseTokenVerifier(AuthProperties properties, Clock clock) {
        AuthProperties.Firebase firebase = properties.firebase();
        return new GoogleFirebaseTokenVerifier(NimbusJwtDecoder.withJwkSetUri(firebase.jwkSetUri()).build(),
                firebase, clock);
    }
}
