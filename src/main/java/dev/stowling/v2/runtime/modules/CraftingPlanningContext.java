package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot.Recipe;
import dev.stowling.automation.CraftingRecipeSnapshot.Slot;
import dev.stowling.automation.WorkstationType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Read-only planning data shared by targets with the same opening stock and workstations. */
public final class CraftingPlanningContext {
    final CraftingRecipeSnapshot snapshot;
    final Map<String, Long> stock;
    private final Set<String> reachable;
    private final Map<String, List<Recipe>> recipes = new HashMap<>();
    private final Map<Slot, List<String>> inputs = new HashMap<>();
    private final Map<String, List<String>> missing = new HashMap<>();
    private final Set<String> known = new HashSet<>();
    private final Map<String, List<String>> skipped = new HashMap<>();
    private final Set<String> returned = new HashSet<>();
    private final Map<String, Long> producedLimit = new HashMap<>();

    // A second bound accounts for competing routes spending the same opening stock.
    // Costs round down, so the cost of outputs never exceeds the cost of their inputs.
    private static final long UNIT = 1024;
    private final Map<String, Long> cost = new HashMap<>();
    private long openingValue;

    CraftingPlanningContext(CraftingRecipeSnapshot snapshot, Map<String, Integer> available,
            Set<WorkstationType> stations) {
        this.snapshot = snapshot;
        var opening = new HashMap<String, Long>();
        available.forEach((key, count) -> {
            if (count < 0) throw new IllegalArgumentException("库存不能为负");
            if (count > 0) opening.put(key, count.longValue());
        });
        stock = Map.copyOf(opening);
        var enabled = new ArrayList<Recipe>();
        var dependents = new HashMap<String, List<Recipe>>();
        for (Recipe recipe : snapshot.recipes()) {
            known.add(recipe.result().itemKey());
            if (!stations.contains(recipe.layout().workstation())) continue;
            enabled.add(recipe);
            var dependencies = new HashSet<String>();
            recipe.cells().values().forEach(slot -> dependencies.addAll(slot.alternatives().keySet()));
            dependencies.forEach(key -> dependents.computeIfAbsent(key, k -> new ArrayList<>()).add(recipe));
        }
        snapshot.skipped().forEach(skip -> skip.resultKey().ifPresent(key ->
                skipped.computeIfAbsent(key, k -> new ArrayList<>()).add(skip.reason())));

        var reached = new HashSet<>(stock.keySet());
        var dirty = new ArrayDeque<>(enabled);
        var queued = new HashSet<>(enabled);
        while (!dirty.isEmpty()) {
            Recipe recipe = dirty.remove();
            queued.remove(recipe);
            if (recipe.cells().values().stream().anyMatch(slot ->
                    slot.alternatives().keySet().stream().noneMatch(reached::contains))) continue;
            var outputs = new HashSet<String>();
            outputs.add(recipe.result().itemKey());
            recipe.cells().values().forEach(slot -> slot.alternatives().forEach((key, remainder) -> {
                if (reached.contains(key)) remainder.ifPresent(item -> outputs.add(item.itemKey()));
            }));
            for (String key : outputs) {
                if (!reached.add(key)) continue;
                for (Recipe dependent : dependents.getOrDefault(key, List.of())) {
                    if (queued.add(dependent)) dirty.add(dependent);
                }
            }
        }
        reachable = Set.copyOf(reached);
        for (Recipe recipe : enabled) {
            String result = recipe.result().itemKey();
            boolean usable = true;
            for (Slot slot : recipe.cells().values()) {
                var choices = inputs.computeIfAbsent(slot, s ->
                        s.alternatives().keySet().stream().filter(reachable::contains).toList());
                if (choices.isEmpty()) {
                    missing.computeIfAbsent(result, k -> new ArrayList<>()).addAll(slot.alternatives().keySet());
                    usable = false;
                }
            }
            if (!usable) continue;
            recipes.computeIfAbsent(result, k -> new ArrayList<>()).add(recipe);
            recipe.cells().values().forEach(slot -> inputs.get(slot).forEach(key ->
                    slot.alternatives().get(key).ifPresent(item -> returned.add(item.itemKey()))));
        }
        recipes.values().forEach(list -> list.sort(Comparator.comparing(
                recipe -> recipe.layout().workstation() != WorkstationType.STONECUTTER)));
        computeBounds();
    }

    /** Includes opening stock and possible returns. Membership alone does not prove a quantity. */
    public Set<String> reachableItems() {
        return reachable;
    }

    /** Each call starts an independent net-new production query, with the usual depth limit. */
    public CraftingPlanner.Query query(String targetKey, int targetCount) {
        return new CraftingPlanner.Query(this, targetKey, targetCount);
    }

    List<Recipe> recipes(String key) { return recipes.getOrDefault(key, List.of()); }
    List<String> inputs(Slot slot) { return inputs.get(slot); }
    List<String> missing(String key) { return missing.getOrDefault(key, List.of()); }
    List<String> skipped(String key) { return skipped.getOrDefault(key, List.of()); }
    boolean known(String key) { return known.contains(key); }

    long ceiling(String key) {
        long bound = producedLimit.getOrDefault(key, 0L);
        long unitCost = cost.getOrDefault(key, 0L);
        if (unitCost == 0 || openingValue == Long.MAX_VALUE) return bound;
        long spendable = openingValue - stock.getOrDefault(key, 0L) * unitCost;
        return Math.min(bound, spendable / unitCost);
    }

    private static long plus(long a, long b) {
        return a + Math.min(Long.MAX_VALUE - a, b);
    }

    private void computeBounds() {
        var remaining = new HashMap<String, Integer>();
        var consumers = new HashMap<String, List<String>>();
        var ready = new ArrayDeque<String>();
        for (String key : reachable) {
            var upstream = new HashSet<String>();
            for (Recipe recipe : recipes(key)) recipe.cells().values().forEach(s -> upstream.addAll(inputs(s)));
            upstream.forEach(input -> consumers.computeIfAbsent(input, k -> new ArrayList<>()).add(key));
            remaining.put(key, upstream.size());
            if (upstream.isEmpty()) ready.add(key);
        }
        while (!ready.isEmpty()) {
            String key = ready.remove();
            boundItem(key);
            remaining.remove(key);
            for (String consumer : consumers.getOrDefault(key, List.of())) {
                if (remaining.merge(consumer, -1, Integer::sum) == 0) ready.add(consumer);
            }
        }
        // Unresolved cyclic inputs may supply unlimited items at zero cost. Bounds remain conservative.
        remaining.keySet().forEach(this::boundItem);
        stock.forEach((key, count) -> openingValue = plus(openingValue, count * cost.get(key)));
    }

    private void boundItem(String key) {
        long total = 0;
        long cheapest = stock.containsKey(key) ? UNIT : Long.MAX_VALUE;
        for (Recipe recipe : recipes(key)) {
            Map<List<String>, Integer> families = new HashMap<>();
            long expense = 0;
            for (Slot slot : recipe.cells().values()) {
                var choices = inputs(slot);
                families.merge(choices, 1, Integer::sum);
                long min = Long.MAX_VALUE;
                for (String input : choices) min = Math.min(min, cost.getOrDefault(input, 0L));
                expense = plus(expense, min);
            }
            long runs = Long.MAX_VALUE;
            for (var family : families.entrySet()) {
                long supply = 0;
                for (String input : family.getKey()) {
                    long made = producedLimit.getOrDefault(input, Long.MAX_VALUE);
                    supply = returned.contains(input) ? Long.MAX_VALUE
                            : plus(supply, plus(stock.getOrDefault(input, 0L), made));
                }
                // MAX is also the sentinel for unknown supply, including replenishable inputs.
                if (supply != Long.MAX_VALUE) runs = Math.min(runs, supply / family.getValue());
            }
            int yield = recipe.result().count();
            total = plus(total, runs > Long.MAX_VALUE / yield ? Long.MAX_VALUE : runs * yield);
            cheapest = Math.min(cheapest, expense / yield);
        }
        producedLimit.put(key, total);
        cost.put(key, returned.contains(key) ? 0L : cheapest);
    }
}
