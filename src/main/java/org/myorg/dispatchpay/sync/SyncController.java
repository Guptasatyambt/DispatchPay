package org.myorg.dispatchpay.sync;

import java.util.List;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.sync.SyncCommandService.BatchResult;
import org.myorg.dispatchpay.sync.SyncCommandService.SyncCommand;
import org.myorg.dispatchpay.sync.SyncService.ChangesPage;
import org.myorg.dispatchpay.sync.SyncService.SnapshotPage;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Offline sync for the business selected with {@value BusinessAccess#HEADER}: queued commands up,
 * changes and snapshots down. Commands carry their own idempotency ids ({@code clientCommandId}), so
 * no {@code Idempotency-Key} header is used.
 */
@RestController
public class SyncController {

    @io.swagger.v3.oas.annotations.media.Schema(name = "SyncCommandsRequest")
    public record SubmitRequest(@NotNull @Size(min = 1, max = SyncCommandService.MAX_COMMANDS)
            List<SyncCommand> commands) {
    }

    private final SyncCommandService commandService;
    private final SyncService syncService;

    public SyncController(SyncCommandService commandService, SyncService syncService) {
        this.commandService = commandService;
        this.syncService = syncService;
    }

    /**
     * Applies queued commands in order, each on its own: {@code 200} with an outcome per command
     * ({@code ACCEPTED}, {@code REJECTED} or {@code CONFLICT}). Sending the batch again applies nothing twice.
     */
    @PostMapping("/v1/sync/commands")
    BatchResult submit(@RequestBody SubmitRequest body, BusinessAccess access) {
        return commandService.submit(access, body.commands());
    }

    /**
     * Returns the caller's changes after {@code cursor}, oldest first. {@code 410 RESYNC_REQUIRED} when
     * the cursor is older than the kept changes: download a snapshot instead.
     */
    @GetMapping("/v1/sync/changes")
    ChangesPage changes(@RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + SyncService.DEFAULT_LIMIT) int limit, BusinessAccess access) {
        return syncService.changes(access, cursor, limit);
    }

    /**
     * Returns a page of every record the caller may cache, pinned to the watermark of its first page;
     * pass {@code nextCursor} back until {@code done}, then follow {@code changesCursor} on the changes feed.
     */
    @GetMapping("/v1/sync/snapshot")
    SnapshotPage snapshot(@RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + SyncService.DEFAULT_LIMIT) int limit, BusinessAccess access) {
        return syncService.snapshot(access, cursor, limit);
    }
}
