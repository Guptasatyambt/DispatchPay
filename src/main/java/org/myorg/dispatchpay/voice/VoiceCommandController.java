package org.myorg.dispatchpay.voice;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.myorg.dispatchpay.voice.VoiceCommandService.ClarificationAnswer;
import org.myorg.dispatchpay.voice.VoiceCommandService.NewVoiceCommand;
import org.myorg.dispatchpay.voice.VoiceCommandService.VoiceCommandView;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * M11: voice commands of the business selected with {@value BusinessAccess#HEADER}. A submitted
 * transcript is turned into a proposal in the background; nothing in the business changes until its
 * member confirms the current revision. Every command needs {@code VOICE_COMMAND_USE}, and only the
 * member who submitted it can see or act on it. Changes after submission require an
 * {@code Idempotency-Key}.
 */
@RestController
public class VoiceCommandController {

    /**
     * @param clientOperationId the client's id for this submission; resubmitting it returns the same command
     * @param transcript        the (edited) ASR text
     * @param locale            e.g. {@code hi-IN}, {@code en-IN}
     * @param capturedAt        when the member spoke, ISO-8601 with offset; the server's time when omitted
     *                          or more than 10 minutes off
     */
    public record SubmitRequest(@Size(max = VoiceCommandService.OPERATION_MAX) String clientOperationId,
            @Size(max = VoiceCommandService.TRANSCRIPT_MAX) String transcript, String locale, String capturedAt,
            @Size(max = VoiceCommandService.ASR_VERSION_MAX) String asrVersion) {
    }

    /** @param revision the revision the answers are for: the current one */
    public record ClarifyRequest(int revision,
            @Size(max = VoiceCommandService.ANSWERS_MAX) List<ClarificationAnswer> answers) {
    }

    /** @param hash the current revision's {@code proposal.hash} */
    @Schema(name = "VoiceConfirmRequest")
    public record ConfirmRequest(int revision, String hash) {
    }

    record ClarifyPayload(UUID businessId, UUID id, ClarifyRequest body) {
    }

    record ConfirmPayload(UUID businessId, UUID id, int revision, String hash) {
    }

    record CancelPayload(UUID businessId, UUID id) {
    }

    private final VoiceCommandService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public VoiceCommandController(VoiceCommandService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Submits a transcript ({@code 202}); poll {@code GET /v1/voice-commands/{id}} for the proposal.
     * The same {@code clientOperationId} returns the existing command; {@code 409} when it was used for
     * another transcript.
     */
    @PostMapping("/v1/voice-commands")
    ResponseEntity<VoiceCommandView> submit(@Valid @RequestBody SubmitRequest body, BusinessAccess access) {
        VoiceCommandView view = service.submit(access, toNewVoiceCommand(body));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(view);
    }

    /** The command of a submit request; offline sync parses its commands the same way (through a {@code *Requests} class: a public
     * non-endpoint method on a controller makes springdoc drop the summaries of all its endpoints). */
    static NewVoiceCommand toNewVoiceCommand(SubmitRequest body) {
        return new NewVoiceCommand(body.clientOperationId(), body.transcript(), body.locale(),
                capturedAt(body.capturedAt()), body.asrVersion());
    }

    /** Returns the command with its current proposal, or the live answer of a query. */
    @GetMapping("/v1/voice-commands/{id}")
    VoiceCommandView get(BusinessAccess access, @PathVariable String id) {
        return service.get(access, parse(id));
    }

    /**
     * Answers open items of the current revision with proposed candidate ids or values, making a new
     * revision. {@code 409 VERSION_CONFLICT} for a stale revision; {@code 422} for anything not proposed.
     */
    @PostMapping("/v1/voice-commands/{id}/clarifications")
    ResponseEntity<VoiceCommandView> clarify(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody ClarifyRequest body, BusinessAccess access) {
        UUID commandId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "voice-commands.clarify",
                idempotencyKey, new ClarifyPayload(access.businessId(), commandId, body));
        return idempotentExecutor
                .execute(request, VoiceCommandView.class,
                        () -> service.clarify(access, commandId, body.revision(), body.answers()))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Confirms the current revision, running its action once (orders and dispatches as drafts). A retry
     * returns the stored result. {@code 409 VERSION_CONFLICT} when the revision or hash is not current;
     * {@code 409 INVALID_VOICE_STATE} unless ready to confirm.
     */
    @PostMapping("/v1/voice-commands/{id}/confirm")
    ResponseEntity<VoiceCommandView> confirm(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, @Valid @RequestBody ConfirmRequest body, BusinessAccess access) {
        UUID commandId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "voice-commands.confirm",
                idempotencyKey, new ConfirmPayload(access.businessId(), commandId, body.revision(), body.hash()));
        return idempotentExecutor
                .execute(request, VoiceCommandView.class,
                        () -> service.confirm(access, commandId, body.revision(), body.hash()))
                .toResponse(HttpStatus.OK);
    }

    /**
     * Cancels a command that has not run. {@code 409 INVALID_VOICE_STATE} for an executed command:
     * reverse what it created in its own module instead.
     */
    @PostMapping("/v1/voice-commands/{id}/cancel")
    ResponseEntity<VoiceCommandView> cancel(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id, BusinessAccess access) {
        UUID commandId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "voice-commands.cancel",
                idempotencyKey, new CancelPayload(access.businessId(), commandId));
        return idempotentExecutor
                .execute(request, VoiceCommandView.class, () -> service.cancel(access, commandId))
                .toResponse(HttpStatus.OK);
    }

    private static java.time.Instant capturedAt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value.strip()).toInstant();
        } catch (DateTimeParseException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "capturedAt must be ISO-8601 with an offset, like 2026-12-10T09:30:00+05:30");
        }
    }

    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw VoiceCommandService.notFound();
        }
    }
}
