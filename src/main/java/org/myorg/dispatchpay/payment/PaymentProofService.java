package org.myorg.dispatchpay.payment;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import io.swagger.v3.oas.annotations.media.Schema;
import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.iam.access.Permission;
import org.myorg.dispatchpay.payment.PaymentClaimRepository.ClaimRow;
import org.myorg.dispatchpay.payment.PaymentProofRepository.Outcome;
import org.myorg.dispatchpay.payment.PaymentProofRepository.ProofRow;
import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.storage.ObjectStorage;
import org.myorg.dispatchpay.platform.storage.ObjectStorage.ObjectInfo;
import org.myorg.dispatchpay.platform.storage.ObjectStorage.PresignedUrl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Proof files of payment claims: JPEG, PNG or PDF screenshots and statements, attached while the
 * claim is {@code SUBMITTED} by its submitter or the owner, at most a configured number per claim.
 * The client uploads to a pre-signed URL, then completes the upload: the stored object must have the
 * declared size, start with the bytes of the declared type (PDFs with active content are refused),
 * and pass the {@link ProofScanner}; otherwise the proof is {@code REJECTED} and the object deleted.
 * A proof is evidence only and changes no balance. Whoever may read the claim may download its
 * available proofs. Object storage is never called inside a database transaction.
 */
@Service
public class PaymentProofService {

    private static final Logger log = LoggerFactory.getLogger(PaymentProofService.class);

    static final String RESOURCE = "payment_proof";
    private static final int FILE_NAME_MAX = 255;
    private static final Pattern UNSAFE_FILE_NAME = Pattern.compile("[\\p{Cntrl}/\\\\\"]");

    @Schema(name = "PaymentProofUpload")
    public record Upload(String url, String method, Map<String, String> headers, Instant expiresAt) {
    }

    /** @param upload where to send the file; only when the proof was just created */
    public record ProofView(
            UUID id,
            UUID claimId,
            ProofStatus status,
            String fileName,
            String contentType,
            long sizeBytes,
            String sha256,
            String rejectionReason,
            UUID uploadedByMembershipId,
            Instant createdAt,
            Instant completedAt,
            long version,
            Upload upload) {
    }

    public record ProofDownload(String url, String fileName, Instant expiresAt) {
    }

    private final PaymentProofRepository proofs;
    private final PaymentClaimRepository claims;
    private final ObjectStorage storage;
    private final ProofScanner scanner;
    private final ProofProperties properties;
    private final AuditWriter audit;
    private final Clock clock;

    public PaymentProofService(PaymentProofRepository proofs, PaymentClaimRepository claims, ObjectStorage storage,
            ProofScanner scanner, ProofProperties properties, AuditWriter audit, Clock clock) {
        this.proofs = proofs;
        this.claims = claims;
        this.storage = storage;
        this.scanner = scanner;
        this.properties = properties;
        this.audit = audit;
        this.clock = clock;
    }

    // --- create -----------------------------------------------------------------------------------

    /**
     * Registers a proof of the claim and returns where to upload it: a pre-signed URL accepting
     * exactly {@code sizeBytes} bytes of {@code contentType}. Runs inside the idempotent command's
     * transaction; signing the URL makes no network call.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ProofView create(BusinessAccess access, UUID claimId, String fileName, String contentType,
            Long sizeBytes) {
        if (!access.isOwner()) {
            access.require(Permission.PAYMENT_CLAIM_SUBMIT);
        }
        if (claimId == null) {
            throw invalid("claimId is required");
        }
        ProofFileType type = ProofFileType.ofContentType(contentType)
                .orElseThrow(() -> invalid("contentType must be one of image/jpeg, image/png, application/pdf"));
        String name = fileName(fileName, type);
        long maxBytes = properties.maxFileSize().toBytes();
        if (sizeBytes == null || sizeBytes < 1 || sizeBytes > maxBytes) {
            throw invalid("sizeBytes must be between 1 and " + maxBytes + " (" + properties.maxFileSize() + ")");
        }
        UUID businessId = access.businessId();
        ClaimRow claim = claims.lock(businessId, claimId)
                .orElseThrow(() -> invalid("claimId: payment claim not found"));
        if (!access.isOwner() && !claim.submittedByMembershipId().equals(access.membershipId())) {
            if (!access.has(Permission.PAYMENT_READ)) {
                throw invalid("claimId: payment claim not found");
            }
            throw new ApiException(ErrorCode.ACCESS_DENIED,
                    "Only the member who submitted " + claim.number() + " or the owner can attach proof to it");
        }
        if (claim.status() != ClaimStatus.SUBMITTED) {
            throw new ApiException(ErrorCode.INVALID_CLAIM_STATE,
                    claim.number() + " is " + claim.status() + "; proof can be attached only while it is SUBMITTED");
        }
        Instant now = now();
        if (proofs.countHeld(claimId, now) >= properties.maxPerClaim()) {
            throw new ApiException(ErrorCode.PROOF_LIMIT_REACHED,
                    claim.number() + " already has " + properties.maxPerClaim() + " proofs");
        }
        UUID id = UUID.randomUUID();
        String objectKey = "payment-proofs/" + businessId + "/" + claimId + "/" + id;
        PresignedUrl upload = storage.presignUpload(objectKey, type.contentType, sizeBytes,
                properties.uploadUrlTtl());
        proofs.insert(id, businessId, claimId, name, type.contentType, sizeBytes, objectKey, upload.expiresAt(),
                access.membershipId(), now);
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(null, ProofStatus.AWAITING_UPLOAD.name()));
        changes.put("claimId", new AuditChange(null, claimId));
        changes.put("fileName", new AuditChange(null, name));
        changes.put("contentType", new AuditChange(null, type.contentType));
        changes.put("sizeBytes", new AuditChange(null, sizeBytes));
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-proof.create", RESOURCE, id,
                changes));
        return view(proofs.find(businessId, id).orElseThrow(),
                new Upload(upload.url(), upload.method(), upload.headers(), upload.expiresAt()));
    }

    // --- complete ---------------------------------------------------------------------------------

    /**
     * Checks the uploaded object: size, type, content and scan. Network calls only, so called before
     * the idempotent command and outside any transaction. Empty when the proof is no longer awaiting
     * its upload (a repeated completion), so there is nothing to check.
     */
    public Optional<Outcome> inspect(BusinessAccess access, UUID id) {
        ProofRow proof = proofs.find(access.businessId(), id).orElseThrow(PaymentProofService::notFound);
        requireUploader(access, proof);
        if (proof.status() == ProofStatus.EXPIRED) {
            throw new ApiException(ErrorCode.CONFLICT, "This upload expired; attach the proof again");
        }
        if (proof.status() != ProofStatus.AWAITING_UPLOAD) {
            return Optional.empty();
        }
        ObjectInfo info = storage.stat(proof.objectKey()).orElseThrow(() -> new ApiException(
                ErrorCode.FILE_NOT_UPLOADED, "Upload the file to the proof's upload URL before completing it"));
        if (info.size() != proof.declaredSize()) {
            return Optional.of(rejected(info.size(), null,
                    "The file has " + info.size() + " bytes, not the " + proof.declaredSize() + " declared"));
        }
        byte[] content = storage.read(proof.objectKey(), properties.maxFileSize().toBytes());
        String sha256 = sha256(content);
        ProofFileType type = ProofFileType.ofContentType(proof.contentType()).orElseThrow();
        String problem = type.problemWith(content);
        if (problem != null) {
            return Optional.of(rejected(content.length, sha256, problem));
        }
        ProofScanner.Verdict verdict = scanner.scan(content, type.contentType);
        if (!verdict.clean()) {
            return Optional.of(new Outcome(ProofStatus.REJECTED, content.length, sha256, verdict.scanner(),
                    verdict.reason() == null ? "The file failed the malware scan" : verdict.reason()));
        }
        return Optional.of(new Outcome(ProofStatus.AVAILABLE, content.length, sha256, verdict.scanner(), null));
    }

    /**
     * Records what {@link #inspect} found. A proof already completed is returned as it is. Runs inside
     * the idempotent command's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ProofView complete(BusinessAccess access, UUID id, Optional<Outcome> outcome) {
        UUID businessId = access.businessId();
        ProofRow proof = proofs.lock(businessId, id).orElseThrow(PaymentProofService::notFound);
        requireUploader(access, proof);
        if (proof.status() != ProofStatus.AWAITING_UPLOAD) {
            return view(proof, null);
        }
        Outcome found = outcome.orElseThrow(() -> new ApiException(ErrorCode.CONFLICT,
                "The proof changed while it was being checked; retry"));
        proofs.complete(id, found, now());
        Map<String, AuditChange> changes = new LinkedHashMap<>();
        changes.put("status", new AuditChange(proof.status().name(), found.status().name()));
        changes.put("fileSize", new AuditChange(null, found.fileSize()));
        if (found.fileSha256() != null) {
            changes.put("sha256", new AuditChange(null, found.fileSha256()));
        }
        if (found.scannedBy() != null) {
            changes.put("scannedBy", new AuditChange(null, found.scannedBy()));
        }
        if (found.rejectionReason() != null) {
            changes.put("rejectionReason", new AuditChange(null, found.rejectionReason()));
        }
        audit.append(AuditEvent.manual(businessId, access.membershipId(), "payment-proof.complete", RESOURCE, id,
                changes));
        return view(proofs.find(businessId, id).orElseThrow(), null);
    }

    /** Deletes the object of a rejected proof; called after its transaction committed. */
    public void discardRejected(BusinessAccess access, ProofView proof) {
        if (proof.status() != ProofStatus.REJECTED) {
            return;
        }
        proofs.find(access.businessId(), proof.id()).ifPresent(row -> {
            try {
                storage.delete(row.objectKey());
            } catch (RuntimeException e) {
                log.warn("Could not delete rejected proof {}: {}", row.id(), e.getMessage());
            }
        });
    }

    // --- read -------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public ProofView get(BusinessAccess access, UUID id) {
        return view(readable(access, id), null);
    }

    /** A short-lived link to an available proof, for whoever may read its claim. */
    @Transactional(readOnly = true)
    public ProofDownload download(BusinessAccess access, UUID id) {
        ProofRow proof = readable(access, id);
        if (proof.status() != ProofStatus.AVAILABLE) {
            throw new ApiException(ErrorCode.CONFLICT, "This proof is " + proof.status() + ", not AVAILABLE");
        }
        PresignedUrl download = storage.presignDownload(proof.objectKey(), proof.fileName(),
                properties.downloadUrlTtl());
        return new ProofDownload(download.url(), proof.fileName(), download.expiresAt());
    }

    static ProofView view(ProofRow row, Upload upload) {
        return new ProofView(row.id(), row.claimId(), row.status(), row.fileName(), row.contentType(),
                row.fileSize() != null ? row.fileSize() : row.declaredSize(), row.fileSha256(), row.rejectionReason(),
                row.uploadedByMembershipId(), row.createdAt(), row.completedAt(), row.version(), upload);
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** The proof, when the caller may read its claim: with PAYMENT_READ, or as the claim's submitter. */
    private ProofRow readable(BusinessAccess access, UUID id) {
        boolean readsAll = access.has(Permission.PAYMENT_READ);
        if (!readsAll) {
            access.require(Permission.PAYMENT_CLAIM_SUBMIT);
        }
        ProofRow proof = proofs.find(access.businessId(), id).orElseThrow(PaymentProofService::notFound);
        if (!readsAll) {
            ClaimRow claim = claims.find(access.businessId(), proof.claimId()).orElseThrow();
            if (!claim.submittedByMembershipId().equals(access.membershipId())) {
                throw notFound();
            }
        }
        return proof;
    }

    /** Only the member who started the upload, or the owner, completes it. */
    private static void requireUploader(BusinessAccess access, ProofRow proof) {
        if (access.isOwner()) {
            return;
        }
        access.require(Permission.PAYMENT_CLAIM_SUBMIT);
        if (!proof.uploadedByMembershipId().equals(access.membershipId())) {
            throw notFound();
        }
    }

    private static String fileName(String fileName, ProofFileType type) {
        if (fileName == null || fileName.isBlank()) {
            throw invalid("fileName is required");
        }
        String name = fileName.strip();
        if (name.length() > FILE_NAME_MAX || UNSAFE_FILE_NAME.matcher(name).find()) {
            throw invalid("fileName must be at most " + FILE_NAME_MAX + " characters without path separators");
        }
        if (!type.matchesName(name)) {
            throw invalid("fileName must end with " + String.join(" or ", type.extensions) + " for "
                    + type.contentType);
        }
        return name;
    }

    private static Outcome rejected(long size, String sha256, String reason) {
        return new Outcome(ProofStatus.REJECTED, size, sha256, null, reason);
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException invalid(String message) {
        return PaymentClaimService.invalid(message);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "Payment proof not found");
    }
}
