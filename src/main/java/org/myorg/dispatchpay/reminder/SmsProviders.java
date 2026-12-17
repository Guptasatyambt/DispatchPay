package org.myorg.dispatchpay.reminder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The SMS provider, chosen by {@code dispatchpay.sms.delivery}: {@code http} sends through an
 * MSG91-style flow API (JSON with a template id and recipients carrying the variables, key in a
 * header); {@code log} (dev profile only) prints instead of sending; {@code disabled} refuses every
 * message permanently, so nothing is ever sent by accident.
 */
@Configuration(proxyBeanMethods = false)
class SmsProviders {

    private static final Logger log = LoggerFactory.getLogger(SmsProviders.class);

    @Bean
    @ConditionalOnProperty(name = "dispatchpay.sms.delivery", havingValue = "http")
    SmsProvider httpSmsProvider(JsonMapper jsonMapper,
            @Value("${dispatchpay.sms.url}") String url,
            @Value("${dispatchpay.sms.auth-key}") String authKey,
            @Value("${dispatchpay.sms.sender-id:}") String senderId,
            @Value("${dispatchpay.sms.timeout:10s}") Duration timeout) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).build();
        return message -> {
            Map<String, Object> recipient = new LinkedHashMap<>();
            recipient.put("mobiles", message.to());
            recipient.putAll(message.variables());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("template_id", message.templateId());
            if (!senderId.isBlank()) {
                body.put("sender", senderId);
            }
            body.put("short_url", "0");
            body.put("reference", message.reference());
            body.put("recipients", List.of(recipient));
            try {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(timeout)
                        .header("authkey", authKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body)))
                        .build(), HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    JsonNode answer = jsonMapper.readTree(response.body());
                    String type = answer.path("type").asString("");
                    if (type.isEmpty() || "success".equalsIgnoreCase(type)) {
                        return new SmsProvider.Sent(answer.path("request_id").asString(answer.path("message").asString("")),
                                "ACCEPTED");
                    }
                    return new SmsProvider.Failed(false, type.toUpperCase(), truncate(answer.path("message").asString("")));
                }
                boolean retryable = status == 429 || status >= 500;
                return new SmsProvider.Failed(retryable, "HTTP_" + status, truncate(response.body()));
            } catch (java.io.IOException e) {
                return new SmsProvider.Failed(true, "NETWORK", truncate(e.getMessage()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new SmsProvider.Failed(true, "INTERRUPTED", "Sending was interrupted");
            } catch (RuntimeException e) {
                return new SmsProvider.Failed(false, "INVALID_RESPONSE", truncate(e.getMessage()));
            }
        };
    }

    @Bean
    @Profile("dev")
    @ConditionalOnProperty(name = "dispatchpay.sms.delivery", havingValue = "log")
    SmsProvider loggingSmsProvider() {
        return message -> {
            log.warn("[DEV ONLY] SMS to {} template {}: {}", message.to(), message.templateId(), message.variables());
            return new SmsProvider.Sent("dev-" + message.reference(), "LOGGED");
        };
    }

    @Bean
    @ConditionalOnProperty(name = "dispatchpay.sms.delivery", havingValue = "disabled", matchIfMissing = true)
    SmsProvider disabledSmsProvider() {
        return message -> new SmsProvider.Failed(false, "DISABLED", "SMS sending is turned off");
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}
