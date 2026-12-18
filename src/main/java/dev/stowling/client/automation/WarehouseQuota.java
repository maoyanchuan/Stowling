package dev.stowling.client.automation;

import dev.stowling.v2.model.StoragePolicy;

/** Per-visit physical and configured room after merging identical loose stacks. */
record WarehouseQuota(int looseSlots, int boxSlots, int looseUsed, int boxes, int slack,
        int limit) {
    static WarehouseQuota inspect(CacheSnapshot contents, StoragePolicy policy,
            String exactItem, int limit) {
        return new WarehouseStoragePlan.Bin(contents, policy).quota(policy, exactItem, limit);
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
