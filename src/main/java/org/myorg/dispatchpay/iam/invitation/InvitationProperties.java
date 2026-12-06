package org.myorg.dispatchpay.iam.invitation;

import java.time.Duration;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param ttl         how long an invitation can be accepted
 * @param linkBaseUrl the invite link prefix; the token is appended as the last path segment
 * @param tokenSecret HMAC key that derives each invitation's token from its id; injected from the environment
 */
@Validated
@ConfigurationProperties("dispatchpay.invitation")
public record InvitationProperties(
        @NotNull Duration ttl,
        @NotBlank @Pattern(regexp = "https?://\\S+") String linkBaseUrl,
        @NotBlank @Size(min = 32) String tokenSecret) {
}
