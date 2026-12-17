package org.myorg.dispatchpay.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.platform.storage.ObjectStorage;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M13.S01 gate: report totals agree with the ledgers (statements) and allocations.
 * M13.S02 gate: a worker who may not export cannot get a file through the background job.
 */
class ReportIT extends IntegrationTest {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Kolkata"));

    @Autowired
    private ExportService exportService;

    @Autowired
    private ObjectStorage storage;

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID ram;
    private UUID shyam;
    private UUID soap;
    private UUID invoiceA;
    private UUID invoiceB;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn("owner@example.test");
        businessId = iam.createBusiness(owner, "Sharma Traders");
        ram = create("/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\"}");
        shyam = create("/v1/customers", "{\"username\":\"shyam\",\"name\":\"Shyam & Sons\"}");
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
        // Ram: 10000 due 95 days ago, 5000 due 35 days ago; Shyam: 3000 due in 10 days.
        invoiceA = invoice(ram, 10, TODAY.minusDays(100), TODAY.minusDays(95));
        invoiceB = invoice(ram, 5, TODAY.minusDays(40), TODAY.minusDays(35));
        invoice(shyam, 3, TODAY.minusDays(5), TODAY.plusDays(10));
        // Ram paid 12000 twenty days ago: 10000 applied to A, 2000 left unapplied.
        postAs(owner, "/v1/cash-receipts", "{\"customerId\":\"" + ram + "\",\"amount\":12000,\"receivedOn\":\""
                + TODAY.minusDays(20) + "\",\"allocations\":[{\"invoiceId\":\"" + invoiceA + "\",\"amount\":10000}]}")
                .andExpect(status().isCreated());
        postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + shyam + "\",\"method\":\"cash\",\"amount\":1500,"
                + "\"paidOn\":\"" + TODAY.minusDays(2) + "\"}").andExpect(status().isCreated());
    }

    @Test
    void reportTotalsAgreeWithStatementsAndAllocations() throws Exception {
        JsonNode summary = get("/v1/reports/summary");
        assertThat(summary.get("asOf").asString()).isEqualTo(TODAY.toString());
        assertThat(summary.get("totalOutstanding").asLong()).isEqualTo(8000);
        assertThat(summary.get("overdueAmount").asLong()).isEqualTo(5000);
        assertThat(summary.get("openInvoices").asInt()).isEqualTo(2);
        assertThat(summary.get("overdueInvoices").asInt()).isEqualTo(1);
        assertThat(summary.get("customersOwing").asInt()).isEqualTo(2);

        JsonNode aging = get("/v1/reports/aging");
        assertThat(aging.at("/total/days31To60").asLong()).isEqualTo(5000);
        assertThat(aging.at("/total/notDue").asLong()).isEqualTo(3000);
        assertThat(aging.at("/total/total").asLong()).isEqualTo(8000);
        assertThat(aging.at("/customers/0/customerName").asString()).isEqualTo("Ram Stores");

        JsonNode unmatched = get("/v1/reports/unmatched");
        assertThat(unmatched.get("unappliedTotal").asLong()).isEqualTo(2000);
        assertThat(unmatched.at("/unappliedPayments/0/amount").asLong()).isEqualTo(12000);
        assertThat(unmatched.get("openClaimsTotal").asLong()).isEqualTo(1500);
        assertThat(unmatched.get("unassignedBankCredits")).isEmpty();

        // Outstanding less unapplied money is exactly what the customer statements say is owed.
        long statements = closing(ram) + closing(shyam);
        assertThat(summary.get("totalOutstanding").asLong() - unmatched.get("unappliedTotal").asLong())
                .isEqualTo(statements).isEqualTo(6000);

        // As of 30 days ago: before the receipt and before Shyam's invoice.
        JsonNode past = get("/v1/reports/aging?asOf=" + TODAY.minusDays(30));
        assertThat(past.at("/total/days61To90").asLong()).isEqualTo(10000);
        assertThat(past.at("/total/days1To30").asLong()).isEqualTo(5000);
        assertThat(past.at("/total/total").asLong()).isEqualTo(15000);
        assertThat(get("/v1/reports/unmatched?asOf=" + TODAY.minusDays(30)).get("unappliedTotal").asLong()).isZero();

        iam.getScoped(owner, businessId, "/v1/reports/summary?asOf=yesterday").andExpect(status().isUnprocessableContent());
    }

    @Test
    void anExportIsBuiltAsItsRequesterAndHandedOutPrivately() throws Exception {
        JsonNode queued = iam.read(postAs(owner, "/v1/exports", "{\"report\":\"aging\"}").andExpect(status().isAccepted()));
        assertThat(queued.get("status").asString()).isEqualTo("QUEUED");
        assertThat(exportService.processPending()).isEqualTo(1);

        JsonNode ready = get("/v1/exports/" + queued.get("id").asString());
        assertThat(ready.get("status").asString()).isEqualTo("READY");
        assertThat(ready.get("downloadUrl").asString()).isNotBlank();
        assertThat(ready.get("rowCount").asInt()).isEqualTo(3);
        String key = jdbc.sql("SELECT object_key FROM export_job").query(String.class).single();
        String csv = new String(storage.read(key, 100_000), StandardCharsets.UTF_8);
        assertThat(csv).contains("customer,not_due_inr").contains("Ram Stores,0.00,0.00,50.00,0.00,0.00,50.00,1")
                .contains("TOTAL,30.00,0.00,50.00,0.00,0.00,80.00,2");
    }

    @Test
    void aWorkerWhoMayNoLongerExportGetsNoFile() throws Exception {
        JsonNode worker = iam.signIn("worker@example.test");
        UUID workerId = iam.addWorker(owner, businessId, worker, "worker@example.test");
        postAs(worker, "/v1/exports", "{\"report\":\"SUMMARY\"}").andExpect(status().isForbidden());
        iam.getScoped(worker, businessId, "/v1/reports/summary").andExpect(status().isForbidden());

        grant(workerId, "[\"REPORT_READ\",\"EXPORT_CREATE\"]", 0);
        JsonNode queued = iam.read(postAs(worker, "/v1/exports", "{\"report\":\"UNMATCHED\"}")
                .andExpect(status().isAccepted()));
        // The owner revokes report access before the job runs: the job must not build the file.
        grant(workerId, "[\"EXPORT_CREATE\"]", 1);
        exportService.processPending();
        JsonNode failed = iam.read(iam.getScoped(worker, businessId, "/v1/exports/" + queued.get("id").asString())
                .andExpect(status().isOk()));
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("errorCode").asString()).isEqualTo("ACCESS_DENIED");
        assertThat(failed.get("downloadUrl").isNull()).isTrue();

        // Someone else's export is not found; the owner may see it.
        JsonNode other = iam.signIn("other@example.test");
        iam.addWorker(owner, businessId, other, "other@example.test");
        iam.getScoped(other, businessId, "/v1/exports/" + queued.get("id").asString()).andExpect(status().isNotFound());
        get("/v1/exports/" + queued.get("id").asString());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private UUID invoice(UUID customer, int quantity, LocalDate invoiceDate, LocalDate dueDate) throws Exception {
        return create("/v1/invoices", "{\"customerId\":\"" + customer + "\",\"invoiceDate\":\"" + invoiceDate
                + "\",\"dueDate\":\"" + dueDate + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":"
                + quantity + "}]}");
    }

    private long closing(UUID customer) throws Exception {
        return get("/v1/customers/" + customer + "/statement").get("closingBalance").asLong();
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
        return UUID.fromString(iam.read(postAs(owner, path, json).andExpect(status().isCreated())).get("id").asString());
    }
}
