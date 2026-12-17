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
 * M10.S02 gate: concurrent reviewers cannot over-allocate a payment or an invoice.
 * M10.S03 gate: a repeated reversal cannot restore value twice.
 * M10.S05 gate: a receipt's value equals its allocated plus unapplied amounts.
 * Also: only verified, settled money allocates; allocations never change the customer's balance;
 * credit notes on account allocate like payments.
 */
class AllocationIT extends IntegrationTest {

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
    private UUID inv2;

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
        inv2 = invoice(ram, "INV-2", 10000);
    }

    // --- S02 allocate -----------------------------------------------------------------------------

    @Test
    void anUnappliedReceiptIsSplitAcrossInvoicesWithoutChangingTheBalance() throws Exception {
        UUID receipt = receipt(15000);
        long balance = balance();
        String body = lines(inv1, 6000, inv2, 4000);
        String key = newKey();
        JsonNode outcome = iam.read(allocate(owner, receipt, key, body).andExpect(status().isCreated()));
        assertThat(outcome.get("fromType").asString()).isEqualTo("PAYMENT");
        assertThat(outcome.get("id").asString()).isEqualTo(receipt.toString());
        assertThat(outcome.get("amount").asLong()).isEqualTo(15000);
        assertThat(outcome.get("allocatedAmount").asLong()).isEqualTo(10000);
        assertThat(outcome.get("unappliedAmount").asLong()).isEqualTo(5000);
        assertThat(outcome.get("allocations")).hasSize(2);
        assertThat(outcome.at("/allocations/0/source").asString()).isEqualTo("MANUAL");
        assertThat(outcome.at("/allocations/0/allocatedOn").asString()).isEqualTo(today());

        // A retry replays.
        allocate(owner, receipt, key, body).andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true"));
        assertThat(count("receivable_allocation")).isEqualTo(2);

        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(4000);
        assertThat(get("/v1/invoices/" + inv2).get("outstandingAmount").asLong()).isEqualTo(6000);
        assertThat(balance()).isEqualTo(balance);
        JsonNode item = get("/v1/payments/" + receipt).get("item");
        assertThat(item.get("allocationStatus").asString()).isEqualTo("PARTIAL");
        assertThat(item.get("unappliedAmount").asLong()).isEqualTo(5000);

        // Beyond the unapplied amount, or beyond an invoice's outstanding.
        allocate(owner, receipt, lines(inv1, 4000, opening, 1001)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OVER_ALLOCATION"));
        allocate(owner, receipt, lines(inv1, 4001)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OVER_ALLOCATION"));
        assertThat(count("receivable_allocation")).isEqualTo(2);

        // Partial: the rest to the opening balance.
        allocate(owner, receipt, lines(opening, 5000)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.unappliedAmount").value(0));
        assertThat(get("/v1/payments/" + receipt).at("/item/allocationStatus").asString()).isEqualTo("FULL");
        assertThat(get("/v1/invoices/" + opening).get("outstandingAmount").asLong()).isEqualTo(45000);
        assertThat(balance()).isEqualTo(balance);
    }

    @Test
    void allocationsAreChecked() throws Exception {
        UUID receipt = receipt(5000);
        UUID shyam = create("/v1/customers", "{\"username\":\"shyam\",\"name\":\"Shyam\"}");
        UUID shyamInvoice = invoice(shyam, "INV-S", 500);
        for (String body : List.of(
                "{}",
                "{\"allocations\":[]}",
                lines(inv1, 0),
                "{\"allocations\":[{\"amount\":10}]}",
                "{\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":10},{\"invoiceId\":\"" + inv1
                        + "\",\"amount\":10}]}",
                lines(shyamInvoice, 100),
                lines(UUID.randomUUID(), 100),
                "{\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":10}],\"allocatedOn\":\"2999-01-01\"}",
                "{\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":10}],\"allocatedOn\":\"2020-01-01\"}",
                "{\"allocations\":[{\"invoiceId\":\"" + inv1 + "\",\"amount\":10}],\"allocatedOn\":\"soon\"}")) {
            allocate(owner, receipt, body).andExpect(status().isUnprocessableContent());
        }
        allocate(owner, UUID.randomUUID(), lines(inv1, 10)).andExpect(status().isNotFound());
        assertThat(count("receivable_allocation")).isZero();
    }

    @Test
    void onlyVerifiedSettledMoneyIsAllocated() throws Exception {
        String dated = LocalDate.now().minusDays(7).toString();
        UUID cheque = id(iam.read(postAs(owner, "/v1/cheque-receipts", "{\"customerId\":\"" + ram
                + "\",\"amount\":3000,\"chequeNumber\":\"100001\",\"chequeDate\":\"" + dated
                + "\",\"bankName\":\"SBI\"}").andExpect(status().isCreated())));
        allocate(owner, cheque, lines(inv1, 1000)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_STATE"));
        postAs(owner, "/v1/cheque-receipts/" + cheque + "/clear", "{\"bankReference\":\"CLR-1\"}")
                .andExpect(status().isOk());
        allocate(owner, cheque, lines(inv1, 1000)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("CHEQUE"))
                .andExpect(jsonPath("$.unappliedAmount").value(2000));

        UUID reversed = receipt(2000);
        postAs(owner, "/v1/cash-receipts/" + reversed + "/reverse", "{\"reason\":\"typo\"}").andExpect(status().isOk());
        allocate(owner, reversed, lines(inv1, 1000)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_STATE"));

        // A cheque returned after clearing takes its allocations back with it.
        postAs(owner, "/v1/cheque-receipts/" + cheque + "/return", "{\"reason\":\"insufficient funds\"}")
                .andExpect(status().isOk());
        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(10000);
        allocate(owner, cheque, lines(inv1, 1000)).andExpect(status().isConflict());
    }

    @Test
    void concurrentReviewersCannotOverAllocateAPayment() throws Exception {
        UUID receipt = receipt(10000);
        List<UUID> invoices = List.of(inv1, inv2, invoice(ram, "INV-3", 10000), invoice(ram, "INV-4", 10000),
                invoice(ram, "INV-5", 10000));
        int created = 0;
        for (ResultActions result : concurrently(5, index -> allocate(owner, receipt, lines(invoices.get(index), 4000)))) {
            int status = result.andReturn().getResponse().getStatus();
            assertThat(status).isIn(201, 409);
            created += status == 201 ? 1 : 0;
        }
        assertThat(created).isEqualTo(2);
        assertThat(get("/v1/payments/" + receipt).at("/item/unappliedAmount").asLong()).isEqualTo(2000);
    }

    @Test
    void concurrentReviewersCannotOverAllocateAnInvoice() throws Exception {
        List<UUID> receipts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            receipts.add(receipt(4000));
        }
        int created = 0;
        for (ResultActions result : concurrently(5, index -> allocate(owner, receipts.get(index), lines(inv1, 4000)))) {
            int status = result.andReturn().getResponse().getStatus();
            assertThat(status).isIn(201, 409);
            created += status == 201 ? 1 : 0;
        }
        assertThat(created).isEqualTo(2);
        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(2000);
    }

    // --- S03 reverse ------------------------------------------------------------------------------

    @Test
    void aReversalRestoresValueOnce() throws Exception {
        UUID receipt = receipt(10000);
        long balance = balance();
        UUID allocation = UUID.fromString(iam.read(allocate(owner, receipt, lines(inv1, 10000))
                .andExpect(status().isCreated())).at("/allocations/0/id").asString());
        assertThat(get("/v1/invoices/" + inv1).get("status").asString()).isEqualTo("SETTLED");

        reverse(owner, allocation, "{}").andExpect(status().isUnprocessableContent());
        JsonNode reversed = iam.read(reverse(owner, allocation, "{\"reason\":\"wrong invoice\"}")
                .andExpect(status().isOk()));
        assertThat(reversed.get("status").asString()).isEqualTo("REVERSED");
        assertThat(reversed.at("/reversal/reason").asString()).isEqualTo("wrong invoice");
        assertThat(reversed.at("/reversal/reversedOn").asString()).isEqualTo(today());
        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(10000);
        assertThat(get("/v1/payments/" + receipt).at("/item/unappliedAmount").asLong()).isEqualTo(10000);
        assertThat(balance()).isEqualTo(balance);

        reverse(owner, allocation, "{\"reason\":\"again\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_ALLOCATION_STATE"));
        assertThat(get("/v1/payments/" + receipt).at("/item/unappliedAmount").asLong()).isEqualTo(10000);

        // Reallocating is a new allocation.
        allocate(owner, receipt, lines(inv2, 10000)).andExpect(status().isCreated());
        assertThat(get("/v1/invoices/" + inv2).get("outstandingAmount").asLong()).isZero();
        JsonNode history = get("/v1/allocations?fromId=" + receipt);
        assertThat(values(history.get("items"), "status")).containsExactly("ACTIVE", "REVERSED");
        assertThat(get("/v1/allocations?invoiceId=" + inv1 + "&status=REVERSED").get("items")).hasSize(1);
        assertThat(get("/v1/allocations/" + allocation).get("invoiceNumber").asString()).isEqualTo("INV-1");
        assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'allocation.reverse'")
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void concurrentReversalsReverseOnce() throws Exception {
        UUID receipt = receipt(10000);
        UUID allocation = UUID.fromString(iam.read(allocate(owner, receipt, lines(inv1, 6000))
                .andExpect(status().isCreated())).at("/allocations/0/id").asString());
        int reversedCount = 0;
        for (ResultActions result : concurrently(5,
                index -> reverse(owner, allocation, "{\"reason\":\"race " + index + "\"}"))) {
            int status = result.andReturn().getResponse().getStatus();
            assertThat(status).isIn(200, 409);
            reversedCount += status == 200 ? 1 : 0;
        }
        assertThat(reversedCount).isEqualTo(1);
        assertThat(get("/v1/payments/" + receipt).at("/item/unappliedAmount").asLong()).isEqualTo(10000);
        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(10000);
    }

    // --- S05 advances -----------------------------------------------------------------------------

    @Test
    void advancesHoldUnappliedPaymentsAndCreditNotesOnAccount() throws Exception {
        UUID receipt = receipt(7000);
        allocate(owner, receipt, lines(inv1, 3000)).andExpect(status().isCreated());
        UUID onAccount = creditNote(null, 2500);
        UUID againstInvoice = creditNote(inv2, 500);
        UUID pending = id(iam.read(postAs(owner, "/v1/credit-notes", "{\"customerId\":\"" + ram
                + "\",\"reason\":\"SCHEME\",\"amount\":100}").andExpect(status().isCreated())));
        long balance = balance();

        JsonNode advances = get("/v1/customer-advances?customerId=" + ram);
        assertThat(values(advances.get("items"), "id")).containsExactly(onAccount.toString(), receipt.toString());
        assertThat(advances.at("/items/0/type").asString()).isEqualTo("CREDIT_NOTE");
        assertThat(advances.at("/items/0/unappliedAmount").asLong()).isEqualTo(2500);
        assertThat(advances.at("/items/1/type").asString()).isEqualTo("PAYMENT");
        assertThat(advances.at("/items/1/kind").asString()).isEqualTo("CASH");
        assertThat(advances.at("/items/1/allocatedAmount").asLong()).isEqualTo(3000);
        assertThat(advances.at("/items/1/unappliedAmount").asLong()).isEqualTo(4000);
        assertThat(get("/v1/customer-advances?type=CREDIT_NOTE").get("items")).hasSize(1);

        // A credit note on account is applied like a payment.
        JsonNode applied = iam.read(postAs(owner, "/v1/customer-advances/" + onAccount + "/allocations",
                lines(inv2, 2500)).andExpect(status().isCreated()));
        assertThat(applied.get("fromType").asString()).isEqualTo("CREDIT_NOTE");
        assertThat(applied.get("unappliedAmount").asLong()).isZero();
        assertThat(applied.at("/allocations/0/paymentId").isNull()).isTrue();
        assertThat(get("/v1/invoices/" + inv2).get("outstandingAmount").asLong()).isEqualTo(7000);
        assertThat(balance()).isEqualTo(balance);
        postAs(owner, "/v1/customer-advances/" + onAccount + "/allocations", lines(inv2, 1))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("OVER_ALLOCATION"));
        postAs(owner, "/v1/customer-advances/" + againstInvoice + "/allocations", lines(inv1, 100))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_ALLOCATION_STATE"));
        postAs(owner, "/v1/customer-advances/" + pending + "/allocations", lines(inv1, 100))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_APPROVAL_STATE"));

        // A payment through the advances endpoint.
        postAs(owner, "/v1/customer-advances/" + receipt + "/allocations", lines(opening, 4000))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.unappliedAmount").value(0));
        assertThat(get("/v1/customer-advances?customerId=" + ram).get("items")).isEmpty();

        // Reversing the credit note's allocation puts it back among the advances.
        UUID cnAllocation = UUID.fromString(applied.at("/allocations/0/id").asString());
        reverse(owner, cnAllocation, "{\"reason\":\"wrong invoice\"}").andExpect(status().isOk());
        assertThat(values(get("/v1/customer-advances").get("items"), "id")).containsExactly(onAccount.toString());

        // Every payment and credit note: amount = active allocations + unapplied, never below zero.
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM (
                            SELECT p.amount - COALESCE(sum(l.amount) FILTER (WHERE l.status = 'ACTIVE'), 0) AS unapplied
                            FROM payment p LEFT JOIN receivable_allocation l ON l.payment_id = p.id GROUP BY p.id
                            UNION ALL
                            SELECT n.amount - COALESCE(sum(l.amount) FILTER (WHERE l.status = 'ACTIVE'), 0)
                            FROM credit_note n LEFT JOIN receivable_allocation l ON l.credit_note_id = n.id GROUP BY n.id
                        ) x WHERE x.unapplied < 0
                        """).query(Long.class).single()).isZero();
    }

    // --- access -----------------------------------------------------------------------------------

    @Test
    void allocatingNeedsAllocationManageAndReadingNeedsPaymentRead() throws Exception {
        UUID receipt = receipt(5000);
        UUID allocation = UUID.fromString(iam.read(allocate(owner, receipt, lines(inv1, 1000))
                .andExpect(status().isCreated())).at("/allocations/0/id").asString());
        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        allocate(worker, receipt, lines(inv1, 1000)).andExpect(status().isForbidden());
        reverse(worker, allocation, "{\"reason\":\"x\"}").andExpect(status().isForbidden());
        iam.getScoped(worker, businessId, "/v1/allocations").andExpect(status().isForbidden());
        iam.getScoped(worker, businessId, "/v1/customer-advances").andExpect(status().isForbidden());
        grant(workerId, "[\"ALLOCATION_MANAGE\"]");
        allocate(worker, receipt, lines(inv1, 1000)).andExpect(status().isCreated());

        JsonNode other = iam.signIn(OTHER_OWNER);
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        iam.getScoped(other, otherBusiness, "/v1/allocations/" + allocation).andExpect(status().isNotFound());
        assertThat(iam.read(iam.getScoped(other, otherBusiness, "/v1/allocations")).get("items")).isEmpty();
        mockMvc.perform(post("/v1/payments/" + receipt + "/allocations")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(lines(inv1, 100)))
                .andExpect(status().isNotFound());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private static String lines(UUID invoice, long amount) {
        return "{\"allocations\":[{\"invoiceId\":\"" + invoice + "\",\"amount\":" + amount + "}]}";
    }

    private static String lines(UUID a, long amountA, UUID b, long amountB) {
        return "{\"allocations\":[{\"invoiceId\":\"" + a + "\",\"amount\":" + amountA + "},{\"invoiceId\":\"" + b
                + "\",\"amount\":" + amountB + "}]}";
    }

    private UUID receipt(long amount) throws Exception {
        return id(iam.read(postAs(owner, "/v1/cash-receipts", "{\"customerId\":\"" + ram + "\",\"amount\":" + amount
                + "}").andExpect(status().isCreated())));
    }

    /** An approved credit note of the customer, on account when {@code invoice} is {@code null}. */
    private UUID creditNote(UUID invoice, long amount) throws Exception {
        UUID note = id(iam.read(postAs(owner, "/v1/credit-notes", "{\"customerId\":\"" + ram + "\","
                + (invoice == null ? "" : "\"invoiceId\":\"" + invoice + "\",")
                + "\"reason\":\"PRICE_CORRECTION\",\"amount\":" + amount + "}").andExpect(status().isCreated())));
        postAs(owner, "/v1/credit-notes/" + note + "/approve", "{}").andExpect(status().isOk());
        return note;
    }

    private long balance() throws Exception {
        return get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong();
    }

    private static String today() {
        return LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).toString();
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

    private ResultActions allocate(JsonNode caller, UUID record, String body) throws Exception {
        return allocate(caller, record, newKey(), body);
    }

    private ResultActions allocate(JsonNode caller, UUID record, String key, String body) throws Exception {
        return mockMvc.perform(post("/v1/payments/" + record + "/allocations")
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions reverse(JsonNode caller, UUID allocation, String body) throws Exception {
        return postAs(caller, "/v1/allocations/" + allocation + "/reverse", body);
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
