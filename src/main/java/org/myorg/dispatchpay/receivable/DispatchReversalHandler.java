package org.myorg.dispatchpay.receivable;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditSource;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.platform.outbox.OutboxEvent;
import org.myorg.dispatchpay.platform.outbox.OutboxEventHandler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * When a dispatch is reversed, flags every invoice that bills it for review. Amounts of a priced
 * invoice are never changed automatically: someone decides explicitly, for example with a credit
 * note, and then clears the flag. The dispatch's own invoice while still PRICE_PENDING owes nothing
 * yet, so its lines are just reduced to what is left. Runs in the outbox delivery transaction, once
 * per event.
 */
@Component
class DispatchReversalHandler implements OutboxEventHandler {

    private final ReceivableRepository repository;
    private final IssuedInvoices issued;
    private final AuditWriter audit;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    DispatchReversalHandler(ReceivableRepository repository, IssuedInvoices issued, AuditWriter audit,
            JsonMapper jsonMapper, Clock clock) {
        this.repository = repository;
        this.issued = issued;
        this.audit = audit;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "receivables.dispatch-reversed";
    }

    @Override
    public boolean supports(String eventType) {
        return "dispatch.reversed".equals(eventType);
    }

    @Override
    public void handle(OutboxEvent event) {
        JsonNode payload = jsonMapper.readTree(event.payload());
        JsonNode metadata = jsonMapper.readTree(event.metadata());
        UUID businessId = UUID.fromString(payload.get("businessId").asString());
        UUID dispatchId = UUID.fromString(payload.get("dispatchId").asString());
        UUID initiator = UUID.fromString(metadata.get("actorMembershipId").asString());
        String note = "Dispatch " + payload.get("number").asString() + " was "
                + (payload.get("fullyReversed").asBoolean() ? "reversed in full" : "partly reversed")
                + " (" + payload.get("reason").asString() + ")";
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Optional<UUID> adjusted = issued.reduceForReversal(businessId, initiator, dispatchId, note);
        for (UUID invoiceId : repository.invoicesOfDispatch(businessId, dispatchId)) {
            if (adjusted.isPresent() && adjusted.get().equals(invoiceId)) {
                continue;
            }
            repository.markNeedsReview(invoiceId, note, now);
            Map<String, AuditChange> changes = new LinkedHashMap<>();
            changes.put("reviewStatus", new AuditChange(null, ReviewStatus.NEEDS_REVIEW.name()));
            changes.put("reviewNote", new AuditChange(null, note));
            changes.put("reversalId", new AuditChange(null, payload.get("reversalId").asString()));
            audit.append(AuditEvent.system(businessId, initiator, AuditSource.SYSTEM, "invoice.review-flag",
                    Receivables.RESOURCE, invoiceId, changes));
        }
    }
}
