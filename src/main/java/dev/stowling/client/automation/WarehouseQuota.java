package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.model.StoragePolicy;

/** Per-visit physical and configured room after merging identical loose stacks. */
record WarehouseQuota(int looseSlots, int boxSlots, int looseUsed, int boxes, int slack,
        int limit) {
    static WarehouseQuota inspect(CacheSnapshot contents, StoragePolicy policy,
            String exactItem, int limit) {
        int reserved = StoragePackingPlanner.looseLimit(policy, contents.slots(), 1);
        int loose = 0;
        int boxes = 0;
        int slack = 0;
        for (var entry : contents.counts().entrySet()) {
            String key = entry.getKey();
            if (ItemIdentity.isBox(key)) {
                boxes += entry.getValue();
                continue;
            }
            int size = contents.stackSizes().get(key);
            int used = Math.ceilDiv(entry.getValue(), size);
            loose += used;
            if (key.equals(exactItem)) slack = used * size - entry.getValue();
        }
        return new WarehouseQuota(reserved, contents.slots() - reserved, loose, boxes, slack, limit);
    }

    boolean needsRepair() {
        return boxes > boxSlots || looseUsed > looseSlots;
    }

    int boxSpace() {
        return Math.max(0, Math.min(boxSlots - boxes, looseSlots + boxSlots - looseUsed - boxes));
    }

    int looseSpace() {
        if (looseUsed > looseSlots) return 0;
        int free = Math.max(0, looseSlots + boxSlots - looseUsed - boxes);
        return slack + Math.min(free, looseSlots - looseUsed) * limit;
    }
}
