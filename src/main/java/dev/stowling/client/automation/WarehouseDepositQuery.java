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
    record Load(Form form, String item, int limit, boolean unpackPartial, boolean mixedBoxes,
            boolean preferFullBoxes) {
        Load(Form form, String item, int limit, boolean unpackPartial, boolean mixedBoxes) {
            this(form, item, limit, unpackPartial, mixedBoxes, false);
        }
    }

    /** One receiving bin. These estimates never reserve space or settle a transfer. */
    record PackingEstimate(int direct, int intoExisting, int newBoxes, boolean checkExternal,
            boolean current) {}

    private final WarehouseStock ledger;
    private final Function<ContainerTarget, Optional<ContainerStockSnapshot>> reads;

    WarehouseDepositQuery(WarehouseStock stock) {
        this(stock, stock.observationsFromNow());
    }

    WarehouseDepositQuery(WarehouseStock stock, Function<ContainerTarget, Optional<ContainerStockSnapshot>> reads) {
        ledger = stock;
        this.reads = reads;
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
        var bin = new WarehouseStoragePlan.Bin(stock, policy);
        int direct = bin.takeLoose(policy, load, count);
        if (direct == count || policy.mode() == StorageMode.NORMAL || bin.overQuota(policy)) {
            return Optional.of(new PackingEstimate(direct, 0, 0, false, current != null));
        }
        int size = StoragePackingPlanner.BOX_SLOTS * load.limit();
        int remaining = bin.receive(target, target, load, count - direct, size,
                new java.util.ArrayList<>(), false, bin, policy);
        int intoExisting = count - direct - remaining;
        boolean external = remaining > 0 && policy.partialBoxDestinationRef() != null;
        int needed = external ? 0 : bin.newBoxes(policy, remaining, size);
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
        var bin = new WarehouseStoragePlan.Bin(stock, policy);
        int boxes = bin.boxSpace(policy);
        if (load.form() == Form.SEALED_BOX) return room(boxes);
        int loose = bin.looseSpace(policy, load, 1);
        if (policy.mode() == StorageMode.NORMAL) return room(loose);
        if (bin.overQuota(policy)) return room(load.form() == Form.LOOSE ? loose : boxes);
        if (load.form() == Form.FULL_BOX) {
            return boxes > 0 || bin.hasReceiver(load) ? Status.AVAILABLE : Status.FULL;
        }
        if (load.form() == Form.LOOSE || load.unpackPartial() && policy.mode() == StorageMode.MIXED) {
            if (loose > 0) return Status.AVAILABLE;
        }
        if (bin.hasReceiver(load)) return Status.AVAILABLE;
        if (policy.partialBoxDestinationRef() != null
                && (load.form() == Form.PARTIAL_BOX || boxes == 0)) return Status.UNKNOWN;
        return room(boxes);
    }

    private static Status room(int count) {
        return count > 0 ? Status.AVAILABLE : Status.FULL;
    }
}
