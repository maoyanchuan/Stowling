package dev.stowling.v2.runtime;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.runtime.modules.TaskProgress;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/** A continuation keeps its progress object. A new manual run always has a different one. */
public final class MaterialBatch {
    private static final Map<TaskProgress, MaterialBatch> BATCHES = new WeakHashMap<>();
    final UUID id = UUID.randomUUID();
    String dimension;
    String scope;
    Map<String, Integer> required = Map.of();
    Map<String, Integer> baseline;
    RegionStorageMode packing;
    private Map<BlockPosition, Map<String, Integer>> ownDeposits = Map.of();
    private final TaskProgress packedMaterials = new TaskProgress();
    private final java.util.Set<BlockPosition> destinations = new java.util.LinkedHashSet<>();
    public final Map<String, Map<String, Integer>> boxContents = new LinkedHashMap<>();

    public static synchronized MaterialBatch of(TaskProgress progress) {
        return BATCHES.computeIfAbsent(progress, ignored -> new MaterialBatch());
    }

    public void begin(String dimension, Map<String, Integer> required) {
        if (this.dimension != null && !this.dimension.equals(dimension)) {
            throw new IllegalStateException("请回到本批材料原来的维度");
        }
        this.dimension = dimension;
        this.required = Map.copyOf(required);
    }

    public void plan(TaskRunWorkspace workspace, List<ContainerTarget> targets, Map<String, Integer> existing) {
        targets.forEach(target -> destinations.add(workspace.warehouse().position(target)));
        if (baseline == null) baseline = Map.copyOf(existing);
    }

    public void packing(RegionStorageMode mode) { packing = mode; }

    public Map<BlockPosition, Map<String, Integer>> ownDeposits() { return ownDeposits; }

    public void record(TaskProgress progress, WarehouseModule.RangeTransfer transfer, boolean separate) {
        var confirmed = transfer.confirmedByContainer();
        destinations.addAll(confirmed.keySet());
        if (separate) ownDeposits = transfer.ownDeposits();
        if (!separate || packing == RegionStorageMode.NORMAL) {
            confirmed.forEach(progress::recordDelivery);
            return;
        }
        // The guarded inspection and cleanup read exact surface keys from progress.
        // Material credit survives a player taking a box away between loads.
        confirmed.forEach(packedMaterials::recordDelivery);
        ownDeposits.forEach((position, items) -> {
            var recorded = progress.deliveredTo(position);
            var added = new LinkedHashMap<String, Integer>();
            items.forEach((key, count) -> {
                int delta = count - recorded.getOrDefault(key, 0);
                if (delta > 0) added.put(key, delta);
            });
            if (!added.isEmpty()) progress.recordDelivery(position, added);
        });
    }

    Map<String, Integer> unpack(Map<String, Integer> moved) {
        var result = new LinkedHashMap<String, Integer>();
        moved.forEach((key, count) -> {
            var contents = boxContents.get(key);
            if (contents == null && ItemIdentity.isBox(key)) return;
            if (contents == null) result.merge(ItemIdentity.base(key), count, Math::addExact);
            else contents.forEach((id, amount) ->
                    result.merge(id, Math.multiplyExact(amount, count), Math::addExact));
        });
        return result;
    }

    public Map<String, Integer> deliveredTo(TaskProgress progress, BlockPosition position) {
        var result = unpack(progress.deliveredTo(position));
        packedMaterials.deliveredTo(position).forEach((key, count) ->
                result.merge(ItemIdentity.base(key), count, Math::addExact));
        return result;
    }

    public Map<BlockPosition, Map<String, Integer>> byPosition(TaskProgress progress) {
        var result = new LinkedHashMap<BlockPosition, Map<String, Integer>>();
        for (var position : destinations) {
            var contents = deliveredTo(progress, position);
            if (!contents.isEmpty()) result.put(position, contents);
        }
        return result;
    }

    public Map<BlockPosition, Map<String, Integer>> byPosition(TaskRunWorkspace workspace,
            List<ContainerTarget> targets) {
        targets.forEach(target -> destinations.add(workspace.warehouse().position(target)));
        return byPosition(workspace.progress());
    }

    public Map<String, Integer> delivered(TaskRunWorkspace workspace, List<ContainerTarget> targets) {
        var result = new LinkedHashMap<String, Integer>();
        byPosition(workspace, targets).values().forEach(counts ->
                counts.forEach((id, count) -> result.merge(id, count, Math::addExact)));
        return result;
    }
}
