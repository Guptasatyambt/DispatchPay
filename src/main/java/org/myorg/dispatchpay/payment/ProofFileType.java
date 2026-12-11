package org.myorg.dispatchpay.payment;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** The proof file types accepted, recognized by their leading bytes rather than their name. */
enum ProofFileType {

    JPEG("image/jpeg", List.of(".jpg", ".jpeg"), new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}),
    PNG("image/png", List.of(".png"), new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}),
    PDF("application/pdf", List.of(".pdf"), "%PDF-".getBytes(StandardCharsets.US_ASCII));

    /** PDF features that run code or carry other files; a payment proof never needs them. */
    private static final List<byte[]> ACTIVE_PDF_CONTENT = List.of(
            "/JavaScript".getBytes(StandardCharsets.US_ASCII),
            "/Launch".getBytes(StandardCharsets.US_ASCII),
            "/EmbeddedFile".getBytes(StandardCharsets.US_ASCII));

    final String contentType;
    final List<String> extensions;
    private final byte[] magic;

    ProofFileType(String contentType, List<String> extensions, byte[] magic) {
        this.contentType = contentType;
        this.extensions = extensions;
        this.magic = magic;
    }

    static Optional<ProofFileType> ofContentType(String contentType) {
        if (contentType == null) {
            return Optional.empty();
        }
        String normalized = contentType.strip().toLowerCase(Locale.ROOT);
        return Arrays.stream(values()).filter(type -> type.contentType.equals(normalized)).findFirst();
    }

    boolean matchesName(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return extensions.stream().anyMatch(lower::endsWith);
    }

    /** Why the content is not a safe file of this type; {@code null} when it is. */
    String problemWith(byte[] content) {
        if (content.length < magic.length || !Arrays.equals(content, 0, magic.length, magic, 0, magic.length)) {
            return "The file content is not " + name();
        }
        if (this == PDF) {
            for (byte[] active : ACTIVE_PDF_CONTENT) {
                if (indexOf(content, active) >= 0) {
                    return "PDFs with scripts, launch actions or embedded files are not accepted";
                }
            }
        }
        return null;
    }

    private static int indexOf(byte[] content, byte[] pattern) {
        outer:
        for (int i = 0; i <= content.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (content[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
