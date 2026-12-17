package org.myorg.dispatchpay.sync;

import java.time.Clock;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Prunes the change log past its retention; a cursor older than what is kept must resync. */
@Component
class SyncCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(SyncCleanupJob.class);

    private final SyncRepository repository;
    private final Duration retention;
    private final Clock clock;

    SyncCleanupJob(SyncRepository repository, @Value("${dispatchpay.sync.change-retention:30d}") Duration retention,
            Clock clock) {
        this.repository = repository;
        this.retention = retention;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${dispatchpay.sync.cleanup-interval:1h}",
            initialDelayString = "${dispatchpay.sync.cleanup-interval:1h}")
    @Transactional
    public void prune() {
        int deleted = repository.prune(clock.instant().minus(retention));
        if (deleted > 0) {
            log.info("Pruned {} sync changes older than {}", deleted, retention);
        }
    }
}
