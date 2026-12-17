package org.myorg.dispatchpay.audit;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.myorg.dispatchpay.platform.web.CorrelationId;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Appends audit events in the caller's mutation transaction and fails if there is none, so an
 * event exists exactly when its mutation commits. The request's correlation id is attached; an
 * action applied from an offline command ({@link SyncAuditContext}) is marked SYNC with its timing.
 */
@Component
public class AuditWriter {

    private final AuditRepository repository;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public AuditWriter(AuditRepository repository, JsonMapper jsonMapper, Clock clock) {
        this.repository = repository;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID append(AuditEvent mutation) {
        AuditEvent event = SyncAuditContext.current().map(sync -> synced(mutation, sync)).orElse(mutation);
        UUID id = UUID.randomUUID();
        repository.insert(id, event, jsonMapper.writeValueAsString(AuditRedaction.redact(event.changes())),
                CorrelationId.current().orElse(null), clock.instant());
        return id;
    }

    /** A member's action applied from an offline command: source SYNC, with the device's timing. */
    private static AuditEvent synced(AuditEvent event, SyncAuditContext sync) {
        Map<String, AuditChange> changes = new LinkedHashMap<>(event.changes());
        changes.put("syncCommandId", new AuditChange(null, sync.clientCommandId()));
        changes.put("occurredAt", new AuditChange(null, sync.occurredAt() == null ? null : sync.occurredAt().toString()));
        changes.put("receivedAt", new AuditChange(null, sync.receivedAt().toString()));
        AuditSource source = event.source() == AuditSource.MANUAL ? AuditSource.SYNC : event.source();
        return new AuditEvent(event.businessId(), event.actor(), event.initiatorMembershipId(),
                event.approverMembershipId(), source, event.action(), event.resourceType(), event.resourceId(), changes);
    }
}
