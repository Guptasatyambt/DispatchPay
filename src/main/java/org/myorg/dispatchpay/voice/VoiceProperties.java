package org.myorg.dispatchpay.voice;

import java.time.Duration;
import java.util.List;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * M11 voice commands and the private extraction service (dispatchpay-ai).
 *
 * @param extractionEnabled   {@code false}: commands go straight to manual entry and the service is never called
 * @param baseUrl             the dispatchpay-ai deployment
 * @param keyId               {@code kid} of the ES256 signing key, present in the service's JWKS
 * @param privateKeyPath      PEM file (PKCS#8, P-256) of the signing key
 * @param readTimeout         how long one call may take (the service gives up at 20 s)
 * @param maxConcurrency      extractions in flight at once (provider quota)
 * @param backoff             delay before each retry of a retryable failure; its size bounds the retries
 * @param extractionTtl       how long a command may wait for a usable extraction before it expires
 * @param proposalTtl         how long a proposal may wait for clarification or confirmation
 * @param maxClockSkew        a device capture time further than this from the server's is replaced
 * @param retention           how long transcripts and raw answers are kept after a command ends
 * @param pollInterval        delay between worker polls
 * @param lease               how long a worker owns a claimed command
 */
@Validated
@ConfigurationProperties("dispatchpay.voice")
public record VoiceProperties(
        boolean extractionEnabled,
        @NotNull String baseUrl,
        String keyId,
        String privateKeyPath,
        @NotNull Duration readTimeout,
        @Min(1) int maxConcurrency,
        @NotEmpty List<Duration> backoff,
        @NotNull Duration extractionTtl,
        @NotNull Duration proposalTtl,
        @NotNull Duration maxClockSkew,
        @NotNull Duration retention,
        @NotNull Duration pollInterval,
        @NotNull Duration lease) {

    /** Attempts of one command: the first plus one per backoff step. */
    int maxAttempts() {
        return backoff.size() + 1;
    }
}
