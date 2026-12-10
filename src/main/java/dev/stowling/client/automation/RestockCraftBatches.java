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

    /** carry is retained in the workspace; release is unloaded before the next cycle. */
    static List<Batch> split(CraftingPlan whole, int goal, int boxSize, int workspace, int productCap,
            ToIntFunction<String> limit, BiFunction<Integer, Map<String, Integer>, CraftingPlan> plan) {
        var raw = new LinkedHashMap<String, Integer>();
        whole.baseMaterials().forEach((k, n) -> raw.put(k, Math.toIntExact(n)));
        var reusable = new HashSet<String>();
        whole.steps().forEach(s -> reusable.addAll(s.inputs().values()));
        Map<String, Integer> carry = Map.of();
        var batches = new ArrayList<Batch>();
        int remaining = goal;
        while (remaining > 0) {
            var available = new HashMap<>(raw);
            carry.forEach((k, n) -> available.merge(k, n, Math::addExact));
            int toBoxBoundary = boxSize - (goal - remaining) % boxSize;
            int upper = Math.min(remaining, Math.min(toBoxBoundary, productCap));
            int lower = 1;
            Batch best = null;
            while (lower <= upper) {
                int mid = lower + (upper - lower) / 2;
                var candidate = plan.apply(mid, available);
                var batch = candidate.complete() ? measure(candidate, carry, reusable, remaining, limit) : null;
                if (batch != null && batch.peakSlots() <= workspace) {
                    best = batch;
                    lower = mid + 1;
                } else upper = mid - 1;
            }
            if (best == null) throw new IllegalStateException("工作区无法完成一小批合成");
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
            var outputs = new HashMap<String, Integer>();
            step.returned().forEach((k, n) -> outputs.put(k, Math.toIntExact(n / step.crafts())));
            outputs.merge(step.resultPerCraft().itemKey(), step.resultPerCraft().count(), Math::addExact);
            // The workstation checks room for its outputs before consuming inputs. Replayed one
            // craft at a time, returns from this operation can finance the next operation.
            for (int run = 0; run < step.crafts(); run++) {
                outputs.forEach((k, n) -> held.merge(k, n, Math::addExact));
                peak = Math.max(peak, slots(held, limit));
                step.inputs().values().forEach(k -> held.compute(k, (key, n) -> n == 1 ? null : n - 1));
            }
        }
        return peak;
    }

    static int slots(Map<String, Integer> counts, ToIntFunction<String> limit) {
        int slots = 0;
        for (var e : counts.entrySet()) slots += Math.ceilDiv(e.getValue(), limit.applyAsInt(e.getKey()));
        return slots;
    }
}

