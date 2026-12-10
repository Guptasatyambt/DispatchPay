package org.myorg.dispatchpay.payment;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import org.myorg.dispatchpay.audit.AuditChange;
import org.myorg.dispatchpay.audit.AuditEvent;
import org.myorg.dispatchpay.audit.AuditSource;
import org.myorg.dispatchpay.audit.AuditWriter;
import org.myorg.dispatchpay.payment.PaymentProofRepository.Expired;
import org.myorg.dispatchpay.platform.storage.ObjectStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Purges proof uploads never completed: marks them {@code EXPIRED} (committed first, so a late
 * completion cannot race the delete) and then deletes whatever was uploaded. Completed proofs are
 * never deleted.
 */
@Component
class ProofCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(ProofCleanupJob.class);
    private static final int BATCH = 100;

    private final PaymentProofRepository proofs;
    private final ObjectStorage storage;
    private final ProofProperties properties;
    private final AuditWriter audit;
    private final TransactionTemplate transactions;
    private final Clock clock;

    ProofCleanupJob(PaymentProofRepository proofs, ObjectStorage storage, ProofProperties properties,
            AuditWriter audit, PlatformTransactionManager transactionManager, Clock clock) {
        this.proofs = proofs;
        this.storage = storage;
        this.properties = properties;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${dispatchpay.payment-proofs.cleanup-interval}",
            initialDelayString = "${dispatchpay.payment-proofs.cleanup-interval}")
    public void purgeAbandoned() {
        int purged = 0;
        List<Expired> expired;
        do {
            expired = transactions.execute(status -> expireBatch());
            for (Expired proof : expired) {
                try {
                    storage.delete(proof.objectKey());
                } catch (RuntimeException e) {
                    log.warn("Could not delete abandoned proof object {}: {}", proof.id(), e.getMessage());
                }
            }
            purged += expired.size();
        } while (expired.size() == BATCH);
        if (purged > 0) {
            log.info("Purged {} abandoned payment proof uploads", purged);
        }
    }

    private List<Expired> expireBatch() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<Expired> expired = proofs.expireAbandoned(now.minus(properties.abandonAfter()), BATCH, now);
        for (Expired proof : expired) {
            audit.append(AuditEvent.system(proof.businessId(), proof.uploadedByMembershipId(), AuditSource.SYSTEM,
                    "payment-proof.expire", PaymentProofService.RESOURCE, proof.id(),
                    Map.of("status", new AuditChange(ProofStatus.AWAITING_UPLOAD.name(),
                            ProofStatus.EXPIRED.name()))));
        }
        return expired;
    }
}
