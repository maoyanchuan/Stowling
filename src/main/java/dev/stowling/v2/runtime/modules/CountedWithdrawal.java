package dev.stowling.v2.runtime.modules;

import java.util.Map;
import java.util.Set;

/** One physical container, with a shared item count across matching component variants. */
public record CountedWithdrawal(String itemId, int count, boolean edibleOnly, boolean stopAfterBatch) {
    public record Receipt(Map<String, Integer> items, Set<Integer> inventorySlots,
            int remaining, Map<String, Integer> unconfirmed) {
        public Receipt {
            items = Map.copyOf(items);
            inventorySlots = Set.copyOf(inventorySlots);
            unconfirmed = Map.copyOf(unconfirmed);
        }
    }
}
