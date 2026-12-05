package dev.stowling.v2.model;

import java.util.Set;

public record TaskStorageExperiments(boolean confirmedOverflowHandoff, boolean drainUnstackableOnStop,
        boolean verifyCleanupRetry, boolean checkPartialBoxDimension, boolean stopFoodAfterBatch) {
    public static final TaskStorageExperiments OFF = new TaskStorageExperiments(false, false, false, false, false);
    public static final Set<String> FIELDS = Set.of("confirmedOverflowHandoff", "drainUnstackableOnStop",
            "verifyCleanupRetry", "checkPartialBoxDimension", "stopFoodAfterBatch");
}
