package org.myorg.dispatchpay.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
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
 * M09.S05 gate: a pending cheque does not count as cleared cash.
 * M09.S06 gate: the same bank credit cannot clear two cheques; a return reverses the settlement.
 * Also: post-dated cheques clear only from their date, a returned cheque may be presented again, and
 * a cheque answers a cheque claim while it is not returned.
 */
class ChequeReceiptIT extends IntegrationTest {

    private static final String OWNER_EMAIL = "owner@example.test";
    private static final String WORKER_EMAIL = "worker@example.test";
    private static final String OTHER_OWNER = "other-owner@example.test";

    /** A week ago: safely in the past in any business time zone. */
    private static final String DATED = LocalDate.now().minusDays(7).toString();

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID soap;
    private UUID ram;
    private UUID inv1;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn(OWNER_EMAIL);
        businessId = iam.createBusiness(owner, "Sharma Traders");
        main = create("/v1/godowns", "{\"name\":\"Main Godown\"}");
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
        postAs(owner, "/v1/stock/inwards", "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":100}]}").andExpect(status().isCreated());
        ram = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isCreated())));
        inv1 = invoice(ram, "INV-1", 10000);
    }

    // --- S05 record -------------------------------------------------------------------------------

    @Test
    void aPendingChequeDoesNotCountUntilCleared() throws Exception {
        String body = cheque("100001", 12000, DATED);
        String key = newKey();
        JsonNode pending = iam.read(record(owner, key, body).andExpect(status().isCreated()));
        assertThat(pending.get("number").asString()).isEqualTo("CHQ-000001");
        assertThat(pending.get("status").asString()).isEqualTo("PENDING");
        assertThat(pending.get("bankName").asString()).isEqualTo("HDFC Bank");
        assertThat(pending.get("presentation").asInt()).isEqualTo(1);
        assertThat(pending.get("postDated").asBoolean()).isFalse();
        assertThat(pending.get("unappliedAmount").asLong()).isZero();
        UUID cheque = id(pending);

        // A retry replays: one cheque.
        record(owner, key, body).andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(cheque.toString()));
        assertThat(count("cheque_receipt")).isEqualTo(1);

        // Pending: no payment, nothing owed changes.
        assertThat(count("payment")).isZero();
        JsonNode statement = get("/v1/customers/" + ram + "/statement");
        assertThat(statement.get("closingBalance").asLong()).isEqualTo(60000);
        assertThat(types(statement)).doesNotContain("CHEQUE_RECEIPT");

        String clearKey = newKey();
        String clearBody = "{\"bankReference\":\"HDFC-TXN-1\",\"allocations\":[{\"invoiceId\":\"" + inv1
                + "\",\"amount\":10000}]}";
        JsonNode cleared = iam.read(clear(owner, cheque, clearKey, clearBody).andExpect(status().isOk()));
        assertThat(cleared.get("status").asString()).isEqualTo("CLEARED");
        assertThat(cleared.get("allocatedAmount").asLong()).isEqualTo(10000);
        assertThat(cleared.get("unappliedAmount").asLong()).isEqualTo(2000);
        assertThat(cleared.at("/clearances/0/paymentNumber").asString()).isEqualTo("CHQ-000001");
        assertThat(cleared.at("/clearances/0/bankReference").asString()).isEqualTo("HDFC-TXN-1");
        assertThat(cleared.at("/clearances/0/allocations/0/amount").asLong()).isEqualTo(10000);
        clear(owner, cheque, clearKey, clearBody).andExpect(status().isOk())
                .andExpect(header().string("Idempotency-Replayed", "true"));
        assertThat(count("payment")).isEqualTo(1);

        assertThat(get("/v1/invoices/" + inv1).get("status").asString()).isEqualTo("SETTLED");
        statement = get("/v1/customers/" + ram + "/statement");
        assertThat(statement.get("closingBalance").asLong()).isEqualTo(48000);
        assertThat(types(statement)).contains("CHEQUE_RECEIPT");
        assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action IN ('cheque-receipt.record',"
                + " 'cheque-receipt.clear')").query(Long.class).single()).isEqualTo(2);

        // Clearing twice fails; cash endpoints do not see cheque payments.
        clear(owner, cheque, "{\"bankReference\":\"HDFC-TXN-2\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CHEQUE_STATE"));
        assertThat(iam.read(iam.getScoped(owner, businessId, "/v1/cash-receipts")).get("items")).isEmpty();
        assertThat(values(get("/v1/cheque-receipts?invoiceId=" + inv1).get("items"), "number"))
                .containsExactly("CHQ-000001");
    }

    @Test
    void recordingIsValidated() throws Exception {
        record(owner, cheque("100001", 100, DATED)).andExpect(status().isCreated());
        record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":100,\"chequeNumber\":\"100001\",\"chequeDate\":\""
                + DATED + "\",\"bankName\":\"hdfc bank\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_CHEQUE"));
        String customer = "{\"customerId\":\"" + ram + "\",";
        for (String body : List.of(
                "{\"amount\":100,\"chequeNumber\":\"100002\",\"chequeDate\":\"" + DATED + "\",\"bankName\":\"SBI\"}",
                customer + "\"amount\":0,\"chequeNumber\":\"100002\",\"chequeDate\":\"" + DATED + "\",\"bankName\":\"SBI\"}",
                customer + "\"amount\":100,\"chequeNumber\":\"12345\",\"chequeDate\":\"" + DATED + "\",\"bankName\":\"SBI\"}",
                customer + "\"amount\":100,\"chequeNumber\":\"12345a\",\"chequeDate\":\"" + DATED + "\",\"bankName\":\"SBI\"}",
                customer + "\"amount\":100,\"chequeNumber\":\"100002\",\"bankName\":\"SBI\"}",
                customer + "\"amount\":100,\"chequeNumber\":\"100002\",\"chequeDate\":\"" + DATED + "\"}",
                customer + "\"amount\":100,\"chequeNumber\":\"100002\",\"chequeDate\":\"" + DATED
                        + "\",\"bankName\":\"SBI\",\"receivedOn\":\"2999-01-01\"}")) {
            record(owner, body).andExpect(status().isUnprocessableContent());
        }
        assertThat(count("cheque_receipt")).isEqualTo(1);
    }

    @Test
    void aPostDatedChequeClearsOnlyFromItsDate() throws Exception {
        JsonNode pdc = iam.read(record(owner, cheque("200001", 5000, "2999-01-01")).andExpect(status().isCreated()));
        assertThat(pdc.get("postDated").asBoolean()).isTrue();
        assertThat(pdc.get("stale").asBoolean()).isFalse();
        clear(owner, id(pdc), "{\"bankReference\":\"REF-PDC\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CHEQUE_STATE"));
        assertThat(count("payment")).isZero();
        assertThat(values(get("/v1/cheque-receipts?chequeDateTo=" + DATED).get("items"), "id")).isEmpty();

        // An old cheque is flagged stale, but can still clear.
        JsonNode old = iam.read(record(owner, cheque("200002", 5000, "2020-01-01")));
        assertThat(old.get("stale").asBoolean()).isTrue();
        clear(owner, id(old), "{\"bankReference\":\"REF-OLD\"}").andExpect(status().isOk());
        // Never before it was received, nor in the future.
        UUID fresh = id(iam.read(record(owner, cheque("200003", 5000, DATED))));
        clear(owner, fresh, "{\"bankReference\":\"REF-F\",\"clearedOn\":\"2020-01-01\"}")
                .andExpect(status().isUnprocessableContent());
        clear(owner, fresh, "{\"bankReference\":\"REF-F\",\"clearedOn\":\"2999-01-01\"}")
                .andExpect(status().isUnprocessableContent());
        clear(owner, fresh, "{}").andExpect(status().isUnprocessableContent());
    }

    // --- S06 outcomes -----------------------------------------------------------------------------

    @Test
    void oneBankCreditClearsOneCheque() throws Exception {
        UUID first = id(iam.read(record(owner, cheque("300001", 1000, DATED))));
        UUID second = id(iam.read(record(owner, cheque("300002", 1000, DATED))));
        clear(owner, first, "{\"bankReference\":\"utr-777\"}").andExpect(status().isOk());
        clear(owner, second, "{\"bankReference\":\"UTR-777\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_BANK_REFERENCE"));
        assertThat(get("/v1/cheque-receipts/" + second).get("status").asString()).isEqualTo("PENDING");

        // Even after the first cheque bounces, its credit cannot clear another.
        returnCheque(owner, first, "{\"reason\":\"insufficient funds\"}").andExpect(status().isOk());
        clear(owner, second, "{\"bankReference\":\"UTR-777\"}").andExpect(status().isConflict());

        // Racing clearances of different cheques with one reference: one wins.
        UUID third = id(iam.read(record(owner, cheque("300003", 1000, DATED))));
        List<UUID> racing = List.of(second, third);
        int cleared = 0;
        for (ResultActions result : concurrently(2,
                index -> clear(owner, racing.get(index), "{\"bankReference\":\"UTR-888\"}"))) {
            int status = result.andReturn().getResponse().getStatus();
            assertThat(status).isIn(200, 409);
            cleared += status == 200 ? 1 : 0;
        }
        assertThat(cleared).isEqualTo(1);
    }

    @Test
    void aReturnAfterClearingReversesTheSettlementAndTheChequeMayBePresentedAgain() throws Exception {
        UUID cheque = id(iam.read(record(owner, cheque("400001", 10000, DATED))));
        clear(owner, cheque, "{\"bankReference\":\"REF-1\",\"allocations\":[{\"invoiceId\":\"" + inv1
                + "\",\"amount\":10000}]}").andExpect(status().isOk());
        assertThat(get("/v1/invoices/" + inv1).get("status").asString()).isEqualTo("SETTLED");

        returnCheque(owner, cheque, "{}").andExpect(status().isUnprocessableContent());
        JsonNode returned = iam.read(returnCheque(owner, cheque, "{\"reason\":\"signature mismatch\"}")
                .andExpect(status().isOk()));
        assertThat(returned.get("status").asString()).isEqualTo("RETURNED");
        assertThat(returned.get("allocatedAmount").asLong()).isZero();
        assertThat(returned.at("/clearances/0/paymentStatus").asString()).isEqualTo("REVERSED");
        assertThat(returned.at("/clearances/0/allocations/0/status").asString()).isEqualTo("REVERSED");
        assertThat(returned.at("/returns/0/reason").asString()).isEqualTo("signature mismatch");
        assertThat(returned.at("/returns/0/paymentId").asString())
                .isEqualTo(returned.at("/clearances/0/paymentId").asString());

        JsonNode reopened = get("/v1/invoices/" + inv1);
        assertThat(reopened.get("status").asString()).isEqualTo("OPEN");
        assertThat(reopened.get("outstandingAmount").asLong()).isEqualTo(10000);
        JsonNode statement = get("/v1/customers/" + ram + "/statement");
        assertThat(statement.get("closingBalance").asLong()).isEqualTo(60000);
        assertThat(types(statement)).contains("CHEQUE_RECEIPT", "CHEQUE_RECEIPT_REVERSAL");

        // A second return restores nothing.
        returnCheque(owner, cheque, "{\"reason\":\"again\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CHEQUE_STATE"));
        assertThat(count("payment_reversal")).isEqualTo(1);

        // Presented again: pending, then cleared as its own payment.
        represent(owner, cheque).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.presentation").value(2));
        represent(owner, cheque).andExpect(status().isConflict());
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(60000);
        JsonNode again = iam.read(clear(owner, cheque, "{\"bankReference\":\"REF-2\"}").andExpect(status().isOk()));
        assertThat(again.at("/clearances/1/paymentNumber").asString()).isEqualTo("CHQ-000001/2");
        assertThat(again.get("unappliedAmount").asLong()).isEqualTo(10000);
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(50000);
    }

    @Test
    void aPendingChequeReturnsWithoutTouchingBalances() throws Exception {
        UUID cheque = id(iam.read(record(owner, cheque("500001", 7000, DATED))));
        JsonNode returned = iam.read(returnCheque(owner, cheque, "{\"reason\":\"account closed\"}")
                .andExpect(status().isOk()));
        assertThat(returned.at("/returns/0/paymentId").isNull()).isTrue();
        assertThat(count("payment")).isZero();
        assertThat(count("payment_reversal")).isZero();
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(60000);
        clear(owner, cheque, "{\"bankReference\":\"REF-X\"}").andExpect(status().isConflict());
    }

    @Test
    void concurrentReturnsReverseOnce() throws Exception {
        UUID cheque = id(iam.read(record(owner, cheque("600001", 10000, DATED))));
        clear(owner, cheque, "{\"bankReference\":\"REF-C\",\"allocations\":[{\"invoiceId\":\"" + inv1
                + "\",\"amount\":10000}]}").andExpect(status().isOk());
        int returned = 0;
        for (ResultActions result : concurrently(5,
                index -> returnCheque(owner, cheque, "{\"reason\":\"race " + index + "\"}"))) {
            int status = result.andReturn().getResponse().getStatus();
            assertThat(status).isIn(200, 409);
            returned += status == 200 ? 1 : 0;
        }
        assertThat(returned).isEqualTo(1);
        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(10000);
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(60000);
    }

    // --- claims -----------------------------------------------------------------------------------

    @Test
    void aChequeAnswersAChequeClaimWhileNotReturned() throws Exception {
        UUID claim = id(iam.read(postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"CHEQUE\",\"amount\":5000,\"reference\":\"700001\"}").andExpect(status().isCreated())));
        UUID cashClaim = id(iam.read(postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"CASH\",\"amount\":5000}")));
        record(owner, withClaim(cheque("700001", 5000, DATED), cashClaim)).andExpect(status().isUnprocessableContent());

        JsonNode cheque = iam.read(record(owner, withClaim(cheque("700001", 5000, DATED), claim))
                .andExpect(status().isCreated()));
        assertThat(cheque.get("claimNumber").asString()).isEqualTo("PC-000001");
        assertThat(get("/v1/payment-claims/" + claim).get("status").asString()).isEqualTo("RECEIVED");
        record(owner, withClaim(cheque("700002", 5000, DATED), claim))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CLAIM_STATE"));

        returnCheque(owner, id(cheque), "{\"reason\":\"refer to drawer\"}").andExpect(status().isOk());
        assertThat(get("/v1/payment-claims/" + claim).get("status").asString()).isEqualTo("SUBMITTED");
        represent(owner, id(cheque)).andExpect(status().isOk());
        assertThat(get("/v1/payment-claims/" + claim).get("status").asString()).isEqualTo("RECEIVED");

        // Withdrawn while returned: the re-presented cheque no longer answers it.
        returnCheque(owner, id(cheque), "{\"reason\":\"refer to drawer\"}").andExpect(status().isOk());
        postAs(owner, "/v1/payment-claims/" + claim + "/withdraw", "{}").andExpect(status().isOk());
        represent(owner, id(cheque)).andExpect(status().isOk())
                .andExpect(jsonPath("$.claimId").isEmpty());
        assertThat(get("/v1/payment-claims/" + claim).get("status").asString()).isEqualTo("WITHDRAWN");
    }

    // --- access -----------------------------------------------------------------------------------

    @Test
    void onlyChequeManagersChangeChequesAndReadersOnlyRead() throws Exception {
        UUID ownerCheque = id(iam.read(record(owner, cheque("800001", 100, DATED))));
        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        record(worker, cheque("800002", 100, DATED)).andExpect(status().isForbidden());
        iam.getScoped(worker, businessId, "/v1/cheque-receipts").andExpect(status().isForbidden());

        grant(workerId, "[\"PAYMENT_READ\"]", 0);
        assertThat(iam.read(iam.getScoped(worker, businessId, "/v1/cheque-receipts")).get("items")).hasSize(1);
        clear(worker, ownerCheque, "{\"bankReference\":\"R-1\"}").andExpect(status().isForbidden());

        grant(workerId, "[\"CHEQUE_MANAGE\"]", 1);
        record(worker, cheque("800002", 100, DATED)).andExpect(status().isCreated());
        assertThat(iam.read(iam.getScoped(worker, businessId, "/v1/cheque-receipts")).get("items")).hasSize(2);
        // Allocating needs ALLOCATION_MANAGE.
        clear(worker, ownerCheque, "{\"bankReference\":\"R-1\",\"allocations\":[{\"invoiceId\":\"" + inv1
                + "\",\"amount\":100}]}").andExpect(status().isForbidden());
        clear(worker, ownerCheque, "{\"bankReference\":\"R-1\"}").andExpect(status().isOk());
        returnCheque(worker, ownerCheque, "{\"reason\":\"bounced\"}").andExpect(status().isOk());

        JsonNode other = iam.signIn(OTHER_OWNER);
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        iam.getScoped(other, otherBusiness, "/v1/cheque-receipts/" + ownerCheque).andExpect(status().isNotFound());
        assertThat(iam.read(iam.getScoped(other, otherBusiness, "/v1/cheque-receipts")).get("items")).isEmpty();
        mockMvc.perform(post("/v1/cheque-receipts/" + ownerCheque + "/represent")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey()))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/v1/cheque-receipts")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cheque("800003", 100, DATED)))
                .andExpect(status().isUnprocessableContent());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private String cheque(String number, long amount, String chequeDate) {
        return "{\"customerId\":\"" + ram + "\",\"amount\":" + amount + ",\"chequeNumber\":\"" + number
                + "\",\"chequeDate\":\"" + chequeDate + "\",\"bankName\":\"HDFC Bank\",\"branch\":\"Karol Bagh\"}";
    }

    private static String withClaim(String body, UUID claim) {
        return body.substring(0, body.length() - 1) + ",\"claimId\":\"" + claim + "\"}";
    }

    /** An external invoice of {@code amount} goods, linked to a fresh confirmed dispatch of the customer. */
    private UUID invoice(UUID customer, String number, long amount) throws Exception {
        UUID dispatch = id(iam.read(postAs(owner, "/v1/dispatches", "{\"customerId\":\"" + customer
                + "\",\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":1}]}")
                .andExpect(status().isCreated())));
        postAs(owner, "/v1/dispatches/" + dispatch + "/confirm", "{\"version\":0}").andExpect(status().isOk());
        removeIssuedInvoice(dispatch);
        return id(iam.read(postAs(owner, "/v1/dispatches/" + dispatch + "/invoice-link", "{\"invoice\":{\"number\":\""
                + number + "\",\"invoiceDate\":\"2026-11-20\",\"goodsAmount\":" + amount + "}}")
                .andExpect(status().isOk())));
    }

    private ResultActions record(JsonNode caller, String body) throws Exception {
        return record(caller, newKey(), body);
    }

    private ResultActions record(JsonNode caller, String key, String body) throws Exception {
        return send(caller, "/v1/cheque-receipts", key, body);
    }

    private ResultActions clear(JsonNode caller, UUID cheque, String body) throws Exception {
        return clear(caller, cheque, newKey(), body);
    }

    private ResultActions clear(JsonNode caller, UUID cheque, String key, String body) throws Exception {
        return send(caller, "/v1/cheque-receipts/" + cheque + "/clear", key, body);
    }

    private ResultActions returnCheque(JsonNode caller, UUID cheque, String body) throws Exception {
        return postAs(caller, "/v1/cheque-receipts/" + cheque + "/return", body);
    }

    private ResultActions represent(JsonNode caller, UUID cheque) throws Exception {
        return mockMvc.perform(post("/v1/cheque-receipts/" + cheque + "/represent")
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey()));
    }

    private ResultActions postAs(JsonNode caller, String path, String body) throws Exception {
        return send(caller, path, newKey(), body);
    }

    private ResultActions send(JsonNode caller, String path, String key, String body) throws Exception {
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
        return id(iam.read(postAs(owner, path, json).andExpect(status().isCreated())));
    }

    private void grant(UUID workerId, String permissionsJson, long version) throws Exception {
        mockMvc.perform(put("/v1/iam/workers/" + workerId + "/permissions")
                        .header("Authorization", bearer(owner))
                        .header("X-Business-Id", businessId.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":" + permissionsJson + ",\"version\":" + version + "}"))
                .andExpect(status().isOk());
    }

    private static List<String> types(JsonNode statement) {
        return values(statement.get("entries"), "type");
    }

    private static List<String> values(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.get(field).asString()));
        return values;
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
