package org.myorg.dispatchpay.payment;

/**
 * Scans an uploaded proof for malware after its type and size were checked. Called outside any
 * database transaction. Replace {@link PassThroughProofScanner} with a real scanner (e.g. ClamAV) by
 * declaring another bean of this type.
 */
public interface ProofScanner {

    /**
     * @param clean   whether the file may be kept
     * @param scanner which scanner decided, stored with the proof
     * @param reason  why it failed; {@code null} when clean
     */
    record Verdict(boolean clean, String scanner, String reason) {
    }

    Verdict scan(byte[] content, String contentType);
}
