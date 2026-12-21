package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.TaskTrace;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Physical stock for one connected world and dimension. Access policy belongs to each request. */
public final class WarehouseStock {
    private final Map<BlockPosition, Observation> stock = new HashMap<>();
    private final Map<BlockPosition, Capacity> capacities = new HashMap<>();
    private final Function<ContainerTarget, BlockPosition> identity;
    private final Function<ContainerTarget, Optional<ContainerStockSnapshot>> history;
    private final Set<BlockPosition> invalidated = new HashSet<>();
    private long reading;
    private final AdaptiveCache refresh;
    private final Function<ContainerStockSnapshot, Map<String, Integer>> materials;
    private WarehouseCacheAreas areas;

    void useAreas(WarehouseCacheAreas current) {
        if (current.equals(areas)) return;
        areas = current;
        refresh.groupBy(current.index());
    }

    /** Only report actual inspection plans, never repeated capacity or route queries. */
    public void reportCache(Collection<ContainerTarget> candidates, Set<BlockPosition> reused,
            String requiredCheck) {
        if (!TaskTrace.active() || candidates.isEmpty()) return;
        var reasons = new LinkedHashMap<String, Integer>();
        long matches = 0, comparisons = 0;
        var seen = new HashSet<BlockPosition>();
        int hits = 0;
        for (var target : candidates) {
            if (!seen.add(target.physicalPosition())) continue;
            var key = position(target);
            var accuracy = refresh.accuracy(key);
            matches += accuracy.matches();
            comparisons += accuracy.comparisons();
            if (reused.contains(target.physicalPosition())) {
                hits++;
                continue;
            }
            var recommendation = advice(target);
            String reason;
            if (recommendation.uncertain() || invalidated.contains(key)) reason = "上次读数异常";
            else if (!recommendation.known()) reason = "首次核对";
            else if (recommendation.due()) reason = "库存变化风险升高";
            else if (lastSlotRead(target).isEmpty()) reason = "缺少现场明细";
            else reason = requiredCheck;
            reasons.merge(reason, 1, Integer::sum);
        }
        String accuracy = comparisons == 0 ? "暂无独立复查" :
                "历史核对相符 " + matches + "/" + comparisons + "（" + Math.round(matches * 100.0 / comparisons) + "%）";
        String message = "自适应缓存命中 " + hits + "/" + seen.size() + "（"
                + Math.round(hits * 100.0 / seen.size()) + "%），省去 " + hits + " 次单独盘点，" + accuracy;
        if (!reasons.isEmpty()) message += "，复查原因 " + reasons;
        TaskTrace.event("DECISION", "cache.summary", message);
    }

    public AdaptiveCache.Advice advice(ContainerTarget target, String item, boolean quietArea) {
        return refresh.advice(position(target), item, quietArea);
    }

    public AdaptiveCache.Advice advice(ContainerTarget target) {
        return advice(target, "", false);
    }

    public void recheck(ContainerTarget target) {
        refresh.invalidate(position(target));
    }

    public record Capacity(int slots, int occupied) {}

    /** Live view of complete reads made since this request began, excluding historical data. */
    public Function<ContainerTarget, Optional<ContainerStockSnapshot>> observationsFromNow() {
        long start = reading;
        return target -> {
            var current = stock.get(position(target));
            if (current == null || current.reading() <= start) return Optional.empty();
            return recorded(target);
        };
    }

    public Optional<ContainerStockSnapshot> lastSlotRead(ContainerTarget target) {
        var record = stock.get(position(target));
        return record == null ? Optional.empty() : Optional.ofNullable(record.slots());
    }

    /** Only a complete live reading can defer an inspection to the transfer itself. */
    public Optional<ContainerStockSnapshot> recentRead(ContainerTarget target) {
        if (advice(target).due() || lastSlotRead(target).isEmpty()) return Optional.empty();
        return recorded(target).filter(snapshot -> snapshot.slots() > 0);
    }

    /** Read-only planning. A historical read must never count as a successful physical visit. */
    public Optional<ContainerStockSnapshot> recorded(ContainerTarget target) {
        var key = position(target);
        var current = stock.get(key);
        var capacity = capacities.get(key);
        if (current == null) {
            if (capacity != null || invalidated.contains(key)) return Optional.empty();
            return history.apply(target);
        }
        var snapshot = current.slots();
        if (snapshot == null || capacity == null || capacity.slots() != snapshot.slots()
                || capacity.occupied() != snapshot.occupiedSlots()
                || !current.counts().equals(snapshot.counts())) return Optional.empty();
        return Optional.of(snapshot);
    }

    public void observe(ContainerTarget target, ContainerStockSnapshot snapshot) {
        publish(target, snapshot, false);
    }

    /** A complete on-site read before any movement, including a menu kept open for delivery. */
    public void inspected(ContainerTarget target, ContainerStockSnapshot snapshot) {
        publish(target, snapshot, true);
    }

    private void publish(ContainerTarget target, ContainerStockSnapshot snapshot, boolean inspection) {
        var key = position(target);
        refresh.record(key, materials.apply(snapshot), inspection);
        invalidated.remove(key);
        stock.put(key, new Observation(new Object(), snapshot.counts(), snapshot, ++reading));
        capacities.put(key, new Capacity(snapshot.slots(), snapshot.occupiedSlots()));
    }

    public void observeCapacity(ContainerTarget target, int slots, int occupied) {
        capacities.put(position(target), new Capacity(slots, occupied));
    }

    public Optional<Capacity> capacity(ContainerTarget target) {
        return Optional.ofNullable(capacities.get(position(target)));
    }

    private record Observation(Object source, Map<String, Integer> counts, ContainerStockSnapshot slots, long reading) {}

    public WarehouseStock() {
        this(ContainerTarget::physicalPosition);
    }

    public WarehouseStock(Function<ContainerTarget, BlockPosition> identity) {
        this(identity, ignored -> Optional.empty());
    }

    public WarehouseStock(Function<ContainerTarget, BlockPosition> identity,
            Function<ContainerTarget, Optional<ContainerStockSnapshot>> history) {
        this(identity, history, new AdaptiveCache(), ContainerStockSnapshot::counts);
    }

    public WarehouseStock(Function<ContainerTarget, BlockPosition> identity,
            Function<ContainerTarget, Optional<ContainerStockSnapshot>> history,
            AdaptiveCache refresh, Function<ContainerStockSnapshot, Map<String, Integer>> materials) {
        this.refresh = refresh;
        this.materials = materials;
        this.identity = identity;
        this.history = history;
    }

    public BlockPosition position(ContainerTarget target) {
        return identity.apply(target);
    }

    public Optional<Map<String, Integer>> contents(ContainerTarget target) {
        return Optional.ofNullable(stock.get(position(target))).map(Observation::counts);
    }

    public void observe(ContainerTarget target, Map<String, Integer> contents) {
        var key = position(target);
        refresh.invalidate(key);
        capacities.remove(key);
        var previous = stock.get(key);
        stock.put(key, new Observation(new Object(), Map.copyOf(contents), previous == null ? null : previous.slots(), 0));
    }

    public void forget(ContainerTarget target) {
        var key = position(target);
        refresh.invalidate(key);
        invalidated.add(key);
        capacities.remove(key);
        stock.remove(key);
    }

    public Transfer begin(ContainerTarget target, boolean withdraw) {
        return begin(position(target), withdraw);
    }

    Transfer begin(BlockPosition position, boolean withdraw) {
        return new Transfer(position, withdraw);
    }

    /** One single-container request. A reopen or stop reports cumulative confirmed quantities. */
    public final class Transfer {
        private final BlockPosition position;
        private final boolean withdraw;
        private final Observation baseline;
        private final Map<String, Integer> consumed = new LinkedHashMap<>();

        private Transfer(BlockPosition position, boolean withdraw) {
            this.position = position;
            this.withdraw = withdraw;
            baseline = stock.get(position);
        }

        public Map<String, Integer> settle(Map<String, Integer> cumulative) {
            Map<String, Integer> delta = new LinkedHashMap<>();
            cumulative.forEach((key, count) -> {
                int added = count - consumed.getOrDefault(key, 0);
                if (added > 0) {
                    delta.put(key, added);
                    consumed.put(key, count);
                }
            });
            // A newer observation can already include this transaction.
            var current = stock.get(position);
            if (!delta.isEmpty() && (current == null || baseline != null && current.source() == baseline.source())) {
                refresh.invalidate(position);
            }
            if (!delta.isEmpty() && current == null) invalidated.add(position);
            if (!delta.isEmpty() && baseline != null && current != null && current.source() == baseline.source()) {
                capacities.remove(position);
                Map<String, Integer> updated = new LinkedHashMap<>(current.counts());
                for (var entry : delta.entrySet()) {
                    int old = updated.getOrDefault(entry.getKey(), 0);
                    int count = Math.addExact(old, withdraw ? -entry.getValue() : entry.getValue());
                    if (count < 0) {
                        invalidated.add(position);
                        stock.remove(position);
                        return Map.copyOf(delta);
                    }
                    if (count == 0) updated.remove(entry.getKey());
                    else updated.put(entry.getKey(), count);
                }
                stock.put(position, new Observation(current.source(), Map.copyOf(updated), current.slots(), 0));
            }
            return Map.copyOf(delta);
        }
    }
}
