package dev.stowling.automation;

import dev.stowling.domain.BlockPosition;
import java.util.Map;
import java.util.Objects;

public record ContainerTransferResult(
        ContainerTransferState state,
        String message,
        Map<String, Integer> remaining,
        Map<String, Integer> transferred,
        Map<String, Integer> unconfirmed,
        java.util.Optional<ContainerStockSnapshot> observedStock,
        BlockPosition unreachableTarget
) {
    public ContainerTransferResult(ContainerTransferState state, String message, Map<String, Integer> remaining,
            Map<String, Integer> transferred, Map<String, Integer> unconfirmed,
            java.util.Optional<ContainerStockSnapshot> observedStock) {
        this(state, message, remaining, transferred, unconfirmed, observedStock, null);
    }

    public ContainerTransferResult(ContainerTransferState state, String message,
            Map<String, Integer> remaining, Map<String, Integer> transferred) {
        this(state, message, remaining, transferred, Map.of());
    }

    public ContainerTransferResult(ContainerTransferState state, String message,
            Map<String, Integer> remaining) {
        this(state, message, remaining, Map.of());
    }

    public ContainerTransferResult(ContainerTransferState state, String message, Map<String, Integer> remaining,
            Map<String, Integer> transferred, Map<String, Integer> unconfirmed) {
        this(state, message, remaining, transferred, unconfirmed, java.util.Optional.empty());
    }

    public Map<String, Integer> confirmedUnmoved() {
        var unmoved = new java.util.LinkedHashMap<>(remaining);
        unconfirmed.forEach((key, count) -> unmoved.computeIfPresent(key, (ignored, left) ->
                left > count ? left - count : null));
        return Map.copyOf(unmoved);
    }

    public ContainerTransferResult {
        transferred = Map.copyOf(transferred);
        unconfirmed = Map.copyOf(unconfirmed);
        state = Objects.requireNonNull(state, "state");
        message = Objects.requireNonNull(message, "message");
        remaining = Map.copyOf(Objects.requireNonNull(remaining, "remaining"));
    }

    public static ContainerTransferResult pending(
            String message,
            Map<String, Integer> remaining
    ) {
        return new ContainerTransferResult(
                ContainerTransferState.PENDING,
                message,
                remaining
        );
    }

    public static ContainerTransferResult succeeded(
            String message,
            Map<String, Integer> remaining
    ) {
        return new ContainerTransferResult(
                ContainerTransferState.SUCCEEDED,
                message,
                remaining
        );
    }

    public static ContainerTransferResult succeeded(String message, Map<String, Integer> remaining,
            Map<String, Integer> transferred) {
        return new ContainerTransferResult(ContainerTransferState.SUCCEEDED, message, remaining, transferred);
    }

    public static ContainerTransferResult failed(
            String message,
            Map<String, Integer> remaining
    ) {
        return new ContainerTransferResult(
                ContainerTransferState.FAILED,
                message,
                remaining
        );
    }
}
