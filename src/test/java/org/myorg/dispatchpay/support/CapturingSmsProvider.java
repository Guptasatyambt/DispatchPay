package org.myorg.dispatchpay.support;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.myorg.dispatchpay.reminder.SmsProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Records SMS instead of sending them; answers can be scripted to simulate provider failures. */
@Component
@Profile("test")
public class CapturingSmsProvider implements SmsProvider {

    private final List<SmsMessage> sent = new CopyOnWriteArrayList<>();
    private final Deque<SmsResult> scripted = new ArrayDeque<>();

    @Override
    public synchronized SmsResult send(SmsMessage message) {
        sent.add(message);
        SmsResult next = scripted.poll();
        return next != null ? next : new Sent("msg-" + sent.size(), "ACCEPTED");
    }

    /** The next answers, in order; after them every message is accepted. */
    public synchronized void answer(SmsResult... results) {
        scripted.addAll(List.of(results));
    }

    public List<SmsMessage> sent() {
        return List.copyOf(sent);
    }

    public synchronized void reset() {
        sent.clear();
        scripted.clear();
    }
}
