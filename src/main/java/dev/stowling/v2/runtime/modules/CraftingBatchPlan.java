package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot.Amount;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;

/** A read-only sequence. Only complete, individually executable recipes appear in batches. */
public record CraftingBatchPlan(int requested, List<Batch> batches, Limit limit, List<CraftingPlan.Obstacle> obstacles) {
    public enum Limit { NONE, MATERIALS, SPACE, QUOTA }

    public CraftingBatchPlan {
        batches = List.copyOf(batches);
        obstacles = List.copyOf(obstacles);
    }

    /** Output goes toward the request. Release includes any extra yield and unused returns.
     * Carry stays in place for the next batch. Peaks are in recipe step order. */
    public record Batch(CraftingPlan craft, Map<String, Integer> withdraw, Map<String, Integer> carry,
            Map<String, Integer> release, int output, List<Integer> stepPeaks) {
        public Batch {
            withdraw = Map.copyOf(withdraw);
            carry = Map.copyOf(carry);
            release = Map.copyOf(release);
            stepPeaks = List.copyOf(stepPeaks);
        }

        public int peakSlots() {
            return java.util.Collections.max(stepPeaks);
        }
    }

    public long produced() {
        return batches.stream().mapToLong(b -> b.craft().produced()).sum();
    }

    static int remaining(String target, long perItemStacks, long totalStacks, Map<String, Long> confirmed,
            ToIntFunction<String> limit) {
        if (perItemStacks < 0 || totalStacks < 0) throw new IllegalArgumentException("生产额度不能为负");
        var units = BigInteger.ONE;
        var left = BigInteger.valueOf(totalStacks);
        for (var entry : confirmed.entrySet()) {
            if (entry.getValue() < 0) throw new IllegalArgumentException("已确认产量不能为负");
            var size = BigInteger.valueOf(stackSize(limit, entry.getKey()));
            var factor = size.divide(units.gcd(size));
            units = units.multiply(factor);
            left = left.multiply(factor).subtract(units.divide(size).multiply(BigInteger.valueOf(entry.getValue())));
        }
        var size = BigInteger.valueOf(stackSize(limit, target));
        var single = size.multiply(BigInteger.valueOf(perItemStacks))
                .subtract(BigInteger.valueOf(confirmed.getOrDefault(target, 0L)));
        return left.multiply(size).divide(units).min(single).max(BigInteger.ZERO)
                .min(BigInteger.valueOf(Integer.MAX_VALUE)).intValueExact();
    }

    private static int stackSize(ToIntFunction<String> lookup, String key) {
        int size = lookup.applyAsInt(key);
        if (size <= 0) throw new IllegalArgumentException("物品堆叠上限无效 " + key);
        return size;
    }

    static CraftingBatchPlan plan(CraftingPlanner planner, CraftingRecipeSnapshot book, CraftingPlanRequest request,
            int workspace, List<Amount> carried, int quota, ToIntFunction<String> lookup) {
        if (workspace < 0 || workspace > 27 || quota < 0 || carried.size() > workspace)
            throw new IllegalArgumentException("可用主背包格、已携带格数或生产额度无效");
        var sizes = new HashMap<String, Integer>();
        ToIntFunction<String> size = k -> sizes.computeIfAbsent(k, key -> stackSize(lookup, key));
        var held = new HashMap<String, Integer>();
        for (var stack : carried) {
            if (stack.count() <= 0 || stack.count() > size.applyAsInt(stack.itemKey())
                    || held.merge(stack.itemKey(), stack.count(), Math::addExact)
                            > request.available().getOrDefault(stack.itemKey(), 0))
                throw new IllegalArgumentException("已携带材料与可用库存不符 " + stack.itemKey());
        }
        int requested = request.targetCount();
        if (quota == 0) return new CraftingBatchPlan(requested, List.of(), Limit.QUOTA, List.of());
        if (workspace == 0) return new CraftingBatchPlan(requested, List.of(), Limit.SPACE, List.of());
        String target = request.targetKey();
        var whole = planner.plan(book, new CraftingPlanRequest(target, Math.min(requested, quota),
                request.available(), request.workstations(), request.maxDepth()));
        int remaining = (int) Math.min(whole.requested(), whole.produced());
        Limit reason = !whole.complete() ? Limit.MATERIALS : requested > quota ? Limit.QUOTA : Limit.NONE;
        // Reserve the ingredients selected for the entire order. Carried stacks already
        // occupy workspace and must not also be counted as available for withdrawal.
        var stock = new HashMap<String, Integer>();
        whole.baseMaterials().forEach((key, n) -> {
            int needed = Math.toIntExact(n) - held.getOrDefault(key, 0);
            if (needed > 0) stock.put(key, needed);
        });
        var reusable = new HashSet<String>();
        boolean shared = false;
        for (var step : whole.steps()) {
            for (var key : new HashSet<>(step.inputs().values())) {
                if (!reusable.add(key)) shared = true;
            }
        }
        int stack = size.applyAsInt(target);
        int capacity = Math.multiplyExact(workspace, stack);
        var batches = new ArrayList<Batch>();
        var opening = List.copyOf(carried);
        while (remaining > 0) {
            var available = new HashMap<>(stock);
            opening.forEach(s -> available.merge(s.itemKey(), s.count(), Math::addExact));
            int upper = Math.min(remaining, Math.min(capacity, quota));
            int lower = 1;
            int count = upper;
            Trial best = null;
            Limit blocked = Limit.QUOTA;
            while (lower <= upper) {
                var craft = count == whole.requested() && batches.isEmpty() && whole.complete() ? whole
                        : planner.plan(book, new CraftingPlanRequest(target, count, available,
                                request.workstations(), request.maxDepth()));
                Trial trial = null;
                if (!craft.complete()) blocked = Limit.MATERIALS;
                else if (craft.produced() > quota) blocked = Limit.QUOTA;
                else {
                    trial = measure(craft, opening, reusable, remaining, workspace, size);
                    if (trial == null) blocked = Limit.SPACE;
                }
                if (trial != null) {
                    best = trial;
                    lower = trial.batch.output() + 1;
                } else upper = count - 1;
                count = lower + (upper - lower) / 2;
            }
            if (best == null) {
                reason = blocked;
                if (!opening.isEmpty() && !batches.isEmpty()) {
                    var last = batches.removeLast();
                    var release = new HashMap<>(last.release());
                    last.carry().forEach((key, n) -> release.merge(key, n, Math::addExact));
                    batches.add(new Batch(last.craft(), last.withdraw(), Map.of(), release,
                            last.output(), last.stepPeaks()));
                }
                break;
            }
            // A shared ingredient should feed all dependent steps in whole output stacks.
            int output = best.batch.output();
            if (shared && output < remaining && output > stack && output % stack != 0) {
                int aligned = output / stack * stack;
                var craft = planner.plan(book, new CraftingPlanRequest(target, aligned, available,
                        request.workstations(), request.maxDepth()));
                if (craft.produced() == aligned) {
                    var trial = measure(craft, opening, reusable, remaining, workspace, size);
                    if (trial != null) best = trial;
                }
            }
            var batch = best.batch;
            // With one input and no carry, repeated cycles have the same recipe and peak.
            int repeats = 1;
            if (stock.size() == 1 && opening.isEmpty() && batch.withdraw().size() == 1
                    && batch.carry().isEmpty() && batch.release().isEmpty() && batch.output() == batch.craft().produced()) {
                var input = batch.withdraw().entrySet().iterator().next();
                repeats = Math.min(remaining / batch.output(), stock.get(input.getKey()) / input.getValue());
            }
            for (int i = 0; i < repeats; i++) batches.add(batch);
            for (var input : batch.withdraw().entrySet()) {
                String key = input.getKey();
                int left = stock.get(key) - Math.multiplyExact(repeats, input.getValue());
                if (left == 0) stock.remove(key);
                else stock.put(key, left);
            }
            opening = best.next;
            remaining -= repeats * batch.output();
            quota -= Math.toIntExact(repeats * batch.craft().produced());
        }
        return new CraftingBatchPlan(requested, batches, reason, whole.obstacles());
    }

    private record Trial(Batch batch, List<Amount> next) {}

    private static Trial measure(CraftingPlan craft, List<Amount> opening, Set<String> reusable,
            int remaining, int workspace, ToIntFunction<String> size) {
        var slots = new ArrayList<>(opening);
        var withdraw = new HashMap<String, Integer>();
        for (var entry : craft.baseMaterials().entrySet()) {
            String key = entry.getKey();
            int held = opening.stream().filter(s -> s.itemKey().equals(key)).mapToInt(Amount::count).sum();
            int n = Math.toIntExact(entry.getValue()) - held;
            if (n <= 0) continue;
            if (!add(slots, key, n, workspace, size)) return null;
            withdraw.put(key, n);
        }
        var peaks = new ArrayList<Integer>();
        for (var step : craft.steps()) {
            int peak = slots.size();
            int wave = step.returned().isEmpty() ? step.inputs().values().stream().mapToInt(size).min().orElseThrow() : 1;
            for (int left = step.crafts(); left > 0;) {
                int runs = Math.min(left, wave);
                // A recipe with returns needs room for all outputs before the input slots are released.
                if (step.returned().isEmpty()) consume(slots, step, runs);
                var result = step.resultPerCraft();
                if (!add(slots, result.itemKey(), Math.multiplyExact(result.count(), runs), workspace, size)) return null;
                for (var entry : step.returned().entrySet()) {
                    int n = Math.toIntExact(entry.getValue() / step.crafts());
                    if (!add(slots, entry.getKey(), n, workspace, size)) return null;
                }
                peak = Math.max(peak, slots.size());
                if (!step.returned().isEmpty()) consume(slots, step, runs);
                left -= runs;
            }
            peaks.add(peak);
        }
        int output = (int) Math.min(remaining, craft.produced());
        remove(slots, craft.targetKey(), output);
        var carry = new HashMap<String, Integer>();
        var release = new HashMap<String, Integer>();
        slots.removeIf(s -> {
            boolean keep = output < remaining && reusable.contains(s.itemKey()) && !s.itemKey().equals(craft.targetKey());
            (keep ? carry : release).merge(s.itemKey(), s.count(), Math::addExact);
            return !keep;
        });
        return new Trial(new Batch(craft, withdraw, carry, release, output, peaks), slots);
    }

    private static boolean add(List<Amount> slots, String key, int count, int workspace, ToIntFunction<String> size) {
        int limit = size.applyAsInt(key);
        for (int i = 0; i < slots.size() && count > 0; i++) {
            var s = slots.get(i);
            if (!s.itemKey().equals(key) || s.count() == limit) continue;
            int n = Math.min(count, limit - s.count());
            slots.set(i, new Amount(key, s.count() + n));
            count -= n;
        }
        while (count > 0) {
            if (slots.size() == workspace) return false;
            int n = Math.min(count, limit);
            slots.add(new Amount(key, n));
            count -= n;
        }
        return true;
    }

    private static void consume(List<Amount> slots, CraftingPlan.Step step, int runs) {
        for (var key : step.inputs().values()) remove(slots, key, runs);
    }

    // Consume in slot order. A partly used stack and a separate tail still occupy two slots.
    private static void remove(List<Amount> slots, String key, int count) {
        for (int i = 0; i < slots.size() && count > 0; i++) {
            var stack = slots.get(i);
            if (!stack.itemKey().equals(key)) continue;
            if (stack.count() > count) {
                slots.set(i, new Amount(key, stack.count() - count));
                return;
            }
            count -= stack.count();
            slots.remove(i--);
        }
        if (count != 0) throw new IllegalStateException("工序缺少已计划的材料 " + key);
    }
}
