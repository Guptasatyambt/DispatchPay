package org.myorg.dispatchpay.report;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Polls for queued exports and builds them; see {@link ExportService#processPending()}. */
@Component
class ExportWorker {

    private final ExportService exports;

    ExportWorker(ExportService exports) {
        this.exports = exports;
    }

    @Scheduled(fixedDelayString = "${dispatchpay.exports.poll-interval:5s}")
    public void poll() {
        exports.processPending();
    }
}
