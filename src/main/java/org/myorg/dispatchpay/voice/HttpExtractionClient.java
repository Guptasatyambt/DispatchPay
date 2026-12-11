package org.myorg.dispatchpay.voice;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Calls dispatchpay-ai over HTTP with a fresh ES256 token per attempt. The body is sent as bytes with
 * a {@code Content-Length} (the service refuses chunked uploads), the read times out after
 * {@link VoiceProperties#readTimeout()}, and every non-2xx answer is classified from the service's
 * error envelope: only {@code retryable: true} is retried, whatever the status.
 */
@Component
class HttpExtractionClient implements ExtractionClient {

    static final String PATH = "/internal/v1/extractions";

    private final RestClient rest;
    private final ServiceTokenSigner signer;
    private final JsonMapper jsonMapper;

    @Autowired
    HttpExtractionClient(VoiceProperties properties, JsonMapper jsonMapper, Clock clock) {
        this(properties.baseUrl(), properties.readTimeout(),
                new ServiceTokenSigner(properties.keyId(), properties.privateKeyPath(), clock), jsonMapper);
    }

    HttpExtractionClient(String baseUrl, Duration readTimeout, ServiceTokenSigner signer, JsonMapper jsonMapper) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build());
        factory.setReadTimeout(readTimeout);
        this.rest = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.signer = signer;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public String extract(ExtractionContract.Request request, String correlationId) {
        String token;
        try {
            token = signer.sign(request.requestId());
        } catch (IllegalStateException e) {
            throw new ExtractionFailure("SIGNING_KEY_UNAVAILABLE", null, false, e.getMessage());
        }
        byte[] body = jsonMapper.writeValueAsBytes(request);
        try {
            return rest.post().uri(PATH)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .header("X-Correlation-Id", correlationId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .contentLength(body.length)
                    .body(body)
                    .exchange((req, response) -> {
                        String text = new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8);
                        int status = response.getStatusCode().value();
                        if (status == 200) {
                            return text;
                        }
                        throw classify(status, text);
                    });
        } catch (ResourceAccessException e) {
            // No answer in time, or the service is unreachable: the same as a provider timeout.
            throw new ExtractionFailure("PROVIDER_TIMEOUT", null, true, e.getMessage());
        }
    }

    /** The service's error envelope, or a status-based guess when the body is not one. */
    private ExtractionFailure classify(int status, String body) {
        try {
            ExtractionContract.ErrorBody error = jsonMapper.readValue(body, ExtractionContract.ErrorBody.class);
            if (error.code() != null && error.retryable() != null) {
                return new ExtractionFailure(error.code(), status, error.retryable(), error.message());
            }
        } catch (RuntimeException notAnEnvelope) {
            // fall through
        }
        boolean retryable = status == 429 || status == 503 || status == 504;
        return new ExtractionFailure("HTTP_" + status, status, retryable, "Unexpected answer " + status);
    }
}
