package org.myorg.dispatchpay.payment;

import java.time.Duration;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

/**
 * @param maxFileSize     largest proof file accepted
 * @param maxPerClaim     most proofs one claim may have (uploads in progress count)
 * @param uploadUrlTtl    lifetime of the pre-signed upload URL
 * @param downloadUrlTtl  lifetime of a download link
 * @param abandonAfter    how long after it was started an upload never completed is purged
 * @param cleanupInterval delay between purges
 */
@Validated
@ConfigurationProperties("dispatchpay.payment-proofs")
public record ProofProperties(
        @NotNull DataSize maxFileSize,
        @Min(1) int maxPerClaim,
        @NotNull Duration uploadUrlTtl,
        @NotNull Duration downloadUrlTtl,
        @NotNull Duration abandonAfter,
        @NotNull Duration cleanupInterval) {
}
