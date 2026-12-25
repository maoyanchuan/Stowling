package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import java.util.List;

/** A transient view of actual cells. No world observation is accepted from the editor. */
public record SupportBlockSelection(boolean supportSelectionAvailable, String dimension, String problem,
        List<Item> items) {
    public record Item(String itemId, boolean ignoreAsSupport, String dimension, BlockPosition selectedPosition,
            List<Candidate> candidates, String problem, String conflictNote, boolean stale) {}

    public record Candidate(BlockPosition position, int sliceIndex, String columnLabel,
            List<BlockPosition> storagePositions, List<String> displayItems, boolean available, String reason) {}
}
