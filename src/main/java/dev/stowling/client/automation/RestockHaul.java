package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.client.automation.RestockSources.Box;
import dev.stowling.client.automation.RestockWork.Target;
import java.util.*;

/** Read-only manifest for one trip. A mixed source box is borrowed and recovered only once. */
final class RestockHaul {
    record Drop(Target target, ContainerTarget chest, int count) {}
    record Draw(Drop drop, int count) {}
    record Load(Box box, List<Draw> draws, Drop sealed) {
        int slots() {
            return draws.stream().mapToInt(d -> Math.ceilDiv(d.count(), d.drop().target().limit())).sum();
        }
    }
    record Loose(ContainerTarget source, Drop drop, int count) {}
    record Trip(List<Drop> drops, List<Loose> loose, List<Load> unpack, List<Load> carry) {}

    private final RestockSources.Ledger stock;
    private final RestockPacking.Space space;
    private final List<Drop> drops = new ArrayList<>();
    private final List<Loose> loose = new ArrayList<>();
    private final Map<Box,Load> boxes = new LinkedHashMap<>();

    RestockHaul(RestockSources.Ledger stock, RestockPacking.Space space) {
        this.stock = stock;
        this.space = space;
    }

    // Different drops must not reserve the same stock or the same destination slots twice.
    int add(Target t, RestockTargets.Gap gap, int allowance) {
        if (gap == null || gap.wantedItems() == 0) return 0;
        var room = gap.rooms().getFirst();
        if (drops.stream().anyMatch(d -> d.target().item().equals(t.item())
                || d.chest().physicalPosition().equals(room.target().physicalPosition()))) return 0;
        int size = 27 * t.limit();
        int want = Math.min(Math.min(allowance, gap.wantedItems()), stock.available().getOrDefault(t.item(), 0));
        boolean sealed = room.loose() == 0;
        if (sealed) {
            if (!room.topUps().isEmpty() || want < size || room.fullBoxes() < 1) return 0;
            int max = Math.min(Math.min(want / size, room.fullBoxes()), space.mainFree() + space.hotbarFree());
            var full = stock.boxes().stream().filter(b -> b.contents().equals(Map.of(t.item(), size))).limit(max).toList();
            while (!full.isEmpty()) {
                var drop = new Drop(t, room.target(), full.size() * size);
                for (var b : full) boxes.put(b, new Load(b, List.of(), drop));
                if (plan() != null) { drops.add(drop); return drop.count(); }
                full.forEach(boxes::remove);
                full = full.subList(0, full.size() - 1);
            }
            return 0;
        }
        want = Math.min(want, room.loose());
        if (want == 0) return 0;
        var drop = new Drop(t, room.target(), want);
        int left = want;
        for (var l : stock.loose()) {
            if (!l.key().equals(t.item())) continue;
            int n = Math.min(left, l.count());
            loose.add(new Loose(l.source(), drop, n));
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
                var draws = new ArrayList<Draw>();
                if (boxes.containsKey(b)) draws.addAll(boxes.get(b).draws());
                draws.add(new Draw(drop, n));
                boxes.put(b, new Load(b, draws, null));
                left -= n;
                if (left == 0) break;
            }
        }
        if (left == 0 && plan() != null) { drops.add(drop); return want; }
        boxes.clear();
        boxes.putAll(previous);
        loose.removeIf(l -> l.drop() == drop);
        return 0;
    }

    Trip plan() {
        int main = space.mainFree(), total = main + space.hotbarFree();
        var unpack = new ArrayList<Load>();
        var carry = new ArrayList<Load>();
        int stacks = loose.stream().mapToInt(l -> Math.ceilDiv(l.count(), l.drop().target().limit())).sum();
        for (var load : boxes.values()) {
            if (load.sealed() != null) carry.add(load);
            else { unpack.add(load); stacks += load.slots(); }
        }
        // Unpack close to the source if everything fits. Otherwise keep the bulkiest
        // loads boxed until the loose drops have freed space at the destination.
        unpack.sort(Comparator.comparingInt(Load::slots).reversed());
        while (stacks > main || stacks + carry.size() > total || !unpack.isEmpty() && stacks >= total) {
            if (unpack.isEmpty()) return null;
            var load = unpack.removeFirst();
            stacks -= load.slots();
            carry.add(load);
        }
        long donors = carry.stream().filter(l -> l.sealed() == null).count();
        if (donors >= total) return null;
        return new Trip(List.copyOf(drops), List.copyOf(loose), unpack, carry);
    }
}
