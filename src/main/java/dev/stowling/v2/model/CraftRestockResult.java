package dev.stowling.v2.model;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Confirmed box counts and item counts for the most recent completed run of a restock task. */
public record CraftRestockResult(UUID runId, long finishedAtEpochMilli, String summary,
        Map<String, Integer> restockedBoxes, boolean usedMultiLevelCrafting, boolean reachedBoxLimit,
        int reusedSourceBoxes, Destinations surplus, Destinations byproducts, List<SkippedTarget> skippedTargets,
        Map<String, Integer> restockedItems, List<TargetNote> targetNotes, Map<String, String> itemNames) {
    public CraftRestockResult(UUID runId, long finishedAtEpochMilli, String summary, Map<String, Integer> restockedBoxes,
            boolean usedMultiLevelCrafting, boolean reachedBoxLimit, int reusedSourceBoxes, Destinations surplus,
            Destinations byproducts, List<SkippedTarget> skippedTargets, Map<String, Integer> restockedItems,
            List<TargetNote> targetNotes) {
        this(runId, finishedAtEpochMilli, summary, restockedBoxes, usedMultiLevelCrafting, reachedBoxLimit,
                reusedSourceBoxes, surplus, byproducts, skippedTargets, restockedItems, targetNotes, Map.of());
    }

    public CraftRestockResult(UUID runId, long finishedAtEpochMilli, String summary, Map<String, Integer> restockedBoxes,
            boolean usedMultiLevelCrafting, boolean reachedBoxLimit, int reusedSourceBoxes, Destinations surplus,
            Destinations byproducts, List<SkippedTarget> skippedTargets) {
        this(runId, finishedAtEpochMilli, summary, restockedBoxes, usedMultiLevelCrafting, reachedBoxLimit,
                reusedSourceBoxes, surplus, byproducts, skippedTargets, Map.of(), List.of());
    }
    public record TargetNote(UUID categoryZoneId, String itemId, String message) {}

    public CraftRestockResult {
        itemNames = itemNames == null ? Map.of() : Map.copyOf(itemNames);
        restockedItems = restockedItems == null ? Map.of() : Map.copyOf(restockedItems);
        targetNotes = targetNotes == null ? List.of() : List.copyOf(targetNotes);
        restockedBoxes = Map.copyOf(restockedBoxes);
        skippedTargets = List.copyOf(skippedTargets);
    }

    public record Destinations(Map<String, Integer> target, Map<String, Integer> robotWarehouse,
            Map<String, Integer> overflow, Map<String, Integer> inventory, Map<String, Integer> sources) {
        public Destinations(Map<String, Integer> target, Map<String, Integer> robotWarehouse,
                Map<String, Integer> overflow, Map<String, Integer> inventory) {
            this(target, robotWarehouse, overflow, inventory, Map.of());
        }
        public Destinations {
            sources = sources == null ? Map.of() : Map.copyOf(sources);
            target = Map.copyOf(target);
            robotWarehouse = Map.copyOf(robotWarehouse);
            overflow = Map.copyOf(overflow);
            inventory = Map.copyOf(inventory);
        }
    }

    public record SkippedTarget(UUID categoryZoneId, String itemId, String reason) {}
}
