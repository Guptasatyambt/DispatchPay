package org.myorg.dispatchpay.voice;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.myorg.dispatchpay.platform.error.ApiException;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.search.SearchText;
import org.myorg.dispatchpay.voice.ExtractionContract.Ambiguity;
import org.myorg.dispatchpay.voice.ExtractionContract.CreateDispatchFields;
import org.myorg.dispatchpay.voice.ExtractionContract.CreateOrderFields;
import org.myorg.dispatchpay.voice.ExtractionContract.DateExpr;
import org.myorg.dispatchpay.voice.ExtractionContract.LineItem;
import org.myorg.dispatchpay.voice.ExtractionContract.Mention;
import org.myorg.dispatchpay.voice.ExtractionContract.OrderReference;
import org.myorg.dispatchpay.voice.ExtractionContract.QueryOrderStatusFields;
import org.myorg.dispatchpay.voice.ExtractionContract.QueryOutstandingFields;
import org.myorg.dispatchpay.voice.ExtractionContract.QueryStockBalanceFields;
import org.myorg.dispatchpay.voice.ExtractionContract.RecordCashReceiptFields;
import org.myorg.dispatchpay.voice.ExtractionContract.RecordChequeFields;
import org.myorg.dispatchpay.voice.ExtractionContract.RecordStockInwardFields;
import org.myorg.dispatchpay.voice.ExtractionContract.SubmitPaymentClaimFields;
import org.myorg.dispatchpay.voice.Proposal.Candidate;
import org.myorg.dispatchpay.voice.Proposal.OpenItem;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.Entity;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.EntityKind;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.OrderEntity;
import org.myorg.dispatchpay.voice.VoiceCommandRepository.ProductEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Turns an extraction into a {@link Proposal} and keeps it consistent across clarifications.
 *
 * <p>Mentions resolve to tenant entities by exact name (the {@code matchedHint} Spring sent, then the
 * spoken words) or approved alias; a mention that matches none or several, or that the extraction
 * flagged ambiguous, becomes a pick among tenant candidates, never a silent choice. Rupees become
 * paise exactly; date expressions become calendar dates in the business timezone. Then Spring's own
 * checks run on the slots (required values, the product's units, past-only dates, the order of a
 * dispatch), and run again after every clarification. A clarification may only answer an open item,
 * with one of its candidate ids or a well-formed value.
 */
@Component
class ProposalResolver {

    static final int CANDIDATES_MAX = 10;
    static final String PICK = "PICK";
    static final String VALUE = "VALUE";
    static final String RESTATE = "RESTATE";

    private static final Pattern ITEM_PATH = Pattern.compile("^(items\\[\\d+\\])\\.(.+)$");
    private static final Pattern ITEM_FIELD = Pattern.compile("^items\\[(\\d+)\\]\\.(\\w+)$");
    private static final Pattern MONEY = Pattern.compile("^(0|[1-9][0-9]{0,13})(\\.[0-9]{1,2})?$");
    private static final Pattern QUANTITY = Pattern.compile("^(0|[1-9][0-9]{0,11})(\\.[0-9]{1,6})?$");
    private static final Set<String> CLAIM_METHODS = Set.of("UPI", "BANK_TRANSFER", "OTHER");
    private static final Set<String> PAST_ONLY = Set.of("receivedOn", "paidOn");

    /** The tenant and calendar a proposal is resolved in. */
    record Context(UUID businessId, String timezone, LocalDate captureDate, LocalDate today) {
    }

    /** One clarification answer: a candidate id for a pick, or a value. */
    record Answer(String field, String candidateId, String value) {
    }

    private final VoiceCommandRepository repository;

    ProposalResolver(VoiceCommandRepository repository) {
        this.repository = repository;
    }

    // --- from an extraction -----------------------------------------------------------------------

    Proposal fromExtraction(VoiceIntent intent, JsonNode fields, List<Ambiguity> ambiguities, Context context) {
        Map<String, Ambiguity> unclear = new HashMap<>();
        for (Ambiguity ambiguity : ambiguities == null ? List.<Ambiguity>of() : ambiguities) {
            unclear.putIfAbsent(fieldOf(ambiguity.field()), ambiguity);
        }
        Proposal.Builder b = new Proposal.Builder(intent.name());
        switch (intent) {
            case CREATE_ORDER -> {
                CreateOrderFields f = read(fields, CreateOrderFields.class);
                entity(b, context, EntityKind.CUSTOMER, "customer", f.customerMention(), unclear);
                entity(b, context, EntityKind.GODOWN, "godown", f.godownMention(), unclear);
                items(b, context, f.items(), unclear, true);
                date(b, context, "requestedDate", f.requestedDate(), unclear);
                date(b, context, "promisedDate", f.promisedDate(), unclear);
            }
            case CREATE_DISPATCH -> {
                CreateDispatchFields f = read(fields, CreateDispatchFields.class);
                entity(b, context, EntityKind.CUSTOMER, "customer", f.customerMention(), unclear);
                order(b, context, f.orderReference(), unclear, true);
                entity(b, context, EntityKind.GODOWN, "godown", f.godownMention(), unclear);
                items(b, context, f.items(), unclear, false);
                date(b, context, "dispatchDate", f.dispatchDate(), unclear);
            }
            case RECORD_CASH_RECEIPT -> {
                RecordCashReceiptFields f = read(fields, RecordCashReceiptFields.class);
                entity(b, context, EntityKind.CUSTOMER, "customer", f.customerMention(), unclear);
                money(b, "amount", f.amount(), unclear);
                date(b, context, "receivedOn", f.receivedDate(), unclear);
            }
            case SUBMIT_PAYMENT_CLAIM -> {
                SubmitPaymentClaimFields f = read(fields, SubmitPaymentClaimFields.class);
                entity(b, context, EntityKind.CUSTOMER, "customer", f.customerMention(), unclear);
                money(b, "amount", f.amount(), unclear);
                if (f.method() != null && !unclear.containsKey("method")) {
                    b.set("method", f.method(), f.method());
                }
                text(b, "reference", f.referenceMention(), unclear);
                date(b, context, "paidOn", f.claimedDate(), unclear);
            }
            case RECORD_CHEQUE -> {
                RecordChequeFields f = read(fields, RecordChequeFields.class);
                entity(b, context, EntityKind.CUSTOMER, "customer", f.customerMention(), unclear);
                money(b, "amount", f.amount(), unclear);
                text(b, "chequeNumber", f.chequeNumberMention(), unclear);
                text(b, "bankName", f.bankMention() == null ? null : f.bankMention().text(), unclear);
                date(b, context, "chequeDate", f.chequeDate(), unclear);
            }
            case RECORD_STOCK_INWARD -> {
                RecordStockInwardFields f = read(fields, RecordStockInwardFields.class);
                entity(b, context, EntityKind.GODOWN, "godown", f.godownMention(), unclear);
                text(b, "supplier", f.supplierMention() == null ? null : f.supplierMention().text(), unclear);
                items(b, context, f.items(), unclear, false);
                date(b, context, "receivedOn", f.receivedDate(), unclear);
            }
            case QUERY_OUTSTANDING -> {
                QueryOutstandingFields f = read(fields, QueryOutstandingFields.class);
                entity(b, context, EntityKind.CUSTOMER, "customer", f.customerMention(), unclear);
            }
            case QUERY_STOCK_BALANCE -> {
                QueryStockBalanceFields f = read(fields, QueryStockBalanceFields.class);
                entity(b, context, EntityKind.PRODUCT, "product", f.productMention(), unclear);
                entity(b, context, EntityKind.GODOWN, "godown", f.godownMention(), unclear);
            }
            case QUERY_ORDER_STATUS -> {
                QueryOrderStatusFields f = read(fields, QueryOrderStatusFields.class);
                order(b, context, f.orderReference(), unclear, false);
            }
        }
        check(b, context);
        return b.build();
    }

    // --- clarification ----------------------------------------------------------------------------

    /** Applies the answers to the open items and checks the result; refuses anything not proposed. */
    Proposal clarify(Proposal proposal, List<Answer> answers, Context context) {
        if (answers == null || answers.isEmpty()) {
            throw invalid("answers: at least one is required");
        }
        Proposal.Builder b = proposal.toBuilder();
        for (int i = 0; i < answers.size(); i++) {
            Answer answer = answers.get(i);
            String at = "answers[" + i + "]";
            if (answer == null || answer.field() == null) {
                throw invalid(at + ".field is required");
            }
            OpenItem item = b.openItems.stream().filter(open -> open.field().equals(answer.field())).findFirst()
                    .orElseThrow(() -> invalid(at + ".field: " + answer.field() + " is not open"));
            switch (item.kind()) {
                case PICK -> {
                    Candidate candidate = item.candidates().stream()
                            .filter(proposed -> proposed.id().equals(answer.candidateId()))
                            .findFirst()
                            .orElseThrow(() -> invalid(at + ".candidateId: not one of the proposed candidates"));
                    requireStillThere(answer.field(), candidate, context);
                    b.set(answer.field(), candidate.id(), candidate.label());
                }
                case VALUE -> {
                    if (answer.value() == null || answer.value().isBlank()) {
                        throw invalid(at + ".value is required");
                    }
                    value(b, at, answer.field(), answer.value().strip(), context);
                }
                default -> throw invalid(at + ": " + answer.field()
                        + " cannot be answered here; cancel and say the command again, or enter it manually");
            }
            b.openItems.remove(item);
        }
        check(b, context);
        return b.build();
    }

    /** A picked entity must still exist under the tenant (a product must still be active). */
    private void requireStillThere(String field, Candidate candidate, Context context) {
        String name = baseName(field);
        EntityKind kind = switch (name) {
            case "customer" -> EntityKind.CUSTOMER;
            case "godown" -> EntityKind.GODOWN;
            case "product" -> EntityKind.PRODUCT;
            default -> null;
        };
        if (kind != null && repository.entity(kind, context.businessId(), UUID.fromString(candidate.id())).isEmpty()) {
            throw invalid(field + ": the chosen " + name + " is no longer available");
        }
        if (name.equals("order") && repository.order(context.businessId(), UUID.fromString(candidate.id())).isEmpty()) {
            throw invalid(field + ": the chosen order is no longer available");
        }
    }

    private void value(Proposal.Builder b, String at, String field, String raw, Context context) {
        String name = baseName(field);
        switch (name) {
            case "amount", "rate" -> {
                if (!MONEY.matcher(raw).matches() || new BigDecimal(raw).signum() <= 0) {
                    throw invalid(at + ".value: rupees like 5000 or 5000.50");
                }
                long paise = new BigDecimal(raw).movePointRight(2).longValueExact();
                b.set(field, Long.toString(paise), rupees(paise));
            }
            case "quantity" -> {
                if (!QUANTITY.matcher(raw).matches() || new BigDecimal(raw).signum() <= 0) {
                    throw invalid(at + ".value: a quantity greater than zero");
                }
                b.set(field, new BigDecimal(raw).stripTrailingZeros().toPlainString(), raw);
            }
            case "requestedDate", "promisedDate", "dispatchDate", "receivedOn", "paidOn", "chequeDate" -> {
                try {
                    LocalDate date = LocalDate.parse(raw);
                    b.set(field, date.toString(), date.toString());
                } catch (DateTimeParseException e) {
                    throw invalid(at + ".value: a date like 2026-12-01");
                }
            }
            case "reference", "chequeNumber", "bankName", "supplier" -> {
                if (raw.length() > 100) {
                    throw invalid(at + ".value: at most 100 characters");
                }
                b.set(field, raw, raw);
            }
            default -> throw invalid(at + ": " + field + " takes a candidate, not a value");
        }
    }

    // --- Spring's checks --------------------------------------------------------------------------

    /** Recomputes the open items Spring's checks raise; extraction-raised ones stay until answered. */
    void check(Proposal.Builder b, Context context) {
        b.openItems.removeIf(OpenItem::fromCheck);
        VoiceIntent intent = VoiceIntent.valueOf(b.intent);
        switch (intent) {
            case CREATE_ORDER -> {
                required(b, "customer");
                godown(b, context);
                required(b, "requestedDate");
                lines(b, context, true);
            }
            case CREATE_DISPATCH -> dispatch(b, context);
            case RECORD_CASH_RECEIPT -> {
                required(b, "customer");
                required(b, "amount");
            }
            case SUBMIT_PAYMENT_CLAIM -> {
                required(b, "customer");
                required(b, "amount");
                if (!b.settledOrOpen("method")) {
                    b.open("method", PICK, "MISSING", null, CLAIM_METHODS.stream().sorted()
                            .map(method -> new Candidate(method, method)).toList(), null, true);
                }
                String method = b.slots.containsKey("method") ? b.slots.get("method").value() : null;
                if (("UPI".equals(method) || "BANK_TRANSFER".equals(method))) {
                    required(b, "reference");
                }
            }
            case RECORD_CHEQUE -> {
                required(b, "customer");
                required(b, "amount");
                required(b, "chequeNumber");
                required(b, "chequeDate");
                required(b, "bankName");
            }
            case RECORD_STOCK_INWARD -> {
                godown(b, context);
                lines(b, context, true);
            }
            case QUERY_OUTSTANDING -> required(b, "customer");
            case QUERY_STOCK_BALANCE -> required(b, "product");
            case QUERY_ORDER_STATUS -> required(b, "order");
        }
        for (String field : PAST_ONLY) {
            Proposal.Slot slot = b.slots.get(field);
            if (slot != null && LocalDate.parse(slot.value()).isAfter(context.today())) {
                b.slots.remove(field);
                b.open(field, VALUE, "DATE_IN_FUTURE", slot.label(), List.of(), null, true);
            }
        }
    }

    private void dispatch(Proposal.Builder b, Context context) {
        String orderId = b.slots.containsKey("order") ? b.slots.get("order").value() : null;
        if (orderId == null) {
            if (b.isOpen("order")) {
                return;
            }
            required(b, "customer");
            godown(b, context);
            lines(b, context, true);
            return;
        }
        Optional<OrderEntity> order = repository.order(context.businessId(), UUID.fromString(orderId));
        if (order.isEmpty() || !Set.of("CONFIRMED", "PARTIALLY_DISPATCHED").contains(order.get().status())) {
            b.open("order", RESTATE, "ORDER_NOT_OPEN", order.map(OrderEntity::number).orElse(null), List.of(), null,
                    true);
            return;
        }
        b.set("customer", order.get().customerId().toString(), order.get().customerName());
        lines(b, context, false);
        for (int i = 0; i < b.items; i++) {
            String product = b.slots.containsKey("items[" + i + "].product")
                    ? b.slots.get("items[" + i + "].product").value() : null;
            if (product != null && repository.orderLine(order.get().id(), UUID.fromString(product)).isEmpty()) {
                b.open("items[" + i + "].product", RESTATE, "NOT_ON_ORDER", b.slots.get("items[" + i + "].product")
                        .label(), List.of(), null, true);
            }
        }
    }

    /** Each line needs a product, a quantity and a unit the product is counted in. */
    private void lines(Proposal.Builder b, Context context, boolean atLeastOne) {
        if (atLeastOne && b.items == 0) {
            b.open("items", RESTATE, "MISSING", null, List.of(), null, true);
            return;
        }
        for (int i = 0; i < b.items; i++) {
            String prefix = "items[" + i + "].";
            if (!b.settledOrOpen(prefix + "product")) {
                b.open(prefix + "product", RESTATE, "MISSING", null, List.of(), null, true);
            }
            required(b, prefix + "quantity");
            Proposal.Slot product = b.slots.get(prefix + "product");
            if (product == null || b.isOpen(prefix + "unit")) {
                continue;
            }
            ProductEntity entity = repository.product(context.businessId(), UUID.fromString(product.value()))
                    .orElse(null);
            if (entity == null) {
                continue;
            }
            List<Candidate> units = entity.units().stream().map(unit -> new Candidate(unit, unit)).toList();
            Proposal.Slot unit = b.slots.get(prefix + "unit");
            if (unit == null) {
                b.open(prefix + "unit", PICK, "CONFIRM_UNIT", null, units, entity.baseUnit(), true);
            } else {
                Optional<String> match = entity.units().stream()
                        .filter(known -> known.equalsIgnoreCase(unit.value())).findFirst();
                if (match.isPresent()) {
                    b.set(prefix + "unit", match.get(), match.get());
                } else {
                    b.slots.remove(prefix + "unit");
                    b.open(prefix + "unit", PICK, "UNIT_NOT_FOR_PRODUCT", unit.value(), units, entity.baseUnit(), true);
                }
            }
        }
    }

    /** A godown is needed: the only one of the business, or a pick among them. */
    private void godown(Proposal.Builder b, Context context) {
        if (b.settledOrOpen("godown")) {
            return;
        }
        List<Entity> godowns = repository.containing(EntityKind.GODOWN, context.businessId(), "%", CANDIDATES_MAX + 1);
        if (godowns.size() == 1) {
            b.set("godown", godowns.getFirst().id().toString(), godowns.getFirst().name());
        } else {
            b.open("godown", PICK, "MISSING", null, candidates(godowns), null, true);
        }
    }

    /** An entity the member did not mention must be said again; a missing value can be given. */
    private static void required(Proposal.Builder b, String field) {
        if (b.settledOrOpen(field)) {
            return;
        }
        String name = baseName(field);
        boolean entity = Set.of("customer", "product", "order").contains(name);
        b.open(field, entity ? RESTATE : VALUE, "MISSING", null, List.of(), null, true);
    }

    // --- extraction parts -------------------------------------------------------------------------

    private void entity(Proposal.Builder b, Context context, EntityKind kind, String field, Mention mention,
            Map<String, Ambiguity> unclear) {
        if (mention == null) {
            return;
        }
        Ambiguity ambiguity = unclear.get(field);
        String heard = mention.latin() != null ? mention.text() + " (" + mention.latin() + ")" : mention.text();
        if (ambiguity != null) {
            Map<UUID, Entity> named = new LinkedHashMap<>();
            for (String hint : ambiguity.candidates() == null ? List.<String>of() : ambiguity.candidates()) {
                repository.byName(kind, context.businessId(), SearchText.normalize(hint))
                        .forEach(entity -> named.putIfAbsent(entity.id(), entity));
            }
            List<Entity> candidates = named.isEmpty() ? search(kind, context, mention) : List.copyOf(named.values());
            b.open(field, PICK, ambiguity.reason(), heard, candidates(candidates), null, false);
            return;
        }
        List<Entity> matches = List.of();
        if (mention.matchedHint() != null) {
            matches = repository.byName(kind, context.businessId(), SearchText.normalize(mention.matchedHint()));
        }
        if (matches.size() != 1) {
            Map<UUID, Entity> found = new LinkedHashMap<>();
            for (String words : spoken(mention)) {
                String normalized = SearchText.normalize(words);
                repository.byName(kind, context.businessId(), normalized).forEach(e -> found.putIfAbsent(e.id(), e));
                repository.byAlias(kind, context.businessId(), normalized).forEach(e -> found.putIfAbsent(e.id(), e));
            }
            matches = List.copyOf(found.values());
        }
        if (matches.size() == 1) {
            b.set(field, matches.getFirst().id().toString(), matches.getFirst().name());
        } else if (matches.isEmpty()) {
            b.open(field, PICK, "NOT_FOUND", heard, candidates(search(kind, context, mention)), null, false);
        } else {
            b.open(field, PICK, "MULTIPLE_MATCHES", heard, candidates(matches), null, false);
        }
    }

    private List<Entity> search(EntityKind kind, Context context, Mention mention) {
        Map<UUID, Entity> found = new LinkedHashMap<>();
        for (String words : spoken(mention)) {
            repository.containing(kind, context.businessId(), SearchText.containsPattern(SearchText.normalize(words)),
                    CANDIDATES_MAX).forEach(entity -> found.putIfAbsent(entity.id(), entity));
        }
        return found.values().stream().limit(CANDIDATES_MAX).toList();
    }

    /** The order a dispatch or a status query points at: by number, else by customer (and date). */
    private void order(Proposal.Builder b, Context context, OrderReference reference, Map<String, Ambiguity> unclear,
            boolean openOnly) {
        if (reference == null) {
            return;
        }
        String heard = reference.orderNumberMention() != null ? reference.orderNumberMention()
                : reference.customerMention() != null ? reference.customerMention().text() : null;
        Ambiguity ambiguity = unclear.get("order");
        List<OrderEntity> matches = new ArrayList<>();
        if (reference.orderNumberMention() != null) {
            orderNumber(reference.orderNumberMention())
                    .flatMap(number -> repository.orderByNumber(context.businessId(), number))
                    .ifPresent(matches::add);
        }
        if (matches.isEmpty() && reference.customerMention() != null) {
            Proposal.Builder probe = new Proposal.Builder(b.intent);
            entity(probe, context, EntityKind.CUSTOMER, "customer", reference.customerMention(), Map.of());
            if (probe.slots.containsKey("customer")) {
                LocalDate placedOn = VoiceDates.resolve(reference.date(), context.captureDate());
                matches.addAll(repository.ordersOf(context.businessId(),
                        UUID.fromString(probe.slots.get("customer").value()), placedOn, context.timezone(), openOnly));
            }
        }
        if (matches.size() == 1 && ambiguity == null) {
            OrderEntity order = matches.getFirst();
            b.set("order", order.id().toString(), orderLabel(order));
        } else {
            b.open("order", PICK, ambiguity != null ? ambiguity.reason()
                            : matches.isEmpty() ? "NOT_FOUND" : "MULTIPLE_MATCHES", heard,
                    matches.stream().limit(CANDIDATES_MAX)
                            .map(order -> new Candidate(order.id().toString(), orderLabel(order))).toList(),
                    null, false);
        }
    }

    private void items(Proposal.Builder b, Context context, List<LineItem> items, Map<String, Ambiguity> unclear,
            boolean withRate) {
        List<LineItem> lines = items == null ? List.of() : items;
        b.items = lines.size();
        for (int i = 0; i < lines.size(); i++) {
            LineItem line = lines.get(i);
            String prefix = "items[" + i + "].";
            entity(b, context, EntityKind.PRODUCT, prefix + "product", line.productMention(), unclear);
            if (unclear.containsKey(prefix + "quantity")) {
                openUnclear(b, prefix + "quantity", unclear);
            } else if (line.quantity() != null) {
                b.set(prefix + "quantity", new BigDecimal(line.quantity()).stripTrailingZeros().toPlainString(),
                        line.quantity());
            }
            // An unclear or unsupported unit is left unset: the unit check offers the product's units.
            if (line.unit() != null && !unclear.containsKey(prefix + "unit")) {
                b.set(prefix + "unit", line.unit(), line.unit());
            }
            if (withRate) {
                money(b, prefix + "rate", line.rate(), unclear);
            }
        }
    }

    private static void money(Proposal.Builder b, String field, String rupees, Map<String, Ambiguity> unclear) {
        if (unclear.containsKey(field)) {
            openUnclear(b, field, unclear);
        } else if (rupees != null) {
            long paise = new BigDecimal(rupees).movePointRight(2).longValueExact();
            b.set(field, Long.toString(paise), rupees(paise));
        }
    }

    private static void date(Proposal.Builder b, Context context, String field, DateExpr expr,
            Map<String, Ambiguity> unclear) {
        if (unclear.containsKey(field)) {
            openUnclear(b, field, unclear);
            return;
        }
        if (expr == null) {
            return;
        }
        LocalDate date = VoiceDates.resolve(expr, context.captureDate());
        if (date == null) {
            b.open(field, VALUE, "DATE_UNCLEAR", expr.raw(), List.of(), null, false);
        } else {
            b.set(field, date.toString(), expr.raw() + " → " + date);
        }
    }

    private static void text(Proposal.Builder b, String field, String value, Map<String, Ambiguity> unclear) {
        if (unclear.containsKey(field)) {
            openUnclear(b, field, unclear);
        } else if (value != null && !value.isBlank()) {
            String text = value.strip();
            b.set(field, text.length() > 100 ? text.substring(0, 100) : text, text);
        }
    }

    private static void openUnclear(Proposal.Builder b, String field, Map<String, Ambiguity> unclear) {
        Ambiguity ambiguity = unclear.get(field);
        b.open(field, VALUE, ambiguity.reason(), ambiguity.mention(), List.of(), null, false);
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** The Spring slot of a contract field path: {@code items[0].productMention} → {@code items[0].product}. */
    static String fieldOf(String path) {
        String prefix = "";
        String rest = path;
        Matcher item = ITEM_PATH.matcher(path);
        if (item.matches()) {
            prefix = item.group(1) + ".";
            rest = item.group(2);
        }
        String root = rest.split("[.\\[]", 2)[0];
        String name = switch (root) {
            case "customerMention" -> "customer";
            case "godownMention" -> "godown";
            case "productMention" -> "product";
            case "orderReference" -> "order";
            case "referenceMention" -> "reference";
            case "chequeNumberMention" -> "chequeNumber";
            case "bankMention" -> "bankName";
            case "supplierMention" -> "supplier";
            case "receivedDate" -> "receivedOn";
            case "claimedDate" -> "paidOn";
            default -> root;
        };
        return prefix + name;
    }

    /** {@code items[2].unit} → {@code unit}. */
    static String baseName(String field) {
        Matcher item = ITEM_FIELD.matcher(field);
        return item.matches() ? item.group(2) : field;
    }

    /** "SO-000012", "12" or "so 12" → SO-000012. */
    static Optional<String> orderNumber(String spoken) {
        String digits = spoken.replaceAll("[^0-9]", "");
        if (digits.isEmpty() || digits.length() > 9) {
            return Optional.empty();
        }
        return Optional.of("SO-%06d".formatted(Long.parseLong(digits)));
    }

    private static List<String> spoken(Mention mention) {
        List<String> words = new ArrayList<>();
        words.add(mention.text());
        if (mention.latin() != null && !mention.latin().equals(mention.text())) {
            words.add(mention.latin());
        }
        return words;
    }

    private static List<Candidate> candidates(List<Entity> entities) {
        return entities.stream().limit(CANDIDATES_MAX)
                .map(entity -> new Candidate(entity.id().toString(), entity.name())).toList();
    }

    private static String orderLabel(OrderEntity order) {
        return (order.number() == null ? "Draft order" : order.number()) + " · " + order.customerName() + " · "
                + order.requestedDate();
    }

    static String rupees(long paise) {
        return "₹" + BigDecimal.valueOf(paise).movePointLeft(2).toPlainString();
    }

    private static <T> T read(JsonNode fields, Class<T> type) {
        return ExtractionContract.STRICT.treeToValue(fields, type);
    }

    static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

}
