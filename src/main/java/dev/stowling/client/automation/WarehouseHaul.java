package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.client.automation.RestockSources.Box;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner;
import java.util.*;

/** Read-only manifest for one trip. A mixed source box is borrowed and recovered only once. */
final class WarehouseHaul<T extends WarehouseHaul.Goods> {
    interface Goods {
        String item();
        int limit();
    }
    record Drop<T>(T target, ContainerTarget chest, int count) {}
    record Draw<T>(Drop<T> drop, int count) {}
    record Load<T extends Goods>(Box box, List<Draw<T>> draws, Drop<T> sealed) {
        int slots() {
            return draws.stream().mapToInt(d -> Math.ceilDiv(d.count(), d.drop().target().limit())).sum();
        }
    }
    record Loose<T>(ContainerTarget source, Drop<T> drop, int count) {}
    record Trip<T extends Goods>(List<Drop<T>> drops, List<Loose<T>> loose, List<Load<T>> unpack, List<Load<T>> carry) {
        int kinds() { return (int) drops.stream().map(d -> d.target().item()).distinct().count(); }

        List<Load<T>> carriedFrom(ContainerTarget source) {
            return carry.stream().filter(l -> l.box().source().physicalPosition().equals(source.physicalPosition())).toList();
        }

        List<Load<T>> sourceBatch(Load<T> first, int spare) {
            // Reserve every source draw up front, even if the route changes the unpack order.
            if (unpack.size() > spare) return List.of(first);
            var source = first.box().source();
            var group = new ArrayList<Load<T>>();
            for (var load : unpack)
                if (load.box().source().physicalPosition().equals(source.physicalPosition())) group.add(load);
            if (unpack.size() + carry.size() <= spare) group.addAll(carriedFrom(source));
            return group;
        }

        List<Load<T>> donors() { return carry.stream().filter(l -> l.sealed() == null).toList(); }

        int directCount(Drop<T> drop) {
            return drop.count() - carry.stream().flatMap(l -> l.draws().stream())
                    .filter(draw -> draw.drop() == drop).mapToInt(Draw::count).sum();
        }

        List<Drop<T>> direct() {
            return drops.stream().filter(d -> directCount(d) > 0).toList();
        }
    }

    private final RestockSources.Ledger stock;
    private final int main, hotbar;
    private final List<Drop<T>> drops = new ArrayList<>();
    private final List<Loose<T>> loose = new ArrayList<>();
    private final Map<Box,Load<T>> boxes = new LinkedHashMap<>();

    WarehouseHaul(RestockSources.Ledger stock, int main, int hotbar) {
        this.stock = stock;
        this.main = main;
        this.hotbar = hotbar;
    }

    // Different drops must not reserve the same stock or the same destination slots twice.
    int add(T t, RestockTargets.Room room, int looseLimit, long sealedItemLimit) {
        if (drops.stream().anyMatch(d -> d.target().item().equals(t.item())
                || d.chest().physicalPosition().equals(room.target().physicalPosition()))) return 0;
        int size = 27 * t.limit();
        int want = Math.min(Math.min(looseLimit, room.loose()), stock.available().getOrDefault(t.item(), 0));
        if (want > 0 && !reserveLoose(t, room.target(), want)) return 0;
        // A box already promised for unpacking cannot also be delivered intact.
        int max = (int) Math.min(room.fullBoxes(), sealedItemLimit / size);
        if (max <= 0 || !room.topUps().isEmpty()) return want;
        var full = stock.boxes().stream().filter(b -> !boxes.containsKey(b)
                && b.contents().equals(Map.of(t.item(), size))).limit(Math.min(max, main + hotbar)).toList();
        int count = fit(full.size()).map(p -> p.sealedBoxes() - sealedCount()).orElse(0);
        if (count <= 0) return want;
        var drop = new Drop<>(t, room.target(), count * size);
        for (var b : full.subList(0, count)) boxes.put(b, new Load<>(b, List.of(), drop));
        drops.add(drop);
        return want + drop.count();
    }

    private boolean reserveLoose(T t, ContainerTarget chest, int want) {
        var drop = new Drop<>(t, chest, want);
        int left = want;
        for (var l : stock.loose()) {
            if (!l.key().equals(t.item())) continue;
            int n = Math.min(left, l.count());
            loose.add(new Loose<>(l.source(), drop, n));
            left -= n;
            if (left == 0) break;
        }
        var previous = new LinkedHashMap<>(boxes);
        if (left > 0) {
            var choices = stock.boxes().stream().filter(b -> b.contents().containsKey(t.item()))
                    .sorted(Comparator.comparing((Box b) -> !boxes.containsKey(b))
                            .thenComparing(b -> -b.contents().get(t.item()))).toList();
            for (var b : choices) {
                int n = Math.min(left, b.contents().get(t.item()));
                var draws = new ArrayList<Draw<T>>();
                if (boxes.containsKey(b)) draws.addAll(boxes.get(b).draws());
                draws.add(new Draw<>(drop, n));
                boxes.put(b, new Load<>(b, List.copyOf(draws), null));
                left -= n;
                if (left == 0) break;
            }
        }
        if (left == 0 && fit(0).filter(p -> p.sealedBoxes() == sealedCount()).isPresent()) {
            drops.add(drop);
            return true;
        }
        boxes.clear();
        boxes.putAll(previous);
        loose.removeIf(l -> l.drop() == drop);
        return false;
    }

    private int sealedCount() {
        return (int) boxes.values().stream().filter(l -> l.sealed() != null).count();
    }

    private Optional<GlobalRoutePlanner.LoadPlan<Load<T>>> fit(int extra) {
        int stacks = loose.stream().mapToInt(l -> Math.ceilDiv(l.count(), l.drop().target().limit())).sum();
        var supplies = boxes.values().stream().filter(l -> l.sealed() == null).toList();
        return GlobalRoutePlanner.load(main, hotbar, stacks, supplies, Load::slots, sealedCount() + extra);
    }

    Trip<T> plan() {
        var fit = fit(0).orElseThrow();
        var carry = new ArrayList<Load<T>>();
        for (var load : boxes.values()) if (load.sealed() != null) carry.add(load);
        carry.addAll(fit.openAtDestination());
        return new Trip<>(List.copyOf(drops), List.copyOf(loose), fit.openAtSource(), List.copyOf(carry));
    }
}
