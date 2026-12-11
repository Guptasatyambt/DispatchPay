package org.myorg.dispatchpay.voice;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * In-process stand-in for dispatchpay-ai in mock mode. It answers the golden transcripts of the
 * vendored {@code contract/examples} (dispatchpay-ai {@code 9346f1a}) with their stored proposals,
 * applies the service's guards (an intent outside {@code allowedIntents} becomes
 * {@code UNSUPPORTED / INTENT_NOT_ALLOWED}; a {@code matchedHint} or candidate Spring did not send is
 * dropped), and simulates the documented failures ({@code __mock:timeout__} and the rest).
 */
@Component
@Primary
@Profile("test")
public class StubExtractionClient implements ExtractionClient {

    private static final Map<String, ExtractionFailure> FAILURES = Map.of(
            "__mock:timeout__", new ExtractionFailure("PROVIDER_TIMEOUT", 504, true, "timeout"),
            "__mock:rate_limited__", new ExtractionFailure("PROVIDER_RATE_LIMITED", 429, true, "rate limited"),
            "__mock:unavailable__", new ExtractionFailure("PROVIDER_UNAVAILABLE", 503, true, "unavailable"),
            "__mock:misconfigured__", new ExtractionFailure("PROVIDER_UNAVAILABLE", 503, false, "misconfigured"),
            "__mock:invalid_output__", new ExtractionFailure("INVALID_MODEL_OUTPUT", 502, false, "invalid output"));

    private final JsonMapper json = JsonMapper.builder().build();
    private final List<JsonNode> examples = new ArrayList<>();
    private final Map<String, String> custom = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<ExtractionFailure> queuedFailures = new ConcurrentLinkedQueue<>();
    private final List<ExtractionContract.Request> requests = new CopyOnWriteArrayList<>();

    public StubExtractionClient() throws IOException {
        for (Resource resource : new PathMatchingResourcePatternResolver()
                .getResources("classpath:voice/examples/*.json")) {
            try (InputStream in = resource.getInputStream()) {
                examples.add(json.readTree(in));
            }
        }
    }

    /** The next calls fail like this, whatever the transcript. */
    public void failNext(ExtractionFailure failure) {
        queuedFailures.add(failure);
    }

    /** Answers {@code transcript} with this raw body (for contract-break tests). */
    public void answer(String transcript, String rawBody) {
        custom.put(transcript, rawBody);
    }

    public List<ExtractionContract.Request> requests() {
        return List.copyOf(requests);
    }

    public void reset() {
        custom.clear();
        queuedFailures.clear();
        requests.clear();
    }

    @Override
    public String extract(ExtractionContract.Request request, String correlationId) {
        requests.add(request);
        ExtractionFailure queued = queuedFailures.poll();
        if (queued != null) {
            throw queued;
        }
        ExtractionFailure failure = FAILURES.get(request.transcript());
        if (failure != null) {
            throw failure;
        }
        if (custom.containsKey(request.transcript())) {
            return custom.get(request.transcript()).replace("${requestId}", request.requestId().toString());
        }
        JsonNode example = pick(request);
        ObjectNode response;
        if (example == null) {
            response = unsupported("UNKNOWN_REQUEST");
        } else {
            response = (ObjectNode) example.get("response").deepCopy();
            String intent = response.path("intent").asString(null);
            if (intent != null && !request.allowedIntents().contains(intent)) {
                response = unsupported("INTENT_NOT_ALLOWED");
            } else {
                dropUnknownHints(response, request.hints());
            }
        }
        response.put("requestId", request.requestId().toString());
        response.put("schemaVersion", "1");
        if (!response.has("metadata")) {
            ObjectNode metadata = response.putObject("metadata");
            metadata.put("provider", "mock");
            metadata.put("modelVersion", "mock-fixtures-v1");
            metadata.put("promptVersion", "v1.4");
            metadata.put("latencyMs", 0);
        }
        return json.writeValueAsString(response);
    }

    /**
     * The example of this transcript: one with the same allowed intents, else one with a proposal
     * (the guards decide), else any.
     */
    private JsonNode pick(ExtractionContract.Request request) {
        JsonNode first = null;
        JsonNode any = null;
        for (JsonNode example : examples) {
            JsonNode req = example.get("request");
            if (!req.get("transcript").asString().equals(request.transcript())) {
                continue;
            }
            Set<String> allowed = new HashSet<>();
            req.get("allowedIntents").forEach(node -> allowed.add(node.asString()));
            if (allowed.equals(new HashSet<>(request.allowedIntents()))) {
                return example;
            }
            if (first == null && !"UNSUPPORTED".equals(example.at("/response/status").asString())) {
                first = example;
            }
            if (any == null) {
                any = example;
            }
        }
        return first != null ? first : any;
    }

    private ObjectNode unsupported(String reason) {
        ObjectNode node = json.createObjectNode();
        node.put("status", "UNSUPPORTED");
        node.putNull("intent");
        node.putNull("fields");
        node.putArray("detectedIntents");
        node.putArray("missingFields");
        node.putArray("ambiguities");
        node.put("unsupportedReason", reason);
        return node;
    }

    /** The service keeps only hint names Spring sent, in matchedHint and in ambiguity candidates. */
    private static void dropUnknownHints(ObjectNode response, ExtractionContract.Hints hints) {
        Set<String> names = new HashSet<>();
        hints.customers().forEach(hint -> names.add(hint.name()));
        hints.products().forEach(hint -> names.add(hint.name()));
        hints.godowns().forEach(hint -> names.add(hint.name()));
        dropMatched(response.get("fields"), names);
        JsonNode ambiguities = response.get("ambiguities");
        if (ambiguities == null) {
            return;
        }
        for (JsonNode ambiguity : ambiguities) {
            List<String> sent = new ArrayList<>();
            JsonNode candidates = ambiguity.get("candidates");
            if (candidates != null) {
                candidates.forEach(candidate -> {
                    if (names.contains(candidate.asString())) {
                        sent.add(candidate.asString());
                    }
                });
            }
            ArrayNode kept = ((ObjectNode) ambiguity).putArray("candidates");
            sent.forEach(kept::add);
        }
    }

    private static void dropMatched(JsonNode node, Set<String> names) {
        if (node == null) {
            return;
        }
        if (node instanceof ObjectNode object) {
            JsonNode matched = object.get("matchedHint");
            if (matched != null && matched.isString() && !names.contains(matched.asString())) {
                object.putNull("matchedHint");
            }
            object.properties().forEach(entry -> dropMatched(entry.getValue(), names));
        } else if (node.isArray()) {
            node.forEach(child -> dropMatched(child, names));
        }
    }
}
