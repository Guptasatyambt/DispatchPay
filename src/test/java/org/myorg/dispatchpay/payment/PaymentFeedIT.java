package org.myorg.dispatchpay.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M09.S09 gate: unverified evidence cannot be allocated as verified credit. Each record carries
 * separate evidence, capture, settlement and allocation statuses; claims never appear as money.
 */
class PaymentFeedIT extends IntegrationTest {

    private static final String OWNER_EMAIL = "owner@example.test";
    private static final String WORKER_EMAIL = "worker@example.test";
    private static final String OTHER_OWNER = "other-owner@example.test";
    private static final String DATED = LocalDate.now().minusDays(7).toString();

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID ram;
    private UUID opening;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn(OWNER_EMAIL);
        businessId = iam.createBusiness(owner, "Sharma Traders");
        ram = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isCreated())));
        opening = UUID.fromString(get("/v1/invoices?customerId=" + ram).at("/items/0/id").asString());
    }

    @Test
    void eachRecordCarriesSeparateStatusesAndOnlyVerifiedSettledMoneyIsAllocatable() throws Exception {
        // A claim: evidence only, never an item.
        UUID claim = id(iam.read(postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"CHEQUE\",\"amount\":4000,\"reference\":\"555001\"}")
                .andExpect(status().isCreated())));
        // Cash, part allocated.
        UUID cash = id(iam.read(postAs(owner, "/v1/cash-receipts", "{\"customerId\":\"" + ram
                + "\",\"amount\":3000,\"allocations\":[{\"invoiceId\":\"" + opening + "\",\"amount\":1000}]}")
                .andExpect(status().isCreated())));
        // A pending cheque answering the claim.
        UUID pending = cheque("555001", 4000, claim);
        // A cleared cheque, fully allocated.
        UUID cleared = cheque("555002", 2000, null);
        postAs(owner, "/v1/cheque-receipts/" + cleared + "/clear", "{\"bankReference\":\"CLG-9\",\"allocations\":"
                + "[{\"invoiceId\":\"" + opening + "\",\"amount\":2000}]}").andExpect(status().isOk());
        // A cheque returned after clearing.
        UUID bounced = cheque("555003", 1500, null);
        postAs(owner, "/v1/cheque-receipts/" + bounced + "/clear", "{\"bankReference\":\"CLG-10\"}")
                .andExpect(status().isOk());
        postAs(owner, "/v1/cheque-receipts/" + bounced + "/return", "{\"reason\":\"insufficient funds\"}")
                .andExpect(status().isOk());

        Map<UUID, JsonNode> items = byId(get("/v1/payments").get("items"));
        assertThat(items).hasSize(4).doesNotContainKey(claim);

        assertStatuses(items.get(cash), "CASH_RECEIPT", "VERIFIED", "RECEIVED", "SETTLED", "PARTIAL", true);
        assertThat(items.get(cash).get("unappliedAmount").asLong()).isEqualTo(2000);
        assertStatuses(items.get(pending), "CHEQUE", "CLAIMED", "PENDING_CLEARANCE", "UNSETTLED", "UNALLOCATED",
                false);
        assertThat(items.get(pending).get("claimNumber").asString()).isEqualTo("PC-000001");
        assertThat(items.get(pending).get("unappliedAmount").asLong()).isZero();
        assertStatuses(items.get(cleared), "CHEQUE", "VERIFIED", "CLEARED", "SETTLED", "FULL", false);
        assertStatuses(items.get(bounced), "CHEQUE", "NONE", "RETURNED", "REVERSED", "UNALLOCATED", false);

        assertThat(ids(get("/v1/payments?allocatable=true").get("items"))).containsExactly(cash.toString());
        assertThat(ids(get("/v1/payments?settlement=UNSETTLED").get("items"))).containsExactly(pending.toString());
        assertThat(ids(get("/v1/payments?source=CHEQUE").get("items"))).hasSize(3);

        JsonNode detail = get("/v1/payments/" + bounced);
        assertThat(detail.at("/settlements/0/number").asString()).isEqualTo("CHQ-000003");
        assertThat(detail.at("/settlements/0/status").asString()).isEqualTo("REVERSED");
        detail = get("/v1/payments/" + cleared);
        assertThat(detail.at("/settlements/0/allocations/0/amount").asLong()).isEqualTo(2000);
        iam.getScoped(owner, businessId, "/v1/payments/" + claim).andExpect(status().isNotFound());
        iam.getScoped(owner, businessId, "/v1/payments?source=CLAIM").andExpect(status().isUnprocessableContent());
    }

    @Test
    void membersWithoutPaymentReadSeeOnlyWhatTheyRecorded() throws Exception {
        UUID ownerCash = id(iam.read(postAs(owner, "/v1/cash-receipts", "{\"customerId\":\"" + ram
                + "\",\"amount\":100}")));
        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        iam.getScoped(worker, businessId, "/v1/payments").andExpect(status().isForbidden());

        grant(workerId, "[\"CASH_RECEIPT_RECORD\"]");
        UUID workerCash = id(iam.read(postAs(worker, "/v1/cash-receipts", "{\"customerId\":\"" + ram
                + "\",\"amount\":200}").andExpect(status().isCreated())));
        assertThat(ids(iam.read(iam.getScoped(worker, businessId, "/v1/payments")).get("items")))
                .containsExactly(workerCash.toString());
        iam.getScoped(worker, businessId, "/v1/payments/" + ownerCash).andExpect(status().isNotFound());
        iam.getScoped(worker, businessId, "/v1/payments/" + workerCash).andExpect(status().isOk());

        JsonNode other = iam.signIn(OTHER_OWNER);
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        assertThat(iam.read(iam.getScoped(other, otherBusiness, "/v1/payments")).get("items")).isEmpty();
        iam.getScoped(other, otherBusiness, "/v1/payments/" + ownerCash).andExpect(status().isNotFound());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private static void assertStatuses(JsonNode item, String source, String evidence, String capture,
            String settlement, String allocation, boolean allocatable) {
        assertThat(item.get("source").asString()).isEqualTo(source);
        assertThat(item.get("evidenceStatus").asString()).isEqualTo(evidence);
        assertThat(item.get("captureStatus").asString()).isEqualTo(capture);
        assertThat(item.get("settlementStatus").asString()).isEqualTo(settlement);
        assertThat(item.get("allocationStatus").asString()).isEqualTo(allocation);
        assertThat(item.get("allocatable").asBoolean()).isEqualTo(allocatable);
    }

    private UUID cheque(String number, long amount, UUID claim) throws Exception {
        return id(iam.read(postAs(owner, "/v1/cheque-receipts", "{\"customerId\":\"" + ram + "\",\"amount\":" + amount
                + ",\"chequeNumber\":\"" + number + "\",\"chequeDate\":\"" + DATED + "\",\"bankName\":\"SBI\""
                + (claim == null ? "" : ",\"claimId\":\"" + claim + "\"") + "}").andExpect(status().isCreated())));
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

    private void grant(UUID workerId, String permissionsJson) throws Exception {
        mockMvc.perform(put("/v1/iam/workers/" + workerId + "/permissions")
                        .header("Authorization", bearer(owner))
                        .header("X-Business-Id", businessId.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":" + permissionsJson + ",\"version\":0}"))
                .andExpect(status().isOk());
    }

    private static Map<UUID, JsonNode> byId(JsonNode array) {
        Map<UUID, JsonNode> items = new HashMap<>();
        array.forEach(item -> items.put(id(item), item));
        return items;
    }

    private static List<String> ids(JsonNode array) {
        List<String> ids = new ArrayList<>();
        array.forEach(item -> ids.add(item.get("id").asString()));
        return ids;
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }
}
