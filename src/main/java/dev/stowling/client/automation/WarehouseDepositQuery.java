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

    /** One receiving bin. These estimates never reserve space or settle a transfer. */
    record PackingEstimate(int direct, int intoExisting, int newBoxes, boolean checkExternal,
            boolean current) {}

    private final WarehouseStock ledger;
    private final Function<ContainerTarget, Optional<ContainerStockSnapshot>> reads;

    WarehouseDepositQuery(WarehouseStock stock) {
        ledger = stock;
        reads = stock.observationsFromNow();
    }

    CacheSnapshot snapshot(ContainerTarget target) {
        return reads.apply(target).filter(CacheSnapshot.class::isInstance).map(CacheSnapshot.class::cast)
                .filter(s -> s.slots() > 0).orElse(null);
    }

    CacheSnapshot usable(ContainerTarget target) {
        return ledger.advice(target).checkBeforeRelying() ? null : snapshot(target);
    }

    Optional<PackingEstimate> estimate(ContainerTarget target, StoragePolicy policy, Load load, int count) {
        if (load.form() != Form.LOOSE || load.limit() < 1 || count < 1) return Optional.empty();
        if (ledger.advice(target, load.item(), false).checkBeforeRelying()) return Optional.empty();
        var current = snapshot(target);
        var stock = current != null ? current : ledger.recorded(target)
                .filter(CacheSnapshot.class::isInstance).map(CacheSnapshot.class::cast).orElse(null);
        if (stock == null || stock.slots() <= 0 || stock.occupiedSlots() > stock.slots()) return Optional.empty();
        var quota = policy.ordered() ? WarehouseQuota.inspect(stock, policy, load.item(), load.limit()) : null;
        int loose = quota == null ? looseSpace(stock, policy, load) : quota.looseSpace();
        int direct = Math.min(count, loose);
        if (direct == count || policy.mode() == StorageMode.NORMAL || quota != null && quota.needsRepair()) {
            return Optional.of(new PackingEstimate(direct, 0, 0, false, current != null));
        }
        int remaining = count - direct;
        int slack = 0;
        for (var stack : stock.stacks()) {
            if (MinecraftItemIdentity.isBox(stack)) {
                remaining -= Math.min(remaining, receiverSpace(stack, load));
            } else if (load.item().equals(MinecraftItemIdentity.key(stack))) {
                slack += stack.getMaxStackSize() - stack.getCount();
            }
        }
        int intoExisting = count - direct - remaining;
        boolean external = remaining > 0 && policy.partialBoxDestinationRef() != null;
        int needed = 0;
        if (!external && remaining > 0) {
            int used = Math.ceilDiv(Math.max(0, direct - slack), load.limit());
            int free = quota == null ? stock.slots() - stock.occupiedSlots() - used : quota.boxSpace();
            int size = Math.multiplyExact(StoragePackingPlanner.BOX_SLOTS, load.limit());
            int boxes = policy.allowPartialBoxes() ? Math.ceilDiv(remaining, size) : remaining / size;
            needed = Math.min(boxes, Math.max(0, free));
        }
        return Optional.of(new PackingEstimate(direct, intoExisting, needed, external, current != null));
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
            if (receiverSpace(stack, load) > 0) return true;
        }
        return false;
    }

    private static int receiverSpace(net.minecraft.world.item.ItemStack box, Load load) {
        var items = MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().toList();
        boolean mixed = load.form() == Form.LOOSE && load.mixedBoxes();
        if (items.isEmpty() && !mixed) return 0;
        int room = Math.max(0, StoragePackingPlanner.BOX_SLOTS - items.size()) * load.limit();
        for (var stack : items) {
            if (load.item().equals(MinecraftItemIdentity.key(stack))) {
                room += stack.getMaxStackSize() - stack.getCount();
            } else if (!mixed) return 0;
        }
        return room;
    }
}
