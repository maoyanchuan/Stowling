package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.domain.BlockPosition;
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

    public record Capacity(int slots, int occupied) {}

    public Optional<ContainerStockSnapshot> lastSlotRead(ContainerTarget target) {
        var record = stock.get(position(target));
        return record == null ? Optional.empty() : Optional.ofNullable(record.slots());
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
        var key = position(target);
        invalidated.remove(key);
        stock.put(key, new Observation(new Object(), snapshot.counts(), snapshot));
        capacities.put(key, new Capacity(snapshot.slots(), snapshot.occupiedSlots()));
    }

    public void observeCapacity(ContainerTarget target, int slots, int occupied) {
        capacities.put(position(target), new Capacity(slots, occupied));
    }

    public Optional<Capacity> capacity(ContainerTarget target) {
        return Optional.ofNullable(capacities.get(position(target)));
    }

    private record Observation(Object source, Map<String, Integer> counts, ContainerStockSnapshot slots) {}

    public WarehouseStock() {
        this(ContainerTarget::physicalPosition);
    }

    public WarehouseStock(Function<ContainerTarget, BlockPosition> identity) {
        this(identity, ignored -> Optional.empty());
    }

    public WarehouseStock(Function<ContainerTarget, BlockPosition> identity,
            Function<ContainerTarget, Optional<ContainerStockSnapshot>> history) {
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
        capacities.remove(key);
        var previous = stock.get(key);
        stock.put(key, new Observation(new Object(), Map.copyOf(contents), previous == null ? null : previous.slots()));
    }

    public void forget(ContainerTarget target) {
        var key = position(target);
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
                stock.put(position, new Observation(current.source(), Map.copyOf(updated), current.slots()));
            }
            return Map.copyOf(delta);
        }
    }
}
