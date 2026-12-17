package org.myorg.dispatchpay.reminder;

import java.util.Map;

/**
 * Sends one templated SMS through a provider. Called outside database transactions; it must not
 * throw for provider answers, only report them. Messages go to customers, so implementations log no
 * phone numbers or variables outside development.
 */
public interface SmsProvider {

    /**
     * @param to         digits with country code, e.g. {@code 919876543210}
     * @param templateId the provider's (DLT-registered) template
     * @param reference  our delivery id, for the provider's own de-duplication and callbacks
     */
    record SmsMessage(String to, String templateId, Map<String, String> variables, String reference) {

        @Override
        public String toString() {
            return "SmsMessage[templateId=" + templateId + ", reference=" + reference + ", to=<redacted>]";
        }
    }

    /** What the provider answered. */
    sealed interface SmsResult permits Sent, Failed {
    }

    record Sent(String providerMessageId, String providerStatus) implements SmsResult {
    }

    /** @param retryable a temporary problem (network, throttling, provider outage) worth trying again */
    record Failed(boolean retryable, String providerStatus, String error) implements SmsResult {
    }

    SmsResult send(SmsMessage message);
}
