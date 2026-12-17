package org.myorg.dispatchpay.reminder;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.myorg.dispatchpay.iam.access.AccessService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.reminder.ReminderRepository.SendContext;
import org.myorg.dispatchpay.reminder.SmsProvider.Failed;
import org.myorg.dispatchpay.reminder.SmsProvider.Sent;
import org.myorg.dispatchpay.reminder.SmsProvider.SmsMessage;
import org.myorg.dispatchpay.reminder.SmsProvider.SmsResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Plans and sends SMS payment reminders. The planner creates at most one delivery per rule, invoice
 * and offset (a unique key, so replaying it never plans twice). The sender takes due deliveries one
 * at a time and, under the delivery's and the customer's locks, checks again everything that may have
 * changed since planning: the rule is still active and its member still holds
 * {@link Permission#REMINDER_MANAGE}, the invoice is still open and owes at least the rule's minimum,
 * the customer still consents and has a usable phone. It holds a reminder during quiet hours and when
 * the customer already got one that day, then calls the provider outside any transaction under a
 * lease and records every attempt. Temporary failures are retried after 1 minute, 10 minutes and 1
 * hour; after the third attempt the delivery is DEAD.
 */
@Component
public class ReminderDispatcher {

    public static final int MAX_ATTEMPTS = 3;
    static final List<Duration> BACKOFF = List.of(Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ofHours(1));

    private static final Logger log = LoggerFactory.getLogger(ReminderDispatcher.class);
    private static final int BATCH_MAX = 200;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** A delivery cleared to go out: the message and the attempt it is. */
    private record Ready(UUID deliveryId, UUID businessId, int attempt, SmsMessage message) {
    }

    private final ReminderRepository repository;
    private final AccessService accessService;
    private final SmsProvider provider;
    private final TransactionTemplate transactions;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final Duration lease;
    private final UUID leaseOwner = UUID.randomUUID();

    ReminderDispatcher(ReminderRepository repository, AccessService accessService, SmsProvider provider,
            PlatformTransactionManager transactionManager, JsonMapper jsonMapper, Clock clock,
            @Value("${dispatchpay.reminders.lease:2m}") Duration lease) {
        this.repository = repository;
        this.accessService = accessService;
        this.provider = provider;
        this.transactions = new TransactionTemplate(transactionManager);
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.lease = lease;
    }

    /** Plans today's (and missed yesterday's) reminders; returns how many were planned. */
    public int plan() {
        Integer planned = transactions.execute(status -> repository.plan(now()));
        return planned == null ? 0 : planned;
    }

    /** Sends every due delivery, one at a time; returns how many provider calls were made. */
    public int sendDue() {
        int calls = 0;
        for (int i = 0; i < BATCH_MAX; i++) {
            Optional<Ready> ready = transactions.execute(status -> decideNext());
            if (ready == null) {
                break;
            }
            if (ready.isPresent()) {
                send(ready.get());
                calls++;
            }
        }
        return calls;
    }

    /**
     * Locks the next due delivery and decides what to do with it; {@code null} when none is due, an
     * empty optional when it was skipped or held, the message when it should be sent now.
     */
    private Optional<Ready> decideNext() {
        Optional<UUID> due = repository.lockNextDue(now());
        if (due.isEmpty()) {
            return null;
        }
        UUID id = due.get();
        SendContext context = repository.context(id);
        repository.lockCustomer(context.customerId());
        Instant now = now();
        if ("SENDING".equals(context.status()) && context.attempts() >= MAX_ATTEMPTS) {
            repository.markDead(id, "The sender stopped before the provider answered, " + MAX_ATTEMPTS + " times", now);
            return Optional.empty();
        }
        String skip = skipReason(context);
        if (skip != null) {
            repository.skip(id, skip, now);
            return Optional.empty();
        }
        ZoneId zone = ZoneId.of(context.timezone());
        ZonedDateTime local = now.atZone(zone);
        if (quiet(local.toLocalTime(), context.quietStart(), context.quietEnd())) {
            repository.hold(id, "QUIET_HOURS", nextAt(local, context.quietEnd()), now);
            return Optional.empty();
        }
        Instant startOfDay = local.toLocalDate().atStartOfDay(zone).toInstant();
        if (repository.sentToCustomerSince(context.customerId(), id, startOfDay)) {
            ZonedDateTime tomorrow = local.toLocalDate().plusDays(1).atTime(context.quietEnd()).atZone(zone);
            repository.hold(id, "DAILY_LIMIT", tomorrow.toInstant(), now);
            return Optional.empty();
        }
        String phone = phone(context.phone());
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("customer", context.customerName());
        variables.put("amount", rupees(context.outstanding()));
        variables.put("invoice", context.invoiceNumber());
        variables.put("dueDate", context.dueDate().toString());
        variables.put("business", context.businessName());
        repository.startSending(id, leaseOwner, now.plus(lease), phone, jsonMapper.writeValueAsString(variables), now);
        return Optional.of(new Ready(id, context.businessId(), context.attempts() + 1,
                new SmsMessage(phone, context.templateId(), variables, id.toString())));
    }

    /** Why the delivery must not go out any more, or {@code null}. */
    private String skipReason(SendContext context) {
        if (!"ACTIVE".equals(context.businessStatus())) {
            return "BUSINESS_INACTIVE";
        }
        if (!context.ruleActive()) {
            return "RULE_INACTIVE";
        }
        Optional<BusinessAccess> member = accessService.resolveMembership(context.businessId(),
                context.managedByMembershipId());
        if (member.isEmpty() || !member.get().has(Permission.REMINDER_MANAGE)) {
            return "NO_PERMISSION";
        }
        if (!"OPEN".equals(context.invoiceStatus())) {
            return "INVOICE_NOT_OPEN";
        }
        if (context.outstanding() <= 0) {
            return "PAID";
        }
        if (context.outstanding() < context.minAmount()) {
            return "BELOW_MINIMUM";
        }
        if (!"OPTED_IN".equals(context.consent())) {
            return "NO_CONSENT";
        }
        if (context.phone() == null || context.phone().isBlank()) {
            return "NO_PHONE";
        }
        if (phone(context.phone()) == null) {
            return "INVALID_PHONE";
        }
        return null;
    }

    private void send(Ready ready) {
        SmsResult result;
        try {
            result = provider.send(ready.message());
        } catch (RuntimeException e) {
            log.warn("SMS provider failed for delivery {}", ready.deliveryId(), e);
            result = new Failed(true, "ERROR", truncate(e.getMessage()));
        }
        SmsResult answer = result;
        transactions.executeWithoutResult(status -> record(ready, answer));
    }

    private void record(Ready ready, SmsResult result) {
        Instant now = now();
        switch (result) {
            case Sent sent -> {
                repository.insertAttempt(ready.businessId(), ready.deliveryId(), ready.attempt(), "SENT",
                        sent.providerMessageId(), sent.providerStatus(), null, now);
                repository.finish(ready.deliveryId(), leaseOwner, "SENT", null, sent.providerMessageId(),
                        sent.providerStatus(), null, now, now);
            }
            case Failed failed -> {
                boolean again = failed.retryable() && ready.attempt() < MAX_ATTEMPTS;
                repository.insertAttempt(ready.businessId(), ready.deliveryId(), ready.attempt(),
                        failed.retryable() ? "RETRYABLE" : "PERMANENT", null, failed.providerStatus(), failed.error(),
                        now);
                repository.finish(ready.deliveryId(), leaseOwner, again ? "RETRYING" : "DEAD",
                        again ? now.plus(BACKOFF.get(ready.attempt() - 1)) : null, null, failed.providerStatus(),
                        failed.error(), null, now);
            }
        }
    }

    /** Whether {@code time} falls in the quiet window [start, end), which may span midnight. */
    static boolean quiet(LocalTime time, LocalTime start, LocalTime end) {
        if (start.equals(end)) {
            return false;
        }
        return start.isBefore(end)
                ? !time.isBefore(start) && time.isBefore(end)
                : !time.isBefore(start) || time.isBefore(end);
    }

    /** The next moment at {@code time} on or after {@code local}. */
    static Instant nextAt(ZonedDateTime local, LocalTime time) {
        ZonedDateTime candidate = local.toLocalDate().atTime(time).atZone(local.getZone());
        return (candidate.isAfter(local) ? candidate : candidate.plusDays(1)).toInstant();
    }

    /** An Indian mobile number as digits with country code ({@code 91} + 10 digits); {@code null} if unusable. */
    static String phone(String raw) {
        if (raw == null) {
            return null;
        }
        String digits = raw.replaceAll("\\D", "");
        if (digits.length() == 11 && digits.startsWith("0")) {
            digits = digits.substring(1);
        }
        if (digits.length() == 10 && "6789".indexOf(digits.charAt(0)) >= 0) {
            return "91" + digits;
        }
        if (digits.length() == 12 && digits.startsWith("91") && "6789".indexOf(digits.charAt(2)) >= 0) {
            return digits;
        }
        return null;
    }

    static String rupees(long paise) {
        return BigDecimal.valueOf(paise).divide(HUNDRED).setScale(2).toPlainString();
    }

    private static String truncate(String value) {
        return value == null || value.length() <= 500 ? value : value.substring(0, 500);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
