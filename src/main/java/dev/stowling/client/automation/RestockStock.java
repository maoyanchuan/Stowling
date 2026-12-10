package dev.stowling.client.automation;

import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.util.List;
import java.util.Optional;

/** One complete slot read. Identical boxes still occupy distinct entries/units. */
public record RestockStock(int slots, List<Stack> stacks) implements ContainerStockSnapshot {
    public record Stack(String key, int count, int limit, java.util.Map<String, Integer> inside) {
        public Stack {
            inside = java.util.Map.copyOf(inside);
        }
    }

    public RestockStock {
        stacks = List.copyOf(stacks);
        if (slots < 1 || stacks.size() > slots) throw new IllegalArgumentException("箱子格数无效");
    }

    public static Optional<RestockStock> from(ContainerStockSnapshot observation) {
        if (observation instanceof RestockStock stock) return Optional.of(stock);
        if (!(observation instanceof CacheSnapshot cache) || cache.slots() < 1) return Optional.empty();
        var stacks = ClassificationManifest.from(cache).stacks().stream()
                .map(s -> new Stack(s.key(), s.count(), s.stackLimit(), s.contents())).toList();
        return Optional.of(new RestockStock(cache.slots(), stacks));
    }

    @Override public int occupiedSlots() { return stacks.size(); }

    @Override public java.util.Map<String, Integer> counts() {
        var counts = new java.util.LinkedHashMap<String, Integer>();
        stacks.forEach(s -> counts.merge(s.key(), s.count(), Math::addExact));
        return java.util.Map.copyOf(counts);
    }

    public static Optional<RestockStock> recorded(WarehouseStock warehouse, ContainerTarget target) {
        // A transfer can update surface totals while retaining an older detailed read.
        return warehouse.lastSlotRead(target)
                .filter(read -> warehouse.capacity(target).filter(c -> c.slots() == read.slots()
                        && c.occupied() == read.occupiedSlots()).isPresent())
                .filter(read -> warehouse.contents(target).filter(read.counts()::equals).isPresent())
                .flatMap(RestockStock::from);
    }
}

