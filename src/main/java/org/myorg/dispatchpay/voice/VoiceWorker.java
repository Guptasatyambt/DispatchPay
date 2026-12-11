package org.myorg.dispatchpay.voice;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.myorg.dispatchpay.platform.search.SearchText;
import org.myorg.dispatchpay.voice.ExtractionClient.ExtractionFailure;
import org.myorg.dispatchpay.voice.ExtractionContract.CaptureContext;
import org.myorg.dispatchpay.voice.ExtractionContract.Hints;
import org.myorg.dispatchpay.voice.ExtractionContract.NameHint;
import org.myorg.dispatchpay.voice.ExtractionContract.ProductHint;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.CommandRow;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.EntityKind;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.HintRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * M11.S06: the voice extraction worker. It claims waiting commands under a lease and calls the
 * extraction service outside any transaction, at most {@code max-concurrency} at a time on virtual
 * threads, then records the answer through {@link VoiceProcessor}. A retryable failure is retried
 * after the configured backoff; anything else, or running out of attempts or time, fails the command
 * and the member falls back to manual entry. Each poll also expires stale commands.
 */
@Component
public class VoiceWorker {

    private static final Logger log = LoggerFactory.getLogger(VoiceWorker.class);
    static final int HINTS_MAX = 200;
    static final int ALIASES_MAX = 20;
    private static final int WORDS_MAX = 20;
    private static final int BATCHES_MAX = 10;

    private final VoiceProcessor processor;
    private final VoiceCommandRepository repository;
    private final ExtractionClient client;
    private final VoiceProperties properties;
    private final UUID leaseOwner = UUID.randomUUID();

    VoiceWorker(VoiceProcessor processor, VoiceCommandRepository repository, ExtractionClient client,
            VoiceProperties properties) {
        this.processor = processor;
        this.repository = repository;
        this.client = client;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${dispatchpay.voice.poll-interval}")
    public void poll() {
        processPending();
    }

    /** Expires stale commands, then runs waiting extractions; returns how many were run. */
    public int processPending() {
        processor.expire();
        int processed = 0;
        for (int batch = 0; batch < BATCHES_MAX; batch++) {
            List<CommandRow> claimed = new ArrayList<>();
            for (int i = 0; i < properties.maxConcurrency(); i++) {
                Optional<CommandRow> next = processor.claimNext(leaseOwner);
                if (next.isEmpty()) {
                    break;
                }
                claimed.add(next.get());
            }
            if (claimed.isEmpty()) {
                break;
            }
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                claimed.forEach(command -> pool.submit(() -> extract(command)));
            }
            processed += claimed.size();
        }
        return processed;
    }

    private void extract(CommandRow command) {
        String correlationId = "voice-" + command.id() + "-" + command.attempts();
        long started = System.nanoTime();
        try {
            String raw = client.extract(request(command), correlationId);
            processor.accept(command, leaseOwner, raw, elapsedMs(started), correlationId);
        } catch (ExtractionFailure failure) {
            processor.reject(command, leaseOwner, failure, elapsedMs(started), correlationId);
        } catch (RuntimeException e) {
            log.warn("Voice command {} extraction errored", command.id(), e);
            processor.reject(command, leaseOwner, new ExtractionFailure("INTERNAL_ERROR", null, true,
                    e.getClass().getSimpleName()), elapsedMs(started), correlationId);
        }
    }

    /** The v1 request: the command's transcript and context, the member's intents and tenant hints. */
    ExtractionContract.Request request(CommandRow command) {
        String timezone = repository.businessTimezone(command.businessId());
        List<String> patterns = words(command.transcript()).stream().map(SearchText::containsPattern).toList();
        UUID business = command.businessId();
        List<NameHint> customers = repository.hints(EntityKind.CUSTOMER, business, patterns, HINTS_MAX, ALIASES_MAX)
                .stream().map(VoiceWorker::nameHint).toList();
        List<ProductHint> products = repository.hints(EntityKind.PRODUCT, business, patterns, HINTS_MAX, ALIASES_MAX)
                .stream().map(row -> new ProductHint(clip(row.name(), 200), aliases(row),
                        row.unit() != null && VoiceProcessor.CONTRACT_UNITS.contains(row.unit().toUpperCase(Locale.ROOT))
                                ? row.unit().toUpperCase(Locale.ROOT) : null))
                .toList();
        List<NameHint> godowns = repository.hints(EntityKind.GODOWN, business, patterns, HINTS_MAX, ALIASES_MAX)
                .stream().map(VoiceWorker::nameHint).toList();
        return new ExtractionContract.Request(command.id(), ExtractionContract.SCHEMA_VERSION, command.transcript(),
                command.locale(), command.allowedIntents(),
                new CaptureContext(command.capturedAt().atZone(ZoneId.of(timezone)).toOffsetDateTime(), timezone,
                        command.asrVersion()),
                new Hints(customers, products, godowns));
    }

    /** Distinct lower-case words of three or more letters, the first {@value #WORDS_MAX}. */
    static List<String> words(String transcript) {
        Set<String> words = new LinkedHashSet<>();
        for (String word : transcript.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (word.codePointCount(0, word.length()) >= 3) {
                words.add(word);
            }
            if (words.size() == WORDS_MAX) {
                break;
            }
        }
        return List.copyOf(words);
    }

    private static NameHint nameHint(HintRow row) {
        return new NameHint(clip(row.name(), 200), aliases(row));
    }

    private static List<String> aliases(HintRow row) {
        return row.aliases().stream().filter(alias -> alias.length() <= 100).toList();
    }

    private static String clip(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static long elapsedMs(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
