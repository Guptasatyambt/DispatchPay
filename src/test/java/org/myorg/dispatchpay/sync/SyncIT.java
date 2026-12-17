package org.myorg.dispatchpay.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M12.S01 gate: a retried batch does not duplicate earlier successes; a stale stock command conflicts.
 * M12.S02 gate: no change leaks across businesses; a revoked godown disappears from the worker's cache.
 * M12.S03 gate: an interrupted snapshot resumes without gaps or duplicate business effects.
 */
class SyncIT extends IntegrationTest {

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID shop;
    private UUID ram;
    private UUID soap;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn("owner@example.test");
        businessId = iam.createBusiness(owner, "Sharma Traders");
        main = create("/v1/godowns", "{\"name\":\"Main Godown\"}");
        shop = create("/v1/godowns", "{\"name\":\"Shop\"}");
        ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\"}");
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
    }

    // --- S01 commands -----------------------------------------------------------------------------

    @Test
    void aRetriedBatchAppliesEveryCommandOnce() throws Exception {
        UUID order = UUID.randomUUID();
        UUID dispatch = UUID.randomUUID();
        String batch = commands(
                command("c-inward-0001", "STOCK_INWARD", null, "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\""
                        + soap + "\",\"quantity\":\"20\"}]}"),
                command("c-order-0001", "ORDER_DRAFT_CREATE", null, orderPayload(order, main, "5")),
                command("c-order-0002", "ORDER_DRAFT_UPDATE", 0L, "{\"orderId\":\"" + order + "\",\"note\":\"call first\"}"),
                command("c-disp-0001", "DISPATCH_DRAFT_CREATE", null, "{\"id\":\"" + dispatch + "\",\"customerId\":\""
                        + ram + "\",\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                        + "\",\"quantity\":\"4\"}]}"),
                command("c-disp-0002", "DISPATCH_CONFIRM", 0L, "{\"dispatchId\":\"" + dispatch + "\"}"),
                command("c-bad-00001", "ORDER_DRAFT_CREATE", null, "{\"customerId\":\"" + ram + "\"}"));

        JsonNode first = submit(batch);
        assertThat(statuses(first)).containsExactly("ACCEPTED", "ACCEPTED", "ACCEPTED", "ACCEPTED", "ACCEPTED",
                "REJECTED");
        assertThat(first.at("/results/1/resourceId").asString()).isEqualTo(order.toString());
        assertThat(first.at("/results/2/result/note").asString()).isEqualTo("call first");
        assertThat(first.at("/results/4/result/status").asString()).isEqualTo("CONFIRMED");
        assertThat(first.at("/results/5/error/code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(get("/v1/orders/" + order).get("note").asString()).isEqualTo("call first");
        // The device's timing is in the audit trail.
        assertThat(jdbc.sql("SELECT source FROM audit_event WHERE action = 'order.create'").query(String.class).single())
                .isEqualTo("SYNC");
        assertThat(jdbc.sql("SELECT changes -> 'occurredAt' ->> 'after' FROM audit_event WHERE action = 'order.create'")
                .query(String.class).single()).isEqualTo("2026-12-16T09:30:00Z");

        long movements = count("stock_movement");
        long audits = count("audit_event");
        JsonNode again = submit(batch);
        assertThat(statuses(again)).containsExactly("ACCEPTED", "ACCEPTED", "ACCEPTED", "ACCEPTED", "ACCEPTED",
                "REJECTED");
        for (int i = 0; i < 5; i++) {
            assertThat(again.at("/results/" + i + "/replayed").asBoolean()).isTrue();
        }
        assertThat(count("stock_movement")).isEqualTo(movements);
        assertThat(count("sales_order")).isEqualTo(1);
        assertThat(count("dispatch")).isEqualTo(1);
        assertThat(count("audit_event")).isEqualTo(audits);
        // Same id, other content: the id is refused rather than reused.
        assertThat(submit(commands(command("c-order-0001", "ORDER_DRAFT_CREATE", null, orderPayload(order, main, "9"))))
                .at("/results/0/status").asString()).isEqualTo("CONFLICT");
    }

    @Test
    void aStaleStockCommandConflictsAndItsDependentsAreNotTried() throws Exception {
        postAs(owner, "/v1/stock/inwards", "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":3}]}").andExpect(status().isCreated());
        UUID short1 = UUID.randomUUID();
        UUID failedOrder = UUID.randomUUID();
        JsonNode result = submit(commands(
                command("c-short-0001", "DISPATCH_DRAFT_CREATE", null, "{\"id\":\"" + short1 + "\",\"customerId\":\""
                        + ram + "\",\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                        + "\",\"quantity\":\"5\"}]}"),
                command("c-short-0002", "DISPATCH_CONFIRM", 0L, "{\"dispatchId\":\"" + short1 + "\"}"),
                command("c-stale-0001", "DISPATCH_CONFIRM", 7L, "{\"dispatchId\":\"" + short1 + "\"}"),
                command("c-fail-00001", "ORDER_DRAFT_CREATE", null, "{\"id\":\"" + failedOrder + "\",\"customerId\":\""
                        + UUID.randomUUID() + "\",\"godownId\":\"" + main + "\",\"requestedDate\":\"2026-12-16\","
                        + "\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":\"1\"}]}"),
                command("c-fail-00002", "ORDER_DRAFT_UPDATE", 0L, "{\"orderId\":\"" + failedOrder
                        + "\",\"note\":\"x\"}")));
        assertThat(statuses(result)).containsExactly("ACCEPTED", "CONFLICT", "CONFLICT", "REJECTED", "CONFLICT");
        assertThat(result.at("/results/1/error/code").asString()).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(result.at("/results/2/error/code").asString()).isEqualTo("DEPENDENCY_FAILED");
        assertThat(result.at("/results/4/error/code").asString()).isEqualTo("DEPENDENCY_FAILED");
        assertThat(get("/v1/dispatches/" + short1).get("status").asString()).isEqualTo("DRAFT");

        // Online, the version moved on; an offline confirm of the old version conflicts.
        JsonNode next = submit(commands(command("c-stale-0002", "DISPATCH_CONFIRM", 3L,
                "{\"dispatchId\":\"" + short1 + "\"}")));
        assertThat(next.at("/results/0/error/code").asString()).isEqualTo("VERSION_CONFLICT");
    }

    @Test
    void returnsAndVoiceTranscriptsCanBeQueued() throws Exception {
        postAs(owner, "/v1/stock/inwards", "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":10}]}").andExpect(status().isCreated());
        UUID dispatch = create("/v1/dispatches", "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main
                + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":4}]}");
        postAs(owner, "/v1/dispatches/" + dispatch + "/confirm", "{\"version\":0}").andExpect(status().isOk());
        String line = get("/v1/dispatches/" + dispatch).at("/lines/0/id").asString();
        UUID returned = UUID.randomUUID();
        JsonNode recorded = submit(commands(
                command("c-ret-000001", "RETURN_RECORD", null, "{\"id\":\"" + returned + "\",\"dispatchId\":\""
                        + dispatch + "\",\"lines\":[{\"dispatchLineId\":\"" + line + "\",\"quantity\":\"1\"}]}"),
                command("c-voice-0001", "VOICE_COMMAND_SUBMIT", null, "{\"clientOperationId\":\"op-1\","
                        + "\"transcript\":\"Ram ko 5 soap\",\"locale\":\"hi-IN\"}")));
        assertThat(statuses(recorded)).containsExactly("ACCEPTED", "ACCEPTED");
        assertThat(recorded.at("/results/0/resourceId").asString()).isEqualTo(returned.toString());
        assertThat(recorded.at("/results/1/resourceType").asString()).isEqualTo("VOICE_COMMAND");

        String returnLine = recorded.at("/results/0/result/lines/0/id").asString();
        JsonNode inspected = submit(commands(command("c-ret-000002", "RETURN_INSPECT",
                recorded.at("/results/0/result/version").asLong(), "{\"returnId\":\"" + returned
                        + "\",\"lines\":[{\"returnLineId\":\"" + returnLine + "\",\"restockQuantity\":\"1\"}]}")));
        assertThat(inspected.at("/results/0/result/status").asString()).isEqualTo("INSPECTED");
    }

    // --- S02 changes ------------------------------------------------------------------------------

    @Test
    void theFeedNeverLeaksAnotherBusinessAndMovesOn() throws Exception {
        JsonNode other = iam.signIn("other@example.test");
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        mockMvc.perform(post("/v1/products")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sku\":\"OTHER-1\",\"name\":\"Secret\",\"baseUnit\":\"PCS\"}"))
                .andExpect(status().isCreated());

        JsonNode page = get("/v1/sync/changes");
        Set<String> ids = changeIds(page);
        assertThat(ids).contains(main.toString(), shop.toString(), ram.toString(), soap.toString());
        assertThat(page.toString()).doesNotContain("Secret").doesNotContain("OTHER-1");

        String cursor = page.get("nextCursor").asString();
        assertThat(get("/v1/sync/changes?cursor=" + cursor).get("changes")).isEmpty();
        UUID ghee = create("/v1/products", "{\"sku\":\"GHEE-01\",\"name\":\"Desi Ghee\",\"baseUnit\":\"PCS\"}");
        JsonNode next = get("/v1/sync/changes?cursor=" + cursor);
        assertThat(changeIds(next)).containsExactly(ghee.toString());
        assertThat(next.at("/changes/0/op").asString()).isEqualTo("UPSERT");
        assertThat(next.at("/changes/0/data/sku").asString()).isEqualTo("GHEE-01");

        // A cursor older than the kept changes must resync.
        jdbc.sql("UPDATE sync_counter SET pruned_through = last_seq WHERE business_id = :b").param("b", businessId)
                .update();
        iam.getScoped(owner, businessId, "/v1/sync/changes?cursor=" + cursor).andExpect(status().isGone());
        iam.getScoped(owner, businessId, "/v1/sync/changes?cursor=garbage").andExpect(status().isUnprocessableContent());
    }

    @Test
    void aRevokedGodownLeavesTheWorkersCache() throws Exception {
        UUID atMain = order(main);
        UUID atShop = order(shop);
        JsonNode worker = iam.signIn("worker@example.test");
        UUID workerId = iam.addWorker(owner, businessId, worker, "worker@example.test");
        workerPut(workerId, "/permissions", "{\"permissions\":[\"ORDER_READ\",\"PRODUCT_READ\"],\"version\":0}");
        workerPut(workerId, "/godowns", "{\"godownIds\":[\"" + main + "\",\"" + shop + "\"],\"version\":1}");

        JsonNode snapshot = snapshotAll(worker, 100);
        assertThat(snapshot.get("ids")).isNotNull();
        Set<String> cached = ids(snapshot.get("ids"));
        assertThat(cached).contains(main.toString(), shop.toString(), atMain.toString(), atShop.toString(),
                soap.toString()).doesNotContain(ram.toString());
        String cursor = snapshot.get("changesCursor").asString();

        workerPut(workerId, "/godowns", "{\"godownIds\":[\"" + main + "\"],\"version\":2}");
        JsonNode changes = iam.read(iam.getScoped(worker, businessId, "/v1/sync/changes?cursor=" + cursor)
                .andExpect(status().isOk()));
        assertThat(changes.at("/changes/0/op").asString()).isEqualTo("SCOPE_CHANGED");

        Set<String> after = ids(snapshotAll(worker, 100).get("ids"));
        assertThat(after).contains(main.toString(), atMain.toString())
                .doesNotContain(shop.toString(), atShop.toString());

        // Changes in the revoked godown no longer reach the worker; a record that left the view is a tombstone.
        String fresh = snapshotAll(worker, 100).get("changesCursor").asString();
        patchAs(owner, "/v1/orders/" + atShop, "{\"note\":\"shop only\",\"version\":0}").andExpect(status().isOk());
        patchAs(owner, "/v1/orders/" + atMain, "{\"godownId\":\"" + shop + "\",\"version\":0}").andExpect(status().isOk());
        JsonNode moved = iam.read(iam.getScoped(worker, businessId, "/v1/sync/changes?cursor=" + fresh)
                .andExpect(status().isOk()));
        assertThat(changeIds(moved)).containsExactly(atMain.toString());
        assertThat(moved.at("/changes/0/op").asString()).isEqualTo("DELETE");
    }

    // --- S03 snapshot -----------------------------------------------------------------------------

    @Test
    void anInterruptedSnapshotResumesWithoutGapsOrDuplicates() throws Exception {
        List<UUID> products = new ArrayList<>(List.of(soap));
        for (int i = 2; i <= 6; i++) {
            products.add(create("/v1/products", "{\"sku\":\"P-" + i + "\",\"name\":\"Product " + i
                    + "\",\"baseUnit\":\"PCS\"}"));
        }
        JsonNode first = get("/v1/sync/snapshot?limit=3");
        assertThat(first.get("done").asBoolean()).isFalse();
        List<String> seen = new ArrayList<>(itemIds(first));
        String cursor = first.get("nextCursor").asString();

        // The device is cut off; meanwhile a product is added. It resumes from the cursor it had.
        UUID late = create("/v1/products", "{\"sku\":\"LATE-1\",\"name\":\"Late\",\"baseUnit\":\"PCS\"}");
        get("/v1/sync/snapshot?limit=3&cursor=" + cursor);
        String changesCursor = null;
        while (cursor != null) {
            JsonNode page = get("/v1/sync/snapshot?limit=3&cursor=" + cursor);
            seen.addAll(itemIds(page));
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
            if (page.get("done").asBoolean()) {
                changesCursor = page.get("changesCursor").asString();
            }
        }
        assertThat(new HashSet<>(seen)).hasSize(seen.size());
        assertThat(seen).contains(main.toString(), shop.toString(), ram.toString());
        for (UUID product : products) {
            assertThat(seen).contains(product.toString());
        }
        // Whatever changed after the watermark comes through the feed.
        assertThat(changeIds(get("/v1/sync/changes?cursor=" + changesCursor))).contains(late.toString());
        assertThat(count("product")).isEqualTo(7);
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** Pages through a whole snapshot as {@code caller}; returns {ids: [...], changesCursor}. */
    private JsonNode snapshotAll(JsonNode caller, int limit) throws Exception {
        List<String> ids = new ArrayList<>();
        String cursor = null;
        String changesCursor;
        while (true) {
            JsonNode page = iam.read(iam.getScoped(caller, businessId, "/v1/sync/snapshot?limit=" + limit
                    + (cursor == null ? "" : "&cursor=" + cursor)).andExpect(status().isOk()));
            ids.addAll(itemIds(page));
            if (page.get("done").asBoolean()) {
                changesCursor = page.get("changesCursor").asString();
                break;
            }
            cursor = page.get("nextCursor").asString();
        }
        StringBuilder json = new StringBuilder("{\"ids\":[");
        for (int i = 0; i < ids.size(); i++) {
            json.append(i == 0 ? "" : ",").append('"').append(ids.get(i)).append('"');
        }
        json.append("],\"changesCursor\":\"").append(changesCursor).append("\"}");
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(json.toString());
    }

    private UUID order(UUID godown) throws Exception {
        return create("/v1/orders", "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + godown
                + "\",\"requestedDate\":\"2026-12-16\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":1}]}");
    }

    private String orderPayload(UUID id, UUID godown, String quantity) {
        return "{\"id\":\"" + id + "\",\"customerId\":\"" + ram + "\",\"godownId\":\"" + godown
                + "\",\"requestedDate\":\"2026-12-16\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":\""
                + quantity + "\"}]}";
    }

    private static String command(String id, String type, Long expectedVersion, String payload) {
        return "{\"clientCommandId\":\"" + id + "\",\"type\":\"" + type + "\",\"occurredAt\":\"2026-12-16T09:30:00Z\""
                + (expectedVersion == null ? "" : ",\"expectedVersion\":" + expectedVersion) + ",\"payload\":" + payload
                + "}";
    }

    private static String commands(String... commands) {
        return "{\"commands\":[" + String.join(",", commands) + "]}";
    }

    private JsonNode submit(String body) throws Exception {
        return iam.read(postAs(owner, "/v1/sync/commands", body).andExpect(status().isOk()));
    }

    private static List<String> statuses(JsonNode batch) {
        List<String> statuses = new ArrayList<>();
        batch.get("results").forEach(result -> statuses.add(result.get("status").asString()));
        return statuses;
    }

    private static Set<String> changeIds(JsonNode page) {
        Set<String> ids = new HashSet<>();
        page.get("changes").forEach(change -> {
            if (change.hasNonNull("id")) {
                ids.add(change.get("id").asString());
            }
        });
        return ids;
    }

    private static List<String> itemIds(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("id").asString()));
        return ids;
    }

    private static Set<String> ids(JsonNode array) {
        Set<String> ids = new HashSet<>();
        array.forEach(node -> ids.add(node.asString()));
        return ids;
    }

    private ResultActions postAs(JsonNode caller, String path, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions patchAs(JsonNode caller, String path, String body) throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private void workerPut(UUID workerId, String path, String body) throws Exception {
        mockMvc.perform(put("/v1/iam/workers/" + workerId + path)
                        .header("Authorization", bearer(owner))
                        .header("X-Business-Id", businessId.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    private JsonNode get(String path) throws Exception {
        return iam.read(iam.getScoped(owner, businessId, path).andExpect(status().isOk()));
    }

    private UUID create(String path, String json) throws Exception {
        return UUID.fromString(iam.read(postAs(owner, path, json).andExpect(status().isCreated())).get("id").asString());
    }
}
