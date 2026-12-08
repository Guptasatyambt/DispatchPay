package org.myorg.dispatchpay.platform.email;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/** Sends through the SMTP server configured with {@code spring.mail.*} (MAIL_HOST and friends). */
@Component
@ConditionalOnProperty(name = "dispatchpay.email.delivery", havingValue = "smtp")
class SmtpEmailSender implements EmailSender {

    private final JavaMailSender mailSender;
    private final EmailProperties properties;

    SmtpEmailSender(JavaMailSender mailSender, EmailProperties properties, @Value("${spring.mail.host:}") String host) {
        if (host.isBlank()) {
            throw new IllegalStateException("Email delivery is smtp but MAIL_HOST (spring.mail.host) is not set");
        }
        this.mailSender = mailSender;
        this.properties = properties;
    }

    @Override
    public void send(EmailMessage message) {
        SimpleMailMessage mail = new SimpleMailMessage();
        mail.setFrom(properties.from());
        mail.setTo(message.to());
        mail.setSubject(message.subject());
        mail.setText(message.body());
        mailSender.send(mail);
    }
}
