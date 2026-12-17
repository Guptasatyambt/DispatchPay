package org.myorg.dispatchpay.reminder;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalTime;

import org.junit.jupiter.api.Test;

class ReminderDispatcherTest {

    @Test
    void quietHoursMaySpanMidnight() {
        LocalTime start = LocalTime.of(21, 0);
        LocalTime end = LocalTime.of(9, 0);
        assertThat(ReminderDispatcher.quiet(LocalTime.of(23, 30), start, end)).isTrue();
        assertThat(ReminderDispatcher.quiet(LocalTime.of(3, 0), start, end)).isTrue();
        assertThat(ReminderDispatcher.quiet(LocalTime.of(9, 0), start, end)).isFalse();
        assertThat(ReminderDispatcher.quiet(LocalTime.of(14, 0), start, end)).isFalse();
        assertThat(ReminderDispatcher.quiet(LocalTime.of(13, 0), LocalTime.of(12, 0), LocalTime.of(14, 0))).isTrue();
        assertThat(ReminderDispatcher.quiet(LocalTime.of(13, 0), LocalTime.of(12, 0), LocalTime.of(12, 0))).isFalse();
    }

    @Test
    void onlyIndianMobileNumbersAreUsable() {
        assertThat(ReminderDispatcher.phone("+91 98765-43210")).isEqualTo("919876543210");
        assertThat(ReminderDispatcher.phone("09876543210")).isEqualTo("919876543210");
        assertThat(ReminderDispatcher.phone("9876543210")).isEqualTo("919876543210");
        assertThat(ReminderDispatcher.phone("0120 4567890")).isNull();
        assertThat(ReminderDispatcher.phone("12345")).isNull();
    }
}
