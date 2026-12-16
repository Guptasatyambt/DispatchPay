package org.myorg.dispatchpay.voice;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * Signs the short-lived ES256 token dispatchpay-ai requires on every call: {@code iss}
 * dispatchpay-backend, {@code aud} dispatchpay-ai, 60 s lifetime, a single-use {@code jti}, and
 * {@code rid} bound to the request id. The private key is read lazily from a PKCS#8 PEM file, so a
 * missing key fails the call (a configuration error), not the application start.
 */
class ServiceTokenSigner {

    static final String ISSUER = "dispatchpay-backend";
    static final String AUDIENCE = "dispatchpay-ai";
    private static final long LIFETIME_SECONDS = 60;

    private final String keyId;
    private final String privateKeyPath;
    private final Clock clock;
    private volatile ECDSASigner signer;

    ServiceTokenSigner(String keyId, String privateKeyPath, Clock clock) {
        this.keyId = keyId;
        this.privateKeyPath = privateKeyPath;
        this.clock = clock;
    }

    /** A fresh token for one attempt of the request. */
    String sign(UUID requestId) {
        Instant now = clock.instant();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(LIFETIME_SECONDS)))
                .jwtID(UUID.randomUUID().toString())
                .claim("rid", requestId.toString())
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keyId).build(), claims);
        try {
            jwt.sign(signer());
        } catch (JOSEException e) {
            throw new IllegalStateException("Could not sign the extraction service token", e);
        }
        return jwt.serialize();
    }

    private ECDSASigner signer() throws JOSEException {
        ECDSASigner current = signer;
        if (current == null) {
            if (keyId == null || keyId.isBlank() || privateKeyPath == null || privateKeyPath.isBlank()) {
                throw new IllegalStateException("dispatchpay.voice.key-id and private-key-path must be set");
            }
            current = new ECDSASigner(readKey(Path.of(privateKeyPath)));
            signer = current;
        }
        return current;
    }

    /** A P-256 private key from a {@code -----BEGIN PRIVATE KEY-----} (PKCS#8) PEM file. */
    static ECPrivateKey readKey(Path path) {
        try {
            System.out.println("Path: " + path);
            System.out.println("Absolute path: " + path.toAbsolutePath());
            System.out.println("File exists: " + Files.exists(path));
            System.out.println("Readable: " + Files.isReadable(path));
            String pem = Files.readString(path, StandardCharsets.US_ASCII);
            if (!pem.contains("BEGIN PRIVATE KEY")) {
                throw new IllegalStateException("The signing key must be a PKCS#8 PEM (BEGIN PRIVATE KEY)");
            }
            String base64 = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
            return (ECPrivateKey) KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (IOException | GeneralSecurityException | ClassCastException e) {
            throw new IllegalStateException("Could not read the extraction signing key", e);
        }
    }
}
