package org.myorg.dispatchpay.support;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.myorg.dispatchpay.platform.email.EmailSender;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Records emails per recipient instead of sending them; can simulate provider failure. */
@Component
@Profile("test")
public class CapturingEmailSender implements EmailSender {

    private static final Pattern CODE = Pattern.compile("code is (\\d{4,8})");
    private static final Pattern LINK = Pattern.compile("(https?://\\S+)");

    private final Map<String, List<EmailMessage>> messages = new ConcurrentHashMap<>();
    private final AtomicInteger sends = new AtomicInteger();
    private volatile boolean failing;

    @Override
    public void send(EmailMessage message) {
        sends.incrementAndGet();
        if (failing) {
            throw new IllegalStateException("simulated email provider outage");
        }
        messages.computeIfAbsent(message.to(), to -> new CopyOnWriteArrayList<>()).add(message);
    }

    /** Every email delivered to {@code email}, oldest first. */
    public List<EmailMessage> messagesTo(String email) {
        return List.copyOf(messages.getOrDefault(email, List.of()));
    }

    /** The code in the last sign-in email to {@code email}, or null. */
    public String lastCode(String email) {
        return lastMatch(email, CODE);
    }

    /** The link in the last invitation email to {@code email}, or null. */
    public String lastLink(String email) {
        return lastMatch(email, LINK);
    }

    public int sends() {
        return sends.get();
    }

    public void failing(boolean failing) {
        this.failing = failing;
    }

    public void reset() {
        messages.clear();
        sends.set(0);
        failing = false;
    }

    private String lastMatch(String email, Pattern pattern) {
        List<EmailMessage> received = messagesTo(email);
        for (int i = received.size() - 1; i >= 0; i--) {
            Matcher matcher = pattern.matcher(received.get(i).body());
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }
}
