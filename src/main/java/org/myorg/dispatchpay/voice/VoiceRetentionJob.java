package org.myorg.dispatchpay.voice;

import java.time.Clock;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Blanks the transcripts and raw extraction answers of commands that ended more than
 * {@code dispatchpay.voice.retention} ago. The command, its resolved proposals and the audit stay.
 */
@Component
public class VoiceRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(VoiceRetentionJob.class);

    private final VoiceCommandRepository repository;
    private final VoiceProperties properties;
    private final Clock clock;

    VoiceRetentionJob(VoiceCommandRepository repository, VoiceProperties properties, Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT10M")
    @Transactional
    public int purge() {
        Instant now = clock.instant();
        int purged = repository.purge(now.minus(properties.retention()), now);
        if (purged > 0) {
            log.info("Purged the transcripts of {} voice commands", purged);
        }
        return purged;
    }
}
