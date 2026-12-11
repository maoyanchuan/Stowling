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
    public record Trip(List<Loan> loans, List<Loose> loose, int extraBoxes) {}
    public record Draw(Loan loan, String key, int count) {}
    /** Craft, unload release, pack prefix into open boxes, pull advance, then pack the balance. */
    public record Cycle(RestockCraftBatches.Batch batch, List<Draw> draws, List<Loose> loose,
            int packingPrefix, List<Draw> advance, int peakSlots) {}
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
        var whole = recipe.apply(wanted, stock.available());
        int available = (int) Math.min(wanted, whole.produced());
        if (available == 0) return empty("原料不足，无法制作一次");
        var delivery = RestockTargets.deliver(gap, available, Map.of(), Map.of());
        int goal = available - Math.toIntExact(delivery.remainder().getOrDefault(product, 0L));
        if (goal == 0) return empty("成品不足整盒，目标箱没有可收散货或半盒的位置");
        int boxes = Math.ceilDiv(goal, size);
        if (whole.produced() > goal && whole.requested() != goal) whole = recipe.apply(goal, stock.available());

        // Crafting normally uses stocked intermediates first. Try leaving boxed intermediates
        // behind when the same recipe book can expand a denser raw material instead.
        var compressed = new HashMap<>(stock.available());
        var looseCounts = new HashMap<String, Integer>();
        stock.loose().forEach(l -> looseCounts.merge(l.key(), l.count(), Math::addExact));
        for (var r : book.recipes()) {
            String key = r.result().itemKey();
            if (!stations.contains(r.layout().workstation()) || r.cells().size() != 1 || r.result().count() <= 1
                    || !whole.baseMaterials().containsKey(key)) continue;
            var inputs = r.cells().values().iterator().next().alternatives();
            long compact = 0;
            for (var input : inputs.keySet()) {
                compact += Math.max(0L, stock.available().getOrDefault(input, 0)
                        - whole.baseMaterials().getOrDefault(input, 0L));
            }
            if (compact > 0) {
                long stillNeeded = whole.baseMaterials().get(key) - compact * r.result().count();
                int keep = Math.toIntExact(Math.max(looseCounts.getOrDefault(key, 0), stillNeeded));
                compressed.merge(key, keep, Math::min);
            }
        }
        if (!compressed.equals(stock.available())) {
            var alternative = recipe.apply(goal, compressed);
            if (alternative.complete() && select(stock, alternative.baseMaterials()).loans().size()
                    < select(stock, whole.baseMaterials()).loans().size()) whole = alternative;
        }
        var batches = RestockCraftBatches.split(whole, goal, size, space.workspace(), size, stackLimit, recipe);
        if (batches.size() == 1 && delivery.allocations().stream()
                .allMatch(a -> a.fullBoxes() == 0 && a.partialBoxItems() == 0)) {
            var batch = batches.getFirst();
            var load = select(stock, batch.craft().baseMaterials());
            var draws = new ArrayList<Draw>();
            for (var loan : load.loans()) loan.take().forEach((k, n) -> draws.add(new Draw(loan, k, n)));
            var direct = new Cycle(batch, draws, load.loose(), 0, List.of(), batch.peakSlots());
            return new Plan(boxes, 0, trips(load, 0, space, stackLimit), List.of(direct), true, "");
        }
        var chosen = arrange(stock, batches, boxes, size, space, stackLimit);
        // A large first batch can crowd out the last stack in a reusable source box.
        long reusable = chosen.trips().stream().flatMap(t -> t.loans().stream()).filter(Loan::reusable).count();
        if (chosen.extraBoxes() > Math.max(0, boxes - reusable) && batches.getFirst().pack() > size / 27) {
            var smaller = RestockCraftBatches.split(whole, goal, size, space.workspace(), size / 27, stackLimit, recipe);
            var alternate = arrange(stock, smaller, boxes, size, space, stackLimit);
            if (alternate.extraBoxes() < chosen.extraBoxes()) return alternate;
        }
        return chosen;
    }

    private static Plan arrange(Ledger stock, List<RestockCraftBatches.Batch> batches, int boxes, int size,
            Space space, ToIntFunction<String> stackLimit) {
        var demand = new HashMap<String, Long>();
        batches.forEach(b -> b.withdraw().forEach((k, n) -> demand.merge(k, n.longValue(), Math::addExact)));
        var load = select(stock, demand);
        return schedule(load, batches, boxes, size, space, stackLimit);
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
                if (useful > high || useful == high && empties && !bestEmpties) {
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
            Space space, ToIntFunction<String> stackLimit) {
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
            cycles.add(new Cycle(batch, draws, List.copyOf(loose), 0, List.of(), batch.peakSlots()));
        }
        int extra = recycle(load.loans(), cycles, size, space, stackLimit);
        return new Plan(boxes, extra, trips(load, extra, space, stackLimit), List.copyOf(cycles), false, "");
    }

    private static int recycle(List<Loan> loans, List<Cycle> cycles, int size, Space space,
            ToIntFunction<String> limit) {
        var remaining = new LinkedHashMap<Loan, Map<String, Integer>>();
        loans.stream().filter(Loan::reusable).forEach(l -> remaining.put(l, new HashMap<>(l.take())));
        int reusable = remaining.size();
        var extraHeld = new ArrayList<Map<String, Integer>>();
        cycles.forEach(c -> extraHeld.add(new HashMap<>()));
        int packed = 0, extra = 0;
        for (int i = 0; i < cycles.size(); i++) {
            var c = cycles.get(i);
            for (var d : c.draws()) {
                var left = remaining.get(d.loan());
                if (left != null) {
                    take(left, d.key(), d.count());
                    if (left.isEmpty()) remaining.remove(d.loan());
                }
            }
            int available = extra + reusable - remaining.size();
            int prefix = (int) Math.min(c.batch().pack(), (long) available * size - packed);
            packed += c.batch().pack();
            int required = Math.ceilDiv(packed, size);
            var advance = new ArrayList<Draw>();
            var held = new HashMap<>(c.batch().carry());
            for (var e : extraHeld.get(i).entrySet()) held.merge(e.getKey(), e.getValue(), Integer::sum);
            held.merge(c.batch().craft().targetKey(), c.batch().pack() - prefix, Integer::sum);
            for (var it = remaining.entrySet().iterator(); available < required && it.hasNext();) {
                var entry = it.next();
                var trial = new HashMap<>(held);
                entry.getValue().forEach((k, n) -> trial.merge(k, n, Integer::sum));
                // The output is already in the backpack. Only later crafts still need their buffer.
                if (RestockCraftBatches.slots(trial, limit) > space.mainFree()
                        || !canAdvance(cycles, extraHeld, i, entry.getKey(), entry.getValue(), space.workspace(), limit)) continue;
                held = trial;
                entry.getValue().forEach((k, n) -> advance.add(new Draw(entry.getKey(), k, n)));
                it.remove();
                available++;
            }
            int peak = Math.max(c.peakSlots(), RestockCraftBatches.slots(held, limit));
            cycles.set(i, new Cycle(c.batch(), List.copyOf(c.draws()), c.loose(), prefix, List.copyOf(advance), peak));
            extra += Math.max(0, required - available);
        }
        return extra;
    }

    /** Move later withdrawals forward only if their raw stacks fit throughout every intervening craft. */
    private static boolean canAdvance(List<Cycle> cycles, List<Map<String, Integer>> extraHeld, int start,
            Loan loan, Map<String, Integer> early, int workspace, ToIntFunction<String> limit) {
        var unused = new HashMap<>(early);
        var peaks = new ArrayList<Integer>();
        var padding = new ArrayList<Map<String, Integer>>();
        for (int j = start + 1; !unused.isEmpty(); j++) {
            var c = cycles.get(j);
            c.draws().stream().filter(d -> loan.equals(d.loan())).forEach(d -> take(unused, d.key(), d.count()));
            var more = new HashMap<>(extraHeld.get(j));
            unused.forEach((k, n) -> more.merge(k, n, Integer::sum));
            var held = new HashMap<>(cycles.get(j - 1).batch().carry());
            c.batch().withdraw().forEach((k, n) -> held.merge(k, n, Integer::sum));
            more.forEach((k, n) -> held.merge(k, n, Integer::sum));
            int peak = RestockCraftBatches.replay(c.batch().craft(), held, limit);
            if (peak > workspace) return false;
            peaks.add(peak);
            padding.add(more);
        }
        for (int offset = 0; offset < peaks.size(); offset++) {
            int j = start + 1 + offset;
            var c = cycles.get(j);
            c.draws().removeIf(d -> loan.equals(d.loan()));
            extraHeld.set(j, padding.get(offset));
            cycles.set(j, new Cycle(c.batch(), c.draws(), c.loose(), 0, List.of(), peaks.get(offset)));
        }
        return true;
    }

    private static List<Trip> trips(Load load, int extra, Space space, ToIntFunction<String> limit) {
        var trips = new ArrayList<Trip>();
        int loanIndex = 0, looseIndex = 0, carriedFromStack = 0;
        int cargo = space.mainFree() - space.workspace();
        while (loanIndex < load.loans().size() || looseIndex < load.loose().size() || extra > 0) {
            var loose = new ArrayList<Loose>();
            int slots = 0;
            while (slots < cargo && looseIndex < load.loose().size()) {
                var l = load.loose().get(looseIndex);
                int n = Math.min(l.count() - carriedFromStack, limit.applyAsInt(l.key()));
                loose.add(new Loose(l.source(), l.key(), n));
                slots++;
                carriedFromStack += n;
                if (carriedFromStack == l.count()) {
                    looseIndex++;
                    carriedFromStack = 0;
                }
            }
            int free = space.hotbarFree() + cargo - slots;
            int end = Math.min(load.loans().size(), loanIndex + free);
            var loans = List.copyOf(load.loans().subList(loanIndex, end));
            loanIndex = end;
            int empties = Math.min(extra, free - loans.size());
            extra -= empties;
            if (slots + loans.size() + empties == 0) throw new IllegalStateException("预留工作区后没有搬运空格");
            trips.add(new Trip(loans, List.copyOf(loose), empties));
        }
        return List.copyOf(trips);
    }
}

