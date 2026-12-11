package org.myorg.dispatchpay.voice;

/**
 * Port to the private extraction service. Implementations return the answer as received (raw JSON,
 * so it can be stored verbatim) or throw {@link ExtractionFailure}; they never change business data.
 */
public interface ExtractionClient {

    /**
     * @param correlationId sent as {@code X-Correlation-Id} and echoed in the service's logs
     * @return the response body of a 200 answer
     */
    String extract(ExtractionContract.Request request, String correlationId);

    /**
     * A classified failure. Only {@code retryable} failures are retried; anything else ends the
     * command as {@code FAILED} with {@code code}, and the member falls back to manual entry.
     *
     * @param httpStatus {@code null} when no answer arrived (timeout, connection refused)
     */
    final class ExtractionFailure extends RuntimeException {

        private final String code;
        private final Integer httpStatus;
        private final boolean retryable;

        public ExtractionFailure(String code, Integer httpStatus, boolean retryable, String message) {
            super(message);
            this.code = code;
            this.httpStatus = httpStatus;
            this.retryable = retryable;
        }

        public String code() {
            return code;
        }

        public Integer httpStatus() {
            return httpStatus;
        }

        public boolean retryable() {
            return retryable;
        }
    }
}
