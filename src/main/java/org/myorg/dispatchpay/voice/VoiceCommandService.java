package org.myorg.dispatchpay.voice;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.AccessService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.voice.ProposalResolver.Answer;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.CommandRow;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.NewCommand;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.NewRevision;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.Outcome;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.RevisionRow;
import org.myorg.dispatchpay.voice.VoiceIntentHandlers.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * M11.S01–S05: voice commands of the member who spoke them, in the business selected with
 * {@link BusinessAccess#HEADER}.
 *
 * <p>Submitting needs {@link Permission#VOICE_COMMAND_USE}; the member's current permissions decide
 * which intents the extraction may propose. A resubmitted client operation returns the same command.
 * The worker then proposes; the member answers open items (each answer a new revision, only with
 * proposed candidates, only on the current revision) and confirms the current revision by its hash.
 * Confirming re-checks the intent's permission and runs the allowlisted use case once: a retry
 * returns the stored result, and an executed command cannot be cancelled (it is reversed in its own
 * module). Only the member who submitted a command reads or acts on it.
 */
@Service
public class VoiceCommandService {

    public static final int OPERATION_MAX = 64;
    public static final int TRANSCRIPT_MAX = 2000;
    public static final int ASR_VERSION_MAX = 100;
    public static final int ANSWERS_MAX = 30;
    static final String RESOURCE = "voice_command";
    private static final Logger log = LoggerFactory.getLogger(VoiceCommandService.class);
    /** The locales the extraction contract accepts. */
    static final Set<String> LOCALES = Set.of("en-IN", "hi-IN", "as-IN", "bn-IN", "brx-IN", "doi-IN", "gu-IN",
            "kn-IN", "ks-IN", "kok-IN", "mai-IN", "ml-IN", "mni-IN", "mr-IN", "ne-IN", "or-IN", "pa-IN", "sa-IN",
            "sat-IN", "sd-IN", "ta-IN", "te-IN", "ur-IN");

    /**
     * @param capturedAt when the member spoke, from the device; replaced by the server's time when
     *                   missing or too far off
     */
    public record NewVoiceCommand(String clientOperationId, String transcript, String locale, Instant capturedAt,
            String asrVersion) {
    }

    /** @param candidateId for a {@code PICK} item; {@code value} for a {@code VALUE} item */
    public record ClarificationAnswer(String field, String candidateId, String value) {
    }

    /**
     * The current proposal.
     *
     * @param hash            echo it with {@code revision} to confirm
     * @param readyToConfirm  no open items left (for a query: answered)
     */
    public record ProposalView(int revision, String hash, String intent, Map<String, Proposal.Slot> slots,
            List<Proposal.OpenItem> openItems, boolean readyToConfirm, String provider, String modelVersion,
            String promptVersion, Instant createdAt) {
    }

    public record ResultView(String type, UUID id) {
    }

    /**
     * A voice command as its member sees it.
     *
     * @param transcript   {@code null} once purged by retention
     * @param answer       the live answer of an {@code ANSWERED} query
     * @param answerError  why the answer could not be read (e.g. {@code ACCESS_DENIED})
     * @param result       what an {@code EXECUTED} command created
     * @param expiresAt    until when it may still be extracted, clarified or confirmed
     */
    public record VoiceCommandView(
            UUID id,
            String clientOperationId,
            VoiceStatus status,
            String intent,
            String transcript,
            String locale,
            String asrVersion,
            Instant capturedAt,
            ProposalView proposal,
            List<String> detectedIntents,
            String unsupportedReason,
            String failureCode,
            String failureMessage,
            Object answer,
            String answerError,
            ResultView result,
            Instant expiresAt,
            Instant createdAt,
            Instant updatedAt) {
    }

    private final VoiceCommandRepository repository;
    private final VoiceProcessor processor;
    private final ProposalResolver resolver;
    private final VoiceIntentHandlers handlers;
    private final VoiceProperties properties;
    private final AuditWriter audit;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public VoiceCommandService(VoiceCommandRepository repository, VoiceProcessor processor, ProposalResolver resolver,
            VoiceIntentHandlers handlers, VoiceProperties properties, AuditWriter audit, JsonMapper jsonMapper,
            Clock clock) {
        this.repository = repository;
        this.processor = processor;
        this.resolver = resolver;
        this.handlers = handlers;
        this.properties = properties;
        this.audit = audit;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    // --- S01 submit -------------------------------------------------------------------------------

    /** Records the command for the worker; the same client operation returns the existing command. */
    @Transactional
    public VoiceCommandView submit(BusinessAccess access, NewVoiceCommand command) {
        access.require(Permission.VOICE_COMMAND_USE);
        String operation = command.clientOperationId() == null ? null : command.clientOperationId().strip();
        if (operation == null || operation.isEmpty() || operation.length() > OPERATION_MAX) {
            throw invalid("clientOperationId is required, at most " + OPERATION_MAX + " characters");
        }
        String transcript = command.transcript() == null ? null : command.transcript().strip();
        if (transcript == null || transcript.isEmpty() || transcript.length() > TRANSCRIPT_MAX) {
            throw invalid("transcript is required, at most " + TRANSCRIPT_MAX + " characters");
        }
        if (command.locale() == null || !LOCALES.contains(command.locale())) {
            throw invalid("locale must be one of " + LOCALES.stream().sorted().toList());
        }
        String asrVersion = command.asrVersion() == null || command.asrVersion().isBlank() ? null
                : command.asrVersion().strip();
        if (asrVersion != null && asrVersion.length() > ASR_VERSION_MAX) {
            throw invalid("asrVersion must be at most " + ASR_VERSION_MAX + " characters");
        }
        UUID businessId = access.businessId();
        var existing = repository.findByOperation(businessId, access.membershipId(), operation);
        if (existing.isPresent()) {
            return replay(access, existing.get(), transcript);
        }
        List<String> allowed = VoiceIntent.allowedFor(access).stream().map(Enum::name).toList();
        if (allowed.isEmpty()) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "None of the actions voice can propose is permitted");
        }
        Instant now = now();
        Instant device = command.capturedAt() == null ? null : command.capturedAt().truncatedTo(ChronoUnit.MICROS);
        Instant capturedAt = device != null && Duration.between(device, now).abs().compareTo(properties.maxClockSkew()) <= 0
                ? device : now;
        boolean enabled = properties.extractionEnabled();
        UUID id = UUID.randomUUID();
        try {
            log.info(String.valueOf(enabled));
            repository.insert(new NewCommand(id, businessId, access.membershipId(), operation, transcript,
                    command.locale(), asrVersion, capturedAt, device, allowed,
                    enabled ? VoiceStatus.RECEIVED : VoiceStatus.FAILED, enabled ? null : "EXTRACTION_DISABLED",
                    enabled ? null : "Voice extraction is turned off; enter the command manually",
                    now.plus(properties.extractionTtl())), now);
        } catch (DuplicateKeyException concurrentSubmit) {
            return replay(access, repository.findByOperation(businessId, access.membershipId(), operation)
                    .orElseThrow(), transcript);
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "voice-command.submit", RESOURCE, id, Map.of(
                "clientOperationId", new AuditChange(null, operation),
                "locale", new AuditChange(null, command.locale()),
                "allowedIntents", new AuditChange(null, allowed))));
        return view(access, repository.find(businessId, id).orElseThrow());
    }

    private VoiceCommandView replay(BusinessAccess access, CommandRow existing, String transcript) {
        if (existing.transcript() != null && !existing.transcript().equals(transcript)) {
            throw new ApiException(ErrorCode.CONFLICT,
                    "clientOperationId was already used for a different transcript");
        }
        return view(access, existing);
    }

    // --- S02 read ---------------------------------------------------------------------------------

    /**
     * The command with its current proposal; an answered query carries its live answer. Not one
     * transaction: the answer is read by the domain services with the reader's access, and a refused
     * read is reported as {@code answerError}.
     */
    public VoiceCommandView get(BusinessAccess access, UUID id) {
        access.require(Permission.VOICE_COMMAND_USE);
        return view(access, own(access, id), true);
    }

    // --- S03 clarify ------------------------------------------------------------------------------

    /** Answers open items of the current revision, making the next revision. */
    @Transactional(propagation = Propagation.MANDATORY)
    public VoiceCommandView clarify(BusinessAccess access, UUID id, int revision, List<ClarificationAnswer> answers) {
        access.require(Permission.VOICE_COMMAND_USE);
        if (answers != null && answers.size() > ANSWERS_MAX) {
            throw invalid("answers: at most " + ANSWERS_MAX);
        }
        CommandRow command = lockOwn(access, id);
        Instant now = now();
        requireLive(command, now, Set.of(VoiceStatus.NEEDS_CLARIFICATION, VoiceStatus.READY_TO_CONFIRM), "clarified");
        requireCurrent(command, revision);
        Proposal current = proposal(command);
        Proposal next = resolver.clarify(current, answers == null ? List.of() : answers.stream()
                .map(answer -> answer == null ? null : new Answer(answer.field(), answer.candidateId(), answer.value()))
                .toList(), processor.context(command, now));
        String json = jsonMapper.writeValueAsString(next);
        int nextRevision = command.currentRevision() + 1;
        repository.insertRevision(command.businessId(), id, new NewRevision(nextRevision, "CLARIFICATION", json,
                VoiceProcessor.sha256(json), null, null, null, null, null, null, access.membershipId()), now);
        VoiceIntent intent = VoiceIntent.valueOf(command.intent());
        repository.applyOutcome(id, new Outcome(VoiceProcessor.statusOf(intent, next), null, nextRevision, null, null,
                null, null, null), now);
        audit.append(AuditEvent.manual(command.businessId(), access.membershipId(), "voice-command.clarify", RESOURCE,
                id, Map.of("revision", new AuditChange(command.currentRevision(), nextRevision))));
        return view(access, repository.find(command.businessId(), id).orElseThrow());
    }

    // --- S04 confirm ------------------------------------------------------------------------------

    /**
     * Runs the current revision's use case once. Inside the idempotent command's transaction: the
     * domain change and the command's {@code EXECUTED} state commit together.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public VoiceCommandView confirm(BusinessAccess access, UUID id, int revision, String hash) {
        access.require(Permission.VOICE_COMMAND_USE);
        if (hash == null || hash.isBlank()) {
            throw invalid("hash is required: the current revision's hash");
        }
        CommandRow command = lockOwn(access, id);
        if (command.status() == VoiceStatus.EXECUTED) {
            if (command.executedRevision() == revision
                    && repository.findRevision(id, revision).map(found -> found.proposalHash().equals(hash))
                    .orElse(false)) {
                return view(access, command);
            }
            throw new ApiException(ErrorCode.INVALID_VOICE_STATE, "The command was already executed");
        }
        Instant now = now();
        requireLive(command, now, Set.of(VoiceStatus.READY_TO_CONFIRM), "confirmed");
        requireCurrent(command, revision);
        RevisionRow stored = repository.findRevision(id, revision).orElseThrow();
        if (!stored.proposalHash().equals(hash)) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT, "hash does not match the current revision");
        }
        Proposal proposal = jsonMapper.readValue(stored.proposal(), Proposal.class);
        VoiceIntent intent = VoiceIntent.valueOf(command.intent());
        access.require(intent.permission);
        Result result = handlers.execute(access, intent, proposal);
        repository.markExecuted(id, revision, result.type(), result.id(), now);
        audit.append(AuditEvent.manual(command.businessId(), access.membershipId(), "voice-command.confirm", RESOURCE,
                id, Map.of(
                        "status", new AuditChange(command.status().name(), VoiceStatus.EXECUTED.name()),
                        "revision", new AuditChange(null, revision),
                        "intent", new AuditChange(null, intent.name()),
                        "result", new AuditChange(null, Map.of("type", result.type(), "id", result.id().toString())))));
        return view(access, repository.find(command.businessId(), id).orElseThrow());
    }

    // --- S05 cancel -------------------------------------------------------------------------------

    /** Cancels a command that has not run; cancelling again changes nothing. */
    @Transactional(propagation = Propagation.MANDATORY)
    public VoiceCommandView cancel(BusinessAccess access, UUID id) {
        access.require(Permission.VOICE_COMMAND_USE);
        CommandRow command = lockOwn(access, id);
        switch (command.status()) {
            case CANCELLED -> {
                return view(access, command);
            }
            case EXECUTED -> throw new ApiException(ErrorCode.INVALID_VOICE_STATE, "The command was executed;"
                    + " cancelling it cannot undo that. Reverse the " + command.resultType() + " in its own module");
            case RECEIVED, NEEDS_CLARIFICATION, READY_TO_CONFIRM -> {
                Instant now = now();
                repository.applyOutcome(id, new Outcome(VoiceStatus.CANCELLED, null, null, command.detectedIntents(),
                        command.unsupportedReason(), null, null, null), now);
                audit.append(AuditEvent.manual(command.businessId(), access.membershipId(), "voice-command.cancel",
                        RESOURCE, id, Map.of("status", new AuditChange(command.status().name(),
                                VoiceStatus.CANCELLED.name()))));
                return view(access, repository.find(command.businessId(), id).orElseThrow());
            }
            default -> throw new ApiException(ErrorCode.INVALID_VOICE_STATE, "The command is " + command.status()
                    + " and cannot be cancelled");
        }
    }

    // --- helpers ----------------------------------------------------------------------------------

    private CommandRow own(BusinessAccess access, UUID id) {
        return repository.find(access.businessId(), id)
                .filter(command -> command.membershipId().equals(access.membershipId()))
                .orElseThrow(VoiceCommandService::notFound);
    }

    private CommandRow lockOwn(BusinessAccess access, UUID id) {
        return repository.lock(access.businessId(), id)
                .filter(command -> command.membershipId().equals(access.membershipId()))
                .orElseThrow(VoiceCommandService::notFound);
    }

    private static void requireLive(CommandRow command, Instant now, Set<VoiceStatus> allowed, String action) {
        if (!allowed.contains(command.status())) {
            throw new ApiException(ErrorCode.INVALID_VOICE_STATE, "The command is " + command.status()
                    + " and cannot be " + action);
        }
        if (command.expiresAt().isBefore(now)) {
            throw new ApiException(ErrorCode.INVALID_VOICE_STATE, "The proposal expired; say the command again");
        }
    }

    private static void requireCurrent(CommandRow command, int revision) {
        if (revision != command.currentRevision()) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT, "revision " + revision + " is not the current revision "
                    + command.currentRevision());
        }
    }

    private Proposal proposal(CommandRow command) {
        RevisionRow row = repository.findRevision(command.id(), command.currentRevision()).orElseThrow();
        return jsonMapper.readValue(row.proposal(), Proposal.class);
    }

    private VoiceCommandView view(BusinessAccess access, CommandRow command) {
        return view(access, command, false);
    }

    /** @param withAnswer read an answered query's live answer (only outside a write transaction) */
    private VoiceCommandView view(BusinessAccess access, CommandRow command, boolean withAnswer) {
        ProposalView proposalView = null;
        Object answer = null;
        String answerError = null;
        if (command.currentRevision() > 0) {
            RevisionRow first = repository.findRevision(command.id(), 1).orElseThrow();
            RevisionRow row = command.currentRevision() == 1 ? first
                    : repository.findRevision(command.id(), command.currentRevision()).orElseThrow();
            Proposal proposal = jsonMapper.readValue(row.proposal(), Proposal.class);
            proposalView = new ProposalView(row.revision(), row.proposalHash(), proposal.intent(), proposal.slots(),
                    proposal.openItems(), proposal.ready(), first.provider(), first.modelVersion(),
                    first.promptVersion(), row.createdAt());
            if (withAnswer && command.status() == VoiceStatus.ANSWERED) {
                try {
                    answer = handlers.answer(access, VoiceIntent.valueOf(command.intent()), proposal);
                } catch (ApiException e) {
                    answerError = e.code().name();
                }
            }
        }
        return new VoiceCommandView(command.id(), command.clientOperationId(), command.status(), command.intent(),
                command.transcript(), command.locale(), command.asrVersion(), command.capturedAt(), proposalView,
                command.detectedIntents(), command.unsupportedReason(), command.failureCode(),
                command.failureMessage(), answer, answerError,
                command.resultType() == null ? null : new ResultView(command.resultType(), command.resultId()),
                command.status().ended() ? null : command.expiresAt(), command.createdAt(), command.updatedAt());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Voice command not found");
    }
}
