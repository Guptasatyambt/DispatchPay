package org.myorg.dispatchpay.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M07.S01 gate: a duplicate creation yields the original draft; a draft has no stock effect.
 * M07.S02 gate: dispatches of godowns outside a worker's scope are inaccessible.
 * M07.S03 gate: a confirmed dispatch cannot be edited as a draft; a stale edit conflicts.
 * M07.S04 gate: two dispatches for the last stock produce one success; retries do not duplicate
 * movements; competing drafts cannot over-fulfil an order.
 * M07.S05 gate: a confirmed dispatch cannot use draft cancellation.
 * M07.S06 gate: a dispatch cannot be reversed beyond its unreturned and unreversed quantity, only
 * within the owner's window, and history is appended, never edited.
 * M07.S07 gate: a return beyond the eligible original quantity fails; a return changes neither the
 * order's fulfilment nor stock until inspected.
 */
class DispatchIT extends IntegrationTest {

    private static final String OWNER_MOBILE = "+919876543210";
    private static final String WORKER_MOBILE = "+919100000001";

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID shop;
    private UUID ram;
    private UUID soap;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, otpSender, invitationSender);
        owner = iam.signIn(OWNER_MOBILE);
        businessId = iam.createBusiness(owner, "Sharma Traders");
        main = create("/v1/godowns", "{\"name\":\"Main Godown\"}");
        shop = create("/v1/godowns", "{\"name\":\"Shop\"}");
        ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\"}");
        // Soap: ₹10.00 a piece, 12 pieces a box; 48 pieces (4 boxes) in the main godown.
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
        mockMvc.perform(put("/v1/products/" + soap + "/unit-conversions")
                        .header("Authorization", bearer(owner))
                        .header("X-Business-Id", businessId.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"conversions\":[{\"unit\":\"BOX\",\"factor\":12}],\"version\":0}"))
                .andExpect(status().isOk());
        inward(main, soap, "48");
    }

    // --- M07.S01 create ---------------------------------------------------------------------------

    @Test
    void aDirectDraftMovesNoStockAndADuplicateCreateReturnsTheOriginal() throws Exception {
        String key = newKey();
        String body = "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main + "\",\"note\":\" by road \","
                + "\"vehicleNumber\":\"MH12AB1234\",\"driverName\":\"Suresh\",\"driverPhone\":\"+919000000000\","
                + "\"transportReference\":\"LR-77\",\"dispatchDate\":\"2026-11-30\","
                + "\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":2,\"unit\":\"box\"}]}";
        JsonNode draft = iam.read(postAs(owner, "/v1/dispatches", key, body).andExpect(status().isCreated()));

        assertThat(draft.get("status").asString()).isEqualTo("DRAFT");
        assertThat(draft.get("number").isNull()).isTrue();
        assertThat(draft.get("orderId").isNull()).isTrue();
        assertThat(draft.at("/customer/name").asString()).isEqualTo("Ram Stores");
        assertThat(draft.get("godownName").asString()).isEqualTo("Main Godown");
        assertThat(draft.get("note").asString()).isEqualTo("by road");
        assertThat(draft.get("vehicleNumber").asString()).isEqualTo("MH12AB1234");
        assertThat(draft.get("dispatchDate").asString()).isEqualTo("2026-11-30");
        assertThat(draft.at("/lines/0/unit").asString()).isEqualTo("BOX");
        assertThat(draft.at("/lines/0/baseQuantity").asInt()).isEqualTo(24);
        assertThat(draft.at("/history/0/action").asString()).isEqualTo("dispatch.create");

        JsonNode replay = iam.read(postAs(owner, "/v1/dispatches", key, body).andExpect(status().isCreated()));
        assertThat(replay.get("id")).isEqualTo(draft.get("id"));
        assertThat(count("dispatch")).isEqualTo(1);
        assertThat(movements("DISPATCH")).isZero();
        assertThat(balance(main, soap)).isEqualByComparingTo("48");
    }

    @Test
    void invalidDraftsAreRejected() throws Exception {
        String direct = "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main + "\",\"lines\":";
        postAs(owner, "/v1/dispatches", newKey(), direct + "[]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("lines must have 1 to 100 items"));
        postAs(owner, "/v1/dispatches", newKey(), direct + "[" + line(soap, "1") + "," + line(soap, "2") + "]}")
                .andExpect(status().isUnprocessableContent());
        postAs(owner, "/v1/dispatches", newKey(), direct + "[{\"orderLineId\":\"" + UUID.randomUUID()
                + "\",\"productId\":\"" + soap + "\",\"quantity\":1}]}")
                .andExpect(status().isUnprocessableContent());
        postAs(owner, "/v1/dispatches", newKey(), direct + "[" + line(soap, "0") + "]}")
                .andExpect(status().isUnprocessableContent());
        postAs(owner, "/v1/dispatches", newKey(), "{\"godownId\":\"" + main + "\",\"lines\":[" + line(soap, "1") + "]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("customerId is required"));
        assertThat(count("dispatch")).isZero();
    }

    // --- M07.S04 confirm --------------------------------------------------------------------------

    @Test
    void confirmingAnOrdersDispatchPostsStockFulfilsTheOrderAndRetriesPostNothingTwice() throws Exception {
        JsonNode order = confirmedOrder("2", "box");
        UUID orderId = id(order);
        String orderLine = order.at("/lines/0/id").asString();
        JsonNode draft = iam.read(postAs(owner, "/v1/dispatches", newKey(), "{\"orderId\":\"" + orderId
                + "\",\"lines\":[{\"orderLineId\":\"" + orderLine + "\",\"quantity\":1}]}")
                .andExpect(status().isCreated()));
        assertThat(draft.at("/customer/id").asString()).isEqualTo(ram.toString());
        assertThat(draft.get("orderNumber").asString()).isEqualTo("SO-000001");

        String key = newKey();
        JsonNode confirmed = iam.read(confirm(id(draft), key, 0).andExpect(status().isOk()));
        assertThat(confirmed.get("status").asString()).isEqualTo("CONFIRMED");
        assertThat(confirmed.get("number").asString()).isEqualTo("DSP-000001");
        assertThat(confirmed.get("dispatchDate").isNull()).isFalse();
        assertThat(confirmed.at("/lines/0/outstandingQuantity").asInt()).isEqualTo(12);
        assertThat(balance(main, soap)).isEqualByComparingTo("36");
        assertThat(jdbc.sql("SELECT quantity FROM stock_movement WHERE type = 'DISPATCH'").query(BigDecimal.class)
                .single()).isEqualByComparingTo("-12");

        JsonNode afterOrder = get("/v1/orders/" + orderId);
        assertThat(afterOrder.get("status").asString()).isEqualTo("PARTIALLY_DISPATCHED");
        assertThat(afterOrder.at("/lines/0/dispatchedQuantity").asInt()).isEqualTo(12);
        assertThat(afterOrder.at("/dispatches/0/number").asString()).isEqualTo("DSP-000001");
        assertThat(revisions(orderId)).containsExactly("1 CONFIRM", "2 DISPATCH");
        assertThat(events("dispatch.confirmed")).isEqualTo(1);

        // Retries: the same key replays; a new key finds it confirmed. Neither posts again.
        confirm(id(draft), key, 0).andExpect(status().isOk());
        confirm(id(draft), newKey(), 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.number").value("DSP-000001"));
        assertThat(movements("DISPATCH")).isEqualTo(1);
        assertThat(balance(main, soap)).isEqualByComparingTo("36");

        // The rest, through the order's own dispatch-draft endpoint, fulfils the order.
        JsonNode rest = iam.read(postAs(owner, "/v1/orders/" + orderId + "/dispatch-drafts", newKey(), "{}")
                .andExpect(status().isCreated()));
        assertThat(rest.at("/lines/0/baseQuantity").asInt()).isEqualTo(12);
        confirm(id(rest), newKey(), 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.number").value("DSP-000002"));
        assertThat(get("/v1/orders/" + orderId).get("status").asString()).isEqualTo("FULFILLED");
        assertThat(balance(main, soap)).isEqualByComparingTo("24");
    }

    @Test
    void competingDraftsCannotOverFulfilAnOrder() throws Exception {
        JsonNode order = confirmedOrder("2", "box");
        UUID orderId = id(order);
        String orderLine = order.at("/lines/0/id").asString();
        UUID everything = id(iam.read(postAs(owner, "/v1/orders/" + orderId + "/dispatch-drafts", newKey(), "{}")
                .andExpect(status().isCreated())));
        UUID oneBox = id(iam.read(postAs(owner, "/v1/orders/" + orderId + "/dispatch-drafts", newKey(),
                "{\"lines\":[{\"orderLineId\":\"" + orderLine + "\",\"quantity\":1}]}")
                .andExpect(status().isCreated())));

        confirm(oneBox, newKey(), 0).andExpect(status().isOk());
        confirm(everything, newKey(), 0)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUANTITY_EXCEEDS_REMAINING"));
        assertThat(get("/v1/dispatches/" + everything).get("status").asString()).isEqualTo("DRAFT");
        assertThat(movements("DISPATCH")).isEqualTo(1);
        assertThat(balance(main, soap)).isEqualByComparingTo("36");

        // Editing the draft down to what remains lets it through.
        patchDispatch(everything, "{\"version\":0,\"lines\":[{\"orderLineId\":\"" + orderLine + "\",\"quantity\":1}]}")
                .andExpect(status().isOk());
        confirm(everything, newKey(), 1).andExpect(status().isOk());
        assertThat(get("/v1/orders/" + orderId).get("status").asString()).isEqualTo("FULFILLED");
    }

    @Test
    void twoDispatchesForTheLastStockProduceOneSuccess() throws Exception {
        UUID first = directDraft(main, "4", "box");
        UUID second = directDraft(main, "4", "box");
        List<UUID> drafts = List.of(first, second);
        List<ResultActions> results = concurrently(2, index -> confirm(drafts.get(index), newKey(), 0));
        List<Integer> statuses = results.stream().map(result -> result.andReturn().getResponse().getStatus()).toList();
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        ResultActions failed = results.get(statuses.indexOf(409));
        failed.andExpect(jsonPath("$.code").value("INSUFFICIENT_STOCK"));
        assertThat(movements("DISPATCH")).isEqualTo(1);
        assertThat(balance(main, soap)).isEqualByComparingTo("0");

        // Concurrent confirmations of one dispatch post it once.
        inward(main, soap, "12");
        UUID third = directDraft(main, "1", "box");
        List<ResultActions> repeats = concurrently(4, index -> confirm(third, newKey(), 0));
        assertThat(repeats).allSatisfy(result -> result.andExpect(status().isOk()));
        assertThat(movements("DISPATCH")).isEqualTo(2);
        assertThat(balance(main, soap)).isEqualByComparingTo("0");
    }

    // --- M07.S03 edit -----------------------------------------------------------------------------

    @Test
    void draftsAreEditedAtTheirVersionAndConfirmedDispatchesCannotBe() throws Exception {
        UUID draft = directDraft(main, "1", "box");
        JsonNode edited = iam.read(patchDispatch(draft, "{\"version\":0,\"vehicleNumber\":\"KA01X9\",\"note\":null,"
                + "\"lines\":[" + line(soap, "5") + "]}").andExpect(status().isOk()));
        assertThat(edited.get("version").asLong()).isEqualTo(1);
        assertThat(edited.get("vehicleNumber").asString()).isEqualTo("KA01X9");
        assertThat(edited.at("/lines/0/baseQuantity").asInt()).isEqualTo(5);
        assertThat(edited.at("/history/1/action").asString()).isEqualTo("dispatch.update");

        patchDispatch(draft, "{\"version\":0,\"driverName\":\"Late\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        patchDispatch(draft, "{\"version\":1,\"unknown\":1}").andExpect(status().isUnprocessableContent());

        JsonNode confirmed = iam.read(confirm(draft, newKey(), 1).andExpect(status().isOk()));
        patchDispatch(draft, "{\"version\":" + confirmed.get("version").asLong() + ",\"driverName\":\"Late\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_DISPATCH_STATE"));

        UUID orderDraft = id(iam.read(postAs(owner, "/v1/dispatches", newKey(), "{\"orderId\":\""
                + id(confirmedOrder("1", "box")) + "\"}").andExpect(status().isCreated())));
        patchDispatch(orderDraft, "{\"version\":0,\"godownId\":\"" + shop + "\"}")
                .andExpect(status().isUnprocessableContent());
    }

    // --- M07.S05 cancel ---------------------------------------------------------------------------

    @Test
    void onlyDraftsAreCancelled() throws Exception {
        UUID draft = directDraft(main, "1", "box");
        action(draft, "/cancel", "{\"reason\":\"OTHER\"}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("note is required when reason is OTHER"));
        JsonNode cancelled = iam.read(action(draft, "/cancel", "{\"reason\":\"duplicate\"}")
                .andExpect(status().isOk()));
        assertThat(cancelled.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(cancelled.at("/cancellation/reason").asString()).isEqualTo("DUPLICATE");
        confirm(draft, newKey(), cancelled.get("version").asLong())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_DISPATCH_STATE"));

        UUID confirmed = directDraft(main, "1", "box");
        confirm(confirmed, newKey(), 0).andExpect(status().isOk());
        action(confirmed, "/cancel", "{\"reason\":\"NOT_NEEDED\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_DISPATCH_STATE"))
                .andExpect(jsonPath("$.detail").value("A confirmed dispatch cannot be cancelled; reverse it instead"));
        assertThat(movements("DISPATCH")).isEqualTo(1);
    }

    // --- M07.S06 reverse --------------------------------------------------------------------------

    @Test
    void reversalsArePartialLinkedAndReopenTheOrder() throws Exception {
        JsonNode order = confirmedOrder("2", "box");
        UUID orderId = id(order);
        UUID dispatch = id(iam.read(postAs(owner, "/v1/orders/" + orderId + "/dispatch-drafts", newKey(), "{}")
                .andExpect(status().isCreated())));
        JsonNode confirmed = iam.read(confirm(dispatch, newKey(), 0).andExpect(status().isOk()));
        String dispatchLine = confirmed.at("/lines/0/id").asString();
        assertThat(get("/v1/orders/" + orderId).get("status").asString()).isEqualTo("FULFILLED");

        JsonNode partly = iam.read(action(dispatch, "/reverse", "{\"reason\":\"WRONG_QUANTITY\",\"lines\":["
                + "{\"dispatchLineId\":\"" + dispatchLine + "\",\"quantity\":1}]}").andExpect(status().isOk()));
        assertThat(partly.get("status").asString()).isEqualTo("CONFIRMED");
        assertThat(partly.at("/lines/0/reversedQuantity").asInt()).isEqualTo(12);
        assertThat(partly.at("/lines/0/outstandingQuantity").asInt()).isEqualTo(12);
        assertThat(partly.at("/reversals/0/reason").asString()).isEqualTo("WRONG_QUANTITY");
        assertThat(partly.at("/reversals/0/lines/0/unit").asString()).isEqualTo("BOX");
        assertThat(balance(main, soap)).isEqualByComparingTo("36");
        JsonNode reopened = get("/v1/orders/" + orderId);
        assertThat(reopened.get("status").asString()).isEqualTo("PARTIALLY_DISPATCHED");
        assertThat(reopened.at("/lines/0/remainingQuantity").asInt()).isEqualTo(12);

        action(dispatch, "/reverse", "{\"reason\":\"WRONG_QUANTITY\",\"lines\":["
                + "{\"dispatchLineId\":\"" + dispatchLine + "\",\"quantity\":2}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUANTITY_EXCEEDS_REMAINING"));

        JsonNode reversed = iam.read(action(dispatch, "/reverse", "{\"reason\":\"NOT_DELIVERED\"}")
                .andExpect(status().isOk()));
        assertThat(reversed.get("status").asString()).isEqualTo("REVERSED");
        assertThat(reversed.get("reversals")).hasSize(2);
        assertThat(balance(main, soap)).isEqualByComparingTo("48");
        JsonNode open = get("/v1/orders/" + orderId);
        assertThat(open.get("status").asString()).isEqualTo("CONFIRMED");
        assertThat(open.at("/lines/0/dispatchedQuantity").asInt()).isZero();
        assertThat(revisions(orderId)).containsExactly("1 CONFIRM", "2 DISPATCH", "3 REVERSAL", "4 REVERSAL");

        action(dispatch, "/reverse", "{\"reason\":\"NOT_DELIVERED\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_DISPATCH_STATE"));
        // History is appended: the original movement stays next to its reversals.
        assertThat(movements("DISPATCH")).isEqualTo(1);
        assertThat(movements("DISPATCH_REVERSAL")).isEqualTo(2);
        assertThat(events("dispatch.reversed")).isEqualTo(2);
        action(dispatch, "/reverse", "{\"reason\":\"OTHER\"}").andExpect(status().isUnprocessableContent());

        // The reopened order can be dispatched again.
        UUID again = id(iam.read(postAs(owner, "/v1/orders/" + orderId + "/dispatch-drafts", newKey(), "{}")
                .andExpect(status().isCreated())));
        confirm(again, newKey(), 0).andExpect(status().isOk());
        assertThat(get("/v1/orders/" + orderId).get("status").asString()).isEqualTo("FULFILLED");
    }

    @Test
    void theOwnerSetsTheReversalWindow() throws Exception {
        JsonNode worker = iam.signIn(WORKER_MOBILE);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_MOBILE);
        grant(workerId, "[\"DISPATCH_READ\",\"DISPATCH_CREATE\",\"DISPATCH_CONFIRM\",\"DISPATCH_REVERSE\"]", 0);
        assignGodowns(workerId, "[\"" + main + "\"]", 1);

        settings(worker, "{\"reversalWindowDays\":0}").andExpect(status().isForbidden());
        settings(owner, "{\"reversalWindowDays\":4000}").andExpect(status().isUnprocessableContent());
        settings(owner, "{}").andExpect(status().isUnprocessableContent());
        settings(owner, "{\"reversalWindowDays\":30}").andExpect(status().isOk());

        UUID dispatch = directDraft(main, "1", "box");
        JsonNode confirmed = iam.read(confirm(worker, dispatch, newKey(), 0).andExpect(status().isOk()));
        assertThat(confirmed.get("reversibleUntil").isNull()).isFalse();

        settings(owner, "{\"reversalWindowDays\":0}").andExpect(status().isOk());
        assertThat(iam.read(iam.getScoped(worker, businessId, "/v1/dispatch-settings"))
                .get("reversalWindowDays").asInt()).isZero();
        action(worker, dispatch, "/reverse", newKey(), "{\"reason\":\"WRONG_ENTRY\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVERSAL_WINDOW_CLOSED"));
        // Nobody can step outside it, the owner included.
        action(dispatch, "/reverse", "{\"reason\":\"WRONG_ENTRY\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVERSAL_WINDOW_CLOSED"));

        settings(owner, "{\"reversalWindowDays\":null}").andExpect(status().isOk());
        action(worker, dispatch, "/reverse", newKey(), "{\"reason\":\"WRONG_ENTRY\"}").andExpect(status().isOk());
        assertThat(balance(main, soap)).isEqualByComparingTo("48");
    }

    // --- M07.S07 returns --------------------------------------------------------------------------

    @Test
    void returnsAreReceivedThenInspectedAndNeverChangeTheOrder() throws Exception {
        JsonNode order = confirmedOrder("2", "box");
        UUID orderId = id(order);
        UUID dispatch = id(iam.read(postAs(owner, "/v1/orders/" + orderId + "/dispatch-drafts", newKey(), "{}")
                .andExpect(status().isCreated())));
        String dispatchLine = iam.read(confirm(dispatch, newKey(), 0).andExpect(status().isOk()))
                .at("/lines/0/id").asString();
        assertThat(balance(main, soap)).isEqualByComparingTo("24");

        String key = newKey();
        String body = "{\"dispatchId\":\"" + dispatch + "\",\"creditNoteDecision\":\"required\",\"lines\":["
                + "{\"dispatchLineId\":\"" + dispatchLine + "\",\"quantity\":1}]}";
        JsonNode received = iam.read(postAs(owner, "/v1/returns", key, body).andExpect(status().isCreated()));
        assertThat(received.get("status").asString()).isEqualTo("RECEIVED");
        assertThat(received.get("number").asString()).isEqualTo("RET-000001");
        assertThat(received.at("/dispatch/number").asString()).isEqualTo("DSP-000001");
        assertThat(received.get("creditNoteDecision").asString()).isEqualTo("REQUIRED");
        assertThat(received.at("/lines/0/baseQuantity").asInt()).isEqualTo(12);
        assertThat(received.at("/lines/0/restockedQuantity").isNull()).isTrue();
        assertThat(iam.read(postAs(owner, "/v1/returns", key, body)).get("id")).isEqualTo(received.get("id"));
        // Received goods are not stock yet, and the order stays fulfilled.
        assertThat(balance(main, soap)).isEqualByComparingTo("24");
        assertThat(get("/v1/orders/" + orderId).get("status").asString()).isEqualTo("FULFILLED");
        JsonNode dispatchView = get("/v1/dispatches/" + dispatch);
        assertThat(dispatchView.at("/lines/0/returnedQuantity").asInt()).isEqualTo(12);
        assertThat(dispatchView.at("/returns/0/number").asString()).isEqualTo("RET-000001");

        postAs(owner, "/v1/returns", newKey(), "{\"dispatchId\":\"" + dispatch + "\",\"lines\":["
                + "{\"dispatchLineId\":\"" + dispatchLine + "\",\"quantity\":2}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUANTITY_EXCEEDS_REMAINING"));
        // A reversal can only take what was neither returned nor reversed.
        action(dispatch, "/reverse", "{\"reason\":\"WRONG_ENTRY\",\"lines\":[{\"dispatchLineId\":\"" + dispatchLine
                + "\",\"quantity\":2}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUANTITY_EXCEEDS_REMAINING"));

        UUID returnId = id(received);
        String returnLine = received.at("/lines/0/id").asString();
        inspect(returnId, "{\"version\":0,\"lines\":[{\"returnLineId\":\"" + returnLine + "\",\"restockQuantity\":0.5}]}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("lines[0]: writeOffReason is required for the quantity not"
                        + " restocked"));
        inspect(returnId, "{\"version\":0,\"lines\":[]}").andExpect(status().isUnprocessableContent());
        inspect(returnId, "{\"version\":7,\"lines\":[{\"returnLineId\":\"" + returnLine + "\",\"restockQuantity\":1}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));

        JsonNode inspected = iam.read(inspect(returnId, "{\"version\":0,\"note\":\"half crushed\",\"lines\":["
                + "{\"returnLineId\":\"" + returnLine + "\",\"restockQuantity\":0.5,\"writeOffReason\":\"damaged\"}]}")
                .andExpect(status().isOk()));
        assertThat(inspected.get("status").asString()).isEqualTo("INSPECTED");
        assertThat(inspected.get("creditNoteDecision").asString()).isEqualTo("REQUIRED");
        assertThat(inspected.at("/lines/0/restockedQuantity").asInt()).isEqualTo(6);
        assertThat(inspected.at("/lines/0/writtenOffQuantity").asInt()).isEqualTo(6);
        assertThat(inspected.at("/lines/0/writeOffReason").asString()).isEqualTo("DAMAGED");
        assertThat(balance(main, soap)).isEqualByComparingTo("30");
        assertThat(movements("RETURN")).isEqualTo(1);
        assertThat(events("return.recorded")).isEqualTo(1);
        assertThat(events("return.inspected")).isEqualTo(1);
        assertThat(get("/v1/orders/" + orderId).at("/lines/0/dispatchedQuantity").asInt()).isEqualTo(24);

        inspect(returnId, "{\"version\":1,\"lines\":[{\"returnLineId\":\"" + returnLine + "\",\"restockQuantity\":1}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_RETURN_STATE"));
        assertThat(get("/v1/returns?status=INSPECTED").get("items")).hasSize(1);
    }

    @Test
    void returnsNeedAConfirmedDispatch() throws Exception {
        UUID draft = directDraft(main, "1", "box");
        String draftLine = get("/v1/dispatches/" + draft).at("/lines/0/id").asString();
        postAs(owner, "/v1/returns", newKey(), "{\"dispatchId\":\"" + draft + "\",\"lines\":["
                + "{\"dispatchLineId\":\"" + draftLine + "\",\"quantity\":1}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_DISPATCH_STATE"));
        postAs(owner, "/v1/returns", newKey(), "{\"dispatchId\":\"" + UUID.randomUUID() + "\",\"lines\":[]}")
                .andExpect(status().isUnprocessableContent());
        assertThat(count("sales_return")).isZero();
    }

    // --- M07.S02 read and access ------------------------------------------------------------------

    @Test
    void workersSeeOnlyTheirGodownsAndNeedEachPermission() throws Exception {
        inward(shop, soap, "12");
        UUID mainDispatch = directDraft(main, "1", "box");
        UUID shopDispatch = directDraft(shop, "1", "box");
        confirm(shopDispatch, newKey(), 0).andExpect(status().isOk());

        JsonNode worker = iam.signIn(WORKER_MOBILE);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_MOBILE);
        iam.getScoped(worker, businessId, "/v1/dispatches").andExpect(status().isForbidden());
        grant(workerId, "[\"DISPATCH_READ\"]", 0);
        assignGodowns(workerId, "[\"" + shop + "\"]", 1);

        JsonNode page = iam.read(iam.getScoped(worker, businessId, "/v1/dispatches").andExpect(status().isOk()));
        assertThat(page.get("items")).hasSize(1);
        assertThat(page.at("/items/0/id").asString()).isEqualTo(shopDispatch.toString());
        iam.getScoped(worker, businessId, "/v1/dispatches/" + mainDispatch).andExpect(status().isNotFound());
        iam.getScoped(worker, businessId, "/v1/dispatches/" + shopDispatch).andExpect(status().isOk());
        iam.getScoped(worker, businessId, "/v1/dispatches?godownId=" + main).andExpect(status().isForbidden());
        confirm(worker, mainDispatch, newKey(), 0).andExpect(status().isForbidden());

        grant(workerId, "[\"DISPATCH_READ\",\"DISPATCH_CONFIRM\"]", 2);
        confirm(worker, mainDispatch, newKey(), 0).andExpect(status().isNotFound());
        assertThat(movements("DISPATCH")).isEqualTo(1);

        JsonNode owners = get("/v1/dispatches?status=draft&q=dsp");
        assertThat(owners.get("items")).isEmpty();
        assertThat(get("/v1/dispatches?status=CONFIRMED&q=dsp-0").get("items")).hasSize(1);
        assertThat(get("/v1/dispatches?size=1").get("nextCursor").isNull()).isFalse();
    }

    // --- helpers ----------------------------------------------------------------------------------

    private JsonNode confirmedOrder(String quantity, String unit) throws Exception {
        JsonNode draft = iam.read(postAs(owner, "/v1/orders", newKey(), "{\"customerId\":\"" + ram
                + "\",\"godownId\":\"" + main + "\",\"requestedDate\":\"2026-11-30\",\"lines\":[{\"productId\":\""
                + soap + "\",\"quantity\":" + quantity + ",\"unit\":\"" + unit + "\"}]}")
                .andExpect(status().isCreated()));
        return iam.read(postAs(owner, "/v1/orders/" + id(draft) + "/confirm", newKey(), "{\"version\":0}")
                .andExpect(status().isOk()));
    }

    private UUID directDraft(UUID godown, String quantity, String unit) throws Exception {
        return id(iam.read(postAs(owner, "/v1/dispatches", newKey(), "{\"customerId\":\"" + ram
                + "\",\"godownId\":\"" + godown + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":"
                + quantity + ",\"unit\":\"" + unit + "\"}]}").andExpect(status().isCreated())));
    }

    private static String line(UUID product, String quantity) {
        return "{\"productId\":\"" + product + "\",\"quantity\":" + quantity + "}";
    }

    private void inward(UUID godown, UUID product, String quantity) throws Exception {
        postAs(owner, "/v1/stock/inwards", newKey(), "{\"godownId\":\"" + godown + "\",\"lines\":["
                + line(product, quantity) + "]}").andExpect(status().isCreated());
    }

    private ResultActions confirm(UUID dispatch, String key, long version) throws Exception {
        return confirm(owner, dispatch, key, version);
    }

    private ResultActions confirm(JsonNode caller, UUID dispatch, String key, long version) throws Exception {
        return action(caller, dispatch, "/confirm", key, "{\"version\":" + version + "}");
    }

    private ResultActions action(UUID dispatch, String path, String body) throws Exception {
        return action(owner, dispatch, path, newKey(), body);
    }

    private ResultActions action(JsonNode caller, UUID dispatch, String path, String key, String body)
            throws Exception {
        return postAs(caller, "/v1/dispatches/" + dispatch + path, key, body);
    }

    private ResultActions inspect(UUID returnId, String body) throws Exception {
        return postAs(owner, "/v1/returns/" + returnId + "/inspect", newKey(), body);
    }

    private ResultActions patchDispatch(UUID dispatch, String body) throws Exception {
        return mockMvc.perform(patch("/v1/dispatches/" + dispatch)
                .header("Authorization", bearer(owner))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions settings(JsonNode caller, String body) throws Exception {
        return mockMvc.perform(put("/v1/dispatch-settings")
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions postAs(JsonNode caller, String path, String key, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private JsonNode get(String path) throws Exception {
        return iam.read(iam.getScoped(owner, businessId, path).andExpect(status().isOk()));
    }

    private UUID create(String path, String json) throws Exception {
        return id(iam.read(postAs(owner, path, newKey(), json).andExpect(status().isCreated())));
    }

    private BigDecimal balance(UUID godown, UUID product) {
        return jdbc.sql("SELECT quantity FROM stock_balance WHERE godown_id = :godown AND product_id = :product")
                .param("godown", godown)
                .param("product", product)
                .query(BigDecimal.class)
                .single();
    }

    private long movements(String type) {
        return jdbc.sql("SELECT count(*) FROM stock_movement WHERE type = :type")
                .param("type", type)
                .query(Long.class)
                .single();
    }

    private long events(String type) {
        return jdbc.sql("SELECT count(*) FROM outbox_event WHERE event_type = :type")
                .param("type", type)
                .query(Long.class)
                .single();
    }

    private List<String> revisions(UUID order) {
        return jdbc.sql("SELECT revision || ' ' || change FROM sales_order_revision WHERE order_id = :id"
                        + " ORDER BY revision")
                .param("id", order)
                .query(String.class)
                .list();
    }

    private void grant(UUID workerId, String permissionsJson, long version) throws Exception {
        workerPut(workerId, "/permissions", "{\"permissions\":" + permissionsJson + ",\"version\":" + version + "}");
    }

    private void assignGodowns(UUID workerId, String idsJson, long version) throws Exception {
        workerPut(workerId, "/godowns", "{\"godownIds\":" + idsJson + ",\"version\":" + version + "}");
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

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }

    private interface Call {
        ResultActions run(int index) throws Exception;
    }

    private static List<ResultActions> concurrently(int threads, Call call) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResultActions>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.run(index);
                }));
            }
            start.countDown();
            List<ResultActions> results = new ArrayList<>();
            for (Future<ResultActions> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
