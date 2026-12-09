package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.WithdrawalPlacement;
import java.util.Map;
import java.util.Set;

/** One physical container, with a shared item count across matching component variants. */
public record CountedWithdrawal(String itemId, int count, boolean edibleOnly, boolean stopAfterBatch,
        WithdrawalPlacement placement) {
    public CountedWithdrawal(String itemId, int count, boolean edibleOnly, boolean stopAfterBatch) {
        this(itemId, count, edibleOnly, stopAfterBatch, WithdrawalPlacement.CARGO);
    }

    public record Receipt(Map<String, Integer> items, Set<Integer> inventorySlots,
            int remaining, Map<String, Integer> unconfirmed) {
        public Receipt {
            items = Map.copyOf(items);
            inventorySlots = Set.copyOf(inventorySlots);
            unconfirmed = Map.copyOf(unconfirmed);
        }
    }
}
