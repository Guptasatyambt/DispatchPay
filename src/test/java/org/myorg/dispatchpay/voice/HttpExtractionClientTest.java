package org.myorg.dispatchpay.voice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.myorg.dispatchpay.voice.ExtractionClient.ExtractionFailure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The HTTP client against a local stand-in server: a fresh ES256 token per call bound to the request
 * id, a {@code Content-Length} body, and every documented error classified by its envelope.
 */
class HttpExtractionClientTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path keys;

    private HttpServer server;
    private KeyPair pair;
    private Path pem;
    private final AtomicReference<Headers> lastHeaders = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String body = "{}";
    private volatile long delayMs;

    @BeforeEach
    void start() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        pair = generator.generateKeyPair();
        pem = keys.resolve("private.pem");
        Files.writeString(pem, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(HttpExtractionClient.PATH, exchange -> {
            lastHeaders.set(exchange.getRequestHeaders());
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (IOException clientGone) {
                // the client timed out
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void signsEachCallAndSendsALengthDelimitedBody() throws Exception {
        UUID requestId = UUID.randomUUID();
        body = "{\"status\":\"UNSUPPORTED\"}";
        String answer = client(pem.toString()).extract(request(requestId), "corr-1");
        assertThat(answer).isEqualTo(body);

        Headers headers = lastHeaders.get();
        assertThat(headers.getFirst("Content-Length")).isNotNull();
        assertThat(headers.getFirst("Transfer-encoding")).isNull();
        assertThat(headers.getFirst("X-correlation-id")).isEqualTo("corr-1");
        SignedJWT jwt = SignedJWT.parse(headers.getFirst("Authorization").substring("Bearer ".length()));
        assertThat(jwt.verify(new ECDSAVerifier((ECPublicKey) pair.getPublic()))).isTrue();
        assertThat(jwt.getHeader().getKeyID()).isEqualTo("spring-1");
        assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo("ES256");
        var claims = jwt.getJWTClaimsSet();
        assertThat(claims.getIssuer()).isEqualTo("dispatchpay-backend");
        assertThat(claims.getAudience()).containsExactly("dispatchpay-ai");
        assertThat(claims.getStringClaim("rid")).isEqualTo(requestId.toString());
        assertThat(claims.getExpirationTime().getTime() - claims.getIssueTime().getTime()).isEqualTo(60_000);

        JsonNode sent = JSON.readTree(lastBody.get());
        assertThat(sent.get("requestId").asString()).isEqualTo(requestId.toString());
        assertThat(sent.get("schemaVersion").asString()).isEqualTo("1");
        assertThat(sent.at("/captureContext/capturedAt").asString()).isEqualTo("2026-12-10T09:30:00+05:30");

        // A new token (jti) on every attempt, even for the same request.
        String firstJti = claims.getJWTID();
        client(pem.toString()).extract(request(requestId), "corr-2");
        assertThat(SignedJWT.parse(lastHeaders.get().getFirst("Authorization").substring(7)).getJWTClaimsSet()
                .getJWTID()).isNotEqualTo(firstJti);
    }

    @Test
    void errorsAreClassifiedByTheirEnvelope() {
        Map<Integer, String[]> cases = Map.of(
                429, new String[] {"PROVIDER_RATE_LIMITED", "true"},
                503, new String[] {"PROVIDER_UNAVAILABLE", "false"},
                502, new String[] {"INVALID_MODEL_OUTPUT", "false"},
                401, new String[] {"UNAUTHENTICATED", "false"},
                422, new String[] {"CONTRACT_VIOLATION", "false"});
        cases.forEach((code, expected) -> {
            status = code;
            body = "{\"code\":\"" + expected[0] + "\",\"message\":\"m\",\"correlationId\":\"c\",\"retryable\":"
                    + expected[1] + ",\"details\":{}}";
            assertThatThrownBy(() -> client(pem.toString()).extract(request(UUID.randomUUID()), "c"))
                    .isInstanceOfSatisfying(ExtractionFailure.class, failure -> {
                        assertThat(failure.code()).isEqualTo(expected[0]);
                        assertThat(failure.httpStatus()).isEqualTo(code);
                        assertThat(failure.retryable()).isEqualTo(Boolean.parseBoolean(expected[1]));
                    });
        });
        status = 504;
        body = "<html>gateway</html>";
        assertThatThrownBy(() -> client(pem.toString()).extract(request(UUID.randomUUID()), "c"))
                .isInstanceOfSatisfying(ExtractionFailure.class, failure -> {
                    assertThat(failure.code()).isEqualTo("HTTP_504");
                    assertThat(failure.retryable()).isTrue();
                });
    }

    @Test
    void noAnswerInTimeIsARetryableTimeoutAndAMissingKeyIsNot() {
        delayMs = 1500;
        assertThatThrownBy(() -> new HttpExtractionClient(url(), Duration.ofMillis(300),
                new ServiceTokenSigner("spring-1", pem.toString(), Clock.systemUTC()), JSON)
                .extract(request(UUID.randomUUID()), "c"))
                .isInstanceOfSatisfying(ExtractionFailure.class, failure -> {
                    assertThat(failure.code()).isEqualTo("PROVIDER_TIMEOUT");
                    assertThat(failure.retryable()).isTrue();
                });
        delayMs = 0;
        assertThatThrownBy(() -> client(keys.resolve("missing.pem").toString()).extract(request(UUID.randomUUID()), "c"))
                .isInstanceOfSatisfying(ExtractionFailure.class, failure -> {
                    assertThat(failure.code()).isEqualTo("SIGNING_KEY_UNAVAILABLE");
                    assertThat(failure.retryable()).isFalse();
                });
    }

    private HttpExtractionClient client(String keyPath) {
        return new HttpExtractionClient(url(), Duration.ofSeconds(5),
                new ServiceTokenSigner("spring-1", keyPath, Clock.systemUTC()), JSON);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static ExtractionContract.Request request(UUID id) {
        return new ExtractionContract.Request(id, "1", "Ramesh se paanch hazaar cash mile", "hi-IN",
                List.of("RECORD_CASH_RECEIPT"),
                new ExtractionContract.CaptureContext(OffsetDateTime.parse("2026-12-10T09:30:00+05:30"),
                        "Asia/Kolkata", "whisper-small-q5_1"),
                new ExtractionContract.Hints(List.of(new ExtractionContract.NameHint("Ramesh Traders",
                        List.of("Ramesh"))), List.of(), List.of()));
    }
}
