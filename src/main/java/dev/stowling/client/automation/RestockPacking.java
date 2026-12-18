package dev.stowling.client.automation;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.WorkstationType;
import dev.stowling.backpack.BackpackModule;
import dev.stowling.client.automation.RestockSources.Box;
import dev.stowling.client.automation.RestockSources.Ledger;
import dev.stowling.client.automation.RestockSources.Loose;
import dev.stowling.v2.runtime.modules.CraftingModule;
import dev.stowling.v2.runtime.modules.CraftingPlan;
import dev.stowling.v2.runtime.modules.CraftingPlanRequest;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.ToIntFunction;

/** A manifest for staged trips to the workstation. It performs no withdrawals or crafting. */
public final class RestockPacking {
    private RestockPacking() {}

    public record Space(int mainFree, int hotbarFree, int workspace) {
        public Space {
            if (mainFree > 27 || hotbarFree < 0 || hotbarFree > 9 || workspace < 1 || workspace > mainFree)
                throw new IllegalArgumentException("工作区超过可用主背包空间");
        }
        public static Space from(BackpackModule.Contents backpack, int workspace) {
            return new Space(backpack.cargoFreeSlots(), backpack.hotbarFreeSlots(), workspace);
        }
    }

    public record Loan(Box box, Map<String, Integer> take, Map<String, Integer> returnContents) {
        public boolean reusable() { return returnContents.isEmpty(); }
    }
    public record Trip(List<Loan> loans, int extraBoxes) {}
    public record Draw(Loan loan, String key, int count) {}
    public record Cycle(RestockCraftBatches.Batch batch, List<Draw> draws, List<Loose> loose, List<Draw> beforePacking) {
        Cycle(RestockCraftBatches.Batch batch, List<Draw> draws, List<Loose> loose) {
            this(batch, draws, loose, List.of());
        }
    }
    public record Plan(int productBoxes, int extraBoxes, List<Trip> trips, List<Cycle> cycles, boolean carryLoose, String reason) {
        int items() { return cycles.stream().mapToInt(c -> c.batch().pack()).sum(); }
    }

    public static Plan plan(CraftingModule crafting, CraftingRecipeSnapshot book, Set<WorkstationType> stations,
            RestockTargets.Gap gap, Ledger stock, Space space, ToIntFunction<String> lookup) {
        String product = gap.item();
        var limits = new HashMap<String, Integer>();
        limits.put(product, gap.stackLimit());
        ToIntFunction<String> stackLimit = key -> limits.computeIfAbsent(key, lookup::applyAsInt);
        BiFunction<Integer, Map<String, Integer>, CraftingPlan> recipe = (amount, available) ->
                crafting.plan(book, new CraftingPlanRequest(product, amount, available, stations));
        int size = Math.multiplyExact(27, stackLimit.applyAsInt(product));
        int wanted = gap.wantedItems();
        if (wanted <= 0) return empty(gap.reason());
        int ready = Math.min(wanted, stock.available().getOrDefault(product, 0));
        // The direct pass has no recipe snapshot, even if placement already located a station.
        if (ready > 0 && !(book != null && wanted > size && ready < size
                && gap.rooms().getFirst().unpackedSpace() == 0 && recipe.apply(size, stock.available()).complete()))
            return existingProducts(gap, stock, space, stackLimit, recipe, ready, book != null && !stations.isEmpty());
        if (book == null) return empty("没有可直接交付的现货");
        var whole = recipe.apply(wanted, stock.available());
        int available = (int) Math.min(wanted, whole.produced());
        if (available == 0) return empty("原料不足，无法制作一次");
        var delivery = RestockTargets.deliver(gap, available, Map.of(), Map.of());
        int goal = available - Math.toIntExact(delivery.remainder().getOrDefault(product, 0L));
        if (goal == 0) return empty("成品不足整盒，目标箱没有可收散货或半盒的位置");
        if (wanted > gap.capacity()) goal = available;
        int boxes = Math.ceilDiv(goal, size);
        if (whole.produced() > goal && whole.requested() != goal) whole = recipe.apply(goal, stock.available());

        var batches = RestockCraftBatches.split(whole, goal, space.workspace(), stackLimit, recipe);
        if (batches.isEmpty()) throw new IllegalStateException("工作区无法完成一小批合成");
        boolean keepTail = goal > gap.capacity() && gap.tailDestination() != null;
        if (!keepTail && batches.size() == 1 && delivery.allocations().stream()
                .allMatch(a -> a.fullBoxes() == 0 && a.partialBoxItems() == 0)) {
            var batch = batches.getFirst();
            var load = select(stock, batch.craft().baseMaterials());
            var draws = new ArrayList<Draw>();
            for (var loan : load.loans()) loan.take().forEach((k, n) -> draws.add(new Draw(loan, k, n)));
            var direct = new Cycle(batch, List.copyOf(draws), load.loose());
            return new Plan(boxes, 0, trips(load, 0, space), List.of(direct), true, "");
        }
        var first = whole.steps().getFirst();
        boolean stageTail = whole.steps().size() > 1 || !first.returned().isEmpty() || first.inputs().size() != 1
                || (long) stackLimit.applyAsInt(first.inputs().values().iterator().next())
                        * first.resultPerCraft().count() > (long) space.workspace() * gap.stackLimit();
        var chosen = arrange(stock, batches, boxes, size, space, stackLimit, stageTail);
        if (stageTail && chosen.extraBoxes() > 0 && space.workspace() > 1) {
            // One slot for the tail of a source can make that very box available for packing.
            var smaller = RestockCraftBatches.split(whole, goal, space.workspace() - 1, stackLimit, recipe);
            if (smaller.isEmpty()) return chosen;
            var alternate = arrange(stock, smaller, boxes, size, space, stackLimit, true);
            if (alternate.extraBoxes() < chosen.extraBoxes()) return alternate;
        }
        return chosen;
    }

    /** A loose delivery can go now. For a whole-box-only target reserve the existing items
     * before planning the missing part. Never count the same items as ingredients too. */
    private static Plan existingProducts(RestockTargets.Gap gap, Ledger stock, Space space,
            ToIntFunction<String> limit, BiFunction<Integer, Map<String, Integer>, CraftingPlan> recipe, int ready, boolean canCraft) {
        String key = gap.item();
        int size = 27 * gap.stackLimit();
        int capacity = space.workspace() * gap.stackLimit();
        int loose = (int)Math.min(gap.rooms().getFirst().unpackedSpace(), capacity);
        if (loose > 0) {
            int n = Math.min(ready, loose);
            var load = select(stock, Map.of(key, (long)n));
            var draws = new ArrayList<Draw>();
            for (var loan : load.loans()) draws.add(new Draw(loan, key, loan.take().get(key)));
            var direct = new Cycle(RestockCraftBatches.existing(key, n), draws, load.loose());
            return new Plan(1, 0, trips(load, 0, space), List.of(direct), true, "");
        }
        ready = Math.min(ready, size);
        var batches = new ArrayList<RestockCraftBatches.Batch>();
        int missing = size - ready;
        if (canCraft && missing > 0 && gap.wantedItems() >= size) {
            var ingredients = new LinkedHashMap<>(stock.available());
            ingredients.remove(key);
            var plan = recipe.apply(size, ingredients);
            if (plan.complete()) {
                // A sealed-only target does not require breaking up ready stock for a few crafts.
                ready = 0;
                missing = size;
            } else if (plan.produced() >= missing) {
                plan = recipe.apply(missing, ingredients);
            }
            if (plan.complete()) batches.addAll(RestockCraftBatches.split(plan, missing,
                    space.workspace(), limit, recipe));
        }
        if (ready == 0 && batches.isEmpty()) return empty("工作区无法完成一小批合成");
        if (batches.isEmpty() && RestockTargets.deliver(gap, ready, Map.of(), Map.of())
                .remainder().getOrDefault(key, 0L) > 0) return empty("现货和可制作数量不足一整盒");
        // Take only the quantity each packing cycle can physically carry.
        var direct = new ArrayList<RestockCraftBatches.Batch>();
        for (int left = ready; left > 0; left -= capacity)
            direct.add(RestockCraftBatches.existing(key, Math.min(left, capacity)));
        direct.addAll(batches);
        return arrange(stock, direct, 1, size, space, limit, true);
    }

    private static Plan arrange(Ledger stock, List<RestockCraftBatches.Batch> batches, int boxes, int size,
            Space space, ToIntFunction<String> limit, boolean stageTail) {
        var demand = new HashMap<String, Long>();
        batches.forEach(b -> b.withdraw().forEach((k, n) -> demand.merge(k, n.longValue(), Math::addExact)));
        var load = select(stock, demand);
        return schedule(load, batches, boxes, size, space, limit, stageTail);
    }

    private static Plan empty(String reason) { return new Plan(0, 0, List.of(), List.of(), false, reason); }

    private record Load(List<Loan> loans, List<Loose> loose) {}

    private static Load select(Ledger stock, Map<String, Long> demand) {
        var need = new HashMap<String, Integer>();
        demand.forEach((k, n) -> need.put(k, Math.toIntExact(n)));
        var loose = new ArrayList<Loose>();
        for (var l : stock.loose()) {
            int n = take(need, l.key(), l.count());
            if (n > 0) loose.add(new Loose(l.source(), l.key(), n));
        }
        var loans = new ArrayList<Loan>();
        var candidates = new ArrayList<>(stock.boxes());
        while (!need.isEmpty()) {
            Box best = null;
            long high = 0;
            boolean bestEmpties = false;
            for (var box : candidates) {
                long useful = 0;
                for (var e : box.contents().entrySet()) useful += Math.min(e.getValue(), need.getOrDefault(e.getKey(), 0));
                boolean empties = useful > 0 && box.contents().entrySet().stream()
                        .allMatch(e -> e.getValue() <= need.getOrDefault(e.getKey(), 0));
                if (useful > 0 && (best == null || box.ordinal() < 0 && best.ordinal() >= 0
                        || (box.ordinal() < 0) == (best.ordinal() < 0)
                                && (useful > high || useful == high && empties && !bestEmpties))) {
                    high = useful;
                    best = box;
                    bestEmpties = empties;
                }
            }
            if (best == null) throw new IllegalStateException("原料账本与库存不符");
            var taken = new LinkedHashMap<String, Integer>();
            var rest = new LinkedHashMap<>(best.contents());
            for (var e : best.contents().entrySet()) {
                int n = take(need, e.getKey(), e.getValue());
                if (n > 0) {
                    taken.put(e.getKey(), n);
                    take(rest, e.getKey(), n);
                }
            }
            loans.add(new Loan(best, Map.copyOf(taken), Map.copyOf(rest)));
            candidates.remove(best);
        }
        // A loan already costs a slot. If loose stock duplicates its last few items, take those
        // items from the loan instead and leave the corresponding loose stock in its source.
        var spareLoose = new HashMap<String, Integer>();
        loose.forEach(l -> spareLoose.merge(l.key(), l.count(), Integer::sum));
        for (int i = 0; i < loans.size(); i++) {
            var loan = loans.get(i);
            if (loan.reusable() || !loan.returnContents().entrySet().stream()
                    .allMatch(e -> e.getValue() <= spareLoose.getOrDefault(e.getKey(), 0))) continue;
            loan.returnContents().forEach((k, n) -> take(spareLoose, k, n));
            loans.set(i, new Loan(loan.box(), loan.box().contents(), Map.of()));
        }
        var selectedLoose = new ArrayList<Loose>();
        for (var l : loose) {
            int n = take(spareLoose, l.key(), l.count());
            if (n > 0) selectedLoose.add(new Loose(l.source(), l.key(), n));
        }
        // Draw from sources that can become an empty packing box first.
        loans.sort(Comparator.comparing(Loan::reusable).reversed()
                .thenComparingLong(l -> l.take().values().stream().mapToLong(Integer::longValue).sum()));
        return new Load(List.copyOf(loans), List.copyOf(selectedLoose));
    }

    private static int take(Map<String, Integer> available, String key, int wanted) {
        int count = available.getOrDefault(key, 0);
        int n = Math.min(count, wanted);
        if (n == count) available.remove(key);
        else available.put(key, count - n);
        return n;
    }

    private static Plan schedule(Load load, List<RestockCraftBatches.Batch> batches, int boxes, int size,
            Space space, ToIntFunction<String> limit, boolean stageTail) {
        var stock = new ArrayList<Map<String, Integer>>();
        load.loans().forEach(l -> stock.add(new HashMap<>(l.take())));
        int[] looseLeft = load.loose().stream().mapToInt(Loose::count).toArray();
        var cycles = new ArrayList<Cycle>();
        for (var batch : batches) {
            var need = new HashMap<>(batch.withdraw());
            var draws = new ArrayList<Draw>();
            for (int i = 0; i < load.loans().size(); i++) {
                var loan = load.loans().get(i);
                var left = stock.get(i);
                if (left.isEmpty()) continue;
                for (var key : loan.take().keySet()) {
                    int n = take(need, key, left.getOrDefault(key, 0));
                    if (n > 0) {
                        take(left, key, n);
                        draws.add(new Draw(loan, key, n));
                    }
                }
            }
            var loose = new ArrayList<Loose>();
            for (int i = 0; i < looseLeft.length; i++) {
                var l = load.loose().get(i);
                int n = take(need, l.key(), looseLeft[i]);
                if (n > 0) {
                    looseLeft[i] -= n;
                    loose.add(new Loose(l.source(), l.key(), n));
                }
            }
            cycles.add(new Cycle(batch, List.copyOf(draws), List.copyOf(loose)));
        }
        var remaining = new HashMap<Loan, Integer>();
        for (var loan : load.loans()) {
            if (loan.reusable()) remaining.put(loan, loan.take().values().stream().mapToInt(Integer::intValue).sum());
        }
        int empty = 0, extra = 0, packed = 0;
        for (int i = 0; i < cycles.size(); i++) {
            var cycle = cycles.get(i);
            int required = Math.ceilDiv(packed + cycle.batch().pack(), size);
            for (var draw : cycle.draws()) {
                var left = remaining.computeIfPresent(draw.loan(), (loan, count) -> count - draw.count());
                if (left != null && left == 0) empty++;
            }
            if (empty + extra < required) {
                // One cycle adds at most one box. Only stage a source that can actually be emptied.
                var candidates = cycle.draws().stream().map(Draw::loan).distinct()
                        .filter(l -> remaining.getOrDefault(l, 0) > 0)
                        .sorted(Comparator.comparingInt(remaining::get)).toList();
                for (var loan : candidates) {
                    if (stageSource(cycles, i, loan, space.workspace(), limit, stageTail)) {
                        remaining.remove(loan);
                        empty++;
                        break;
                    }
                }
            }
            packed += cycle.batch().pack();
            extra = Math.max(extra, Math.ceilDiv(packed, size) - empty);
        }
        return new Plan(boxes, extra, trips(load, extra, space), List.copyOf(cycles), false, "");
    }

    private static boolean stageSource(List<Cycle> cycles, int start, Loan loan, int workspace,
            ToIntFunction<String> limit, boolean tryBeforeCraft) {
        var staged = new LinkedHashMap<String, Integer>();
        int last = start;
        for (int i = start + 1; i < cycles.size(); i++) {
            for (var draw : cycles.get(i).draws()) if (draw.loan().equals(loan)) {
                staged.merge(draw.key(), draw.count(), Math::addExact);
                last = i;
            }
        }
        if (staged.isEmpty()) return false;
        // A large intermediate can fill the entire backpack. The finished product may be
        // much smaller, leaving room for the rest of the source just before packing.
        boolean early = tryBeforeCraft && fits(cycles, start, last, loan, staged, workspace, limit, true);
        if (!early && !fits(cycles, start, last, loan, staged, workspace, limit, false)) return false;
        for (int i = start; i <= last; i++) {
            var c = cycles.get(i);
            var draws = new ArrayList<>(c.draws());
            var beforePacking = new ArrayList<Draw>();
            if (i == start) {
                if (early) draws.removeIf(d -> {
                    if (!d.loan().equals(loan)) return false;
                    staged.merge(d.key(), d.count(), Math::addExact);
                    return true;
                });
                staged.forEach((k, n) -> (early ? draws : beforePacking).add(new Draw(loan, k, n)));
            } else draws.removeIf(d -> d.loan().equals(loan));
            cycles.set(i, new Cycle(c.batch(), List.copyOf(draws), c.loose(), List.copyOf(beforePacking)));
        }
        return true;
    }

    private static boolean fits(List<Cycle> cycles, int start, int last, Loan loan, Map<String,Integer> staged,
            int workspace, ToIntFunction<String> limit, boolean early) {
        var held = new HashMap<String, Integer>();
        for (int i = 0; i <= last; i++) {
            var c = cycles.get(i);
            if (i == start && early) staged.forEach((k, n) -> held.merge(k, n, Math::addExact));
            for (var draw : c.draws()) {
                if (i > start && draw.loan().equals(loan)) continue;
                held.merge(draw.key(), draw.count(), Math::addExact);
            }
            c.loose().forEach(l -> held.merge(l.key(), l.count(), Math::addExact));
            if (RestockCraftBatches.replay(c.batch().craft(), held, limit) > workspace) return false;
            var product = c.batch().craft().targetKey();
            c.batch().release().forEach((k, n) -> {
                if (!k.equals(product)) held.merge(k, -n, Integer::sum);
            });
            c.beforePacking().forEach(d -> held.merge(d.key(), d.count(), Math::addExact));
            if (i == start && !early) staged.forEach((k, n) -> held.merge(k, n, Math::addExact));
            if (RestockCraftBatches.slots(held, limit) > workspace) return false;
            held.merge(product, -c.batch().pack(), Integer::sum);
        }
        return true;
    }

    // Loose ingredients stay in their source until the corresponding crafting cycle.
    private static List<Trip> trips(Load load, int extra, Space space) {
        var trips = new ArrayList<Trip>();
        int capacity = space.hotbarFree() + space.mainFree();
        for (int index = 0; index < load.loans().size() || extra > 0;) {
            if (capacity == 0) throw new IllegalStateException("没有可搬运潜影盒的空格");
            int empties = Math.min(extra, capacity);
            int end = Math.min(load.loans().size(), index + capacity - empties);
            var loans = List.copyOf(load.loans().subList(index, end));
            trips.add(new Trip(loans, empties));
            extra -= empties;
            index = end;
        }
        return List.copyOf(trips);
    }
}
