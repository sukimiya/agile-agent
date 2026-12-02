package io.github.sukimiya.agileagent.memory.dream;

import java.util.List;

/**
 * What one opportunity shows the model: experiences under consideration, the derived index, L1 items, and the
 * inventory overview (possibly cut in this input only). Nothing here is a list of merges or deletes to perform.
 */
public record AutoDreamMaterials(List<Experience> experiences, List<IndexView> index, List<ItemView> items,
        List<ClosedItem> closedItems, String overviewForPrompt, boolean overviewInputCut) {

    public AutoDreamMaterials {
        experiences = experiences == null ? List.of() : List.copyOf(experiences);
        index = index == null ? List.of() : List.copyOf(index);
        items = items == null ? List.of() : List.copyOf(items);
        closedItems = closedItems == null ? List.of() : List.copyOf(closedItems);
    }

    public record Experience(String messageId, String sourceType, String role, String text) {}

    public record IndexView(String chunkId, String turnId, String sourceTypes, String entities, String note,
            String content) {}

    public record ItemView(String id, long revision, String itemType, String assertion, String status,
            String content) {}

    /** A forgotten or deleted item. Its content is not repeated, so the opportunity does not hand it back. */
    public record ClosedItem(String id, String status) {}
}
