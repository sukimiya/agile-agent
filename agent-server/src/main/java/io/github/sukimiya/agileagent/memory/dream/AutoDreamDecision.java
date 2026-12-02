package io.github.sukimiya.agileagent.memory.dream;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The model's decision for one opportunity. {@link Kind#NO_CHANGE} is a completed decision: any write fields
 * on that object are ignored. A missing or unreadable object is {@link InvalidOutputException} and is not
 * treated as "no change".
 */
public record AutoDreamDecision(Kind kind, String overview, List<ItemWrite> items, List<IndexNote> indexNotes) {

    public enum Kind {
        NO_CHANGE,
        WRITE
    }

    /** One derived L1 write. {@code targetItemId} null creates an item; otherwise it updates that item. */
    public record ItemWrite(String itemType, String content, String assertion, List<String> sourceMessageIds,
            String targetItemId, Long expectedRevision) {}

    /** A note on an existing derived chunk. It does not replace the chunk's original text. */
    public record IndexNote(String chunkId, String note) {}

    public static final class InvalidOutputException extends IllegalArgumentException {
        public InvalidOutputException(String message) {
            super(message);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    public AutoDreamDecision {
        items = items == null ? List.of() : List.copyOf(items);
        indexNotes = indexNotes == null ? List.of() : List.copyOf(indexNotes);
    }

    public static AutoDreamDecision parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidOutputException("empty autodream output");
        }
        JsonNode node;
        try {
            node = JSON.readTree(raw.trim());
        } catch (Exception e) {
            throw new InvalidOutputException("autodream output is not JSON");
        }
        if (!node.isObject()) {
            throw new InvalidOutputException("autodream output must be a JSON object");
        }
        String decision = node.path("decision").asText("").trim().toUpperCase(Locale.ROOT);
        if ("NO_CHANGE".equals(decision)) {
            return new AutoDreamDecision(Kind.NO_CHANGE, null, List.of(), List.of());
        }
        if (!"WRITE".equals(decision)) {
            throw new InvalidOutputException("autodream decision must be NO_CHANGE or WRITE");
        }
        String overview = textOrNull(node.get("overview"));
        var items = new ArrayList<ItemWrite>();
        var itemNode = node.get("items");
        if (itemNode != null && !itemNode.isNull()) {
            if (!itemNode.isArray()) {
                throw new InvalidOutputException("items must be an array");
            }
            for (JsonNode el : itemNode) {
                if (!el.isObject()) {
                    throw new InvalidOutputException("item write must be an object");
                }
                var sources = new ArrayList<String>();
                var sourceNode = el.get("sourceMessageIds");
                if (sourceNode != null && sourceNode.isArray()) {
                    for (JsonNode id : sourceNode) {
                        if (id.isTextual() && !id.asText().isBlank()) {
                            sources.add(id.asText());
                        }
                    }
                }
                Long revision = el.hasNonNull("expectedRevision") && el.get("expectedRevision").canConvertToLong()
                        ? el.get("expectedRevision").asLong() : null;
                items.add(new ItemWrite(textOrNull(el.get("itemType")), textOrNull(el.get("content")),
                        textOrNull(el.get("assertion")), List.copyOf(sources), textOrNull(el.get("targetItemId")),
                        revision));
            }
        }
        var notes = new ArrayList<IndexNote>();
        var noteNode = node.get("indexNotes");
        if (noteNode != null && !noteNode.isNull()) {
            if (!noteNode.isArray()) {
                throw new InvalidOutputException("indexNotes must be an array");
            }
            for (JsonNode el : noteNode) {
                if (!el.isObject()) {
                    throw new InvalidOutputException("index note must be an object");
                }
                notes.add(new IndexNote(textOrNull(el.get("chunkId")), textOrNull(el.get("note"))));
            }
        }
        return new AutoDreamDecision(Kind.WRITE, overview, items, notes);
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String text = node.asText(null);
        return text == null || text.isBlank() ? null : text;
    }
}
