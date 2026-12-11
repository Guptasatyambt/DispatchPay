package org.myorg.dispatchpay.voice;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Spring's resolved proposal for one voice command revision: named slots holding tenant ids, paise,
 * calendar dates and texts, and the open items the member still has to choose or say. Only a proposal
 * without open items can be confirmed; confirming executes exactly these slots.
 *
 * <p>Slot names: {@code customer}, {@code godown}, {@code product}, {@code order} (ids);
 * {@code items[i].product}, {@code items[i].quantity}, {@code items[i].unit}, {@code items[i].rate};
 * {@code amount} and rates in paise; dates ISO ({@code requestedDate}, {@code promisedDate},
 * {@code dispatchDate}, {@code receivedOn}, {@code paidOn}, {@code chequeDate}); {@code method};
 * texts {@code reference}, {@code chequeNumber}, {@code bankName}, {@code supplier}.
 *
 * @param items how many line items the command names
 */
public record Proposal(String intent, Map<String, Slot> slots, List<OpenItem> openItems, int items) {

    public Proposal {
        slots = new TreeMap<>(slots);
        openItems = List.copyOf(openItems);
    }

    /** @param label how the value reads to the member (a name, "kal → 2026-12-12", "₹5,000.00") */
    public record Slot(String value, String label) {
    }

    /**
     * Something the member must settle before confirming.
     *
     * @param kind       {@code PICK}: choose one of {@code candidates}; {@code VALUE}: say or type a value;
     *                   {@code RESTATE}: cannot be fixed here, cancel and speak again or enter manually
     * @param reason     why it is open, e.g. {@code MULTIPLE_MATCHES}, {@code NOT_FOUND}, {@code MISSING},
     *                   {@code CONFIRM_UNIT}, or the extraction's ambiguity reason
     * @param mention    the words heard, if any
     * @param suggested  a candidate id offered first (e.g. the product's base unit)
     * @param fromCheck  raised by Spring's checks of the slots (recomputed on every revision), not by
     *                   the extraction
     */
    public record OpenItem(String field, String kind, String reason, String mention, List<Candidate> candidates,
            String suggested, boolean fromCheck) {
    }

    public record Candidate(String id, String label) {
    }

    boolean ready() {
        return openItems.isEmpty();
    }

    String value(String field) {
        Slot slot = slots.get(field);
        return slot == null ? null : slot.value();
    }

    boolean has(String field) {
        return slots.containsKey(field);
    }

    boolean open(String field) {
        return openItems.stream().anyMatch(item -> item.field().equals(field));
    }

    /** A mutable copy for building the next revision. */
    Builder toBuilder() {
        return new Builder(intent, slots, openItems, items);
    }

    static final class Builder {

        final String intent;
        final Map<String, Slot> slots;
        final List<OpenItem> openItems;
        int items;

        Builder(String intent, Map<String, Slot> slots, List<OpenItem> openItems, int items) {
            this.intent = intent;
            this.slots = new TreeMap<>(slots);
            this.openItems = new ArrayList<>(openItems);
            this.items = items;
        }

        Builder(String intent) {
            this(intent, Map.of(), List.of(), 0);
        }

        void set(String field, String value, String label) {
            slots.put(field, new Slot(value, label));
        }

        void open(String field, String kind, String reason, String mention, List<Candidate> candidates,
                String suggested, boolean fromCheck) {
            if (openItems.stream().noneMatch(item -> item.field().equals(field))) {
                openItems.add(new OpenItem(field, kind, reason, mention, List.copyOf(candidates), suggested,
                        fromCheck));
            }
        }

        boolean isOpen(String field) {
            return openItems.stream().anyMatch(item -> item.field().equals(field));
        }

        boolean settledOrOpen(String field) {
            return slots.containsKey(field) || openItems.stream().anyMatch(item -> item.field().equals(field));
        }

        Proposal build() {
            return new Proposal(intent, slots, openItems, items);
        }
    }
}
