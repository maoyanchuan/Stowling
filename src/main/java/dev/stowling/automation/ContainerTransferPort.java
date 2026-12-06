package dev.stowling.automation;

import java.util.Map;

public interface ContainerTransferPort {
    ContainerTransferResult startDeposit(
            ContainerTarget target,
            Map<String, Integer> items
    );

    default ContainerTransferResult startDeposit(
            ContainerTarget target,
            Map<String, Integer> items,
            boolean tightApproach
    ) {
        return startDeposit(target, items);
    }

    default ContainerTransferResult startCollectedCacheDeposit(
            ContainerTarget target, Map<String, Integer> items) {
        return startDeposit(target, items);
    }

    /** Allows consecutive fixed batches to reuse the same open pickup cache. */
    default ContainerTransferResult startPickupCacheDeposit(ContainerTarget target,
            Map<String, Integer> items) {
        return startCollectedCacheDeposit(target, items);
    }

    default void finishPickupCacheDeposit() {
        cancelDeposit();
    }

    /** Reads capacity from the confirmed open cache, without opening another container. */
    default boolean isPickupCacheFull(ContainerTarget target) {
        return false;
    }

    ContainerTransferResult pollDeposit();

    /** Called on the client tick. An issued opening or transfer still needs its normal settlement. */
    default boolean cancelApproach() { return false; }

    void cancelDeposit();
}
