package dev.stowling.client.automation;

import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Read-only capacity for one run. The stock ledger owns all observations. */
final class WarehouseDepositQuery {
    enum Status { AVAILABLE, FULL, UNKNOWN }
    enum Form { LOOSE, FULL_BOX, PARTIAL_BOX, SEALED_BOX }

    /** For a pure box the item and limit describe its contents. Sealed boxes cannot be exchanged. */
    record Load(Form form, String item, int limit, boolean unpackPartial, boolean mixedBoxes) {}

    private final Function<ContainerTarget, Optional<ContainerStockSnapshot>> reads;

    WarehouseDepositQuery(WarehouseStock stock) {
        reads = stock.observationsFromNow();
    }

    CacheSnapshot snapshot(ContainerTarget target) {
        return reads.apply(target).filter(CacheSnapshot.class::isInstance).map(CacheSnapshot.class::cast)
                .filter(s -> s.slots() > 0).orElse(null);
    }

    Status query(List<ContainerTarget> targets, Load load) {
        Status result = Status.FULL;
        for (var target : targets) {
            var status = query(target, target.storagePolicy(), load);
            if (status == Status.AVAILABLE) return status;
            if (status == Status.UNKNOWN) result = status;
        }
        return result;
    }

    Status query(ContainerTarget target, StoragePolicy policy, Load load) {
        var stock = snapshot(target);
        if (stock == null) return Status.UNKNOWN;
        int free = stock.slots() - stock.occupiedSlots();
        var quota = policy.ordered() ? WarehouseQuota.inspect(stock, policy, load.item(), load.limit()) : null;
        int boxes = quota == null ? free : quota.boxSpace();
        if (load.form() == Form.SEALED_BOX) return room(boxes);
        if (policy.mode() == StorageMode.NORMAL) {
            if (free > 0) return Status.AVAILABLE;
            return stock.stacks().stream().anyMatch(s -> s.getCount() < s.getMaxStackSize()
                    && load.item().equals(MinecraftItemIdentity.key(s))) ? Status.AVAILABLE : Status.FULL;
        }
        if (quota != null && quota.needsRepair()) {
            return room(load.form() == Form.LOOSE ? quota.looseSpace() : boxes);
        }
        if (load.form() == Form.FULL_BOX) {
            return boxes > 0 || hasReceiver(stock, load) ? Status.AVAILABLE : Status.FULL;
        }
        if (load.form() == Form.LOOSE || load.unpackPartial() && policy.mode() == StorageMode.MIXED) {
            int loose = quota == null ? looseSpace(stock, policy, load) : quota.looseSpace();
            if (loose > 0) return Status.AVAILABLE;
        }
        if (hasReceiver(stock, load)) return Status.AVAILABLE;
        if (policy.partialBoxDestinationRef() != null
                && (load.form() == Form.PARTIAL_BOX || boxes == 0)) return Status.UNKNOWN;
        return room(boxes);
    }

    private static Status room(int count) {
        return count > 0 ? Status.AVAILABLE : Status.FULL;
    }

    private static int looseSpace(CacheSnapshot stock, StoragePolicy policy, Load load) {
        int others = 0, slack = 0;
        for (var stack : stock.stacks()) {
            if (MinecraftItemIdentity.isBox(stack)) continue;
            if (load.item().equals(MinecraftItemIdentity.key(stack))) slack += stack.getMaxStackSize() - stack.getCount();
            else others++;
        }
        return Math.toIntExact(StoragePackingPlanner.looseSpace(policy, stock.slots(), load.limit(),
                stock.counts().getOrDefault(load.item(), 0), others, stock.occupiedSlots(), slack));
    }

    private static boolean hasReceiver(CacheSnapshot stock, Load load) {
        for (var stack : stock.stacks()) {
            if (!MinecraftItemIdentity.isBox(stack) || stock.fullBoxKeys().contains(MinecraftItemIdentity.key(stack))) continue;
            var items = MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().toList();
            boolean mixed = load.form() == Form.LOOSE && load.mixedBoxes();
            if (!mixed && (items.isEmpty() || !items.stream().allMatch(s ->
                    load.item().equals(MinecraftItemIdentity.key(s))))) continue;
            if (items.size() < StoragePackingPlanner.BOX_SLOTS || items.stream().anyMatch(s ->
                    s.getCount() < s.getMaxStackSize() && load.item().equals(MinecraftItemIdentity.key(s)))) return true;
        }
        return false;
    }
}
