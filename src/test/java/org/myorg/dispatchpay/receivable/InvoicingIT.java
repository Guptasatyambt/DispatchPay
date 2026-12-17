package org.myorg.dispatchpay.receivable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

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
 * Invoices DispatchPay issues: one per confirmed dispatch, numbered by business and month, priced from
 * the order or product and waiting for prices otherwise; returns become credit notes at the invoice
 * prices; invoices may also be entered by hand.
 */
class InvoicingIT extends IntegrationTest {

    @Autowired
    private OutboxPublisher publisher;

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID ram;
    private UUID soap;
    private UUID ghee;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn("owner@example.test");
        businessId = iam.createBusiness(owner, "Sharma Traders");
        main = create("/v1/godowns", "{\"name\":\"Main Godown\"}");
        ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\"}");
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
        ghee = create("/v1/products", "{\"sku\":\"GHEE-01\",\"name\":\"Desi Ghee\",\"baseUnit\":\"PCS\"}");
        postAs("/v1/stock/inwards", "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":100},{\"productId\":\"" + ghee + "\",\"quantity\":100}]}")
                .andExpect(status().isCreated());
    }

    @Test
    void confirmingADispatchIssuesItsInvoiceNumberedByBusinessAndMonth() throws Exception {
        UUID first = confirmedDispatch(soap, "5", "2026-12-05");
        JsonNode invoice = invoiceOf(first);
        assertThat(invoice.get("number").asString()).isEqualTo("SH2612-00001");
        assertThat(invoice.get("source").asString()).isEqualTo("DISPATCH");
        assertThat(invoice.get("status").asString()).isEqualTo("OPEN");
        assertThat(invoice.get("invoiceDate").asString()).isEqualTo("2026-12-05");
        assertThat(invoice.get("totalAmount").asLong()).isEqualTo(5000);
        assertThat(invoice.get("outstandingAmount").asLong()).isEqualTo(5000);
        assertThat(invoice.at("/lines/0/unitPrice").asLong()).isEqualTo(1000);
        assertThat(invoice.at("/lines/0/quantity").asString()).isEqualTo("5");
        assertThat(invoice.at("/lines/0/dispatchLineId").asString())
                .isEqualTo(get("/v1/dispatches/" + first).at("/lines/0/id").asString());
        assertThat(invoice.at("/dispatches/0/dispatchId").asString()).isEqualTo(first.toString());
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(5000);

        // The serial counts on within the month and restarts with the next one.
        assertThat(invoiceOf(confirmedDispatch(soap, "1", "2026-12-06")).get("number").asString())
                .isEqualTo("SH2612-00002");
        assertThat(invoiceOf(confirmedDispatch(soap, "1", "2027-01-02")).get("number").asString())
                .isEqualTo("SH2701-00001");

        // A dispatch invoiced automatically is not linked to another invoice by hand.
        postAs("/v1/dispatches/" + first + "/invoice-link", "{\"invoice\":{\"number\":\"EXT-1\","
                + "\"invoiceDate\":\"2026-12-05\",\"goodsAmount\":5000}}").andExpect(status().isConflict());
    }

    @Test
    void anOrdersDispatchIsInvoicedAtTheOrdersPrices() throws Exception {
        JsonNode order = iam.read(postAs("/v1/orders", "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main
                + "\",\"requestedDate\":\"2026-12-01\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":10,\"unitPrice\":1200,\"discountPercent\":10,\"taxRate\":18}]}")
                .andExpect(status().isCreated()));
        postAs("/v1/orders/" + id(order) + "/confirm", "{\"version\":0}").andExpect(status().isOk());
        UUID dispatch = id(iam.read(postAs("/v1/orders/" + id(order) + "/dispatch-drafts", "{}")));
        postAs("/v1/dispatches/" + dispatch + "/confirm", "{\"version\":0}").andExpect(status().isOk());

        JsonNode invoice = invoiceOf(dispatch);
        // 10 × ₹12 = 12000; 10% off = 1200; 18% of 10800 = 1944.
        assertThat(invoice.get("goodsAmount").asLong()).isEqualTo(12000);
        assertThat(invoice.get("discountAmount").asLong()).isEqualTo(1200);
        assertThat(invoice.get("taxAmount").asLong()).isEqualTo(1944);
        assertThat(invoice.get("totalAmount").asLong()).isEqualTo(12744);
    }

    @Test
    void aDispatchWithoutAPriceWaitsForOneAndNotifiesTheManagers() throws Exception {
        UUID dispatch = confirmedDispatch(ghee, "3", null);
        JsonNode pending = invoiceOf(dispatch);
        UUID invoice = id(pending);
        assertThat(pending.get("status").asString()).isEqualTo("PRICE_PENDING");
        assertThat(pending.get("totalAmount").asLong()).isZero();
        assertThat(pending.get("outstandingAmount").asLong()).isZero();
        assertThat(pending.get("unpricedLines").asInt()).isEqualTo(1);
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isZero();
        assertThat(get("/v1/invoices?status=PRICE_PENDING").get("items")).hasSize(1);
        assertThat(get("/v1/invoices?status=OPEN").get("items")).isEmpty();

        JsonNode notifications = get("/v1/notifications?unread=true");
        assertThat(notifications.get("unreadCount").asLong()).isEqualTo(1);
        assertThat(notifications.at("/items/0/type").asString()).isEqualTo("INVOICE_PRICE_PENDING");
        assertThat(notifications.at("/items/0/resourceId").asString()).isEqualTo(invoice.toString());

        String line = pending.at("/lines/0/id").asString();
        long version = pending.get("version").asLong();
        patchAs("/v1/invoices/" + invoice, "{\"version\":" + (version + 1) + ",\"lines\":[{\"invoiceLineId\":\""
                + line + "\",\"unitPrice\":2500}]}").andExpect(status().isConflict());
        patchAs("/v1/invoices/" + invoice, "{\"version\":" + version + ",\"lines\":[{\"invoiceLineId\":\""
                + line + "\",\"taxRate\":5}]}").andExpect(status().isUnprocessableContent());

        JsonNode priced = iam.read(patchAs("/v1/invoices/" + invoice, "{\"version\":" + version
                + ",\"lines\":[{\"invoiceLineId\":\"" + line + "\",\"unitPrice\":2500,\"taxRate\":5}]}")
                .andExpect(status().isOk()));
        assertThat(priced.get("status").asString()).isEqualTo("OPEN");
        assertThat(priced.get("goodsAmount").asLong()).isEqualTo(7500);
        assertThat(priced.get("taxAmount").asLong()).isEqualTo(375);
        assertThat(priced.get("outstandingAmount").asLong()).isEqualTo(7875);
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(7875);
        assertThat(get("/v1/notifications?unread=true").get("unreadCount").asLong()).isZero();

        // A priced invoice changes only through credit notes and adjustments.
        patchAs("/v1/invoices/" + invoice, "{\"version\":" + priced.get("version").asLong() + ",\"lines\":[{"
                + "\"invoiceLineId\":\"" + line + "\",\"unitPrice\":2000}]}").andExpect(status().isConflict());
    }

    @Test
    void aReturnBecomesAPendingCreditNoteAtTheInvoicePrice() throws Exception {
        UUID dispatch = confirmedDispatch(soap, "10", null);
        UUID invoice = id(invoiceOf(dispatch));
        UUID credit = inspectedReturn(dispatch, "2");

        JsonNode note = get("/v1/credit-notes/" + credit);
        assertThat(note.get("source").asString()).isEqualTo("RETURN");
        assertThat(note.get("type").asString()).isEqualTo("SALES_RETURN");
        assertThat(note.get("status").asString()).isEqualTo("PENDING_APPROVAL");
        assertThat(note.get("invoiceId").asString()).isEqualTo(invoice.toString());
        assertThat(note.get("amount").asLong()).isEqualTo(2000);
        assertThat(note.at("/lines/0/unitPrice").asLong()).isEqualTo(1000);
        // Pending: nothing is taken off yet.
        assertThat(get("/v1/invoices/" + invoice).get("outstandingAmount").asLong()).isEqualTo(10000);

        JsonNode repriced = iam.read(patchAs("/v1/credit-notes/" + credit, "{\"version\":" + note.get("version")
                + ",\"lines\":[{\"creditNoteLineId\":\"" + note.at("/lines/0/id").asString()
                + "\",\"unitPrice\":900}]}").andExpect(status().isOk()));
        assertThat(repriced.get("amount").asLong()).isEqualTo(1800);

        postAs("/v1/credit-notes/" + credit + "/approve", "{}").andExpect(status().isOk());
        assertThat(get("/v1/invoices/" + invoice).get("outstandingAmount").asLong()).isEqualTo(8200);
        patchAs("/v1/credit-notes/" + credit, "{\"version\":" + (repriced.get("version").asLong() + 1)
                + ",\"lines\":[{\"creditNoteLineId\":\"" + note.at("/lines/0/id").asString()
                + "\",\"unitPrice\":800}]}").andExpect(status().isConflict());
    }

    @Test
    void aReturnAgainstAnUnpricedInvoiceIsCreditedOnceItIsPriced() throws Exception {
        UUID dispatch = confirmedDispatch(ghee, "4", null);
        JsonNode pending = invoiceOf(dispatch);
        inspectedReturn(dispatch, "1");
        assertThat(count("credit_note")).isZero();

        patchAs("/v1/invoices/" + id(pending), "{\"version\":" + pending.get("version").asLong()
                + ",\"lines\":[{\"invoiceLineId\":\"" + pending.at("/lines/0/id").asString()
                + "\",\"unitPrice\":2000}]}").andExpect(status().isOk());
        JsonNode credit = get("/v1/credit-notes?invoiceId=" + id(pending)).at("/items/0");
        assertThat(credit.get("source").asString()).isEqualTo("RETURN");
        assertThat(credit.get("amount").asLong()).isEqualTo(2000);
    }

    @Test
    void reversingAnUnpricedDispatchTakesTheQuantityOffItsInvoice() throws Exception {
        UUID dispatch = confirmedDispatch(ghee, "5", null);
        UUID invoice = id(invoiceOf(dispatch));
        postAs("/v1/dispatches/" + dispatch + "/reverse", "{\"reason\":\"WRONG_QUANTITY\",\"lines\":[{"
                + "\"dispatchLineId\":\"" + get("/v1/dispatches/" + dispatch).at("/lines/0/id").asString()
                + "\",\"quantity\":2}]}").andExpect(status().isOk());
        publisher.publishBatch();

        JsonNode adjusted = get("/v1/invoices/" + invoice);
        assertThat(adjusted.at("/lines/0/quantity").asString()).isEqualTo("3");
        assertThat(adjusted.get("reviewStatus").asString()).isEqualTo("NONE");
    }

    @Test
    void anInvoiceEnteredByHandIsNumberedAndPricedFromItsLines() throws Exception {
        JsonNode invoice = iam.read(postAs("/v1/invoices", "{\"customerId\":\"" + ram + "\",\"invoiceDate\":"
                + "\"2026-12-10\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":2},{\"productId\":\"" + ghee
                + "\",\"quantity\":1,\"unitPrice\":5000,\"discountPercent\":10}],\"charges\":[{\"type\":\"OTHER\","
                + "\"label\":\"Freight\",\"amount\":300}]}").andExpect(status().isCreated()));
        assertThat(invoice.get("number").asString()).isEqualTo("SH2612-00001");
        assertThat(invoice.get("source").asString()).isEqualTo("ISSUED");
        assertThat(invoice.get("status").asString()).isEqualTo("OPEN");
        // 2 × ₹10 + ₹50 = 7000; 10% of 5000 off = 500; freight 300.
        assertThat(invoice.get("goodsAmount").asLong()).isEqualTo(7000);
        assertThat(invoice.get("discountAmount").asLong()).isEqualTo(500);
        assertThat(invoice.get("totalAmount").asLong()).isEqualTo(6800);

        JsonNode pending = iam.read(postAs("/v1/invoices", "{\"customerId\":\"" + ram + "\",\"invoiceDate\":"
                + "\"2026-12-11\",\"lines\":[{\"productId\":\"" + ghee + "\",\"quantity\":1}]}")
                .andExpect(status().isCreated()));
        assertThat(pending.get("number").asString()).isEqualTo("SH2612-00002");
        assertThat(pending.get("status").asString()).isEqualTo("PRICE_PENDING");

        postAs("/v1/invoices", "{\"customerId\":\"" + ram + "\",\"lines\":[]}")
                .andExpect(status().isUnprocessableContent());
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** A confirmed direct dispatch to Ram Stores; {@code date} today when {@code null}. */
    private UUID confirmedDispatch(UUID product, String quantity, String date) throws Exception {
        UUID dispatch = create("/v1/dispatches", "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main + "\","
                + (date == null ? "" : "\"dispatchDate\":\"" + date + "\",") + "\"lines\":[{\"productId\":\""
                + product + "\",\"quantity\":" + quantity + "}]}");
        postAs("/v1/dispatches/" + dispatch + "/confirm", "{\"version\":0}").andExpect(status().isOk());
        return dispatch;
    }

    /** Returns {@code quantity} of the dispatch's first line, restocks it and asks for a credit note. */
    private UUID inspectedReturn(UUID dispatch, String quantity) throws Exception {
        JsonNode recorded = iam.read(postAs("/v1/returns", "{\"dispatchId\":\"" + dispatch + "\",\"creditNoteDecision\":"
                + "\"REQUIRED\",\"lines\":[{\"dispatchLineId\":\"" + get("/v1/dispatches/" + dispatch)
                .at("/lines/0/id").asString() + "\",\"quantity\":" + quantity + "}]}")
                .andExpect(status().isCreated()));
        postAs("/v1/returns/" + id(recorded) + "/inspect", "{\"version\":" + recorded.get("version").asLong()
                + ",\"lines\":[{\"returnLineId\":\"" + recorded.at("/lines/0/id").asString() + "\",\"restockQuantity\":"
                + quantity + "}]}").andExpect(status().isOk());
        JsonNode credits = get("/v1/credit-notes");
        return credits.get("items").isEmpty() ? null : id(credits.at("/items/0"));
    }

    private JsonNode invoiceOf(UUID dispatch) throws Exception {
        JsonNode items = get("/v1/invoices?dispatchId=" + dispatch).get("items");
        assertThat(items).hasSize(1);
        return get("/v1/invoices/" + items.get(0).get("id").asString());
    }

    private ResultActions postAs(String path, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", bearer(owner))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions patchAs(String path, String body) throws Exception {
        return mockMvc.perform(patch(path)
                .header("Authorization", bearer(owner))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private JsonNode get(String path) throws Exception {
        return iam.read(iam.getScoped(owner, businessId, path).andExpect(status().isOk()));
    }

    private UUID create(String path, String json) throws Exception {
        return id(iam.read(postAs(path, json).andExpect(status().isCreated())));
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }
}
