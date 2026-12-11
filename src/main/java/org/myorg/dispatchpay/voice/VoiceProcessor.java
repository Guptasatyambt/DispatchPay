package org.myorg.dispatchpay.voice;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.myorg.dispatchpay.voice.ExtractionClient.ExtractionFailure;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.CommandRow;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.NewRevision;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.Outcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The transactional steps of the voice worker: claiming a command, and recording an extraction's
 * answer or failure. Its only writes are the command, its proposal revision and the attempt log:
 * nothing in the business changes here, whatever the extraction says.
 */
@Component
class VoiceProcessor {

    private static final Logger log = LoggerFactory.getLogger(VoiceProcessor.class);

    private final VoiceCommandRepository repository;
    private final ProposalResolver resolver;
    private final VoiceProperties properties;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    VoiceProcessor(VoiceCommandRepository repository, ProposalResolver resolver, VoiceProperties properties,
            JsonMapper jsonMapper, Clock clock) {
        this.repository = repository;
        this.resolver = resolver;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    @Transactional
    public Optional<CommandRow> claimNext(UUID leaseOwner) {
        Instant now = now();
        return repository.claimNext(leaseOwner, now, now.plus(properties.lease()));
    }

    @Transactional
    public int expire() {
        return repository.expire(now());
    }

    /** Records a 200 answer: a proposal revision, or why there is none. */
    @Transactional
    public void accept(CommandRow claimed, UUID leaseOwner, String raw, long latencyMs, String correlationId) {
        Optional<CommandRow> locked = repository.lockLeased(claimed.id(), leaseOwner);
        if (locked.isEmpty()) {
            return; // cancelled, expired or taken over meanwhile
        }
        CommandRow command = locked.get();
        Instant now = now();
        repository.insertAttempt(command.id(), command.attempts(), true, 200, null, null, latencyMs, correlationId, now);
        ExtractionContract.Response response;
        try {
            response = ExtractionContract.STRICT.readValue(raw, ExtractionContract.Response.class);
        } catch (JacksonException e) {
            fail(command, "CONTRACT_MISMATCH", "The extraction answer does not match contract v1", now);
            return;
        }
        if (!command.id().equals(response.requestId())
                || !ExtractionContract.SCHEMA_VERSION.equals(response.schemaVersion())) {
            fail(command, "CONTRACT_MISMATCH", "The extraction answer is for another request or schema", now);
            return;
        }
        switch (response.status() == null ? "" : response.status()) {
            case "NEEDS_SPLIT" -> repository.applyOutcome(command.id(), new Outcome(VoiceStatus.NEEDS_SPLIT, null, null,
                    response.detectedIntents(), null, null, null, null), now);
            case "UNSUPPORTED" -> repository.applyOutcome(command.id(), new Outcome(VoiceStatus.UNSUPPORTED, null,
                    null, null, response.unsupportedReason(), null, null, null), now);
            case "OK" -> propose(command, response, raw, now);
            default -> fail(command, "CONTRACT_MISMATCH", "Unknown extraction status " + response.status(), now);
        }
    }

    private void propose(CommandRow command, ExtractionContract.Response response, String raw, Instant now) {
        Optional<VoiceIntent> intent = VoiceIntent.parse(response.intent())
                .filter(found -> command.allowedIntents().contains(found.name()));
        if (intent.isEmpty() || response.fields() == null) {
            repository.applyOutcome(command.id(), new Outcome(VoiceStatus.UNSUPPORTED, null, null, null,
                    "INTENT_NOT_ALLOWED", null, null, null), now);
            return;
        }
        Proposal proposal;
        try {
            proposal = resolver.fromExtraction(intent.get(), response.fields(), response.ambiguities(),
                    context(command, now));
        } catch (JacksonException | IllegalArgumentException | ArithmeticException e) {
            fail(command, "CONTRACT_MISMATCH", "The extraction fields do not match contract v1", now);
            return;
        }
        ExtractionContract.Metadata metadata = response.metadata();
        String json = jsonMapper.writeValueAsString(proposal);
        repository.insertRevision(command.businessId(), command.id(), new NewRevision(1, "EXTRACTION", json,
                sha256(json), raw, response.schemaVersion(), metadata == null ? null : metadata.provider(),
                metadata == null ? null : metadata.modelVersion(), metadata == null ? null : metadata.promptVersion(),
                metadata == null ? null : metadata.latencyMs(), null), now);
        VoiceStatus status = statusOf(intent.get(), proposal);
        repository.applyOutcome(command.id(), new Outcome(status, intent.get().name(), 1, null, null, null, null,
                status.ended() ? null : now.plus(properties.proposalTtl())), now);
    }

    /** Records a failed call: retried later when retryable and time allows, otherwise the command fails. */
    @Transactional
    public void reject(CommandRow claimed, UUID leaseOwner, ExtractionFailure failure, long latencyMs,
            String correlationId) {
        Optional<CommandRow> locked = repository.lockLeased(claimed.id(), leaseOwner);
        if (locked.isEmpty()) {
            return;
        }
        CommandRow command = locked.get();
        Instant now = now();
        repository.insertAttempt(command.id(), command.attempts(), false, failure.httpStatus(), failure.code(),
                failure.retryable(), latencyMs, correlationId, now);
        if (failure.retryable() && command.attempts() < properties.maxAttempts()) {
            Instant next = now.plus(properties.backoff().get(command.attempts() - 1));
            if (next.isBefore(command.expiresAt())) {
                repository.retryAt(command.id(), next, now);
                return;
            }
        }
        log.warn("Voice command {} extraction failed: {} (attempt {})", command.id(), failure.code(),
                command.attempts());
        fail(command, failure.code(), failure.getMessage(), now);
    }

    private void fail(CommandRow command, String code, String message, Instant now) {
        repository.applyOutcome(command.id(), new Outcome(VoiceStatus.FAILED, null, null, null, null, code, message,
                null), now);
    }

    // --- shared with the service ------------------------------------------------------------------

    /** Ready proposals of queries are answered; others wait for confirmation; open ones for answers. */
    static VoiceStatus statusOf(VoiceIntent intent, Proposal proposal) {
        if (!proposal.ready()) {
            return VoiceStatus.NEEDS_CLARIFICATION;
        }
        return intent.query ? VoiceStatus.ANSWERED : VoiceStatus.READY_TO_CONFIRM;
    }

    ProposalResolver.Context context(CommandRow command, Instant now) {
        ZoneId zone = ZoneId.of(repository.businessTimezone(command.businessId()));
        return new ProposalResolver.Context(command.businessId(), zone.getId(),
                LocalDate.ofInstant(command.capturedAt(), zone), LocalDate.ofInstant(now, zone));
    }

    static String sha256(String json) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(json.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Hint unit codes the contract accepts. */
    static final List<String> CONTRACT_UNITS = List.of("PCS", "PAIR", "DOZEN", "G", "KG", "QUINTAL", "TONNE", "ML", "L",
            "M", "BOX", "CARTON", "PACK", "BAG", "BUNDLE", "ROLL", "BOTTLE", "CAN", "SET");

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
