package org.myorg.dispatchpay.platform.email;

/**
 * Sends plain-text email. Implementations are called outside database transactions and may throw;
 * callers decide whether a failure matters. Messages can carry secrets (codes, invite links), so
 * they must never be logged outside a dev-only sender.
 */
public interface EmailSender {

    record EmailMessage(String to, String subject, String body) {

        @Override
        public String toString() {
            return "EmailMessage[subject=" + subject + ", body=<redacted>]";
        }
    }

    void send(EmailMessage message);
}
