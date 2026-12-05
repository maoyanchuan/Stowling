package dev.stowling.automation;

import java.util.Set;
import java.util.List;

public interface ContainerWithdrawalPort {
    default ContainerWithdrawalPort withOnDemandHand() {
        return this;
    }

    ContainerWithdrawalResult startWithdrawal(
            ContainerTarget target,
            Set<String> matchingItemIds
    );

    ContainerWithdrawalResult pollWithdrawal();

    default ContainerWithdrawalResult startClassificationBatch(
            ContainerTarget target, Set<String> matchingItemIds) {
        return startWithdrawal(target, matchingItemIds);
    }

    default ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories) {
        return startClassificationBatch(target, matchingItemIds);
    }

    default ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories, List<String> itemOrder) {
        return startClassificationBatch(target, matchingItemIds, fullBoxCategories);
    }

    default ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories, List<String> itemOrder,
            int stackLimit) {
        return startClassificationBatch(target, matchingItemIds, fullBoxCategories, itemOrder);
    }

    default ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories, List<String> itemOrder,
            int stackLimit, boolean tightApproach) {
        return startClassificationBatch(target, matchingItemIds, fullBoxCategories, itemOrder,
                stackLimit);
    }

    default ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories, List<String> itemOrder,
            int stackLimit, boolean tightApproach, boolean independentClassification) {
        return startClassificationBatch(target, matchingItemIds, fullBoxCategories, itemOrder,
                stackLimit, tightApproach);
    }

    /** Called on the client tick. An issued opening or transfer still needs its normal settlement. */
    default boolean cancelApproach() { return false; }

    void cancelWithdrawal();
}
