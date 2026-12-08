package dev.stowling.automation;

import java.util.List;
import java.util.Map;

public record PlayerInventorySlot(
        int index, String key, String icon, int count, int maxCount,
        List<String> tooltip, int remainingDurability, int maxDurability,
        Map<String, Integer> boxContents
) {
    public PlayerInventorySlot(int index, String key, String icon, int count, int maxCount,
            List<String> tooltip, int remainingDurability, int maxDurability) {
        this(index, key, icon, count, maxCount, tooltip, remainingDurability, maxDurability, null);
    }

    public static PlayerInventorySlot empty(int index) {
        return new PlayerInventorySlot(index, "", "", 0, 64, List.of(), 0, 0);
    }

    public PlayerInventorySlot {
        tooltip = List.copyOf(tooltip);
        // A missing observation is distinct from a box observed to be empty.
        boxContents = boxContents == null ? null : Map.copyOf(boxContents);
    }
}
