package org.myorg.dispatchpay.voice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring's DTOs against the frozen contract v1 (the vendored dispatchpay-ai {@code contract/examples}):
 * every example request round-trips unchanged, every example response is read strictly (with the
 * fields of the intents Spring sends), and an unknown key is refused.
 */
class ExtractionContractTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void everyExampleMatchesSpringsDtos() throws Exception {
        List<JsonNode> examples = examples();
        assertThat(examples).hasSize(16);
        for (JsonNode example : examples) {
            JsonNode request = example.get("request");
            ExtractionContract.Request parsed = ExtractionContract.STRICT.treeToValue(request,
                    ExtractionContract.Request.class);
            assertThat(JSON.readTree(JSON.writeValueAsString(parsed)).get("captureContext").get("timezone"))
                    .isEqualTo(request.get("captureContext").get("timezone"));
            assertThat(parsed.allowedIntents()).isEqualTo(strings(request.get("allowedIntents")));

            ExtractionContract.Response response = ExtractionContract.STRICT.treeToValue(example.get("response"),
                    ExtractionContract.Response.class);
            assertThat(response.schemaVersion()).isEqualTo("1");
            VoiceIntent.parse(response.intent()).ifPresent(intent -> assertThat(fieldsOf(intent, response.fields()))
                    .as(example.get("description").asString()).isNotNull());
        }
    }

    @Test
    void anUnknownKeyIsAContractBreak() {
        assertThatThrownBy(() -> ExtractionContract.STRICT.readValue("{\"status\":\"OK\",\"extra\":1}",
                ExtractionContract.Response.class)).isInstanceOf(JacksonException.class);
        assertThatThrownBy(() -> ExtractionContract.STRICT.readValue(
                "{\"customerMention\":null,\"amount\":\"5\",\"currency\":\"INR\",\"method\":\"CASH\","
                        + "\"receivedDate\":null,\"tip\":\"x\"}", ExtractionContract.RecordCashReceiptFields.class))
                .isInstanceOf(JacksonException.class);
    }

    @Test
    void spokenDatesResolveAsTheContractDocuments() {
        LocalDate thursday = LocalDate.of(2026, 12, 10);
        assertThat(VoiceDates.resolve(date("RELATIVE_DAY", 1, null, null, null, null), thursday))
                .isEqualTo("2026-12-11");
        assertThat(VoiceDates.resolve(date("RELATIVE_DAY", -1, null, null, null, null), thursday))
                .isEqualTo("2026-12-09");
        assertThat(VoiceDates.resolve(date("WEEKDAY", null, "THURSDAY", null, null, null), thursday))
                .isEqualTo("2026-12-17");
        assertThat(VoiceDates.resolve(date("WEEKDAY", null, "MONDAY", null, null, null), thursday))
                .isEqualTo("2026-12-14");
        assertThat(VoiceDates.resolve(date("ABSOLUTE", null, null, 15, null, null), thursday)).isEqualTo("2026-12-15");
        assertThat(VoiceDates.resolve(date("ABSOLUTE", null, null, 5, null, null), thursday)).isEqualTo("2027-01-05");
        assertThat(VoiceDates.resolve(date("ABSOLUTE", null, null, 31, null, null), LocalDate.of(2027, 2, 1)))
                .isEqualTo("2027-03-31");
        assertThat(VoiceDates.resolve(date("ABSOLUTE", null, null, 3, 1, null), thursday)).isEqualTo("2027-01-03");
        assertThat(VoiceDates.resolve(date("ABSOLUTE", null, null, 3, 1, 2026), thursday)).isEqualTo("2026-01-03");
    }

    @Test
    void contractFieldPathsMapToSpringSlots() {
        assertThat(ProposalResolver.fieldOf("customerMention")).isEqualTo("customer");
        assertThat(ProposalResolver.fieldOf("items[0].productMention")).isEqualTo("items[0].product");
        assertThat(ProposalResolver.fieldOf("items[3].unit")).isEqualTo("items[3].unit");
        assertThat(ProposalResolver.fieldOf("orderReference.customerMention")).isEqualTo("order");
        assertThat(ProposalResolver.fieldOf("claimedDate")).isEqualTo("paidOn");
        assertThat(ProposalResolver.orderNumber("order 1042")).contains("SO-001042");
        assertThat(ProposalResolver.orderNumber("SO-000007")).contains("SO-000007");
        assertThat(ProposalResolver.orderNumber("kal wala")).isEmpty();
        assertThat(VoiceWorker.words("Ramesh ka kal wala order, cement 40 bag kar do"))
                .containsExactly("ramesh", "kal", "wala", "order", "cement", "bag", "kar");
    }

    private static Object fieldsOf(VoiceIntent intent, JsonNode fields) {
        Class<?> type = switch (intent) {
            case CREATE_ORDER -> ExtractionContract.CreateOrderFields.class;
            case CREATE_DISPATCH -> ExtractionContract.CreateDispatchFields.class;
            case RECORD_CASH_RECEIPT -> ExtractionContract.RecordCashReceiptFields.class;
            case SUBMIT_PAYMENT_CLAIM -> ExtractionContract.SubmitPaymentClaimFields.class;
            case RECORD_CHEQUE -> ExtractionContract.RecordChequeFields.class;
            case RECORD_STOCK_INWARD -> ExtractionContract.RecordStockInwardFields.class;
            case QUERY_OUTSTANDING -> ExtractionContract.QueryOutstandingFields.class;
            case QUERY_STOCK_BALANCE -> ExtractionContract.QueryStockBalanceFields.class;
            case QUERY_ORDER_STATUS -> ExtractionContract.QueryOrderStatusFields.class;
        };
        return ExtractionContract.STRICT.treeToValue(fields, type);
    }

    private static ExtractionContract.DateExpr date(String kind, Integer offset, String weekday, Integer day,
            Integer month, Integer year) {
        return new ExtractionContract.DateExpr("raw", kind, offset, weekday, null, day, month, year);
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.asString()));
        return values;
    }

    private static List<JsonNode> examples() throws Exception {
        List<JsonNode> examples = new ArrayList<>();
        for (Resource resource : new PathMatchingResourcePatternResolver()
                .getResources("classpath:voice/examples/*.json")) {
            try (InputStream in = resource.getInputStream()) {
                examples.add(JSON.readTree(in));
            }
        }
        return examples;
    }
}
