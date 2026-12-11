package org.myorg.dispatchpay.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.imports.ImportWorker;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M09.S08 gate: replaying a statement produces one verified credit, and imported balances reconcile.
 * Also: a credit lowers a balance only once assigned, possible repeats wait for review, a credit and a
 * cleared cheque with the same reference settle one payment, and bank accounts are the owner's.
 */
class BankStatementIT extends IntegrationTest {

    private static final String OWNER_EMAIL = "owner@example.test";
    private static final String WORKER_EMAIL = "worker@example.test";
    private static final String OTHER_OWNER = "other-owner@example.test";

    private static final String HEADER = "txnDate,valueDate,description,reference,credit,debit,balance\n";
    /** Without a balance column: nothing to reconcile. */
    private static final String PLAIN = "txnDate,valueDate,description,reference,credit,debit\n";
    private static final String DATED = LocalDate.now().minusDays(7).toString();

    private final HttpClient http = HttpClient.newHttpClient();

    @Autowired
    private ImportWorker worker;

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID ram;
    private UUID hdfc;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn(OWNER_EMAIL);
        businessId = iam.createBusiness(owner, "Sharma Traders");
        ram = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isCreated())));
        hdfc = id(iam.read(postAs(owner, "/v1/bank-accounts",
                "{\"name\":\"HDFC current\",\"bankName\":\"HDFC Bank\",\"accountLast4\":\"4321\"}")
                .andExpect(status().isCreated())));
    }

    // --- import -----------------------------------------------------------------------------------

    @Test
    void replayingAStatementCreatesEachCreditOnce() throws Exception {
        String csv = HEADER
                + "2026-12-01,,UPI from Ram Stores,UTR-1001,15000,,115000\n"
                + "2026-12-02,2026-12-02,Bank charges,CHG-1,,500,114500\n"
                + "2026-12-03,,NEFT RAM STORES,UTR-1002,20000,,134500\n";
        UUID first = committed(hdfc, csv);
        JsonNode summary = get("/v1/statement-imports/" + first);
        assertThat(summary.at("/importJob/status").asString()).isEqualTo("COMMITTED");
        assertThat(summary.at("/result/credits").asLong()).isEqualTo(2);
        assertThat(summary.at("/result/debits").asLong()).isEqualTo(1);
        assertThat(summary.get("skippedRows").asLong()).isZero();

        JsonNode credits = get("/v1/bank-credits?importId=" + first).get("items");
        assertThat(values(credits, "status")).containsOnly("UNASSIGNED");
        assertThat(values(credits, "number")).containsExactlyInAnyOrder("BC-000001", "BC-000002");
        assertThat(credits.get(0).at("/bankAccount/accountLast4").asString()).isEqualTo("4321");

        // An overlapping statement: the known lines are skipped, the new one is added.
        UUID second = committed(hdfc, HEADER
                + "2026-12-03,,NEFT RAM STORES,utr-1002,20000,,134500\n"
                + "2026-12-04,,UPI from Shyam,UTR-1003,1000,,135500\n");
        summary = get("/v1/statement-imports/" + second);
        assertThat(summary.at("/result/credits").asLong()).isEqualTo(1);
        assertThat(summary.get("skippedRows").asLong()).isEqualTo(1);
        assertThat(count("bank_credit")).isEqualTo(3);
        assertThat(count("bank_statement_line")).isEqualTo(4);

        // Credits alone change no customer's balance.
        assertThat(count("payment")).isZero();
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(50000);
    }

    @Test
    void rowsAreValidatedAndBalancesMustReconcile() throws Exception {
        String csv = HEADER
                + "2026-12-01,,Opening deposit,R-1,1000,,1000\n"
                + "2026-12-02,,Wrong balance,R-2,500,,1400\n"
                + "2026-11-30,,Out of order,R-3,100,,1500\n"
                + "2026-12-03,,Both sides,R-4,100,100,1500\n"
                + "2026-12-03,,Same ref,R-1,100,,1600\n"
                + "2026-12-03,,No balance,R-5,100,,\n"
                + "2026-12-03,,,R-6,100,,1800\n";
        UUID id = validated(hdfc, csv);
        JsonNode job = iam.read(iam.getScoped(owner, businessId, "/v1/imports/" + id + "?errorsOnly=true")
                .andExpect(status().isOk()));
        assertThat(job.get("status").asString()).isEqualTo("INVALID");
        List<String> codes = new ArrayList<>();
        job.at("/rows/items").forEach(row -> row.get("errors").forEach(error -> codes.add(
                row.get("rowNumber").asInt() + ":" + error.get("code").asString())));
        assertThat(codes).contains("3:BALANCE_MISMATCH", "4:OUT_OF_ORDER", "5:INVALID_FORMAT",
                "6:DUPLICATE_IN_FILE", "7:REQUIRED", "8:REQUIRED");
        assertThat(codes).noneMatch(code -> code.startsWith("2:"));

        // Without a balance column nothing is reconciled, and a debit-only file is fine.
        UUID plain = committed(hdfc, "txnDate,description,credit,debit\n2026-12-01,Cash deposit,700,\n"
                + "2026-12-01,ATM,,200\n");
        assertThat(get("/v1/statement-imports/" + plain).at("/result/credits").asLong()).isEqualTo(1);
    }

    @Test
    void possibleRepeatsWaitForReview() throws Exception {
        UUID icici = id(iam.read(postAs(owner, "/v1/bank-accounts",
                "{\"name\":\"ICICI savings\",\"bankName\":\"ICICI Bank\",\"accountLast4\":\"9876\"}")));
        committed(hdfc, PLAIN + "2026-12-01,,Cash deposit counter,,3000,\n"
                + "2026-12-01,,UPI XYZ,UTR-77,4000,\n");
        // Same line without a reference again, and UTR-77 on another account.
        committed(hdfc, PLAIN + "2026-12-01,,cash  DEPOSIT counter,,3000,\n");
        committed(icici, PLAIN + "2026-12-01,,UPI XYZ,UTR-77,4000,\n");

        List<JsonNode> review = items(get("/v1/bank-credits?status=NEEDS_REVIEW").get("items"));
        assertThat(review).hasSize(2);
        assertThat(review).allMatch(credit -> credit.get("reviewReason").asString().contains("BC-00000"));
        JsonNode repeat = review.stream().filter(credit -> credit.get("reference").isNull()).findFirst().orElseThrow();
        JsonNode elsewhere = review.stream().filter(credit -> !credit.get("reference").isNull()).findFirst()
                .orElseThrow();

        assign(owner, id(repeat), "{\"customerId\":\"" + ram + "\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CREDIT_STATE"));
        postAs(owner, "/v1/bank-credits/" + id(repeat) + "/mark-duplicate", "{\"duplicateOfId\":\"" + id(repeat)
                + "\"}").andExpect(status().isUnprocessableContent());
        postAs(owner, "/v1/bank-credits/" + id(repeat) + "/mark-duplicate", "{\"note\":\"same deposit\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DUPLICATE"));
        postAs(owner, "/v1/bank-credits/" + id(elsewhere) + "/confirm", "{\"note\":\"two real payments\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNASSIGNED"));
        postAs(owner, "/v1/bank-credits/" + id(elsewhere) + "/confirm", "{}").andExpect(status().isConflict());
    }

    // --- assignment -------------------------------------------------------------------------------

    @Test
    void anAssignedCreditLowersTheBalanceUntilUnassigned() throws Exception {
        UUID invoice = id(iam.read(iam.getScoped(owner, businessId, "/v1/invoices?customerId=" + ram))
                .at("/items/0"));
        committed(hdfc, PLAIN + "2026-12-01,,UPI from Ram,UTR-9,12000,\n");
        UUID credit = id(get("/v1/bank-credits").at("/items/0"));
        UUID claim = id(iam.read(postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"UPI\",\"amount\":12000,\"reference\":\"UTR-9\"}").andExpect(status().isCreated())));
        UUID cashClaim = id(iam.read(postAs(owner, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"CASH\",\"amount\":12000}")));
        assign(owner, credit, "{\"customerId\":\"" + ram + "\",\"claimId\":\"" + cashClaim + "\"}")
                .andExpect(status().isUnprocessableContent());

        JsonNode assigned = iam.read(assign(owner, credit, "{\"customerId\":\"" + ram + "\",\"claimId\":\"" + claim
                + "\"}").andExpect(status().isOk()));
        assertThat(assigned.get("status").asString()).isEqualTo("ASSIGNED");
        assertThat(assigned.at("/customer/name").asString()).isEqualTo("Ram Stores");
        assertThat(assigned.at("/payments/0/number").asString()).isEqualTo("BC-000001");
        assertThat(assigned.at("/payments/0/kind").asString()).isEqualTo("BANK_CREDIT");
        assertThat(get("/v1/payment-claims/" + claim).get("status").asString()).isEqualTo("RECEIVED");
        JsonNode statement = get("/v1/customers/" + ram + "/statement");
        assertThat(statement.get("closingBalance").asLong()).isEqualTo(38000);
        assertThat(types(statement)).contains("BANK_CREDIT_RECEIPT");
        // Allocation to invoices is M10's: the opening balance stays open.
        assertThat(get("/v1/invoices/" + invoice).get("outstandingAmount").asLong()).isEqualTo(50000);
        assign(owner, credit, "{\"customerId\":\"" + ram + "\"}").andExpect(status().isConflict());

        postAs(owner, "/v1/bank-credits/" + credit + "/unassign", "{}").andExpect(status().isUnprocessableContent());
        JsonNode unassigned = iam.read(postAs(owner, "/v1/bank-credits/" + credit + "/unassign",
                "{\"reason\":\"wrong customer\"}").andExpect(status().isOk()));
        assertThat(unassigned.get("status").asString()).isEqualTo("UNASSIGNED");
        assertThat(unassigned.at("/payments/0/status").asString()).isEqualTo("REVERSED");
        assertThat(get("/v1/payment-claims/" + claim).get("status").asString()).isEqualTo("SUBMITTED");
        statement = get("/v1/customers/" + ram + "/statement");
        assertThat(statement.get("closingBalance").asLong()).isEqualTo(50000);
        assertThat(types(statement)).contains("BANK_CREDIT_RECEIPT_REVERSAL");

        // Assigned again as its own payment, allocating part of it at once (M10).
        assign(owner, credit, "{\"customerId\":\"" + ram + "\",\"allocations\":[{\"invoiceId\":\"" + invoice
                + "\",\"amount\":50001}]}").andExpect(status().isUnprocessableContent());
        assign(owner, credit, "{\"customerId\":\"" + ram + "\",\"allocations\":[{\"invoiceId\":\"" + invoice
                + "\",\"amount\":2000}]}").andExpect(status().isOk())
                .andExpect(jsonPath("$.payments[1].number").value("BC-000001/2"))
                .andExpect(jsonPath("$.payments[1].allocatedAmount").value(2000));
        assertThat(get("/v1/invoices/" + invoice).get("outstandingAmount").asLong()).isEqualTo(48000);
    }

    // --- cheques ----------------------------------------------------------------------------------

    @Test
    void aCreditAndAClearedChequeWithOneReferenceSettleOnePayment() throws Exception {
        // Cleared first, imported later: the credit is linked to the cheque's payment.
        UUID first = cheque("100001", 5000);
        postAs(owner, "/v1/cheque-receipts/" + first + "/clear", "{\"bankReference\":\"CLG-1\"}")
                .andExpect(status().isOk());
        committed(hdfc, PLAIN + "2026-12-02,,Clearing chq 100001,clg-1,5000,\n"
                + "2026-12-02,,Clearing chq 100002,CLG-2,7000,\n");
        JsonNode linked = items(get("/v1/bank-credits?status=LINKED").get("items")).getFirst();
        assertThat(linked.get("reference").asString()).isEqualTo("clg-1");
        assertThat(linked.at("/payments/0/kind").asString()).isEqualTo("CHEQUE");
        assign(owner, id(linked), "{\"customerId\":\"" + ram + "\"}").andExpect(status().isConflict());

        // Imported first, cleared later: clearing links the unassigned credit.
        UUID second = cheque("100002", 7000);
        UUID pending = id(items(get("/v1/bank-credits?status=UNASSIGNED").get("items")).getFirst());
        postAs(owner, "/v1/cheque-receipts/" + second + "/clear", "{\"bankReference\":\"CLG-2\"}")
                .andExpect(status().isOk());
        assertThat(get("/v1/bank-credits/" + pending).get("status").asString()).isEqualTo("LINKED");
        // Balance counts each cheque once: 50,000 - 5,000 - 7,000.
        assertThat(get("/v1/customers/" + ram + "/statement").get("closingBalance").asLong()).isEqualTo(38000);

        // A credit assigned to a customer cannot also clear a cheque.
        committed(hdfc, PLAIN + "2026-12-03,,UPI,UTR-55,900,\n");
        UUID upi = id(items(get("/v1/bank-credits?status=UNASSIGNED").get("items")).getFirst());
        assign(owner, upi, "{\"customerId\":\"" + ram + "\"}").andExpect(status().isOk());
        UUID third = cheque("100003", 900);
        postAs(owner, "/v1/cheque-receipts/" + third + "/clear", "{\"bankReference\":\"UTR-55\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_BANK_REFERENCE"));
    }

    // --- access -----------------------------------------------------------------------------------

    @Test
    void bankAccountsAreTheOwnersAndEachStepNeedsItsPermission() throws Exception {
        postAs(owner, "/v1/bank-accounts",
                "{\"name\":\"hdfc CURRENT\",\"bankName\":\"HDFC\",\"accountLast4\":\"1111\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_BANK_ACCOUNT"));
        postAs(owner, "/v1/bank-accounts", "{\"name\":\"X\",\"bankName\":\"HDFC\",\"accountLast4\":\"123456\"}")
                .andExpect(status().isUnprocessableContent());

        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        postAs(worker, "/v1/bank-accounts", "{\"name\":\"W\",\"bankName\":\"SBI\",\"accountLast4\":\"2222\"}")
                .andExpect(status().isForbidden());
        iam.getScoped(worker, businessId, "/v1/bank-accounts").andExpect(status().isForbidden());
        startImport(worker, hdfc, 10).andExpect(status().isForbidden());

        grant(workerId, "[\"IMPORT_MANAGE\",\"STATEMENT_IMPORT\"]", 0);
        assertThat(iam.read(iam.getScoped(worker, businessId, "/v1/bank-accounts"))).hasSize(1);
        startImport(worker, hdfc, 10).andExpect(status().isCreated());
        startImport(worker, UUID.randomUUID(), 10).andExpect(status().isUnprocessableContent());
        iam.getScoped(worker, businessId, "/v1/bank-credits").andExpect(status().isForbidden());
        // Statement imports start only through /v1/statement-imports.
        postAs(owner, "/v1/imports", "{\"type\":\"BANK_STATEMENT\",\"fileName\":\"s.csv\",\"sizeBytes\":10}")
                .andExpect(status().isUnprocessableContent());

        // An archived account takes no new imports.
        postAs(owner, "/v1/bank-accounts/" + hdfc + "/archive", "").andExpect(status().isOk())
                .andExpect(jsonPath("$.archived").value(true));
        startImport(owner, hdfc, 10).andExpect(status().isUnprocessableContent());
        assertThat(iam.read(iam.getScoped(owner, businessId, "/v1/bank-accounts"))).isEmpty();

        JsonNode other = iam.signIn(OTHER_OWNER);
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        iam.getScoped(other, otherBusiness, "/v1/bank-accounts/" + hdfc).andExpect(status().isNotFound());
        mockMvc.perform(post("/v1/statement-imports")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bankAccountId\":\"" + hdfc + "\",\"fileName\":\"s.csv\",\"sizeBytes\":10}"))
                .andExpect(status().isUnprocessableContent());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private UUID cheque(String number, long amount) throws Exception {
        return id(iam.read(postAs(owner, "/v1/cheque-receipts", "{\"customerId\":\"" + ram + "\",\"amount\":" + amount
                + ",\"chequeNumber\":\"" + number + "\",\"chequeDate\":\"" + DATED + "\",\"bankName\":\"SBI\"}")
                .andExpect(status().isCreated())));
    }

    private ResultActions startImport(JsonNode caller, UUID account, long size) throws Exception {
        return postAs(caller, "/v1/statement-imports", "{\"bankAccountId\":\"" + account
                + "\",\"fileName\":\"statement.csv\",\"sizeBytes\":" + size + "}");
    }

    /** Starts a statement import, uploads the CSV, validates it and runs the worker. */
    private UUID validated(UUID account, String csv) throws Exception {
        byte[] content = csv.getBytes(StandardCharsets.UTF_8);
        JsonNode created = iam.read(startImport(owner, account, content.length).andExpect(status().isCreated()));
        assertThat(created.get("type").asString()).isEqualTo("BANK_STATEMENT");
        assertThat(upload(created.get("upload"), content)).isEqualTo(200);
        UUID id = id(created);
        postAs(owner, "/v1/imports/" + id + "/validate", "").andExpect(status().isAccepted());
        worker.processPending();
        return id;
    }

    /** As {@link #validated}, then commits and runs the worker. */
    private UUID committed(UUID account, String csv) throws Exception {
        UUID id = validated(account, csv);
        postAs(owner, "/v1/imports/" + id + "/commit", "").andExpect(status().isAccepted());
        worker.processPending();
        assertThat(get("/v1/imports/" + id).get("status").asString()).isEqualTo("COMMITTED");
        return id;
    }

    private int upload(JsonNode upload, byte[] content) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(upload.get("url").asString()))
                .method(upload.get("method").asString(), HttpRequest.BodyPublishers.ofByteArray(content));
        upload.get("headers").properties().forEach(entry -> {
            if (!entry.getKey().equalsIgnoreCase("Content-Length")) {
                request.header(entry.getKey(), entry.getValue().asString());
            }
        });
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode();
    }

    private ResultActions assign(JsonNode caller, UUID credit, String body) throws Exception {
        return postAs(caller, "/v1/bank-credits/" + credit + "/assign", body);
    }

    private ResultActions postAs(JsonNode caller, String path, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.isEmpty() ? "{}" : body));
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

    private static List<String> types(JsonNode statement) {
        return values(statement.get("entries"), "type");
    }

    private static List<JsonNode> items(JsonNode array) {
        List<JsonNode> items = new ArrayList<>();
        array.forEach(items::add);
        return items;
    }

    private static List<String> values(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.get(field).asString()));
        return values;
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }
}
