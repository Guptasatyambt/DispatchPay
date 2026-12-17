package org.myorg.dispatchpay.reminder;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Plans and sends reminders on a schedule, only where {@code dispatchpay.reminders.enabled} is true
 * (off by default, so no environment texts customers until it is configured on purpose).
 */
@Component
class ReminderWorker {

    private final ReminderDispatcher dispatcher;
    private final boolean enabled;

    ReminderWorker(ReminderDispatcher dispatcher, @Value("${dispatchpay.reminders.enabled:false}") boolean enabled) {
        this.dispatcher = dispatcher;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${dispatchpay.reminders.plan-interval:15m}")
    public void plan() {
        if (enabled) {
            dispatcher.plan();
        }
    }

    @Scheduled(fixedDelayString = "${dispatchpay.reminders.send-interval:30s}")
    public void send() {
        if (enabled) {
            dispatcher.sendDue();
        }
    }
}
