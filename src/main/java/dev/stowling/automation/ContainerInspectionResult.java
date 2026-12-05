package dev.stowling.automation;

import java.util.Objects;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

public record ContainerInspectionResult(
        ContainerTransferState state,
        Set<String> itemIds,
        String message,
        java.util.Optional<java.util.Map<String, Integer>> observedStock
) {
    public ContainerInspectionResult(ContainerTransferState state, Set<String> itemIds, String message) {
        this(state, itemIds, message, java.util.Optional.empty());
    }

    public ContainerInspectionResult {
        observedStock = observedStock.map(java.util.Map::copyOf);
        state = Objects.requireNonNull(state, "state");
        itemIds = Collections.unmodifiableSet(new LinkedHashSet<>(
                Objects.requireNonNull(itemIds, "itemIds")));
        message = Objects.requireNonNull(message, "message");
    }

    public static ContainerInspectionResult pending(String message) {
        return new ContainerInspectionResult(
                ContainerTransferState.PENDING,
                Set.of(),
                message
        );
    }

    public static ContainerInspectionResult success(
            String message,
            Set<String> itemIds
    ) {
        return new ContainerInspectionResult(
                ContainerTransferState.SUCCEEDED,
                itemIds,
                message
        );
    }

    public static ContainerInspectionResult failed(String message) {
        return new ContainerInspectionResult(
                ContainerTransferState.FAILED,
                Set.of(),
                message
        );
    }
}
