package dev.stowling.backpack;

import java.util.LinkedHashMap;
import java.util.Map;

/** Confirmed quantities attributed to one owner. Item variants retain their exact keys. */
public final class BackpackLedger {
    private final Map<String, Integer> items = new LinkedHashMap<>();

    public synchronized Map<String, Integer> items() {
        return Map.copyOf(items);
    }

    public synchronized void recordReceived(String itemKey, int count) {
        if (itemKey == null || itemKey.isBlank() || count <= 0) {
            throw new IllegalArgumentException("入账需要物品和正数数量");
        }
        items.merge(itemKey.trim(), count, Math::addExact);
    }

    /** Returns the part of the confirmed outgoing quantity that belonged to this ledger. */
    public synchronized int recordRemoved(String itemKey, int count) {
        if (itemKey == null || itemKey.isBlank() || count < 0) {
            throw new IllegalArgumentException("扣账需要物品和非负数量");
        }
        String key = itemKey.trim();
        int held = items.getOrDefault(key, 0);
        int removed = Math.min(held, count);
        if (held == removed) {
            items.remove(key);
        } else {
            items.put(key, held - removed);
        }
        return removed;
    }
}
