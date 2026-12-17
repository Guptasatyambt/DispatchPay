package org.myorg.dispatchpay.sync;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.myorg.dispatchpay.catalog.ProductService;
import org.myorg.dispatchpay.customer.CustomerService;
import org.myorg.dispatchpay.dispatch.DispatchService;
import org.myorg.dispatchpay.dispatch.ReturnService;
import org.myorg.dispatchpay.godown.GodownService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.order.OrderService;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.sync.SyncRepository.ChangeRow;
import org.springframework.stereotype.Service;

/**
 * What an offline device downloads (M12.S02, S03): the records it may cache, as an ordered feed of
 * changes since its cursor, or as a paged snapshot pinned to a watermark when it has no usable cursor.
 * Everything is the caller's view: their business, their godown scope, and only the types their
 * permissions let them read. Each change carries the record's current state, or a tombstone when it
 * was deleted or left the caller's view. A change to the caller's own permissions or godown scope
 * arrives as {@code SCOPE_CHANGED}: the device drops its cache and takes a fresh snapshot.
 */
@Service
public class SyncService {

    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 200;

    public enum ChangeOp {
        UPSERT, DELETE, SCOPE_CHANGED
    }

    /**
     * One record to store ({@code UPSERT}, with {@code data}) or drop ({@code DELETE}); or
     * {@code SCOPE_CHANGED} (no type or id): drop the whole cache and resync from a snapshot.
     *
     * @param data the record as its own GET endpoint returns it
     */
    public record SyncChange(SyncEntity type, UUID id, ChangeOp op, Object data) {
    }

    /**
     * @param nextCursor pass back as {@code cursor}; it moves on even when nothing was returned
     * @param hasMore    more changes are already waiting: ask again right away
     */
    public record ChangesPage(List<SyncChange> changes, String nextCursor, boolean hasMore) {
    }

    /**
     * @param nextCursor    pass back as {@code cursor} for the next page; {@code null} once done
     * @param changesCursor when done, the cursor of {@code GET /v1/sync/changes}: it picks up every
     *                      change since the snapshot started
     */
    public record SnapshotPage(List<SyncChange> items, String nextCursor, boolean done, String changesCursor) {
    }

    private final SyncRepository repository;
    private final GodownService godowns;
    private final ProductService products;
    private final CustomerService customers;
    private final OrderService orders;
    private final DispatchService dispatches;
    private final ReturnService returns;

    public SyncService(SyncRepository repository, GodownService godowns, ProductService products,
            CustomerService customers, OrderService orders, DispatchService dispatches, ReturnService returns) {
        this.repository = repository;
        this.godowns = godowns;
        this.products = products;
        this.customers = customers;
        this.orders = orders;
        this.dispatches = dispatches;
        this.returns = returns;
    }

    // --- S02 changes ------------------------------------------------------------------------------

    /**
     * The caller's changes after {@code cursor}, oldest first. Without a cursor the feed starts at the
     * business's first change; a cursor older than the retained log is {@code 410 RESYNC_REQUIRED}.
     * Not one transaction: each record is read by its own service (a record out of view must not
     * roll anything back), and reading the counter before the log keeps the page consistent.
     */
    public ChangesPage changes(BusinessAccess access, String cursor, int limit) {
        int size = limit(limit);
        UUID businessId = access.businessId();
        long after = cursor == null || cursor.isBlank() ? 0 : decodeSeq(cursor);
        long pruned = repository.prunedThrough(businessId);
        if (after < pruned) {
            throw new ApiException(ErrorCode.RESYNC_REQUIRED,
                    "This cursor is older than the kept changes; download a snapshot from GET /v1/sync/snapshot");
        }
        // Read the counter first: every change numbered up to it has committed and is visible below.
        long through = repository.lastSeq(businessId);
        Set<SyncEntity> types = readable(access);
        List<ChangeRow> rows = repository.changes(businessId, access.membershipId(), after, through,
                types.stream().map(Enum::name).toList(),
                types.stream().filter(type -> !type.godownScoped).map(Enum::name).toList(),
                access.godownScope().all(), access.godownScope().godownIds(), size);
        for (ChangeRow row : rows) {
            if ("SCOPE".equals(row.type())) {
                return new ChangesPage(List.of(new SyncChange(null, null, ChangeOp.SCOPE_CHANGED, null)),
                        encodeSeq(row.seq()), false);
            }
        }
        boolean more = rows.size() == size;
        Map<String, ChangeRow> latest = new LinkedHashMap<>();
        for (ChangeRow row : rows) {
            latest.remove(row.type() + ":" + row.id());
            latest.put(row.type() + ":" + row.id(), row);
        }
        List<SyncChange> changes = new ArrayList<>();
        for (ChangeRow row : latest.values()) {
            SyncEntity type = SyncEntity.valueOf(row.type());
            Optional<Object> data = "DELETE".equals(row.op()) ? Optional.empty() : load(access, type, row.id());
            changes.add(data.map(record -> new SyncChange(type, row.id(), ChangeOp.UPSERT, record))
                    .orElseGet(() -> new SyncChange(type, row.id(), ChangeOp.DELETE, null)));
        }
        long next = more ? rows.getLast().seq() : Math.max(after, through);
        return new ChangesPage(changes, encodeSeq(next), more);
    }

    // --- S03 snapshot -----------------------------------------------------------------------------

    /**
     * A page of everything the caller can see, type by type in {@link SyncEntity} order and by id
     * within a type. The first call (no cursor) pins a watermark; the cursor carries it with the
     * position, so an interrupted snapshot resumes where it stopped. Pages only read, so resuming
     * never repeats a business effect; records changed meanwhile also come through the changes feed
     * from {@code changesCursor}, so nothing is missed.
     */
    public SnapshotPage snapshot(BusinessAccess access, String cursor, int limit) {
        int size = limit(limit);
        UUID businessId = access.businessId();
        Position position = cursor == null || cursor.isBlank()
                ? new Position(repository.lastSeq(businessId), 0, null)
                : decodePosition(cursor);
        if (position.watermark() < repository.prunedThrough(businessId)) {
            throw new ApiException(ErrorCode.RESYNC_REQUIRED,
                    "This snapshot is older than the kept changes; start a new one without a cursor");
        }
        Set<SyncEntity> types = readable(access);
        SyncEntity[] all = SyncEntity.values();
        List<SyncChange> items = new ArrayList<>();
        int typeIndex = position.typeIndex();
        UUID afterId = position.afterId();
        while (typeIndex < all.length && items.size() < size) {
            SyncEntity type = all[typeIndex];
            if (!types.contains(type)) {
                typeIndex++;
                afterId = null;
                continue;
            }
            int wanted = size - items.size();
            List<UUID> ids = repository.ids(type, businessId, access.godownScope().all(),
                    access.godownScope().godownIds(), afterId, wanted);
            for (UUID id : ids) {
                load(access, type, id).ifPresent(record -> items.add(new SyncChange(type, id, ChangeOp.UPSERT,
                        record)));
                afterId = id;
            }
            if (ids.size() < wanted) {
                typeIndex++;
                afterId = null;
            }
        }
        boolean done = typeIndex >= all.length;
        return new SnapshotPage(items, done ? null : encodePosition(new Position(position.watermark(), typeIndex,
                afterId)), done, done ? encodeSeq(position.watermark()) : null);
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** The types the caller may read; godowns always (their scope is the filter). */
    static Set<SyncEntity> readable(BusinessAccess access) {
        Set<SyncEntity> types = EnumSet.of(SyncEntity.GODOWN);
        if (access.has(Permission.PRODUCT_READ)) {
            types.add(SyncEntity.PRODUCT);
        }
        if (access.has(Permission.CUSTOMER_READ)) {
            types.add(SyncEntity.CUSTOMER);
        }
        if (access.has(Permission.ORDER_READ)) {
            types.add(SyncEntity.ORDER);
        }
        if (access.has(Permission.DISPATCH_READ)) {
            types.add(SyncEntity.DISPATCH);
            types.add(SyncEntity.RETURN);
        }
        return types;
    }

    /** The record as the caller sees it now; empty when it is gone or outside their view. */
    private Optional<Object> load(BusinessAccess access, SyncEntity type, UUID id) {
        return switch (type) {
            case GODOWN -> godowns.find(access, id).map(Object.class::cast);
            case PRODUCT -> visible(() -> products.get(access, id));
            case CUSTOMER -> visible(() -> customers.get(access, id));
            case ORDER -> visible(() -> orders.get(access, id));
            case DISPATCH -> visible(() -> dispatches.get(access, id));
            case RETURN -> visible(() -> returns.get(access, id));
        };
    }

    private static Optional<Object> visible(Supplier<Object> read) {
        try {
            return Optional.of(read.get());
        } catch (ApiException e) {
            if (e.code() == ErrorCode.NOT_FOUND || e.code() == ErrorCode.ACCESS_DENIED) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private static int limit(int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "limit must be between 1 and " + MAX_LIMIT);
        }
        return limit;
    }

    // --- cursors ----------------------------------------------------------------------------------

    /** Where a snapshot stands: its watermark, the type being paged and the last id returned of it. */
    record Position(long watermark, int typeIndex, UUID afterId) {
    }

    static String encodeSeq(long seq) {
        return encode("c1:" + seq);
    }

    static long decodeSeq(String cursor) {
        String raw = decode(cursor);
        try {
            if (!raw.startsWith("c1:")) {
                throw new IllegalArgumentException();
            }
            long seq = Long.parseLong(raw.substring(3));
            if (seq < 0) {
                throw new IllegalArgumentException();
            }
            return seq;
        } catch (IllegalArgumentException e) {
            throw invalidCursor();
        }
    }

    static String encodePosition(Position position) {
        return encode("s1:" + position.watermark() + ":" + position.typeIndex() + ":"
                + (position.afterId() == null ? "" : position.afterId()));
    }

    static Position decodePosition(String cursor) {
        String[] parts = decode(cursor).split(":", -1);
        try {
            if (parts.length != 4 || !"s1".equals(parts[0])) {
                throw new IllegalArgumentException();
            }
            int typeIndex = Integer.parseInt(parts[2]);
            if (typeIndex < 0 || typeIndex > SyncEntity.values().length) {
                throw new IllegalArgumentException();
            }
            return new Position(Long.parseLong(parts[1]), typeIndex,
                    parts[3].isEmpty() ? null : UUID.fromString(parts[3]));
        } catch (IllegalArgumentException e) {
            throw invalidCursor();
        }
    }

    private static String encode(String raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String cursor) {
        try {
            return new String(Base64.getUrlDecoder().decode(cursor.strip()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalidCursor();
        }
    }

    private static ApiException invalidCursor() {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "cursor is invalid");
    }
}
