package org.myorg.dispatchpay.platform.email;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Local development only: prints each email, codes and links included, instead of sending it.
 * Other profiles must use SMTP or the application will not start.
 */
@Component
@Profile("dev")
@ConditionalOnProperty(name = "dispatchpay.email.delivery", havingValue = "log")
class DevLoggingEmailSender implements EmailSender {

    private static final Logger log = LoggerFactory.getLogger(DevLoggingEmailSender.class);

    @Override
    public void send(EmailMessage message) {
        log.warn("[DEV ONLY] Email to {}: {}\n{}", message.to(), message.subject(), message.body());
    }
}
