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
 * M09.S03 gate: a retry creates one receipt and the audit identifies the receiver.
 * M09.S04 gate: a settled invoice is reopened correctly and a duplicate reversal fails safely.
 * Also: a receipt lowers the customer's balance at once, invoices only by allocation, and concurrent
 * receipts cannot over-allocate an invoice.
 */
class CashReceiptIT extends IntegrationTest {

    private static final String OWNER_EMAIL = "owner@example.test";
    private static final String WORKER_EMAIL = "worker@example.test";
    private static final String OTHER_OWNER = "other-owner@example.test";

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID soap;
    private UUID ram;
    private UUID opening;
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
        opening = UUID.fromString(get("/v1/invoices?customerId=" + ram).at("/items/0/id").asString());
        inv1 = invoice(ram, "INV-1", 10000);
    }

    // --- S03 record -------------------------------------------------------------------------------

    @Test
    void aReceiptLowersTheBalanceAtOnceAndInvoicesOnlyByAllocation() throws Exception {
        String body = "{\"customerId\":\"" + ram + "\",\"amount\":15000,\"receivedOn\":\"2026-12-01\","
                + "\"note\":\"collected at shop\",\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":10000},"
                + "{\"invoiceId\":\"" + opening + "\",\"amount\":3000}]}";
        String key = newKey();
        JsonNode receipt = iam.read(record(owner, key, body).andExpect(status().isCreated()));
        assertThat(receipt.get("number").asString()).isEqualTo("RCT-000001");
        assertThat(receipt.get("status").asString()).isEqualTo("SETTLED");
        assertThat(receipt.get("amount").asLong()).isEqualTo(15000);
        assertThat(receipt.get("allocatedAmount").asLong()).isEqualTo(13000);
        assertThat(receipt.get("unappliedAmount").asLong()).isEqualTo(2000);
        assertThat(receipt.get("allocations")).hasSize(2);
        assertThat(receipt.at("/customer/name").asString()).isEqualTo("Ram Stores");
        UUID ownerMembership = UUID.fromString(receipt.get("receivedByMembershipId").asString());

        // A retry replays: one receipt, one set of allocations.
        record(owner, key, body).andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(receipt.get("id").asString()));
        assertThat(count("payment")).isEqualTo(1);
        assertThat(count("receivable_allocation")).isEqualTo(2);
        // The audit names the receiver.
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM audit_event WHERE action = 'cash-receipt.record'
                          AND actor_membership_id = :membership
                        """).param("membership", ownerMembership).query(Long.class).single()).isEqualTo(1);

        JsonNode settled = get("/v1/invoices/" + inv1);
        assertThat(settled.get("allocatedAmount").asLong()).isEqualTo(10000);
        assertThat(settled.get("outstandingAmount").asLong()).isZero();
        assertThat(settled.get("status").asString()).isEqualTo("SETTLED");
        assertThat(get("/v1/invoices/" + opening).get("outstandingAmount").asLong()).isEqualTo(47000);

        // The customer owes 60,000 - 15,000, unapplied part included.
        JsonNode statement = get("/v1/customers/" + ram + "/statement");
        assertThat(statement.get("closingBalance").asLong()).isEqualTo(45000);
        assertThat(types(statement)).contains("CASH_RECEIPT");

        // Unallocated cash changes the balance but no invoice.
        record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":500}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.unappliedAmount").value(500));
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(44500);
        assertThat(get("/v1/invoices/" + opening).get("outstandingAmount").asLong()).isEqualTo(47000);

        assertThat(values(get("/v1/cash-receipts?invoiceId=" + inv1).get("items"), "number"))
                .containsExactly("RCT-000001");
    }

    @Test
    void allocationsAreChecked() throws Exception {
        UUID shyam = create("/v1/customers", "{\"username\":\"shyam\",\"name\":\"Shyam\"}");
        UUID shyamInvoice = invoice(shyam, "INV-S", 500);
        String customer = "{\"customerId\":\"" + ram + "\",";

        record(owner, customer + "\"amount\":20000,\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":10001}]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OVER_ALLOCATION"));
        for (String body : List.of(
                "{\"amount\":100}",
                customer + "\"amount\":0}",
                customer + "\"amount\":100,\"receivedOn\":\"2999-01-01\"}",
                customer + "\"amount\":100,\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":101}]}",
                customer + "\"amount\":100,\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":0}]}",
                customer + "\"amount\":100,\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":50},"
                        + "{\"invoiceId\":\"" + inv1 + "\",\"amount\":50}]}",
                customer + "\"amount\":100,\"allocations\":[{\"invoiceId\":\"" + shyamInvoice + "\",\"amount\":50}]}",
                customer + "\"amount\":100,\"allocations\":[{\"invoiceId\":\"" + UUID.randomUUID()
                        + "\",\"amount\":50}]}")) {
            record(owner, body).andExpect(status().isUnprocessableContent());
        }
        assertThat(count("payment")).isZero();
    }

    @Test
    void concurrentReceiptsCannotOverAllocateAnInvoice() throws Exception {
        String body = "{\"customerId\":\"" + ram + "\",\"amount\":4000,\"allocations\":[{\"invoiceId\":\"" + inv1
                + "\",\"amount\":4000}]}";
        int created = 0;
        for (ResultActions result : concurrently(5, index -> record(owner, body))) {
            int status = result.andReturn().getResponse().getStatus();
            assertThat(status).isIn(201, 409);
            created += status == 201 ? 1 : 0;
        }
        assertThat(created).isEqualTo(2);
        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(2000);
    }

    // --- S04 reverse ------------------------------------------------------------------------------

    @Test
    void reversingReopensSettledInvoicesOnce() throws Exception {
        UUID receipt = id(iam.read(record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":12000,"
                + "\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":10000}]}").andExpect(status().isCreated())));
        assertThat(get("/v1/invoices/" + inv1).get("status").asString()).isEqualTo("SETTLED");

        reverse(owner, receipt, "{}").andExpect(status().isUnprocessableContent());
        JsonNode reversed = iam.read(reverse(owner, receipt, "{\"reason\":\"counted twice\"}")
                .andExpect(status().isOk()));
        assertThat(reversed.get("status").asString()).isEqualTo("REVERSED");
        assertThat(reversed.at("/reversal/reason").asString()).isEqualTo("counted twice");
        assertThat(reversed.at("/allocations/0/status").asString()).isEqualTo("REVERSED");
        assertThat(reversed.get("allocatedAmount").asLong()).isZero();
        assertThat(reversed.get("unappliedAmount").asLong()).isZero();

        JsonNode reopened = get("/v1/invoices/" + inv1);
        assertThat(reopened.get("outstandingAmount").asLong()).isEqualTo(10000);
        assertThat(reopened.get("status").asString()).isEqualTo("OPEN");
        JsonNode statement = get("/v1/customers/" + ram + "/statement");
        assertThat(statement.get("closingBalance").asLong()).isEqualTo(60000);
        assertThat(types(statement)).contains("CASH_RECEIPT", "CASH_RECEIPT_REVERSAL");

        // A second reversal restores nothing.
        reverse(owner, receipt, "{\"reason\":\"again\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_STATE"));
        assertThat(count("payment_reversal")).isEqualTo(1);
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(60000);
    }

    @Test
    void concurrentReversalsReverseOnce() throws Exception {
        UUID receipt = id(iam.read(record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":10000,"
                + "\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":10000}]}")));
        int reversed = 0;
        for (ResultActions result : concurrently(5,
                index -> reverse(owner, receipt, "{\"reason\":\"race " + index + "\"}"))) {
            int status = result.andReturn().getResponse().getStatus();
            assertThat(status).isIn(200, 409);
            reversed += status == 200 ? 1 : 0;
        }
        assertThat(reversed).isEqualTo(1);
        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(10000);
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(60000);
    }

    // --- claims -----------------------------------------------------------------------------------

    @Test
    void aReceiptAnswersACashClaimUntilReversed() throws Exception {
        UUID claim = id(iam.read(postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"CASH\",\"amount\":5000}").andExpect(status().isCreated())));
        UUID upiClaim = id(iam.read(postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"UPI\",\"amount\":5000,\"reference\":\"UTR-1\"}")));
        record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":5000,\"claimId\":\"" + upiClaim + "\"}")
                .andExpect(status().isUnprocessableContent());

        JsonNode receipt = iam.read(record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":5000,\"claimId\":\""
                + claim + "\"}").andExpect(status().isCreated()));
        assertThat(receipt.get("claimNumber").asString()).isEqualTo("PC-000001");
        assertThat(get("/v1/payment-claims/" + claim).get("status").asString()).isEqualTo("RECEIVED");
        postAs(owner, "/v1/payment-claims/" + claim + "/withdraw", "{}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CLAIM_STATE"));
        record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":5000,\"claimId\":\"" + claim + "\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CLAIM_STATE"));

        reverse(owner, id(receipt), "{\"reason\":\"wrong customer\"}").andExpect(status().isOk());
        assertThat(get("/v1/payment-claims/" + claim).get("status").asString()).isEqualTo("SUBMITTED");
        // Answerable again.
        record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":5000,\"claimId\":\"" + claim + "\"}")
                .andExpect(status().isCreated());
    }

    // --- access -----------------------------------------------------------------------------------

    @Test
    void receiversRecordAndSeeTheirOwnAndOnlyReversersReverse() throws Exception {
        UUID ownerReceipt = id(iam.read(record(owner, "{\"customerId\":\"" + ram + "\",\"amount\":100}")));
        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        record(worker, "{\"customerId\":\"" + ram + "\",\"amount\":100}").andExpect(status().isForbidden());
        grant(workerId, "[\"CASH_RECEIPT_RECORD\"]");

        UUID workerReceipt = id(iam.read(record(worker, "{\"customerId\":\"" + ram + "\",\"amount\":200}")
                .andExpect(status().isCreated())));
        // Allocating needs ALLOCATION_MANAGE.
        record(worker, "{\"customerId\":\"" + ram + "\",\"amount\":200,\"allocations\":[{\"invoiceId\":\"" + inv1
                + "\",\"amount\":200}]}").andExpect(status().isForbidden());
        assertThat(values(iam.read(iam.getScoped(worker, businessId, "/v1/cash-receipts")).get("items"), "id"))
                .containsExactly(workerReceipt.toString());
        iam.getScoped(worker, businessId, "/v1/cash-receipts/" + ownerReceipt).andExpect(status().isNotFound());
        reverse(worker, workerReceipt, "{\"reason\":\"mistake\"}").andExpect(status().isForbidden());
        reverse(owner, workerReceipt, "{\"reason\":\"mistake\"}").andExpect(status().isOk());

        JsonNode other = iam.signIn(OTHER_OWNER);
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        iam.getScoped(other, otherBusiness, "/v1/cash-receipts/" + ownerReceipt).andExpect(status().isNotFound());
        assertThat(iam.read(iam.getScoped(other, otherBusiness, "/v1/cash-receipts")).get("items")).isEmpty();
        mockMvc.perform(post("/v1/cash-receipts/" + ownerReceipt + "/reverse")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"x\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/v1/cash-receipts")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerId\":\"" + ram + "\",\"amount\":100}"))
                .andExpect(status().isUnprocessableContent());
    }

    // --- helpers ----------------------------------------------------------------------------------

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
        return mockMvc.perform(post("/v1/cash-receipts")
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions reverse(JsonNode caller, UUID receipt, String body) throws Exception {
        return postAs(caller, "/v1/cash-receipts/" + receipt + "/reverse", body);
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

    private UUID create(String path, String json) throws Exception {
        return id(iam.read(postAs(owner, path, json).andExpect(status().isCreated())));
    }

    private void grant(UUID workerId, String permissionsJson) throws Exception {
        mockMvc.perform(put("/v1/iam/workers/" + workerId + "/permissions")
                        .header("Authorization", bearer(owner))
                        .header("X-Business-Id", businessId.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":" + permissionsJson + ",\"version\":0}"))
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
