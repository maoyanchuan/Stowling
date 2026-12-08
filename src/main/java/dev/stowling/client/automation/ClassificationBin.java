package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.model.StoragePolicy;
import java.util.List;

/** A current target observation, evaluated for one exact component identity. */
record ClassificationBin(int slots, int occupied, int loose, int otherSlots, int slack,
        List<ClassificationManifest.Entry> boxes) {
    static ClassificationBin inspect(CacheSnapshot snapshot, String key) {
        int loose = 0, others = 0, slack = 0;
        var boxes = new java.util.ArrayList<ClassificationManifest.Entry>();
        for (var entry : ClassificationManifest.from(snapshot).stacks()) {
            if (ItemIdentity.isBox(entry.key())) boxes.add(entry);
            else if (entry.key().equals(key)) {
                loose += entry.count();
                slack += entry.stackLimit() - entry.count();
            } else others++;
        }
        return new ClassificationBin(snapshot.slots(), snapshot.occupiedSlots(), loose, others, slack, boxes);
    }

    int looseSpace(StoragePolicy policy, int limit) {
        return Math.toIntExact(StoragePackingPlanner.looseSpace(policy, slots, limit, loose,
                otherSlots, occupied, slack));
    }

    int refill(StoragePolicy policy, int limit, ClassificationManifest.Entry box, boolean external) {
        if (box.contents().size() != 1 || !StoragePackingPlanner.canUnpackBoxForRefill(policy,
                box.kind() == ClassificationManifest.Kind.FULL_BOX)) return 0;
        return StoragePackingPlanner.physicalRefillCount(policy, slots, limit, loose, otherSlots,
                slots - occupied, slack, box.contents().values().iterator().next(), true, external);
    }
}
