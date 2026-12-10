package org.myorg.dispatchpay.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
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
 * M09.S02 gate: cross-tenant and unsafe uploads are rejected. Also: proofs attach only to a submitted
 * claim of the caller (or by the owner), at most five; abandoned uploads are purged; a proof changes
 * nothing owed.
 */
class PaymentProofIT extends IntegrationTest {

    private static final String OWNER_EMAIL = "owner@example.test";
    private static final String WORKER_EMAIL = "worker@example.test";
    private static final String READER_EMAIL = "reader@example.test";
    private static final String OTHER_OWNER = "other-owner@example.test";

    private static final byte[] PNG = concat(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A},
            "a payment screenshot".getBytes(StandardCharsets.US_ASCII));
    private static final byte[] PDF = "%PDF-1.7\n1 0 obj << /Type /Catalog >> endobj\n%%EOF"
            .getBytes(StandardCharsets.US_ASCII);

    @Autowired
    private ObjectStorage storage;

    @Autowired
    private ProofCleanupJob cleanupJob;

    private final HttpClient http = HttpClient.newHttpClient();

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID ram;
    private UUID claim;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn(OWNER_EMAIL);
        businessId = iam.createBusiness(owner, "Sharma Traders");
        ram = id(iam.read(postAs(owner, "/v1/customers", "{\"username\":\"ram-stores\",\"name\":\"Ram Stores\","
                + "\"openingBalance\":{\"amount\":50000,\"asOfDate\":\"2026-10-31\"}}").andExpect(status().isCreated())));
        claim = claim(owner, "UTR-1");
    }

    @Test
    void anUploadedScreenshotBecomesAvailableEvidence() throws Exception {
        JsonNode created = iam.read(createProof(owner, claim, "phonepe.PNG", "image/png", PNG.length)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("AWAITING_UPLOAD"))
                .andExpect(jsonPath("$.upload.method").value("PUT"))
                .andExpect(jsonPath("$.upload.headers.content-type").value("image/png")));
        UUID proof = id(created);
        // Before the upload there is nothing to check.
        complete(owner, proof).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("FILE_NOT_UPLOADED"));
        assertThat(upload(created.get("upload"), PNG)).isEqualTo(200);

        String key = newKey();
        JsonNode completed = iam.read(complete(owner, proof, key).andExpect(status().isOk()));
        assertThat(completed.get("status").asString()).isEqualTo("AVAILABLE");
        assertThat(completed.get("sha256").asString()).isEqualTo(sha256(PNG));
        assertThat(completed.get("sizeBytes").asLong()).isEqualTo(PNG.length);
        assertThat(completed.get("upload").isNull()).isTrue();
        complete(owner, proof, key).andExpect(status().isOk()).andExpect(header().string("Idempotency-Replayed", "true"));
        complete(owner, proof).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("AVAILABLE"));

        JsonNode view = get("/v1/payment-claims/" + claim);
        assertThat(view.at("/proofs/0/id").asString()).isEqualTo(proof.toString());
        assertThat(view.at("/proofs/0/fileName").asString()).isEqualTo("phonepe.PNG");

        JsonNode link = get("/v1/payment-proofs/" + proof + "/download");
        HttpResponse<byte[]> download = http.send(HttpRequest.newBuilder(URI.create(link.get("url").asString()))
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(download.statusCode()).isEqualTo(200);
        assertThat(download.body()).isEqualTo(PNG);

        // Evidence only: nothing owed moved.
        UUID opening = UUID.fromString(get("/v1/invoices?customerId=" + ram).at("/items/0/id").asString());
        assertThat(get("/v1/invoices/" + opening).get("outstandingAmount").asLong()).isEqualTo(50000);
    }

    @Test
    void unsafeUploadsAreRejected() throws Exception {
        // Refused before any upload.
        createProof(owner, claim, "page.html", "text/html", 10).andExpect(status().isUnprocessableContent());
        createProof(owner, claim, "shot.pdf", "image/png", 10).andExpect(status().isUnprocessableContent());
        createProof(owner, claim, "../shot.png", "image/png", 10).andExpect(status().isUnprocessableContent());
        createProof(owner, claim, "shot.png", "image/png", 0).andExpect(status().isUnprocessableContent());
        createProof(owner, claim, "shot.png", "image/png", 5L * 1024 * 1024 + 1)
                .andExpect(status().isUnprocessableContent());
        assertThat(count("payment_proof")).isZero();

        // A script named as an image.
        byte[] script = "<script>alert(1)</script>".getBytes(StandardCharsets.US_ASCII);
        UUID fake = uploaded(owner, claim, "shot.png", "image/png", script);
        JsonNode rejected = iam.read(complete(owner, fake).andExpect(status().isOk()));
        assertThat(rejected.get("status").asString()).isEqualTo("REJECTED");
        assertThat(rejected.get("rejectionReason").asString()).contains("not PNG");
        assertThat(storage.stat(objectKey(fake))).isEmpty();
        mockMvc.perform(iamGet(owner, "/v1/payment-proofs/" + fake + "/download")).andExpect(status().isConflict());

        // A PDF that runs script.
        byte[] activePdf = "%PDF-1.4\n<< /OpenAction << /S /JavaScript /JS (app.alert(1)) >> >>"
                .getBytes(StandardCharsets.US_ASCII);
        UUID pdf = uploaded(owner, claim, "statement.pdf", "application/pdf", activePdf);
        complete(owner, pdf).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED"));

        // A different file than declared, put in place behind the URL's back.
        JsonNode created = iam.read(createProof(owner, claim, "bank.pdf", "application/pdf", PDF.length));
        UUID swapped = id(created);
        storage.write(objectKey(swapped), concat(PDF, PDF), "application/pdf");
        complete(owner, swapped).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value(org.hamcrest.Matchers.containsString("declared")));

        // A clean PDF passes.
        UUID good = uploaded(owner, claim, "bank.pdf", "application/pdf", PDF);
        complete(owner, good).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("AVAILABLE"));
    }

    @Test
    void aClaimHoldsAtMostFiveProofsAndOnlyWhileSubmitted() throws Exception {
        for (int i = 0; i < 5; i++) {
            createProof(owner, claim, "shot" + i + ".png", "image/png", PNG.length).andExpect(status().isCreated());
        }
        createProof(owner, claim, "shot5.png", "image/png", PNG.length)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PROOF_LIMIT_REACHED"));

        UUID other = claim(owner, "UTR-2");
        postAs(owner, "/v1/payment-claims/" + other + "/withdraw", "{}").andExpect(status().isOk());
        createProof(owner, other, "shot.png", "image/png", PNG.length)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_CLAIM_STATE"));
    }

    @Test
    void onlyTheSubmitterOrOwnerAttachesAndReadersDownload() throws Exception {
        JsonNode worker = iam.signIn(WORKER_EMAIL);
        UUID workerId = iam.addWorker(owner, businessId, worker, WORKER_EMAIL);
        grant(workerId, "[\"PAYMENT_CLAIM_SUBMIT\"]");
        UUID workerClaim = claim(worker, "UTR-W");

        UUID proof = uploaded(worker, workerClaim, "shot.png", "image/png", PNG);
        complete(worker, proof).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("AVAILABLE"));
        mockMvc.perform(iamGet(worker, "/v1/payment-proofs/" + proof + "/download")).andExpect(status().isOk());
        // Not to someone else's claim, which they cannot even see.
        createProof(worker, claim, "shot.png", "image/png", PNG.length).andExpect(status().isUnprocessableContent());
        // The owner attaches to anyone's.
        createProof(owner, workerClaim, "receipt.jpg", "image/jpeg", 100).andExpect(status().isCreated());

        JsonNode reader = iam.signIn(READER_EMAIL);
        UUID readerId = iam.addWorker(owner, businessId, reader, READER_EMAIL);
        mockMvc.perform(iamGet(reader, "/v1/payment-proofs/" + proof)).andExpect(status().isForbidden());
        grant(readerId, "[\"PAYMENT_READ\",\"PAYMENT_CLAIM_SUBMIT\"]");
        mockMvc.perform(iamGet(reader, "/v1/payment-proofs/" + proof + "/download")).andExpect(status().isOk());
        createProof(reader, workerClaim, "shot.png", "image/png", PNG.length).andExpect(status().isForbidden());
        complete(reader, proof).andExpect(status().isNotFound());
    }

    @Test
    void proofsAreTenantScoped() throws Exception {
        UUID proof = uploaded(owner, claim, "shot.png", "image/png", PNG);
        complete(owner, proof).andExpect(status().isOk());

        JsonNode other = iam.signIn(OTHER_OWNER);
        UUID otherBusiness = iam.createBusiness(other, "Other Traders");
        mockMvc.perform(post("/v1/payment-proofs")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(proofBody(claim, "shot.png", "image/png", PNG.length)))
                .andExpect(status().isUnprocessableContent());
        for (String path : new String[] {"/v1/payment-proofs/" + proof, "/v1/payment-proofs/" + proof + "/download"}) {
            iam.getScoped(other, otherBusiness, path).andExpect(status().isNotFound());
        }
        mockMvc.perform(post("/v1/payment-proofs/" + proof + "/complete")
                        .header("Authorization", bearer(other))
                        .header("X-Business-Id", otherBusiness.toString())
                        .header("Idempotency-Key", newKey()))
                .andExpect(status().isNotFound());
    }

    @Test
    void abandonedUploadsArePurgedAndCompletedProofsKept() throws Exception {
        UUID kept = uploaded(owner, claim, "kept.png", "image/png", PNG);
        complete(owner, kept).andExpect(status().isOk());
        UUID abandoned = uploaded(owner, claim, "abandoned.png", "image/png", PNG);
        UUID recent = id(iam.read(createProof(owner, claim, "recent.png", "image/png", PNG.length)));
        jdbc.sql("UPDATE payment_proof SET created_at = created_at - INTERVAL '25 hours' WHERE id IN (:ids)")
                .param("ids", java.util.List.of(kept, abandoned))
                .update();

        cleanupJob.purgeAbandoned();

        assertThat(proofStatus(abandoned)).isEqualTo("EXPIRED");
        assertThat(storage.stat(objectKey(abandoned))).isEmpty();
        assertThat(proofStatus(kept)).isEqualTo("AVAILABLE");
        assertThat(storage.stat(objectKey(kept))).isPresent();
        assertThat(proofStatus(recent)).isEqualTo("AWAITING_UPLOAD");
        assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'payment-proof.expire'")
                .query(Long.class).single()).isEqualTo(1);
        // Expired uploads are left out of the claim and can no longer be completed.
        assertThat(get("/v1/payment-claims/" + claim).get("proofs")).hasSize(2);
        complete(owner, abandoned).andExpect(status().isConflict());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private UUID claim(JsonNode caller, String reference) throws Exception {
        return id(iam.read(postAs(caller, "/v1/payment-claims", "{\"customerId\":\"" + ram
                + "\",\"method\":\"UPI\",\"amount\":5000,\"reference\":\"" + reference + "\"}")
                .andExpect(status().isCreated())));
    }

    private static String proofBody(UUID claimId, String fileName, String contentType, long size) {
        return "{\"claimId\":\"" + claimId + "\",\"fileName\":\"" + fileName + "\",\"contentType\":\"" + contentType
                + "\",\"sizeBytes\":" + size + "}";
    }

    private ResultActions createProof(JsonNode caller, UUID claimId, String fileName, String contentType, long size)
            throws Exception {
        return postAs(caller, "/v1/payment-proofs", proofBody(claimId, fileName, contentType, size));
    }

    /** Creates a proof and uploads {@code content} to its URL. */
    private UUID uploaded(JsonNode caller, UUID claimId, String fileName, String contentType, byte[] content)
            throws Exception {
        JsonNode created = iam.read(createProof(caller, claimId, fileName, contentType, content.length)
                .andExpect(status().isCreated()));
        assertThat(upload(created.get("upload"), content)).isEqualTo(200);
        return id(created);
    }

    private ResultActions complete(JsonNode caller, UUID proof) throws Exception {
        return complete(caller, proof, newKey());
    }

    private ResultActions complete(JsonNode caller, UUID proof, String key) throws Exception {
        return mockMvc.perform(post("/v1/payment-proofs/" + proof + "/complete")
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", key));
    }

    /** Sends the file to the pre-signed URL with its signed headers; returns the storage's status. */
    private int upload(JsonNode upload, byte[] content) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(upload.get("url").asString()))
                .method(upload.get("method").asString(), HttpRequest.BodyPublishers.ofByteArray(content));
        upload.get("headers").properties().forEach(entry -> {
            // The HTTP client sets Content-Length from the body itself.
            if (!entry.getKey().equalsIgnoreCase("Content-Length")) {
                request.header(entry.getKey(), entry.getValue().asString());
            }
        });
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private String objectKey(UUID proof) {
        return jdbc.sql("SELECT object_key FROM payment_proof WHERE id = :id").param("id", proof)
                .query(String.class).single();
    }

    private String proofStatus(UUID proof) {
        return jdbc.sql("SELECT status FROM payment_proof WHERE id = :id").param("id", proof)
                .query(String.class).single();
    }

    private org.springframework.test.web.servlet.RequestBuilder iamGet(JsonNode caller, String path) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString());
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

    private static String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] joined = new byte[first.length + second.length];
        System.arraycopy(first, 0, joined, 0, first.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").asString());
    }
}
