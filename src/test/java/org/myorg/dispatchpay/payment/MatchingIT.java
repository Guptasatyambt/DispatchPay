package org.myorg.dispatchpay.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M10.S01 gate: the same amount alone cannot close an invoice.
 * M10.S04 gate: a suggestion does not change balances without an allocation.
 * Also: claim hints and invoice numbers in references are strong evidence; rejected candidates stay
 * visible and traceable; approving allocates in the same step.
 */
class MatchingIT extends IntegrationTest {

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID soap;
    private UUID ram;
    private UUID opening;
    private UUID inv1;
    private UUID inv2;
    private UUID inv3;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn("owner@example.test");
        businessId = iam.createBusiness(owner, "Sharma Traders");
        main = create("/v1/godowns", "{\"name\":\"Main Godown\"}");
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
        postAs(owner, "/v1/stock/inwards", "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":100}]}").andExpect(status().isCreated());
        ram = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isCreated())));
        opening = UUID.fromString(get("/v1/invoices?customerId=" + ram).at("/items/0/id").asString());
        inv1 = invoice("INV-1001", "2026-11-10", 10000);
        inv2 = invoice("INV-1002", "2026-11-15", 8000);
        inv3 = invoice("INV-1003", "2026-11-20", 7000);
    }

    // --- S01 candidates ---------------------------------------------------------------------------

    @Test
    void claimHintsAndReferencedInvoicesAreStrongAndNothingIsApplied() throws Exception {
        UUID claim = id(iam.read(postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"CASH\",\"amount\":12000,\"invoices\":[{\"invoiceId\":\"" + inv2
                + "\",\"amount\":3000}]}").andExpect(status().isCreated())));
        UUID receipt = receipt("{\"customerId\":\"" + ram + "\",\"amount\":12000,\"claimId\":\"" + claim
                + "\",\"note\":\"against inv-1001 and the rest\"}");

        JsonNode view = get("/v1/payments/" + receipt + "/candidates");
        assertThat(view.get("allocatable").asBoolean()).isTrue();
        assertThat(view.get("unappliedAmount").asLong()).isEqualTo(12000);
        assertThat(view.get("rulesVersion").asString()).isEqualTo("m10-rules-v1");
        JsonNode candidates = view.get("candidates");
        // Strong first (claim hint, then the referenced number), then weak, oldest first.
        assertThat(values(candidates, "invoiceId")).containsExactly(inv2.toString(), inv1.toString(),
                opening.toString());
        assertThat(candidates.at("/0/strength").asString()).isEqualTo("STRONG");
        assertThat(candidates.at("/0/rules/0").asString()).isEqualTo("CLAIM_HINT");
        assertThat(candidates.at("/0/suggestedAmount").asLong()).isEqualTo(3000);
        assertThat(candidates.at("/0/reasons/0").asString()).contains("PC-000001");
        assertThat(candidates.at("/1/strength").asString()).isEqualTo("STRONG");
        assertThat(candidates.at("/1/rules/0").asString()).isEqualTo("INVOICE_REFERENCE");
        assertThat(candidates.at("/1/suggestedAmount").asLong()).isEqualTo(10000);
        // The opening balance is only the customer's oldest open item: weak.
        assertThat(candidates.at("/2/strength").asString()).isEqualTo("WEAK");
        assertThat(values(candidates.at("/2/rules"))).containsExactly("OLDEST_OPEN");
        assertThat(candidates.at("/2/suggestedAmount").asLong()).isEqualTo(12000);

        // Reading candidates changes nothing.
        assertThat(count("receivable_allocation")).isZero();
        assertThat(get("/v1/invoices/" + inv1).get("outstandingAmount").asLong()).isEqualTo(10000);
    }

    @Test
    void theSameAmountAloneIsOnlyWeakEvidence() throws Exception {
        // Settle the older items first so the 7,000 receipt matches INV-1003 on amount alone.
        UUID older = receipt("{\"customerId\":\"" + ram + "\",\"amount\":68000,\"allocations\":["
                + "{\"invoiceId\":\"" + opening + "\",\"amount\":50000},{\"invoiceId\":\"" + inv1 + "\",\"amount\":10000},"
                + "{\"invoiceId\":\"" + inv2 + "\",\"amount\":8000}]}");
        assertThat(older).isNotNull();
        UUID receipt = receipt("{\"customerId\":\"" + ram + "\",\"amount\":7000}");
        long balance = balance();

        JsonNode candidates = get("/v1/payments/" + receipt + "/candidates").get("candidates");
        assertThat(candidates).hasSize(1);
        assertThat(candidates.at("/0/invoiceId").asString()).isEqualTo(inv3.toString());
        assertThat(candidates.at("/0/strength").asString()).isEqualTo("WEAK");
        assertThat(values(candidates.at("/0/rules"))).containsExactly("OLDEST_OPEN", "AMOUNT_EQUAL");
        // Never applied on its own.
        assertThat(get("/v1/invoices/" + inv3).get("outstandingAmount").asLong()).isEqualTo(7000);
        assertThat(get("/v1/payments/" + receipt).at("/item/allocationStatus").asString()).isEqualTo("UNALLOCATED");
        assertThat(balance()).isEqualTo(balance);
    }

    @Test
    void moneyThatCannotBeAllocatedHasNoCandidates() throws Exception {
        UUID receipt = receipt("{\"customerId\":\"" + ram + "\",\"amount\":500}");
        postAs(owner, "/v1/cash-receipts/" + receipt + "/reverse", "{\"reason\":\"typo\"}").andExpect(status().isOk());
        JsonNode view = get("/v1/payments/" + receipt + "/candidates");
        assertThat(view.get("allocatable").asBoolean()).isFalse();
        assertThat(view.get("candidates")).isEmpty();
        iam.getScoped(owner, businessId, "/v1/payments/" + UUID.randomUUID() + "/candidates")
                .andExpect(status().isNotFound());
    }

    // --- S04 decisions ----------------------------------------------------------------------------

    @Test
    void aRejectionChangesNoBalanceAndStaysTraceable() throws Exception {
        UUID receipt = receipt("{\"customerId\":\"" + ram + "\",\"amount\":9000,\"note\":\"INV-1002\"}");
        long balance = balance();

        decide(receipt, "{\"invoiceId\":\"" + inv2 + "\",\"decision\":\"REJECT\"}")
                .andExpect(status().isUnprocessableContent());
        JsonNode rejected = iam.read(decide(receipt, "{\"invoiceId\":\"" + inv2
                + "\",\"decision\":\"REJECT\",\"reason\":\"payer meant the old bill\"}").andExpect(status().isCreated()));
        assertThat(rejected.get("decision").asString()).isEqualTo("REJECTED");
        assertThat(rejected.get("strength").asString()).isEqualTo("STRONG");
        assertThat(values(rejected.get("rules"))).containsExactly("INVOICE_REFERENCE");
        assertThat(rejected.get("rulesVersion").asString()).isEqualTo("m10-rules-v1");
        assertThat(rejected.get("allocation").isNull()).isTrue();

        assertThat(count("receivable_allocation")).isZero();
        assertThat(get("/v1/invoices/" + inv2).get("outstandingAmount").asLong()).isEqualTo(8000);
        assertThat(balance()).isEqualTo(balance);

        // Still a candidate, marked rejected with the reason.
        JsonNode candidate = get("/v1/payments/" + receipt + "/candidates").at("/candidates/0");
        assertThat(candidate.get("invoiceId").asString()).isEqualTo(inv2.toString());
        assertThat(candidate.at("/rejection/reason").asString()).isEqualTo("payer meant the old bill");
        assertThat(get("/v1/payments/" + receipt + "/matching-decisions")).hasSize(1);
    }

    @Test
    void anApprovalAllocatesInTheSameStep() throws Exception {
        UUID receipt = receipt("{\"customerId\":\"" + ram + "\",\"amount\":9000,\"note\":\"INV-1002\"}");
        decide(receipt, "{\"invoiceId\":\"" + inv2 + "\",\"decision\":\"REJECT\",\"reason\":\"not sure\"}")
                .andExpect(status().isCreated());
        String key = newKey();
        String body = "{\"invoiceId\":\"" + inv2 + "\",\"decision\":\"APPROVE\",\"reason\":\"confirmed by phone\"}";
        JsonNode approved = iam.read(decide(receipt, key, body).andExpect(status().isCreated()));
        assertThat(approved.get("decision").asString()).isEqualTo("APPROVED");
        assertThat(approved.get("amount").asLong()).isEqualTo(8000);
        assertThat(approved.at("/allocation/source").asString()).isEqualTo("MATCHING");
        assertThat(approved.at("/allocation/decisionId").asString()).isEqualTo(approved.get("id").asString());
        decide(receipt, key, body).andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true"));
        assertThat(count("receivable_allocation")).isEqualTo(1);
        assertThat(get("/v1/invoices/" + inv2).get("outstandingAmount").asLong()).isZero();

        // The settled invoice is no longer a candidate; the decision history keeps both.
        assertThat(values(get("/v1/payments/" + receipt + "/candidates").get("candidates"), "invoiceId"))
                .doesNotContain(inv2.toString());
        decide(receipt, "{\"invoiceId\":\"" + inv2 + "\",\"decision\":\"APPROVE\"}")
                .andExpect(status().isUnprocessableContent());
        assertThat(values(get("/v1/payments/" + receipt + "/matching-decisions"), "decision"))
                .containsExactly("REJECTED", "APPROVED");

        // A chosen amount, up to what is unapplied.
        decide(receipt, "{\"invoiceId\":\"" + opening + "\",\"decision\":\"APPROVE\",\"amount\":1001}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("OVER_ALLOCATION"));
        decide(receipt, "{\"invoiceId\":\"" + opening + "\",\"decision\":\"APPROVE\",\"amount\":600}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.amount").value(600));
        assertThat(get("/v1/payments/" + receipt).at("/item/unappliedAmount").asLong()).isEqualTo(400);

        decide(receipt, "{\"invoiceId\":\"" + UUID.randomUUID() + "\",\"decision\":\"APPROVE\"}")
                .andExpect(status().isUnprocessableContent());
        decide(receipt, "{\"invoiceId\":\"" + inv1 + "\",\"decision\":\"MAYBE\"}")
                .andExpect(status().isUnprocessableContent());
        decide(receipt, "{\"invoiceId\":\"" + inv1 + "\",\"decision\":\"REJECT\",\"reason\":\"x\",\"amount\":5}")
                .andExpect(status().isUnprocessableContent());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private UUID receipt(String body) throws Exception {
        return id(iam.read(postAs(owner, "/v1/cash-receipts", body).andExpect(status().isCreated())));
    }

    private long balance() throws Exception {
        return get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong();
    }

    private UUID invoice(String number, String date, long amount) throws Exception {
        UUID dispatch = id(iam.read(postAs(owner, "/v1/dispatches", "{\"customerId\":\"" + ram
                + "\",\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":1}]}")
                .andExpect(status().isCreated())));
        postAs(owner, "/v1/dispatches/" + dispatch + "/confirm", "{\"version\":0}").andExpect(status().isOk());
        removeIssuedInvoice(dispatch);
        return id(iam.read(postAs(owner, "/v1/dispatches/" + dispatch + "/invoice-link", "{\"invoice\":{\"number\":\""
                + number + "\",\"invoiceDate\":\"" + date + "\",\"goodsAmount\":" + amount + "}}")
                .andExpect(status().isOk())));
    }

    private ResultActions decide(UUID record, String body) throws Exception {
        return decide(record, newKey(), body);
    }

    private ResultActions decide(UUID record, String key, String body) throws Exception {
        return mockMvc.perform(post("/v1/payments/" + record + "/matching-decisions")
                .header("Authorization", bearer(owner))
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
