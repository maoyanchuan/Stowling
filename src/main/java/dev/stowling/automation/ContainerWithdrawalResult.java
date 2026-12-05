package dev.stowling.automation;

import java.util.Map;
import java.util.Objects;

public record ContainerWithdrawalResult(
        ContainerTransferState state,
        String message,
        Map<String, Integer> withdrawn,
        boolean matchingItemsRemain,
        Map<String, Integer> unconfirmed,
        java.util.Optional<ContainerStockSnapshot> observedStock
) {
    public ContainerWithdrawalResult(ContainerTransferState state, String message,
            Map<String, Integer> withdrawn, boolean matchingItemsRemain) {
        this(state, message, withdrawn, matchingItemsRemain, Map.of());
    }

    public ContainerWithdrawalResult(ContainerTransferState state, String message,
            Map<String, Integer> withdrawn, boolean matchingItemsRemain, Map<String, Integer> unconfirmed) {
        this(state, message, withdrawn, matchingItemsRemain, unconfirmed, java.util.Optional.empty());
    }

    public ContainerWithdrawalResult {
        state = Objects.requireNonNull(state, "state");
        message = Objects.requireNonNull(message, "message");
        unconfirmed = Map.copyOf(unconfirmed);
        withdrawn = Map.copyOf(Objects.requireNonNull(withdrawn, "withdrawn"));
    }

    public static ContainerWithdrawalResult pending(String message) {
        return new ContainerWithdrawalResult(
                ContainerTransferState.PENDING,
                message,
                Map.of(),
                false
        );
    }

    public static ContainerWithdrawalResult succeeded(
            String message,
            Map<String, Integer> withdrawn,
            boolean matchingItemsRemain
    ) {
        return new ContainerWithdrawalResult(
                ContainerTransferState.SUCCEEDED,
                message,
                withdrawn,
                matchingItemsRemain
        );
    }

    public static ContainerWithdrawalResult failed(
            String message,
            Map<String, Integer> withdrawn,
            boolean matchingItemsRemain
    ) {
        return new ContainerWithdrawalResult(
                ContainerTransferState.FAILED,
                message,
                withdrawn,
                matchingItemsRemain
        );
    }
}
