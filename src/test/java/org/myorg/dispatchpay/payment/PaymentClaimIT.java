package org.myorg.dispatchpay.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
 * M09.S01 gate: a claim (with or without a screenshot) leaves outstanding unchanged. Also: retries
 * create one claim, a reference is claimed once per method, and access is permission- and
 * tenant-scoped.
 */
class PaymentClaimIT extends IntegrationTest {

    private static final String OWNER_EMAIL = "owner@example.test";
    private static final String WORKER_EMAIL = "worker@example.test";
    private static final String OTHER_WORKER_EMAIL = "other-worker@example.test";
    private static final String OTHER_OWNER = "other-owner@example.test";

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID ram;
    private UUID ramOpening;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn(OWNER_EMAIL);
        businessId = iam.createBusiness(owner, "Sharma Traders");
        ram = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isCreated())));
        ramOpening = UUID.fromString(get("/v1/invoices?customerId=" + ram).at("/items/0/id").asString());
    }

    // --- the gate ---------------------------------------------------------------------------------

    @Test
    void aClaimLeavesWhatIsOwedUnchanged() throws Exception {
        String body = "{\"customerId\":\"" + ram + "\",\"method\":\"upi\",\"amount\":50000,\"paidOn\":\"2026-12-01\","
                + "\"reference\":\" 433912345678 \",\"note\":\"paid on PhonePe\","
                + "\"invoices\":[{\"invoiceId\":\"" + ramOpening + "\",\"amount\":50000}]}";
        String key = newKey();
        JsonNode claim = iam.read(submit(owner, key, body).andExpect(status().isCreated()));
        assertThat(claim.get("number").asString()).isEqualTo("PC-000001");
        assertThat(claim.get("status").asString()).isEqualTo("SUBMITTED");
        assertThat(claim.get("method").asString()).isEqualTo("UPI");
        assertThat(claim.get("amount").asLong()).isEqualTo(50000);
        assertThat(claim.get("paidOn").asString()).isEqualTo("2026-12-01");
        assertThat(claim.get("reference").asString()).isEqualTo("433912345678");
        assertThat(claim.at("/customer/name").asString()).isEqualTo("Ram Stores");
        assertThat(claim.at("/invoices/0/invoiceId").asString()).isEqualTo(ramOpening.toString());
        assertThat(claim.at("/invoices/0/amount").asLong()).isEqualTo(50000);

        // A retry replays the same claim.
        submit(owner, key, body).andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(claim.get("id").asString()));
        assertThat(count("payment_claim")).isEqualTo(1);

        // Nothing owed moved.
        JsonNode invoice = get("/v1/invoices/" + ramOpening);
        assertThat(invoice.get("outstandingAmount").asLong()).isEqualTo(50000);
        assertThat(get("/v1/customers/" + ram + "/statement").toString()).doesNotContain(claim.get("id").asString());
        assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'payment-claim.submit'")
                .query(Long.class).single()).isEqualTo(1);

        // Cash needs no reference and still changes nothing.
        JsonNode cash = iam.read(submit(owner, "{\"customerId\":\"" + ram + "\",\"method\":\"CASH\",\"amount\":100}")
                .andExpect(status().isCreated()));
        assertThat(cash.get("reference").isNull()).isTrue();
        assertThat(cash.get("invoices")).isEmpty();
        assertThat(get("/v1/invoices/" + ramOpening).get("outstandingAmount").asLong()).isEqualTo(50000);

        JsonNode read = get("/v1/payment-claims/" + claim.get("id").asString());
        assertThat(read.get("number").asString()).isEqualTo("PC-000001");
        assertThat(read.at("/invoices/0/amount").asLong()).isEqualTo(50000);
        JsonNode page = get("/v1/payment-claims?size=1");
        assertThat(values(page.get("items"), "number")).containsExactly("PC-000002");
        JsonNode next = get("/v1/payment-claims?size=1&cursor=" + page.get("nextCursor").asString());
        assertThat(values(next.get("items"), "number")).containsExactly("PC-000001");
        assertThat(values(get("/v1/payment-claims?method=upi").get("items"), "number")).containsExactly("PC-000001");
        assertThat(values(get("/v1/payment-claims?invoiceId=" + ramOpening).get("items"), "number"))
                .containsExactly("PC-000001");
    }

    @Test
    void aClaimIsValidated() throws Exception {
        UUID shyam = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"shyam\",\"name\":\"Shyam\","
                + "\"openingBalance\":{\"amount\":700,\"asOfDate\":\"2026-10-31\"}}")));
        UUID shyamOpening = UUID.fromString(get("/v1/invoices?customerId=" + shyam).at("/items/0/id").asString());
        String customer = "{\"customerId\":\"" + ram + "\",";

        for (String body : List.of(
                "{\"method\":\"CASH\",\"amount\":100}",
                customer + "\"amount\":100}",
                customer + "\"method\":\"CARD\",\"amount\":100}",
                customer + "\"method\":\"CASH\"}",
                customer + "\"method\":\"CASH\",\"amount\":0}",
                customer + "\"method\":\"UPI\",\"amount\":100}",
                customer + "\"method\":\"BANK_TRANSFER\",\"amount\":100,\"reference\":\"  \"}",
                customer + "\"method\":\"CHEQUE\",\"amount\":100}",
                customer + "\"method\":\"CASH\",\"amount\":100,\"paidOn\":\"2999-01-01\"}",
                customer + "\"method\":\"CASH\",\"amount\":100,\"paidOn\":\"yesterday\"}",
                customer + "\"method\":\"CASH\",\"amount\":100,\"reference\":\"" + "x".repeat(65) + "\"}",
                customer + "\"method\":\"CASH\",\"amount\":100,\"invoices\":[{\"invoiceId\":\"" + shyamOpening
                        + "\"}]}",
                customer + "\"method\":\"CASH\",\"amount\":100,\"invoices\":[{\"invoiceId\":\"" + UUID.randomUUID()
                        + "\"}]}",
                customer + "\"method\":\"CASH\",\"amount\":100,\"invoices\":[{\"invoiceId\":\"" + ramOpening
                        + "\"},{\"invoiceId\":\"" + ramOpening + "\"}]}",
                customer + "\"method\":\"CASH\",\"amount\":100,\"invoices\":[{\"invoiceId\":\"" + ramOpening
                        + "\",\"amount\":101}]}",
                "{\"customerId\":\"" + UUID.randomUUID() + "\",\"method\":\"CASH\",\"amount\":100}")) {
            submit(owner, body).andExpect(status().isUnprocessableContent());
        }
        assertThat(count("payment_claim")).isZero();
    }

    // --- references -------------------------------------------------------------------------------

    @Test
    void aReferenceIsClaimedOncePerMethodUntilWithdrawn() throws Exception {
        UUID first = id(iam.read(submit(owner, upi("UTR-77", 1000)).andExpect(status().isCreated())));
        submit(owner, upi("utr-77", 2000))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_PAYMENT_REFERENCE"));
        // The same text under another method is another payment.
        submit(owner, "{\"customerId\":\"" + ram + "\",\"method\":\"CHEQUE\",\"amount\":1000,\"reference\":\"UTR-77\"}")
                .andExpect(status().isCreated());

        JsonNode withdrawn = iam.read(postAs(owner, "/v1/payment-claims/" + first + "/withdraw",
                "{\"note\":\"wrong customer\"}").andExpect(status().isOk()));
        assertThat(withdrawn.get("status").asString()).isEqualTo("WITHDRAWN");
        assertThat(withdrawn.get("withdrawalNote").asString()).isEqualTo("wrong customer");
        postAs(owner, "/v1/payment-claims/" + first + "/withdraw", "{}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CLAIM_STATE"));
        submit(owner, upi("UTR-77", 1000)).andExpect(status().isCreated());
    }

    @Test
    void concurrentClaimsOfOneReferenceCreateOne() throws Exception {
        List<ResultActions> results = concurrently(6, index -> submit(owner, upi("UTR-RACE", 1000 + index)));
        int created = 0;
        for (ResultActions result : results) {
            int status = result.andReturn().getResponse().getStatus();
            assertThat(status).isIn(201, 409);
            created += status == 201 ? 1 : 0;
        }
        assertThat(created).isEqualTo(1);
        assertThat(count("payment_claim")).isEqualTo(1);
    }

    // --- access -----------------------------------------------------------------------------------

    @Test
    void submittersSeeAndWithdrawTheirOwnClaims() throws Exception {
        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        submit(worker, upi("UTR-1", 100)).andExpect(status().isForbidden());
        grant(workerId, "[\"PAYMENT_CLAIM_SUBMIT\"]", 0);

        UUID ownerClaim = id(iam.read(submit(owner, upi("UTR-OWNER", 100)).andExpect(status().isCreated())));
        JsonNode claim = iam.read(submit(worker, upi("UTR-1", 100)).andExpect(status().isCreated()));
        UUID workerClaim = id(claim);
        assertThat(claim.get("submittedByMembershipId").asString()).isEqualTo(workerId.toString());

        // Without PAYMENT_READ a submitter reads only their own.
        assertThat(values(iam.read(iam.getScoped(worker, businessId, "/v1/payment-claims")).get("items"), "id"))
                .containsExactly(workerClaim.toString());
        iam.getScoped(worker, businessId, "/v1/payment-claims/" + workerClaim).andExpect(status().isOk());
        iam.getScoped(worker, businessId, "/v1/payment-claims/" + ownerClaim).andExpect(status().isNotFound());
        postAs(worker, "/v1/payment-claims/" + ownerClaim + "/withdraw", "{}").andExpect(status().isNotFound());

        // A reader sees everything but withdraws only their own.
        JsonNode reader = iam.signIn(OTHER_WORKER_EMAIL);
        UUID readerId = iam.addWorker(owner, businessId, reader, OTHER_WORKER_EMAIL);
        iam.getScoped(reader, businessId, "/v1/payment-claims").andExpect(status().isForbidden());
        grant(readerId, "[\"PAYMENT_READ\",\"PAYMENT_CLAIM_SUBMIT\"]", 0);
        assertThat(iam.read(iam.getScoped(reader, businessId, "/v1/payment-claims")).get("items")).hasSize(2);
        postAs(reader, "/v1/payment-claims/" + workerClaim + "/withdraw", "{}").andExpect(status().isForbidden());

        // The owner may withdraw anyone's.
        postAs(owner, "/v1/payment-claims/" + workerClaim + "/withdraw", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("WITHDRAWN"));
    }

    @Test
    void claimsAreTenantScoped() throws Exception {
        UUID claim = id(iam.read(submit(owner, upi("UTR-9", 100)).andExpect(status().isCreated())));
        JsonNode other = iam.signIn(OTHER_OWNER);
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        iam.getScoped(other, otherBusiness, "/v1/payment-claims/" + claim).andExpect(status().isNotFound());
        assertThat(iam.read(iam.getScoped(other, otherBusiness, "/v1/payment-claims")).get("items")).isEmpty();
        mockMvc.perform(post("/v1/payment-claims/" + claim + "/withdraw")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());
        // Another business's customer and invoice are unknown here; its references are its own.
        mockMvc.perform(post("/v1/payment-claims")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(upi("UTR-9", 100)))
                .andExpect(status().isUnprocessableContent());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private String upi(String reference, long amount) {
        return "{\"customerId\":\"" + ram + "\",\"method\":\"UPI\",\"amount\":" + amount + ",\"reference\":\""
                + reference + "\"}";
    }

    private ResultActions submit(JsonNode caller, String body) throws Exception {
        return submit(caller, newKey(), body);
    }

    private ResultActions submit(JsonNode caller, String key, String body) throws Exception {
        return mockMvc.perform(post("/v1/payment-claims")
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions postAs(JsonNode caller, String path, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private JsonNode get(String path) throws Exception {
        return iam.read(iam.getScoped(owner, businessId, path).andExpect(status().isOk()));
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
