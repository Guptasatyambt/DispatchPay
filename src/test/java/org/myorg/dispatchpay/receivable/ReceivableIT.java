package org.myorg.dispatchpay.receivable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import org.myorg.dispatchpay.platform.outbox.OutboxPublisher;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M08.S01 gate (opening balances; invoice imports are in ImportIT): nothing is counted twice.
 * M08.S02 gate: linking challans never creates a duplicate invoice.
 * M08.S03 gate: outstanding amounts reconcile to fixtures.
 * M08.S04 gate: statement totals reconcile; access is permission- and tenant-scoped.
 * M08.S05 gate: adjustments are not cash, need another member's approval, and cannot over-adjust.
 */
class ReceivableIT extends IntegrationTest {

    private static final String OWNER_EMAIL = "owner@example.test";
    private static final String WORKER_EMAIL = "worker@example.test";
    private static final String OTHER_OWNER = "other-owner@example.test";

    @Autowired
    private OutboxPublisher publisher;

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID soap;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn(OWNER_EMAIL);
        businessId = iam.createBusiness(owner, "Sharma Traders");
        main = create("/v1/godowns", "{\"name\":\"Main Godown\"}");
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
        postAs(owner, "/v1/stock/inwards", "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":100}]}").andExpect(status().isCreated());
    }

    // --- opening balances -------------------------------------------------------------------------

    @Test
    void aNewCustomerGivesTheirPreviousBalanceOnceAndItIsNeverCountedTwice() throws Exception {
        JsonNode ram = iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isCreated()));
        assertThat(ram.at("/openingBalance/amount").asLong()).isEqualTo(50000);
        assertThat(ram.at("/openingBalance/asOfDate").asString()).isEqualTo("2026-10-31");
        UUID ramId = id(ram);
        assertThat(balance(ramId)).isEqualTo(50000);

        postAs(owner, "/v1/customers/" + ramId + "/opening-balance", "{\"amount\":1,\"asOfDate\":\"2026-11-01\"}")
                .andExpect(status().isConflict());
        // An invoice dated inside the opening balance is refused.
        UUID dispatch = confirmedDirectDispatch(ramId, "5");
        link(dispatch, "{\"invoice\":{\"number\":\"INV-OLD\",\"invoiceDate\":\"2026-10-20\",\"goodsAmount\":5000}}")
                .andExpect(status().isConflict());

        // A customer added earlier gets theirs later, but not over an existing invoice.
        UUID shyam = create("/v1/customers", "{\"username\":\"shyam\",\"name\":\"Shyam\"}");
        UUID shyamDispatch = confirmedDirectDispatch(shyam, "1");
        link(shyamDispatch, "{\"invoice\":{\"number\":\"INV-S1\",\"invoiceDate\":\"2026-11-10\",\"goodsAmount\":1000}}")
                .andExpect(status().isOk());
        postAs(owner, "/v1/customers/" + shyam + "/opening-balance", "{\"amount\":700,\"asOfDate\":\"2026-11-15\"}")
                .andExpect(status().isConflict());
        JsonNode opening = iam.read(postAs(owner, "/v1/customers/" + shyam + "/opening-balance",
                "{\"amount\":700,\"asOfDate\":\"2026-11-01\"}").andExpect(status().isCreated()));
        assertThat(opening.get("kind").asString()).isEqualTo("OPENING_BALANCE");
        assertThat(opening.get("source").asString()).isEqualTo("MANUAL");
        assertThat(balance(shyam)).isEqualTo(1700);

        postAs(owner, "/v1/customers", "{\"username\":\"bad\",\"name\":\"Bad\",\"openingBalance\":{\"amount\":0,"
                + "\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isUnprocessableContent());
        assertThat(count("customer")).isEqualTo(2);

        // Giving one needs INVOICE_MANAGE, not just CUSTOMER_MANAGE.
        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        grant(workerId, "[\"CUSTOMER_MANAGE\",\"CUSTOMER_READ\"]", 0);
        postAs(worker, "/v1/customers", "{\"username\":\"gopal\",\"name\":\"Gopal\",\"openingBalance\":{\"amount\":5,"
                + "\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isForbidden());
        // Without the receivables permission the opening balance is not shown.
        assertThat(iam.read(iam.getScoped(worker, businessId, "/v1/customers/" + ramId)).get("openingBalance")
                .isNull()).isTrue();
    }

    // --- M08.S02 dispatch links -------------------------------------------------------------------

    @Test
    void linkingChallansNeverDuplicatesAnInvoice() throws Exception {
        UUID ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\",\"paymentTermsDays\":15}");
        UUID first = confirmedDirectDispatch(ram, "10");
        UUID second = confirmedDirectDispatch(ram, "5");

        String invoice = "{\"invoice\":{\"number\":\"INV-101\",\"invoiceDate\":\"2026-11-20\",\"goodsAmount\":15000,"
                + "\"discountAmount\":1500,\"charges\":[{\"type\":\"TAX\",\"label\":\"GST 18%\",\"amount\":2430},"
                + "{\"type\":\"other\",\"label\":\"Freight\",\"amount\":500}]}}";
        String key = newKey();
        JsonNode linked = iam.read(link(first, key, invoice).andExpect(status().isOk()));
        assertThat(linked.get("source").asString()).isEqualTo("EXTERNAL");
        assertThat(linked.get("goodsAmount").asLong()).isEqualTo(15000);
        assertThat(linked.get("discountAmount").asLong()).isEqualTo(1500);
        assertThat(linked.get("chargesAmount").asLong()).isEqualTo(2930);
        assertThat(linked.get("totalAmount").asLong()).isEqualTo(16430);
        assertThat(linked.get("outstandingAmount").asLong()).isEqualTo(16430);
        assertThat(linked.get("dueDate").asString()).isEqualTo("2026-12-05");
        assertThat(linked.at("/charges/0/type").asString()).isEqualTo("TAX");
        assertThat(linked.at("/dispatches/0/dispatchNumber").asString()).isEqualTo("DSP-000001");

        // Replay, relinking, and linking the second challan by number alone: still one invoice.
        link(first, key, invoice).andExpect(status().isOk());
        link(first, invoice).andExpect(status().isOk());
        JsonNode both = iam.read(link(second, "{\"invoice\":{\"number\":\"inv-101\"}}").andExpect(status().isOk()));
        assertThat(both.get("id")).isEqualTo(linked.get("id"));
        assertThat(both.get("dispatches")).hasSize(2);
        assertThat(count("invoice")).isEqualTo(1);
        assertThat(count("invoice_dispatch_link")).isEqualTo(2);

        // A known number with other amounts is not rewritten.
        link(second, "{\"invoice\":{\"number\":\"INV-101\",\"goodsAmount\":1}}")
                .andExpect(status().isConflict());
        // One challan can be billed by a second invoice.
        link(second, "{\"invoice\":{\"number\":\"INV-102\",\"invoiceDate\":\"2026-11-21\",\"goodsAmount\":100}}")
                .andExpect(status().isOk());
        assertThat(iam.read(iam.getScoped(owner, businessId, "/v1/invoices?dispatchId=" + second)).get("items"))
                .hasSize(2);

        link(first, "{}").andExpect(status().isUnprocessableContent());
        link(first, "{\"invoice\":{\"number\":\"INV-103\",\"invoiceDate\":\"2026-11-21\",\"goodsAmount\":100,"
                + "\"discountAmount\":200}}").andExpect(status().isUnprocessableContent());
        UUID shyam = create("/v1/customers", "{\"username\":\"shyam\",\"name\":\"Shyam\"}");
        link(confirmedDirectDispatch(shyam, "1"), "{\"invoice\":{\"number\":\"INV-101\"}}")
                .andExpect(status().isUnprocessableContent());
        UUID draft = id(iam.read(postAs(owner, "/v1/dispatches", "{\"customerId\":\"" + ram + "\",\"godownId\":\""
                + main + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":1}]}")));
        link(draft, "{\"invoice\":{\"number\":\"INV-101\"}}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_DISPATCH_STATE"));
    }

    @Test
    void anOrdersDispatchSuggestsItsValueAndAReversalFlagsItsInvoices() throws Exception {
        UUID ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\"}");
        JsonNode order = iam.read(postAs(owner, "/v1/orders", "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main
                + "\",\"requestedDate\":\"2026-11-30\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":10,\"discountPercent\":10,\"taxRate\":18}]}").andExpect(status().isCreated()));
        postAs(owner, "/v1/orders/" + id(order) + "/confirm", "{\"version\":0}").andExpect(status().isOk());
        UUID dispatch = id(iam.read(postAs(owner, "/v1/orders/" + id(order) + "/dispatch-drafts", "{}")));
        postAs(owner, "/v1/dispatches/" + dispatch + "/confirm", "{\"version\":0}").andExpect(status().isOk());

        JsonNode suggestion = iam.read(iam.getScoped(owner, businessId, "/v1/dispatches/" + dispatch
                + "/invoice-suggestion").andExpect(status().isOk()));
        // 10 × ₹10 = 10000; 10% off = 1000; 18% of 9000 = 1620.
        assertThat(suggestion.get("goodsAmount").asLong()).isEqualTo(10000);
        assertThat(suggestion.get("discountAmount").asLong()).isEqualTo(1000);
        assertThat(suggestion.get("taxAmount").asLong()).isEqualTo(1620);

        // Confirming invoiced it at the order's prices; it cannot be linked to another invoice.
        UUID invoice = UUID.fromString(get("/v1/invoices?dispatchId=" + dispatch).at("/items/0/id").asString());
        assertThat(get("/v1/invoices/" + invoice).get("totalAmount").asLong()).isEqualTo(10620);
        link(dispatch, "{\"invoice\":{\"number\":\"INV-7\",\"invoiceDate\":\"2026-11-30\",\"goodsAmount\":10000}}")
                .andExpect(status().isConflict());
        postAs(owner, "/v1/dispatches/" + dispatch + "/reverse", "{\"reason\":\"WRONG_QUANTITY\",\"lines\":["
                + "{\"dispatchLineId\":\"" + get("/v1/dispatches/" + dispatch).at("/lines/0/id").asString()
                + "\",\"quantity\":2}]}").andExpect(status().isOk());
        publisher.publishBatch();

        JsonNode flagged = get("/v1/invoices/" + invoice);
        assertThat(flagged.get("reviewStatus").asString()).isEqualTo("NEEDS_REVIEW");
        assertThat(flagged.get("reviewNote").asString()).contains("partly reversed");
        // The amount is never changed automatically.
        assertThat(flagged.get("totalAmount").asLong()).isEqualTo(10620);
        assertThat(get("/v1/invoices?needsReview=true").get("items")).hasSize(1);
        // Redelivery flags nothing twice.
        jdbc.sql("UPDATE outbox_event SET status = 'PENDING', next_attempt_at = now() - interval '1 minute'").update();
        publisher.publishBatch();
        assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'invoice.review-flag'")
                .query(Long.class).single()).isEqualTo(1);

        postAs(owner, "/v1/invoices/" + invoice + "/resolve-review", "{}").andExpect(status().isUnprocessableContent());
        JsonNode resolved = iam.read(postAs(owner, "/v1/invoices/" + invoice + "/resolve-review",
                "{\"note\":\"credit note CN-000001 for 2 pcs\"}").andExpect(status().isOk()));
        assertThat(resolved.get("reviewStatus").asString()).isEqualTo("NONE");
        postAs(owner, "/v1/invoices/" + invoice + "/resolve-review", "{\"note\":\"again\"}")
                .andExpect(status().isConflict());
    }

    // --- M08.S05 credit notes and adjustments -----------------------------------------------------

    @Test
    void creditsNeedAnotherMembersApprovalAndNeverOverAdjust() throws Exception {
        UUID ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\"}");
        UUID invoice = invoice(ram, "INV-1", "2026-11-10", 10000);

        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        grant(workerId, "[\"RECEIVABLE_ADJUST\",\"INVOICE_READ\"]", 0);

        JsonNode tds = iam.read(postAs(worker, "/v1/receivable-adjustments", "{\"invoiceId\":\"" + invoice
                + "\",\"type\":\"tds\",\"amount\":1000}").andExpect(status().isCreated()));
        assertThat(tds.get("number").asString()).isEqualTo("ADJ-000001");
        assertThat(tds.get("status").asString()).isEqualTo("PENDING_APPROVAL");
        // Pending: owed amounts are unchanged.
        assertThat(get("/v1/invoices/" + invoice).get("outstandingAmount").asLong()).isEqualTo(10000);

        postAs(worker, "/v1/receivable-adjustments/" + id(tds) + "/approve", "{}")
                .andExpect(status().isForbidden());
        postAs(owner, "/v1/receivable-adjustments/" + id(tds) + "/approve", "{\"note\":\"certificate seen\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        postAs(owner, "/v1/receivable-adjustments/" + id(tds) + "/reject", "{}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_APPROVAL_STATE"));
        assertThat(get("/v1/invoices/" + invoice).get("outstandingAmount").asLong()).isEqualTo(9000);

        // The owner may approve their own; more than is outstanding fails.
        postAs(owner, "/v1/receivable-adjustments", "{\"invoiceId\":\"" + invoice + "\",\"type\":\"WRITE_OFF\","
                + "\"amount\":9001,\"note\":\"bad debt\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OVER_ADJUSTMENT"));
        postAs(owner, "/v1/receivable-adjustments", "{\"invoiceId\":\"" + invoice + "\",\"type\":\"WRITE_OFF\","
                + "\"amount\":100}").andExpect(status().isUnprocessableContent());
        JsonNode note = iam.read(postAs(owner, "/v1/credit-notes", "{\"customerId\":\"" + ram + "\",\"invoiceId\":\""
                + invoice + "\",\"reason\":\"PRICE_CORRECTION\",\"amount\":500}").andExpect(status().isCreated()));
        assertThat(note.get("number").asString()).isEqualTo("CN-000001");
        postAs(owner, "/v1/credit-notes/" + id(note) + "/approve", "{}").andExpect(status().isOk());

        // Two pending adjustments that each fit, approved together: one fails.
        UUID a = id(iam.read(postAs(worker, "/v1/receivable-adjustments", "{\"invoiceId\":\"" + invoice
                + "\",\"type\":\"DISCOUNT\",\"amount\":5000}").andExpect(status().isCreated())));
        UUID b = id(iam.read(postAs(worker, "/v1/receivable-adjustments", "{\"invoiceId\":\"" + invoice
                + "\",\"type\":\"DISCOUNT\",\"amount\":5000}").andExpect(status().isCreated())));
        List<UUID> pending = List.of(a, b);
        List<Integer> statuses = concurrently(2, index -> postAs(owner, "/v1/receivable-adjustments/"
                + pending.get(index) + "/approve", "{}")).stream()
                .map(result -> result.andReturn().getResponse().getStatus()).toList();
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(get("/v1/invoices/" + invoice).get("outstandingAmount").asLong()).isEqualTo(3500);

        // On account: lowers what the customer owes, not any invoice.
        UUID onAccount = id(iam.read(postAs(owner, "/v1/credit-notes", "{\"customerId\":\"" + ram
                + "\",\"reason\":\"SCHEME\",\"amount\":700}").andExpect(status().isCreated())));
        postAs(owner, "/v1/credit-notes/" + onAccount + "/approve", "{}").andExpect(status().isOk());
        assertThat(get("/v1/invoices/" + invoice).get("outstandingAmount").asLong()).isEqualTo(3500);
        assertThat(balance(ram)).isEqualTo(2800);

        // Never cash: no receipt exists, and the statement shows adjustments as their own entries.
        assertThat(values(get("/v1/customers/" + ram + "/statement").get("entries"), "type"))
                .contains("ADJUSTMENT_TDS", "ADJUSTMENT_DISCOUNT", "CREDIT_NOTE");
        assertThat(get("/v1/receivable-adjustments?status=REJECTED").get("items")).isEmpty();
        assertThat(get("/v1/receivable-adjustments?status=PENDING_APPROVAL").get("items")).hasSize(1);
    }

    // --- M08.S03 / S04 reconciliation -------------------------------------------------------------

    @Test
    void outstandingAndStatementsReconcile() throws Exception {
        UUID ram = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}")));
        UUID first = invoice(ram, "INV-1", "2026-11-05", 11120);
        UUID second = invoice(ram, "INV-2", "2026-11-20", 3000);
        approved("/v1/credit-notes", "{\"customerId\":\"" + ram + "\",\"invoiceId\":\"" + first
                + "\",\"reason\":\"QUALITY_CLAIM\",\"amount\":1000,\"date\":\"2026-11-10\"}");
        approved("/v1/receivable-adjustments", "{\"invoiceId\":\"" + first + "\",\"type\":\"TDS\",\"amount\":200,"
                + "\"date\":\"2026-11-12\"}");
        approved("/v1/receivable-adjustments", "{\"invoiceId\":\"" + second + "\",\"type\":\"ROUND_OFF\",\"amount\":3000,"
                + "\"date\":\"2026-11-25\"}");
        // Pending and rejected credits never count.
        UUID rejected = id(iam.read(postAs(owner, "/v1/credit-notes", "{\"customerId\":\"" + ram
                + "\",\"reason\":\"SCHEME\",\"amount\":99}")));
        postAs(owner, "/v1/credit-notes/" + rejected + "/reject", "{\"note\":\"no scheme\"}").andExpect(status().isOk());
        postAs(owner, "/v1/credit-notes", "{\"customerId\":\"" + ram + "\",\"reason\":\"SCHEME\",\"amount\":77}")
                .andExpect(status().isCreated());

        JsonNode inv1 = get("/v1/invoices/" + first);
        assertThat(inv1.get("creditedAmount").asLong()).isEqualTo(1000);
        assertThat(inv1.get("adjustedAmount").asLong()).isEqualTo(200);
        assertThat(inv1.get("outstandingAmount").asLong()).isEqualTo(9920);
        assertThat(inv1.get("credits")).hasSize(2);
        assertThat(get("/v1/invoices/" + second).get("status").asString()).isEqualTo("SETTLED");
        assertThat(get("/v1/invoices?status=SETTLED").get("items")).hasSize(1);
        assertThat(get("/v1/invoices?customerId=" + ram + "&kind=INVOICE").get("items")).hasSize(2);
        assertThat(get("/v1/invoices?overdue=true").get("items")).hasSize(2);

        JsonNode statement = get("/v1/customers/" + ram + "/statement?from=2026-11-01&to=2026-11-30");
        assertThat(statement.get("openingBalance").asLong()).isEqualTo(50000);
        assertThat(statement.get("totalDebit").asLong()).isEqualTo(14120);
        assertThat(statement.get("totalCredit").asLong()).isEqualTo(4200);
        assertThat(statement.get("closingBalance").asLong()).isEqualTo(59920);
        assertThat(values(statement.get("entries"), "number"))
                .containsExactly("INV-1", "CN-000001", "ADJ-000001", "INV-2", "ADJ-000002");
        assertThat(statement.at("/entries/4/balance").asLong()).isEqualTo(59920);
        // The closing balance is exactly what the invoices still owe.
        assertThat(balance(ram)).isEqualTo(59920);
        long outstanding = 0;
        for (JsonNode item : get("/v1/invoices?customerId=" + ram).get("items")) {
            outstanding += item.get("outstandingAmount").asLong();
        }
        assertThat(outstanding).isEqualTo(59920);

        JsonNode whole = get("/v1/customers/" + ram + "/statement");
        assertThat(whole.get("openingBalance").asLong()).isZero();
        assertThat(whole.at("/entries/0/type").asString()).isEqualTo("OPENING_BALANCE");
        assertThat(whole.get("closingBalance").asLong()).isEqualTo(59920);
    }

    @Test
    void receivablesAreScopedByPermissionAndBusiness() throws Exception {
        UUID ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\"}");
        UUID invoice = invoice(ram, "INV-1", "2026-11-10", 1000);

        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        iam.getScoped(worker, businessId, "/v1/invoices").andExpect(status().isForbidden());
        iam.getScoped(worker, businessId, "/v1/customers/" + ram + "/statement").andExpect(status().isForbidden());
        postAs(worker, "/v1/credit-notes", "{\"customerId\":\"" + ram + "\",\"reason\":\"SCHEME\",\"amount\":1}")
                .andExpect(status().isForbidden());
        grant(workerId, "[\"INVOICE_READ\",\"CUSTOMER_RECEIVABLES_READ\"]", 0);
        iam.getScoped(worker, businessId, "/v1/invoices/" + invoice).andExpect(status().isOk());
        iam.getScoped(worker, businessId, "/v1/customers/" + ram + "/statement").andExpect(status().isOk());

        JsonNode other = iam.signIn(OTHER_OWNER);
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        iam.getScoped(other, otherBusiness, "/v1/invoices/" + invoice).andExpect(status().isNotFound());
        iam.getScoped(other, otherBusiness, "/v1/customers/" + ram + "/statement").andExpect(status().isNotFound());
        assertThat(iam.read(iam.getScoped(other, otherBusiness, "/v1/invoices")).get("items")).isEmpty();
    }

    // --- credit check -----------------------------------------------------------------------------

    @Test
    void theCreditLimitCountsWhatTheCustomerOwes() throws Exception {
        UUID ram = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"creditLimit\":60000,\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}")));
        UUID order = id(iam.read(postAs(owner, "/v1/orders", "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main
                + "\",\"requestedDate\":\"2026-11-30\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":12}]}")));
        postAs(owner, "/v1/orders/" + order + "/confirm", "{\"version\":0}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CREDIT_LIMIT_EXCEEDED"));

        UUID opening = UUID.fromString(get("/v1/invoices?customerId=" + ram).at("/items/0/id").asString());
        approved("/v1/credit-notes", "{\"customerId\":\"" + ram + "\",\"invoiceId\":\"" + opening
                + "\",\"reason\":\"OTHER\",\"note\":\"settled in cash before go-live\",\"amount\":2000}");
        postAs(owner, "/v1/orders/" + order + "/confirm", "{\"version\":0}").andExpect(status().isOk());
    }

    // --- helpers ----------------------------------------------------------------------------------

    /**
     * A confirmed direct dispatch of soap to the customer, without the invoice confirming issues (as
     * if confirmed before dispatches were invoiced automatically), to link by hand.
     */
    private UUID confirmedDirectDispatch(UUID customer, String quantity) throws Exception {
        UUID dispatch = id(iam.read(postAs(owner, "/v1/dispatches", "{\"customerId\":\"" + customer
                + "\",\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":"
                + quantity + "}]}").andExpect(status().isCreated())));
        postAs(owner, "/v1/dispatches/" + dispatch + "/confirm", "{\"version\":0}").andExpect(status().isOk());
        removeIssuedInvoice(dispatch);
        return dispatch;
    }

    /** An external invoice of {@code amount} goods, linked to a fresh dispatch of the customer. */
    private UUID invoice(UUID customer, String number, String date, long amount) throws Exception {
        return id(iam.read(link(confirmedDirectDispatch(customer, "1"), "{\"invoice\":{\"number\":\"" + number
                + "\",\"invoiceDate\":\"" + date + "\",\"goodsAmount\":" + amount + "}}").andExpect(status().isOk())));
    }

    /** Creates a credit note or adjustment as the owner and approves it; the owner may approve their own. */
    private void approved(String path, String body) throws Exception {
        UUID id = id(iam.read(postAs(owner, path, body).andExpect(status().isCreated())));
        postAs(owner, path + "/" + id + "/approve", "{}").andExpect(status().isOk());
    }

    private ResultActions link(UUID dispatch, String body) throws Exception {
        return link(dispatch, newKey(), body);
    }

    private ResultActions link(UUID dispatch, String key, String body) throws Exception {
        return mockMvc.perform(post("/v1/dispatches/" + dispatch + "/invoice-link")
                .header("Authorization", bearer(owner))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private long balance(UUID customer) {
        return jdbc.sql("""
                        SELECT COALESCE((SELECT sum(total_amount) FROM invoice WHERE customer_id = :id), 0)
                             - COALESCE((SELECT sum(amount) FROM credit_note WHERE customer_id = :id
                                         AND status = 'APPROVED'), 0)
                             - COALESCE((SELECT sum(amount) FROM receivable_adjustment WHERE customer_id = :id
                                         AND status = 'APPROVED'), 0)
                        """)
                .param("id", customer)
                .query(Long.class)
                .single();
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
