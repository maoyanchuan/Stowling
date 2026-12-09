package dev.stowling.automation;

import java.util.Set;
import java.util.List;

public interface ContainerWithdrawalPort {
    ContainerWithdrawalResult startWithdrawal(
            ContainerTarget target,
            Set<String> matchingItemIds
    );

    default ContainerWithdrawalResult startWithdrawal(ContainerTarget target, Set<String> matchingItemIds,
            WithdrawalPlacement placement) {
        if (placement == WithdrawalPlacement.CARGO) return startWithdrawal(target, matchingItemIds);
        throw new UnsupportedOperationException("当前取出接口不支持快捷栏优先");
    }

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

    /** Called on the client tick. An issued opening or transfer still needs its normal settlement. */
    default boolean cancelApproach() { return false; }

    void cancelWithdrawal();
}
