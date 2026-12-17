package org.myorg.dispatchpay.audit;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The offline command being applied on this thread, if any. While set, every audit event a member
 * writes is marked {@link AuditSource#SYNC} and carries when the action happened on the device and
 * when the server received it.
 *
 * @param occurredAt when it happened on the device; {@code null} when the device did not say
 */
public record SyncAuditContext(String clientCommandId, Instant occurredAt, Instant receivedAt) {

    private static final ThreadLocal<SyncAuditContext> CURRENT = new ThreadLocal<>();

    public static Optional<SyncAuditContext> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /** Runs {@code action} with this context set on the current thread. */
    public <T> T run(Supplier<T> action) {
        SyncAuditContext previous = CURRENT.get();
        CURRENT.set(this);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
