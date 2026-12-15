package dev.stowling.client.automation;

import dev.stowling.v2.runtime.modules.CraftingPlan;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.ToIntFunction;

/** Plans the exact CraftingModule input for each withdrawal/craft/pack cycle. */
public final class RestockCraftBatches {
    private RestockCraftBatches() {}

    public record Batch(CraftingPlan craft, Map<String, Integer> withdraw, Map<String, Integer> carry,
            Map<String, Integer> release, int pack, int peakSlots) {}

    /** Transfer-only batch, with no workstation actions. */
    static Batch existing(String key, int count) {
        return new Batch(new CraftingPlan(0, key, count, 0, List.of(), Map.of(), Map.of(), Map.of(), List.of()),
                Map.of(key, count), Map.of(), Map.of(), count, 0);
    }

    /** carry is retained in the workspace; release is unloaded before the next cycle. */
    static List<Batch> split(CraftingPlan whole, int goal, int workspace,
            ToIntFunction<String> limit, BiFunction<Integer, Map<String, Integer>, CraftingPlan> plan) {
        var raw = new LinkedHashMap<String, Integer>();
        whole.baseMaterials().forEach((k, n) -> raw.put(k, Math.toIntExact(n)));
        var reusable = new HashSet<String>();
        boolean sharedInput = false;
        for (var step : whole.steps()) {
            for (String key : new HashSet<>(step.inputs().values())) {
                if (!reusable.add(key)) sharedInput = true;
            }
        }
        Map<String, Integer> carry = Map.of();
        var batches = new ArrayList<Batch>();
        int stackSize = limit.applyAsInt(whole.targetKey());
        int productCap = Math.multiplyExact(workspace, stackSize);
        if (whole.steps().size() == 1) {
            var step = whole.steps().getFirst();
            if (step.inputs().size() == 1 && step.returned().isEmpty()) {
                int inputStack = limit.applyAsInt(step.inputs().values().iterator().next());
                int perStack = Math.multiplyExact(inputStack, step.resultPerCraft().count());
                int fullInputs = Math.min(workspace, productCap / perStack);
                if (fullInputs > 0) productCap = fullInputs * perStack;
            }
        }
        int remaining = goal;
        Batch repeatable = null;
        while (remaining > 0) {
            var available = new HashMap<>(raw);
            carry.forEach((k, n) -> available.merge(k, n, Math::addExact));
            int upper = Math.min(remaining, productCap);
            if (whole.steps().size() > 1 || !whole.returned().isEmpty()) {
                int boxSize = 27 * stackSize;
                upper = Math.min(upper, boxSize - (goal - remaining) % boxSize);
            }
            int wanted = upper;
            int lower = 1;
            int mid = upper;
            Batch best = null;
            if (repeatable != null && carry.isEmpty() && repeatable.pack() <= upper
                    && repeatable.withdraw().entrySet().stream().allMatch(e -> raw.get(e.getKey()) >= e.getValue())) {
                best = repeatable;
                lower = upper + 1;
            }
            while (lower <= upper) {
                var candidate = batches.isEmpty() && mid == whole.requested() && whole.complete()
                        ? whole : plan.apply(mid, available);
                var batch = candidate.complete() ? measure(candidate, carry, reusable, remaining, limit) : null;
                if (batch != null && batch.peakSlots() <= workspace) {
                    best = batch;
                    lower = mid + 1;
                } else upper = mid - 1;
                mid = lower + (upper - lower) / 2;
            }
            if (best == null) return List.of();
            // When two steps share an ingredient, size both from the same whole stacks
            // of finished goods. Let the recipe planner deduct stock and round each yield.
            if (sharedInput && best.pack() < wanted && best.pack() % stackSize != 0
                    && best.pack() > stackSize) {
                int aligned = best.pack() / stackSize * stackSize;
                var candidate = plan.apply(aligned, available);
                if (candidate.complete()) {
                    var batch = measure(candidate, carry, reusable, remaining, limit);
                    if (batch.peakSlots() <= workspace && batch.pack() == aligned) best = batch;
                }
            }
            // Reuse the largest validated cycle, never a smaller end-of-box tail.
            // With a single raw ingredient and no carry in either direction the inputs are identical.
            if (whole.steps().size() > 1 && raw.size() == 1 && carry.isEmpty()
                    && best.carry().isEmpty() && best.release().isEmpty()
                    && (repeatable == null || best.pack() > repeatable.pack())) repeatable = best;
            best.withdraw().forEach((k, n) -> raw.compute(k, (key, before) -> before - n));
            carry = best.carry();
            remaining -= best.pack();
            batches.add(best);
        }
        return List.copyOf(batches);
    }

    private static Batch measure(CraftingPlan plan, Map<String, Integer> carry, Set<String> reusable,
            int remaining, ToIntFunction<String> limit) {
        var held = new HashMap<>(carry);
        var withdraw = new LinkedHashMap<String, Integer>();
        plan.baseMaterials().forEach((k, n) -> {
            int need = Math.max(0, Math.toIntExact(n) - held.getOrDefault(k, 0));
            if (need > 0) {
                withdraw.put(k, need);
                held.merge(k, need, Math::addExact);
            }
        });
        int peak = replay(plan, held, limit);
        int pack = Math.toIntExact(Math.min(remaining, plan.produced()));
        held.compute(plan.targetKey(), (k, n) -> n == pack ? null : n - pack);
        var release = new LinkedHashMap<String, Integer>();
        held.entrySet().removeIf(e -> {
            if (pack < remaining && reusable.contains(e.getKey()) && !e.getKey().equals(plan.targetKey())) return false;
            release.put(e.getKey(), e.getValue());
            return true;
        });
        return new Batch(plan, Map.copyOf(withdraw), Map.copyOf(held), Map.copyOf(release), pack, peak);
    }

    static int replay(CraftingPlan plan, Map<String, Integer> held, ToIntFunction<String> limit) {
        int peak = slots(held, limit);
        for (var step : plan.steps()) {
            if (step.returned().isEmpty()) {
                int wave = step.inputs().values().stream().mapToInt(limit).min().orElseThrow();
                var inputs = new HashMap<String, Integer>();
                step.inputs().values().forEach(key -> inputs.merge(key, 1, Integer::sum));
                for (int remaining = step.crafts(); remaining > 0;) {
                    int n = Math.min(remaining, wave);
                    int partialSlots = 0;
                    for (var input : inputs.entrySet()) {
                        String key = input.getKey();
                        int before = held.get(key);
                        int used = n * input.getValue();
                        int left = before - used;
                        if (left == 0) {
                            held.remove(key);
                        } else {
                            held.put(key, left);
                            // Full stacks may be consumed first. A partial stack in another
                            // slot does not disappear just because the totals could merge.
                            int size = limit.applyAsInt(key);
                            int occupied = Math.ceilDiv(before, size) - used / size;
                            partialSlots += occupied - Math.ceilDiv(left, size);
                        }
                    }
                    held.merge(step.resultPerCraft().itemKey(), n * step.resultPerCraft().count(), Math::addExact);
                    peak = Math.max(peak, slots(held, limit) + partialSlots);
                    remaining -= n;
                }
                continue;
            }
            var outputs = new HashMap<String, Integer>();
            step.returned().forEach((k, n) -> outputs.put(k, Math.toIntExact(n / step.crafts())));
            outputs.merge(step.resultPerCraft().itemKey(), step.resultPerCraft().count(), Math::addExact);
            var change = new HashMap<>(outputs);
            step.inputs().values().forEach(key -> change.merge(key, -1, Math::addExact));
            // Immediately before the first input is consumed. Later peaks can only occur
            // when a growing item crosses a stack boundary. All other stacks shrink or stay put.
            outputs.forEach((key, count) -> held.merge(key, count, Math::addExact));
            int remaining = step.crafts() - 1;
            while (true) {
                peak = Math.max(peak, slots(held, limit));
                if (remaining == 0) break;
                int jump = remaining;
                for (var e : change.entrySet()) {
                    if (e.getValue() <= 0) continue;
                    int count = held.get(e.getKey());
                    int stack = limit.applyAsInt(e.getKey());
                    int slack = (stack - count % stack) % stack;
                    jump = Math.min(jump, slack / e.getValue() + 1);
                }
                int runs = jump;
                change.forEach((key, delta) -> held.merge(key, Math.multiplyExact(runs, delta), Math::addExact));
                remaining -= runs;
            }
            step.inputs().values().forEach(key -> held.compute(key, (k, n) -> n == 1 ? null : n - 1));
        }
        return peak;
    }

    static int slots(Map<String, Integer> counts, ToIntFunction<String> limit) {
        int slots = 0;
        for (var e : counts.entrySet()) slots += Math.ceilDiv(e.getValue(), limit.applyAsInt(e.getKey()));
        return slots;
    }
}

