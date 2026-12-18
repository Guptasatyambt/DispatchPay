package org.myorg.dispatchpay.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/** Dashboards agree with the reports and the records behind them, and show only what the caller may read. */
class DashboardIT extends IntegrationTest {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Kolkata"));

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID main;
    private UUID shop;
    private UUID ram;
    private UUID shyam;
    private UUID soap;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn("owner@example.test");
        businessId = iam.createBusiness(owner, "Sharma Traders");
        main = create("/v1/godowns", "{\"name\":\"Main Godown\"}");
        shop = create("/v1/godowns", "{\"name\":\"Shop\"}");
        ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\"}");
        shyam = create("/v1/customers", "{\"username\":\"shyam\",\"name\":\"Shyam & Sons\"}");
        // Soap: ₹10.00 a piece, 12 a box, 48 pieces in the main godown; oil is never stocked.
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
        create("/v1/products", "{\"sku\":\"OIL-01\",\"name\":\"Mustard Oil\",\"baseUnit\":\"PCS\",\"price\":5000}");
        mockMvc.perform(put("/v1/products/" + soap + "/unit-conversions")
                        .header("Authorization", bearer(owner))
                        .header("X-Business-Id", businessId.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"conversions\":[{\"unit\":\"BOX\",\"factor\":12}],\"version\":0}"))
                .andExpect(status().isOk());
        postAs(owner, "/v1/stock/inwards", "{\"godownId\":\"" + main + "\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":48}]}").andExpect(status().isCreated());

        // A confirmed order of 2 boxes (₹240.00), dispatched in full, one box of it returned.
        UUID order = orderDraft("2");
        postAs(owner, "/v1/orders/" + order + "/confirm", "{\"version\":0}").andExpect(status().isOk());
        UUID dispatch = id(iam.read(postAs(owner, "/v1/orders/" + order + "/dispatch-drafts", "{}")
                .andExpect(status().isCreated())));
        String dispatchLine = iam.read(postAs(owner, "/v1/dispatches/" + dispatch + "/confirm", "{\"version\":0}")
                .andExpect(status().isOk())).at("/lines/0/id").asString();
        postAs(owner, "/v1/returns", "{\"dispatchId\":\"" + dispatch + "\",\"creditNoteDecision\":\"required\","
                + "\"lines\":[{\"dispatchLineId\":\"" + dispatchLine + "\",\"quantity\":1}]}")
                .andExpect(status().isCreated());
        // Waiting: a draft order and a draft dispatch.
        orderDraft("1");
        postAs(owner, "/v1/dispatches", "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main
                + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":1}]}").andExpect(status().isCreated());
        // Ram owes ₹50.00 due 10 days ago; Shyam paid ₹20.00 today (unapplied) and ₹7.00 ten days ago.
        create("/v1/invoices", "{\"customerId\":\"" + ram + "\",\"invoiceDate\":\"" + TODAY.minusDays(20)
                + "\",\"dueDate\":\"" + TODAY.minusDays(10) + "\",\"lines\":[{\"productId\":\"" + soap
                + "\",\"quantity\":5}]}");
        receipt(shyam, 2000, TODAY);
        receipt(shyam, 700, TODAY.minusDays(10));
    }

    @Test
    void theOwnerSeesEveryFigureAndTheyAgreeWithTheReports() throws Exception {
        JsonNode summary = get("/v1/reports/summary");

        JsonNode home = get("/v1/dashboard/home?days=7");
        assertThat(home.get("asOf").asString()).isEqualTo(TODAY.toString());
        assertThat(home.get("from").asString()).isEqualTo(TODAY.minusDays(6).toString());
        assertThat(home.at("/queues/ordersToConfirm").asInt()).isEqualTo(1);
        assertThat(home.at("/queues/invoicesDue").asInt()).isEqualTo(summary.get("openInvoices").asInt());
        assertThat(home.at("/queues/overdueInvoices").asInt()).isEqualTo(1);
        assertThat(home.at("/queues/pricePending").asInt()).isZero();
        assertThat(home.at("/queues/dispatchesPending").asInt()).isEqualTo(1);
        assertThat(home.at("/queues/returnsToInspect").asInt()).isEqualTo(1);
        assertThat(home.at("/inventory/godowns").asInt()).isEqualTo(2);
        assertThat(home.at("/inventory/inStock").asInt()).isEqualTo(1);
        assertThat(home.at("/inventory/outOfStock").asInt()).isEqualTo(1);
        assertThat(money(home.at("/customerPayments/totalOutstanding")))
                .isEqualByComparingTo(rupees(summary.get("totalOutstanding").asLong()));
        assertThat(money(home.at("/customerPayments/notDue"))).isEqualByComparingTo(
                rupees(summary.get("totalOutstanding").asLong() - summary.get("overdueAmount").asLong()));
        assertThat(home.at("/customerPayments/receivedInPeriod").asString()).isEqualTo("20.00");

        JsonNode sales = get("/v1/dashboard/sales?days=7");
        assertThat(sales.at("/orders/current").asInt()).isEqualTo(1);
        assertThat(sales.at("/orders/value").asString()).isEqualTo("240.00");
        assertThat(sales.at("/orders/previous").asInt()).isZero();
        assertThat(sales.at("/orders/previousValue").asString()).isEqualTo("0.00");
        assertThat(sales.at("/dispatched/current").asInt()).isEqualTo(1);
        assertThat(sales.at("/returns/current").asInt()).isEqualTo(1);
        assertThat(sales.at("/returns/previous").asInt()).isZero();

        JsonNode payments = get("/v1/dashboard/payments?days=7");
        assertThat(payments.at("/received/current").asString()).isEqualTo("20.00");
        assertThat(payments.at("/received/previous").asString()).isEqualTo("7.00");
        assertThat(payments.at("/received/daily")).hasSize(7);
        assertThat(payments.at("/received/daily/0/date").asString()).isEqualTo(TODAY.minusDays(6).toString());
        assertThat(payments.at("/received/daily/0/amount").asString()).isEqualTo("0.00");
        assertThat(payments.at("/received/daily/6/amount").asString()).isEqualTo("20.00");
        assertThat(money(payments.at("/outstanding/total")))
                .isEqualByComparingTo(rupees(summary.get("totalOutstanding").asLong()));
        assertThat(payments.at("/outstanding/overdue").asString()).isEqualTo("50.00");
        assertThat(payments.at("/outstanding/overdueInvoices").asInt()).isEqualTo(1);
        assertThat(payments.get("unappliedTotal").asString()).isEqualTo("27.00");
        assertThat(payments.at("/mostOverdue/customerId").asString()).isEqualTo(ram.toString());
        assertThat(payments.at("/mostOverdue/customerName").asString()).isEqualTo("Ram Stores");
        assertThat(payments.at("/mostOverdue/amount").asString()).isEqualTo("50.00");

        // Default window is 30 days; out-of-range or non-numeric days are rejected.
        assertThat(get("/v1/dashboard/payments").at("/received/daily")).hasSize(30);
        iam.getScoped(owner, businessId, "/v1/dashboard/home?days=0").andExpect(status().isUnprocessableContent());
        iam.getScoped(owner, businessId, "/v1/dashboard/sales?days=366").andExpect(status().isUnprocessableContent());
        iam.getScoped(owner, businessId, "/v1/dashboard/payments?days=week")
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void aWorkerSeesOnlyWhatTheyMayReadInTheirGodowns() throws Exception {
        JsonNode worker = iam.signIn("worker@example.test");
        UUID workerId = iam.addWorker(owner, businessId, worker, "worker@example.test");
        workerPut(workerId, "/permissions", "{\"permissions\":[\"DISPATCH_READ\",\"STOCK_READ\"],\"version\":0}");
        workerPut(workerId, "/godowns", "{\"godownIds\":[\"" + shop + "\"],\"version\":1}");

        JsonNode home = iam.read(iam.getScoped(worker, businessId, "/v1/dashboard/home").andExpect(status().isOk()));
        assertThat(home.at("/queues/ordersToConfirm").isNull()).isTrue();
        assertThat(home.at("/queues/invoicesDue").isNull()).isTrue();
        assertThat(home.at("/queues/dispatchesPending").asInt()).isZero();
        assertThat(home.at("/queues/returnsToInspect").asInt()).isZero();
        assertThat(home.at("/inventory/godowns").asInt()).isEqualTo(1);
        assertThat(home.at("/inventory/inStock").asInt()).isZero();
        assertThat(home.at("/inventory/outOfStock").asInt()).isEqualTo(2);
        assertThat(home.at("/customerPayments/totalOutstanding").isNull()).isTrue();
        assertThat(home.at("/customerPayments/receivedInPeriod").isNull()).isTrue();

        JsonNode sales = iam.read(iam.getScoped(worker, businessId, "/v1/dashboard/sales").andExpect(status().isOk()));
        assertThat(sales.get("orders").isNull()).isTrue();
        assertThat(sales.at("/dispatched/current").asInt()).isZero();

        JsonNode payments = iam.read(iam.getScoped(worker, businessId, "/v1/dashboard/payments")
                .andExpect(status().isOk()));
        assertThat(payments.get("received").isNull()).isTrue();
        assertThat(payments.get("outstanding").isNull()).isTrue();
        assertThat(payments.get("unappliedTotal").isNull()).isTrue();
        assertThat(payments.get("mostOverdue").isNull()).isTrue();
    }

    // --- helpers ----------------------------------------------------------------------------------

    private UUID orderDraft(String boxes) throws Exception {
        return create("/v1/orders", "{\"customerId\":\"" + ram + "\",\"godownId\":\"" + main
                + "\",\"requestedDate\":\"" + TODAY + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":"
                + boxes + ",\"unit\":\"box\"}]}");
    }

    private void receipt(UUID customer, long amount, LocalDate receivedOn) throws Exception {
        postAs(owner, "/v1/cash-receipts", "{\"customerId\":\"" + customer + "\",\"amount\":" + amount
                + ",\"receivedOn\":\"" + receivedOn + "\"}").andExpect(status().isCreated());
    }

    private static BigDecimal money(JsonNode node) {
        return new BigDecimal(node.asString());
    }

    private static BigDecimal rupees(long paise) {
        return BigDecimal.valueOf(paise, 2);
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

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }
}
