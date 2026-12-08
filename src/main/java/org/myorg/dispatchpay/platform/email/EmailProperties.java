package org.myorg.dispatchpay.platform.email;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param delivery {@code smtp} sends through {@code spring.mail.*}; {@code log} (dev profile only)
 *                 prints messages to the console instead
 * @param from     sender address of every message
 */
@Validated
@ConfigurationProperties("dispatchpay.email")
public record EmailProperties(@NotNull Delivery delivery, @NotBlank String from) {

    public enum Delivery {
        SMTP, LOG
    }
}
