package dev.stowling.v2.runtime.modules;

import dev.stowling.backpack.BackpackModule;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.ToIntFunction;

/** One order. Pack by actual stack size and keep the current load separate from future trips. */
public final class WarehouseManifest {
    public enum Packing { LOOSE, MIXED, SEPARATE }
    public enum Action { TAKE, GET_BOX, PACK, DELIVER, NO_SPACE, EXHAUSTED }
    private final Packing packing;
    private final WarehouseModule.ItemUse use;
    private final Map<String, Integer> limits = new LinkedHashMap<>();
    private final Map<String, Integer> outstanding;
    private final Set<String> exhausted = new LinkedHashSet<>();
    private final ArrayDeque<String> pending = new ArrayDeque<>();
    private final long plannedBoxes;

    public WarehouseManifest(Map<String, Integer> quantities, Packing packing, WarehouseModule.ItemUse use,
            ToIntFunction<String> stackLimit, BackpackModule.Contents pack) {
        this.packing = packing;
        this.use = use;
        this.outstanding = new LinkedHashMap<>(quantities);
        // Each trip delivers its own box. Reserve one main slot only when the hotbar is unavailable.
        int space = Math.min(27, pack.cargoFreeSlots() - (pack.hotbarFreeSlots() == 0 ? 1 : 0));
        if (packing != Packing.LOOSE && space < 1) throw new IllegalStateException("主背包没有可用于装盒的材料位置");
        long slots = 0, separate = 0;
        for (var entry : quantities.entrySet()) {
            int limit = stackLimit.applyAsInt(entry.getKey());
            limits.put(entry.getKey(), limit);
            long stacks = Math.ceilDiv((long) entry.getValue(), limit);
            slots += stacks;
            if (packing == Packing.SEPARATE) separate += Math.ceilDiv(stacks, space);
        }
        plannedBoxes = switch (packing) {
            case LOOSE -> 0;
            case MIXED -> Math.ceilDiv(slots, space);
            case SEPARATE -> separate;
        };
    }

    public long plannedBoxes() { return plannedBoxes; }

    public void startLoad(Map<String, Integer> remaining) {
        pending.clear();
        outstanding.replaceAll((id, count) -> Math.min(count, remaining.getOrDefault(id, 0)));
        outstanding.forEach((id, count) -> {
            if (count > 0 && !exhausted.contains(id)) pending.add(id);
        });
    }

    public Action next(BackpackModule.Contents pack, Map<String, Integer> cargo, boolean hasBox, boolean yielding) {
        boolean loaded = !cargo.isEmpty();
        if (loaded && (yielding || packing == Packing.SEPARATE)) return unload(hasBox);
        if (pack.cargoFreeSlots() == 0) {
            // A partial stack can accept a top-up even when there is no new cargo slot.
            var keys = pack.unlockedItems().keySet();
            pending.removeIf(id -> keys.stream().noneMatch(key -> use.matches(id, key)
                    && pack.cargoRemainingCapacity(key, limits.get(id)) > 0));
        }
        if (pending.isEmpty()) {
            if (loaded) return unload(hasBox);
            return pack.cargoFreeSlots() == 0 ? Action.NO_SPACE : Action.EXHAUSTED;
        }
        if (plannedBoxes > 0 && !hasBox && pack.hotbarFreeSlots() == 0) {
            if (pack.freeSlots() == 0 || !loaded && pack.cargoFreeSlots() < 2) return Action.NO_SPACE;
            return Action.GET_BOX;
        }
        return Action.TAKE;
    }

    private Action unload(boolean hasBox) {
        if (packing == Packing.LOOSE) return Action.DELIVER;
        return hasBox ? Action.PACK : Action.GET_BOX;
    }

    public WarehouseModule.Item take() {
        var id = pending.removeFirst();
        return new WarehouseModule.Item(id, outstanding.get(id), limits.get(id));
    }

    public void received(String id, int count, Optional<WarehouseModule.Limit> limit, boolean hasSpace,
            boolean carrying) {
        outstanding.compute(id, (key, left) -> Math.subtractExact(left, count));
        if (limit.isPresent() && (count == 0 && !carrying || limit.get() == WarehouseModule.Limit.RANGE && hasSpace)) {
            exhausted.add(id);
        }
    }
}
