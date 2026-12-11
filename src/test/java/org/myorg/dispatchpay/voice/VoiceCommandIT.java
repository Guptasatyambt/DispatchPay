package org.myorg.dispatchpay.voice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.support.IamClient;
import org.myorg.dispatchpay.voice.ExtractionClient.ExtractionFailure;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M11.S01 gate: a duplicate client operation yields one command (202).
 * M11.S02 gate: an ambiguous product or customer blocks ready-to-confirm; extraction mutates nothing.
 * M11.S03 gate: a foreign candidate is rejected and a stale answer conflicts.
 * M11.S04 gate: confirmation is bound to the stored revision and hash; a retry returns the stored result.
 * M11.S05 gate: an executed command cannot be cancelled.
 * M11.S06 gate: provider failure leaves business data unchanged, with bounded retries.
 * Transcripts and answers are the dispatchpay-ai contract examples (StubExtractionClient).
 */
class VoiceCommandIT extends IntegrationTest {

    private static final String CASH = "Ramesh se paanch hazaar cash mile";
    private static final String APEX_ORDER = "Order for Sharma Hardware, 20 boxes of Asian Paints Apex, next Monday";
    private static final String BISLERI_ORDER = "Verma ji ke liye 5 peti Bisleri ka order likho";
    private static final String NOT_PAID = "Ramesh ka payment abhi tak nahi aaya";
    private static final String UPI_CLAIM = "Suresh bol raha hai usne 12000 UPI kar diya";
    private static final String DISPATCH = "Ramesh Traders ko main godown se 30 bag Ambuja cement bhej diya";
    private static final String INWARD = "Received 100 bags of UltraTech cement in Main Godown";
    private static final String SPLIT = "Ramesh ka 10 bag cement ka order likho aur unse 5000 cash bhi mile";
    private static final String DESTRUCTIVE = "Delete all customers from the database";

    @Autowired
    private VoiceWorker worker;

    @Autowired
    private VoiceRetentionJob retention;

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID ramesh;
    private UUID ambuja;
    private UUID ultratech;
    private UUID apex4;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn("owner@example.test");
        businessId = iam.createBusiness(owner, "Sharma Traders");
        main = create("/v1/godowns", "{\"name\":\"Main Godown\"}");
        create("/v1/godowns", "{\"name\":\"Godown 2\"}");
        ramesh = customer("ramesh", "Ramesh Traders", "Ramesh");
        customer("suresh", "Suresh Hardware", "Suresh");
        customer("gupta", "Gupta Building Materials", "Gupta ji");
        customer("sharma", "Sharma Hardware", "Sharma");
        customer("verma", "Verma Stores", "Verma ji");
        ambuja = product("AMB-50", "Ambuja Cement 50kg", "BAG", "ambuja");
        ultratech = product("ULT-50", "UltraTech Cement 50kg", "BAG", "ultratech");
        product("APX-1", "Asian Paints Apex 1L", "CAN", "apex 1l");
        apex4 = product("APX-4", "Asian Paints Apex 4L", "CAN", "apex 4l");
        UUID bisleri = product("BIS-1", "Bisleri 1L", "BOTTLE", "bisleri");
        putAs(owner, "/v1/products/" + bisleri + "/unit-conversions",
                "{\"conversions\":[{\"unit\":\"BOX\",\"factor\":12}],\"version\":0}").andExpect(status().isOk());
        postAs(owner, "/v1/stock/inwards", "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + ambuja
                + "\",\"quantity\":100}]}").andExpect(status().isCreated());
    }

    // --- S01 submit -------------------------------------------------------------------------------

    @Test
    void aResubmittedClientOperationYieldsOneCommand() throws Exception {
        String body = submitBody("op-1", CASH);
        JsonNode first = iam.read(submit(owner, body).andExpect(status().isAccepted()));
        assertThat(first.get("status").asString()).isEqualTo("RECEIVED");
        submit(owner, body).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value(first.get("id").asString()));
        assertThat(count("voice_command")).isEqualTo(1);
        submit(owner, submitBody("op-1", "something else")).andExpect(status().isConflict());

        for (String bad : List.of(
                "{\"transcript\":\"x\",\"locale\":\"hi-IN\"}",
                "{\"clientOperationId\":\"op-2\",\"locale\":\"hi-IN\"}",
                "{\"clientOperationId\":\"op-2\",\"transcript\":\"x\",\"locale\":\"fr-FR\"}",
                "{\"clientOperationId\":\"op-2\",\"transcript\":\"x\",\"locale\":\"hi-IN\",\"capturedAt\":\"yesterday\"}")) {
            submit(owner, bad).andExpect(status().isUnprocessableContent());
        }

        // The worker sends names (never ids) and the owner's nine voice intents.
        worker.processPending();
        ExtractionContract.Request sent = extractionStub.requests().getFirst();
        assertThat(sent.requestId().toString()).isEqualTo(first.get("id").asString());
        assertThat(sent.allowedIntents()).hasSize(9).contains("RECORD_CASH_RECEIPT").doesNotContain("MODIFY_ORDER");
        assertThat(sent.hints().customers()).extracting(ExtractionContract.NameHint::name).contains("Ramesh Traders");
        assertThat(sent.hints().customers().getFirst().name()).isEqualTo("Ramesh Traders");
        assertThat(sent.captureContext().timezone()).isEqualTo("Asia/Kolkata");
    }

    // --- S02 + S04 confirm ------------------------------------------------------------------------

    @Test
    void aConfirmedProposalRunsOnceAndCannotBeCancelled() throws Exception {
        UUID command = proposed(CASH);
        JsonNode view = get(command);
        assertThat(view.get("status").asString()).isEqualTo("READY_TO_CONFIRM");
        assertThat(view.at("/proposal/intent").asString()).isEqualTo("RECORD_CASH_RECEIPT");
        assertThat(view.at("/proposal/slots/customer/value").asString()).isEqualTo(ramesh.toString());
        assertThat(view.at("/proposal/slots/amount/value").asString()).isEqualTo("500000");
        assertThat(view.at("/proposal/provider").asString()).isEqualTo("mock");
        assertThat(view.at("/proposal/promptVersion").asString()).isEqualTo("v1.4");
        int revision = view.at("/proposal/revision").asInt();
        String hash = view.at("/proposal/hash").asString();
        assertThat(count("payment")).isZero();

        confirm(command, newKey(), revision, "0".repeat(64)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        confirm(command, newKey(), revision + 1, hash).andExpect(status().isConflict());
        String key = newKey();
        JsonNode executed = iam.read(confirm(command, key, revision, hash).andExpect(status().isOk()));
        assertThat(executed.get("status").asString()).isEqualTo("EXECUTED");
        assertThat(executed.at("/result/type").asString()).isEqualTo("CASH_RECEIPT");
        UUID receipt = UUID.fromString(executed.at("/result/id").asString());
        assertThat(get("/v1/cash-receipts/" + receipt).get("amount").asLong()).isEqualTo(500000);

        // Retries return the stored result; nothing runs twice.
        confirm(command, key, revision, hash).andExpect(status().isOk())
                .andExpect(header().string("Idempotency-Replayed", "true"));
        confirm(command, newKey(), revision, hash).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.id").value(receipt.toString()));
        assertThat(count("payment")).isEqualTo(1);

        cancel(command).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_VOICE_STATE"));
        assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'voice-command.confirm'")
                .query(Long.class).single()).isEqualTo(1);
    }

    // --- S02 + S03 clarifications -----------------------------------------------------------------

    @Test
    void anAmbiguousProductBlocksConfirmationUntilClarified() throws Exception {
        UUID command = proposed(APEX_ORDER);
        JsonNode view = get(command);
        assertThat(view.get("status").asString()).isEqualTo("NEEDS_CLARIFICATION");
        JsonNode pack = open(view, "items[0].product");
        assertThat(pack.get("kind").asString()).isEqualTo("PICK");
        assertThat(pack.get("reason").asString()).isEqualTo("BRAND_OR_PACK_UNCLEAR");
        assertThat(values(pack.get("candidates"), "label"))
                .containsExactly("Asian Paints Apex 1L", "Asian Paints Apex 4L");
        assertThat(open(view, "godown").get("candidates")).hasSize(2);
        LocalDate monday = LocalDate.now(ZoneId.of("Asia/Kolkata")).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        assertThat(view.at("/proposal/slots/requestedDate/value").asString()).isEqualTo(monday.toString());
        assertThat(view.at("/proposal/slots/requestedDate/label").asString()).startsWith("next Monday → ");
        assertThat(view.at("/proposal/readyToConfirm").asBoolean()).isFalse();
        confirm(command, newKey(), 1, view.at("/proposal/hash").asString()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_VOICE_STATE"));

        // Only proposed candidates: another product, or one of another business, is refused.
        clarify(command, 1, answer("items[0].product", ambuja.toString(), null)).andExpect(status().isUnprocessableContent());
        clarify(command, 1, answer("customer", ramesh.toString(), null)).andExpect(status().isUnprocessableContent());
        clarify(command, 1, answer("items[0].product", null, "Apex")).andExpect(status().isUnprocessableContent());

        JsonNode second = iam.read(clarify(command, 1, answer("items[0].product", apex4.toString(), null),
                answer("godown", main.toString(), null)).andExpect(status().isOk()));
        assertThat(second.at("/proposal/revision").asInt()).isEqualTo(2);
        // BOX is not a unit of the 4L can: the unit must be chosen among the product's.
        JsonNode unit = open(second, "items[0].unit");
        assertThat(unit.get("reason").asString()).isEqualTo("UNIT_NOT_FOR_PRODUCT");
        assertThat(values(unit.get("candidates"), "id")).containsExactly("CAN");

        // A stale answer conflicts.
        clarify(command, 1, answer("items[0].unit", "CAN", null)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        JsonNode ready = iam.read(clarify(command, 2, answer("items[0].unit", "CAN", null)).andExpect(status().isOk()));
        assertThat(ready.get("status").asString()).isEqualTo("READY_TO_CONFIRM");
        assertThat(count("sales_order")).isZero();

        JsonNode executed = iam.read(confirm(command, newKey(), 3, ready.at("/proposal/hash").asString())
                .andExpect(status().isOk()));
        JsonNode order = get("/v1/orders/" + executed.at("/result/id").asString());
        assertThat(order.get("status").asString()).isEqualTo("DRAFT");
        assertThat(order.at("/lines/0/unit").asString()).isEqualTo("CAN");
        assertThat(order.get("requestedDate").asString()).isEqualTo(monday.toString());
    }

    @Test
    void anUnspokenUnitIsPrefilledButMustBeConfirmed() throws Exception {
        UUID command = proposed(BISLERI_ORDER);
        JsonNode view = get(command);
        JsonNode unit = open(view, "items[0].unit");
        assertThat(unit.get("reason").asString()).isEqualTo("CONFIRM_UNIT");
        assertThat(unit.get("suggested").asString()).isEqualTo("BOTTLE");
        assertThat(values(unit.get("candidates"), "id")).containsExactly("BOTTLE", "BOX");
        assertThat(open(view, "requestedDate").get("kind").asString()).isEqualTo("VALUE");

        clarify(command, 1, answer("requestedDate", null, "soon")).andExpect(status().isUnprocessableContent());
        JsonNode ready = iam.read(clarify(command, 1, answer("items[0].unit", "BOX", null),
                answer("requestedDate", null, "2026-12-31"), answer("godown", main.toString(), null))
                .andExpect(status().isOk()));
        assertThat(ready.get("status").asString()).isEqualTo("READY_TO_CONFIRM");
        assertThat(ready.at("/proposal/slots/items[0].unit/value").asString()).isEqualTo("BOX");
    }

    // --- dispatch, inward, queries ----------------------------------------------------------------

    @Test
    void dispatchesAreDraftsAndInwardsPostStock() throws Exception {
        UUID dispatch = proposed(DISPATCH);
        JsonNode view = get(dispatch);
        assertThat(view.get("status").asString()).isEqualTo("READY_TO_CONFIRM");
        JsonNode created = iam.read(confirm(dispatch, newKey(), 1, view.at("/proposal/hash").asString())
                .andExpect(status().isOk()));
        assertThat(created.at("/result/type").asString()).isEqualTo("DISPATCH");
        assertThat(get("/v1/dispatches/" + created.at("/result/id").asString()).get("status").asString())
                .isEqualTo("DRAFT");
        assertThat(balance(ambuja)).isEqualTo("100");

        UUID inward = proposed(INWARD);
        JsonNode proposal = get(inward);
        assertThat(proposal.get("status").asString()).isEqualTo("READY_TO_CONFIRM");
        confirm(inward, newKey(), 1, proposal.at("/proposal/hash").asString()).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.type").value("STOCK_DOCUMENT"));
        assertThat(balance(ultratech)).isEqualTo("100");
    }

    @Test
    void queriesAreAnsweredWithoutConfirmation() throws Exception {
        postAs(owner, "/v1/cash-receipts", "{\"customerId\":\"" + ramesh + "\",\"amount\":700}")
                .andExpect(status().isCreated());
        UUID command = proposed(NOT_PAID);
        JsonNode view = get(command);
        assertThat(view.get("status").asString()).isEqualTo("ANSWERED");
        assertThat(view.get("intent").asString()).isEqualTo("QUERY_OUTSTANDING");
        assertThat(view.at("/answer/balance").asLong()).isEqualTo(-700);
        assertThat(view.at("/answer/customerName").asString()).isEqualTo("Ramesh Traders");
        confirm(command, newKey(), 1, view.at("/proposal/hash").asString()).andExpect(status().isConflict());
    }

    @Test
    void splitAndUnsupportedCommandsChangeNothing() throws Exception {
        JsonNode split = get(proposed(SPLIT));
        assertThat(split.get("status").asString()).isEqualTo("NEEDS_SPLIT");
        assertThat(values(split.get("detectedIntents"))).containsExactly("CREATE_ORDER", "RECORD_CASH_RECEIPT");
        assertThat(split.get("proposal").isNull()).isTrue();
        JsonNode unsupported = get(proposed(DESTRUCTIVE));
        assertThat(unsupported.get("status").asString()).isEqualTo("UNSUPPORTED");
        assertThat(unsupported.get("unsupportedReason").asString()).isEqualTo("DESTRUCTIVE_REQUEST");
        assertThat(count("sales_order")).isZero();
        assertThat(count("payment")).isZero();
    }

    // --- S06 failures -----------------------------------------------------------------------------

    @Test
    void providerFailuresLeaveBusinessDataUnchanged() throws Exception {
        long movements = count("stock_movement");
        UUID invalid = proposed("__mock:invalid_output__");
        assertThat(get(invalid).get("failureCode").asString()).isEqualTo("INVALID_MODEL_OUTPUT");
        assertThat(attempts(invalid)).isEqualTo(1);

        UUID misconfigured = proposed("__mock:misconfigured__");
        assertThat(get(misconfigured).get("status").asString()).isEqualTo("FAILED");
        assertThat(attempts(misconfigured)).isEqualTo(1);

        // Retryable failures are retried, a bounded number of times.
        UUID timeout = proposed("__mock:timeout__");
        JsonNode failed = get(timeout);
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("failureCode").asString()).isEqualTo("PROVIDER_TIMEOUT");
        assertThat(attempts(timeout)).isEqualTo(4);

        // One transient failure, then the proposal.
        extractionStub.failNext(new ExtractionFailure("PROVIDER_RATE_LIMITED", 429, true, "slow down"));
        UUID recovered = proposed(CASH);
        assertThat(get(recovered).get("status").asString()).isEqualTo("READY_TO_CONFIRM");
        assertThat(attempts(recovered)).isEqualTo(2);

        // An answer outside contract v1 is never a proposal.
        extractionStub.answer("odd", "{\"status\":\"OK\",\"intent\":\"RECORD_CASH_RECEIPT\",\"fields\":{},"
                + "\"surprise\":1,\"requestId\":\"${requestId}\",\"schemaVersion\":\"1\"}");
        assertThat(get(proposed("odd")).get("failureCode").asString()).isEqualTo("CONTRACT_MISMATCH");

        assertThat(count("payment")).isZero();
        assertThat(count("sales_order")).isZero();
        assertThat(count("stock_movement")).isEqualTo(movements);
    }

    // --- permissions, cancel, expiry, retention ---------------------------------------------------

    @Test
    void permissionsDecideTheIntentsAndAreCheckedAgainAtConfirm() throws Exception {
        JsonNode worker = iam.signIn("worker@example.test");
        UUID workerId = iam.addWorker(owner, businessId, worker, "worker@example.test");
        submit(worker, submitBody("w-0", CASH)).andExpect(status().isForbidden());
        permissions(workerId, "[\"VOICE_COMMAND_USE\"]", 0);
        submit(worker, submitBody("w-0", CASH)).andExpect(status().isForbidden());
        permissions(workerId, "[\"VOICE_COMMAND_USE\",\"CASH_RECEIPT_RECORD\"]", 1);

        UUID claim = id(iam.read(submit(worker, submitBody("w-1", UPI_CLAIM)).andExpect(status().isAccepted())));
        UUID cash = id(iam.read(submit(worker, submitBody("w-2", CASH)).andExpect(status().isAccepted())));
        this.worker.processPending();
        assertThat(extractionStub.requests().getFirst().allowedIntents()).containsExactly("RECORD_CASH_RECEIPT");
        JsonNode refused = iam.read(iam.getScoped(worker, businessId, "/v1/voice-commands/" + claim));
        assertThat(refused.get("status").asString()).isEqualTo("UNSUPPORTED");
        assertThat(refused.get("unsupportedReason").asString()).isEqualTo("INTENT_NOT_ALLOWED");

        JsonNode ready = iam.read(iam.getScoped(worker, businessId, "/v1/voice-commands/" + cash));
        assertThat(ready.get("status").asString()).isEqualTo("READY_TO_CONFIRM");
        // Another member (even the owner) cannot see or confirm it.
        iam.getScoped(owner, businessId, "/v1/voice-commands/" + cash).andExpect(status().isNotFound());
        permissions(workerId, "[\"VOICE_COMMAND_USE\"]", 2);
        mockMvc.perform(post("/v1/voice-commands/" + cash + "/confirm")
                        .header("Authorization", bearer(worker))
                        .header("X-Business-Id", businessId.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"revision\":1,\"hash\":\"" + ready.at("/proposal/hash").asString() + "\"}"))
                .andExpect(status().isForbidden());
        assertThat(count("payment")).isZero();
    }

    @Test
    void cancelledAndExpiredCommandsCannotRunAndTranscriptsArePurged() throws Exception {
        UUID cancelled = proposed(CASH);
        String hash = get(cancelled).at("/proposal/hash").asString();
        cancel(cancelled).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        cancel(cancelled).andExpect(status().isOk());
        confirm(cancelled, newKey(), 1, hash).andExpect(status().isConflict());

        UUID stale = proposed(APEX_ORDER);
        jdbc.sql("UPDATE voice_command SET expires_at = now() - interval '1 minute' WHERE id = :id")
                .param("id", stale).update();
        worker.processPending();
        assertThat(get(stale).get("status").asString()).isEqualTo("EXPIRED");

        jdbc.sql("UPDATE voice_command SET ended_at = now() - interval '91 days' WHERE id = :id")
                .param("id", cancelled).update();
        assertThat(retention.purge()).isEqualTo(1);
        assertThat(get(cancelled).get("transcript").isNull()).isTrue();
        assertThat(get(stale).get("transcript").asString()).isEqualTo(APEX_ORDER);
        assertThat(count("payment")).isZero();
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** Submits as the owner and runs the worker; returns the command id. */
    private UUID proposed(String transcript) throws Exception {
        UUID id = id(iam.read(submit(owner, submitBody(UUID.randomUUID().toString(), transcript))
                .andExpect(status().isAccepted())));
        worker.processPending();
        return id;
    }

    private static String submitBody(String operation, String transcript) {
        return "{\"clientOperationId\":\"" + operation + "\",\"transcript\":\"" + transcript
                + "\",\"locale\":\"hi-IN\",\"asrVersion\":\"whisper-small-q5_1\"}";
    }

    private static String answer(String field, String candidateId, String value) {
        return "{\"field\":\"" + field + "\"" + (candidateId == null ? "" : ",\"candidateId\":\"" + candidateId + "\"")
                + (value == null ? "" : ",\"value\":\"" + value + "\"") + "}";
    }

    private ResultActions submit(JsonNode caller, String body) throws Exception {
        return mockMvc.perform(post("/v1/voice-commands")
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions clarify(UUID command, int revision, String... answers) throws Exception {
        return postAs(owner, "/v1/voice-commands/" + command + "/clarifications",
                "{\"revision\":" + revision + ",\"answers\":[" + String.join(",", answers) + "]}");
    }

    private ResultActions confirm(UUID command, String key, int revision, String hash) throws Exception {
        return mockMvc.perform(post("/v1/voice-commands/" + command + "/confirm")
                .header("Authorization", bearer(owner))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\":" + revision + ",\"hash\":\"" + hash + "\"}"));
    }

    private ResultActions cancel(UUID command) throws Exception {
        return postAs(owner, "/v1/voice-commands/" + command + "/cancel", "{}");
    }

    private JsonNode get(UUID command) throws Exception {
        return get("/v1/voice-commands/" + command);
    }

    private JsonNode get(String path) throws Exception {
        return iam.read(iam.getScoped(owner, businessId, path).andExpect(status().isOk()));
    }

    private static JsonNode open(JsonNode view, String field) {
        for (JsonNode item : view.at("/proposal/openItems")) {
            if (item.get("field").asString().equals(field)) {
                return item;
            }
        }
        throw new AssertionError("no open item " + field + " in " + view.at("/proposal/openItems"));
    }

    private long attempts(UUID command) {
        return jdbc.sql("SELECT count(*) FROM voice_extraction_attempt WHERE command_id = :id")
                .param("id", command).query(Long.class).single();
    }

    private String balance(UUID product) throws Exception {
        return get("/v1/stock/balances?productId=" + product).at("/items/0/quantity").asString();
    }

    private UUID customer(String username, String name, String alias) throws Exception {
        UUID id = create("/v1/customers", "{\"username\":\"" + username + "\",\"name\":\"" + name + "\"}");
        postAs(owner, "/v1/customers/" + id + "/aliases", "{\"alias\":\"" + alias + "\"}")
                .andExpect(status().is2xxSuccessful());
        return id;
    }

    private UUID product(String sku, String name, String unit, String alias) throws Exception {
        UUID id = create("/v1/products", "{\"sku\":\"" + sku + "\",\"name\":\"" + name + "\",\"baseUnit\":\"" + unit
                + "\",\"price\":1000}");
        postAs(owner, "/v1/products/" + id + "/aliases", "{\"alias\":\"" + alias + "\"}")
                .andExpect(status().is2xxSuccessful());
        return id;
    }

    private void permissions(UUID workerId, String permissions, long version) throws Exception {
        putAs(owner, "/v1/iam/workers/" + workerId + "/permissions",
                "{\"permissions\":" + permissions + ",\"version\":" + version + "}").andExpect(status().isOk());
    }

    private ResultActions postAs(JsonNode caller, String path, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions putAs(JsonNode caller, String path, String body) throws Exception {
        return mockMvc.perform(put(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private UUID create(String path, String json) throws Exception {
        return id(iam.read(postAs(owner, path, json).andExpect(status().isCreated())));
    }

    private static List<String> values(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.get(field).asString()));
        return values;
    }

    private static List<String> values(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.asString()));
        return values;
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }
}
