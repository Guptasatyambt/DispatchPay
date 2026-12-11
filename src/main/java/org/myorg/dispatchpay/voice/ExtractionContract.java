package org.myorg.dispatchpay.voice;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The frozen v1 contract of {@code POST /internal/v1/extractions} (dispatchpay-ai
 * {@code contract/openapi-v1.json}). Amounts, quantities and rates are decimal strings; Python never
 * returns business ids, only mentions and the hint names Spring sent. Responses are read with
 * {@link #STRICT}: an unknown key is a contract break, never ignored.
 */
final class ExtractionContract {

    static final String SCHEMA_VERSION = "1";

    /** Rejects unknown properties: v1 is frozen, so an extra key is a bug or a version mismatch. */
    static final JsonMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private ExtractionContract() {
    }

    // --- request ----------------------------------------------------------------------------------

    record Request(UUID requestId, String schemaVersion, String transcript, String locale,
            List<String> allowedIntents, CaptureContext captureContext, Hints hints) {
    }

    record CaptureContext(OffsetDateTime capturedAt, String timezone, String asrVersion) {
    }

    record Hints(List<NameHint> customers, List<ProductHint> products, List<NameHint> godowns) {
    }

    record NameHint(String name, List<String> aliases) {
    }

    record ProductHint(String name, List<String> aliases, String unit) {
    }

    // --- response ---------------------------------------------------------------------------------

    /** {@code fields} is read per intent with {@link #STRICT} once the intent is known. */
    record Response(String status, String intent, JsonNode fields, List<String> detectedIntents,
            List<String> missingFields, List<Ambiguity> ambiguities, String unsupportedReason, UUID requestId,
            String schemaVersion, Metadata metadata) {
    }

    record Metadata(String provider, String modelVersion, String promptVersion, int latencyMs) {
    }

    record Ambiguity(String field, String mention, String reason, List<String> candidates) {
    }

    /** The error envelope of every non-2xx answer. */
    record ErrorBody(String code, String message, String correlationId, Boolean retryable, JsonNode details) {
    }

    // --- shared parts -----------------------------------------------------------------------------

    /** A name as spoken; {@code matchedHint} can only be a hint name Spring sent. */
    record Mention(String text, String latin, String matchedHint) {
    }

    /** A spoken date, structured but not resolved: Spring resolves it (see {@code VoiceDates}). */
    record DateExpr(String raw, String kind, Integer offsetDays, String weekday, String modifier, Integer day,
            Integer month, Integer year) {
    }

    record LineItem(Mention productMention, String quantity, String unit, String rate) {
    }

    record OrderReference(String orderNumberMention, Mention customerMention, DateExpr date) {
    }

    // --- fields of the intents Spring sends -------------------------------------------------------

    record CreateOrderFields(Mention customerMention, Mention godownMention, List<LineItem> items,
            DateExpr requestedDate, DateExpr promisedDate) {
    }

    record CreateDispatchFields(Mention customerMention, Mention godownMention, OrderReference orderReference,
            List<LineItem> items, DateExpr dispatchDate) {
    }

    record RecordCashReceiptFields(Mention customerMention, String amount, String currency, String method,
            DateExpr receivedDate) {
    }

    record SubmitPaymentClaimFields(Mention customerMention, String amount, String currency, String method,
            String referenceMention, DateExpr claimedDate) {
    }

    record RecordChequeFields(Mention customerMention, String amount, String currency, String chequeNumberMention,
            Mention bankMention, DateExpr chequeDate) {
    }

    record RecordStockInwardFields(Mention godownMention, Mention supplierMention, List<LineItem> items,
            DateExpr receivedDate) {
    }

    record QueryOutstandingFields(Mention customerMention) {
    }

    record QueryStockBalanceFields(Mention productMention, Mention godownMention) {
    }

    record QueryOrderStatusFields(OrderReference orderReference) {
    }
}
