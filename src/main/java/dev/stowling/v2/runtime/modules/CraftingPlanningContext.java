package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot.Recipe;
import dev.stowling.automation.CraftingRecipeSnapshot.Slot;
import dev.stowling.automation.WorkstationType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Read-only planning data shared by targets with the same opening stock and workstations. */
public final class CraftingPlanningContext {
    final CraftingRecipeSnapshot snapshot;
    final Map<String, Long> stock;
    private final Routes routes;
    private final Map<String, Long> producedLimit = new HashMap<>();

    // Positive stock identities determine reachable routes. Quantities only affect bounds
    // and the actual plan, so a smaller backpack batch can share the same route index.
    record RouteKey(Set<String> items, Set<WorkstationType> stations) {}

    static final class Routes {
        private final Set<String> reachable;
        private final Map<String, List<Recipe>> recipes = new HashMap<>();
        private final Map<Slot, List<String>> inputs = new HashMap<>();
        private final Map<String, List<String>> missing = new HashMap<>();
        private final Set<String> known = new HashSet<>();
        private final Map<String, List<String>> skipped = new HashMap<>();
        private final Set<String> returned = new HashSet<>();

        Routes(CraftingRecipeSnapshot snapshot, Set<String> openingKeys, Set<WorkstationType> stations) {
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

            var reached = new HashSet<>(openingKeys);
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
            recipes.values().forEach(Routes::preferEfficientStation);
        }

        private static void preferEfficientStation(List<Recipe> choices) {
            if (choices.size() < 2 || choices.stream().noneMatch(Routes::isCut)
                    || choices.stream().allMatch(Routes::isCut)) return;
            // Compare full recipe yields, independent of the requested batch's rounding.
            // Stable ties keep the server's ordering within each station.
            choices.sort((a, b) -> {
                long left = (long) a.cells().size() * b.result().count();
                long right = (long) b.cells().size() * a.result().count();
                int cost = Long.compare(left, right);
                return cost != 0 ? cost : Boolean.compare(isCut(a), isCut(b));
            });
        }

        private static boolean isCut(Recipe recipe) {
            return recipe.layout().workstation() == WorkstationType.STONECUTTER;
        }
    }

    // A second bound accounts for competing routes spending the same opening stock.
    // Costs round down, so the cost of outputs never exceeds the cost of their inputs.
    private static final long UNIT = 1024;
    private final Map<String, Long> cost = new HashMap<>();
    private long openingValue;

    CraftingPlanningContext(CraftingRecipeSnapshot snapshot, Map<String, Integer> available,
            Set<WorkstationType> stations) {
        this(snapshot, available, stations, null);
    }

    CraftingPlanningContext(CraftingRecipeSnapshot snapshot, Map<String, Integer> available,
            Set<WorkstationType> stations, Map<RouteKey, Routes> cache) {
        this.snapshot = snapshot;
        var opening = new HashMap<String, Long>();
        available.forEach((key, count) -> {
            if (count < 0) throw new IllegalArgumentException("库存不能为负");
            if (count > 0) opening.put(key, count.longValue());
        });
        stock = Map.copyOf(opening);
        routes = cache == null ? new Routes(snapshot, stock.keySet(), stations)
                : cache.computeIfAbsent(new RouteKey(stock.keySet(), Set.copyOf(stations)),
                        key -> new Routes(snapshot, key.items(), key.stations()));
    }

    /** Includes opening stock and possible returns. Membership alone does not prove a quantity. */
    public Set<String> reachableItems() {
        return routes.reachable;
    }

    /** Each call starts an independent net-new production query, with the usual depth limit. */
    public CraftingPlanner.Query query(String targetKey, int targetCount) {
        return new CraftingPlanner.Query(this, targetKey, targetCount);
    }

    List<Recipe> recipes(String key) { return routes.recipes.getOrDefault(key, List.of()); }
    List<String> inputs(Slot slot) { return routes.inputs.get(slot); }
    List<String> missing(String key) { return routes.missing.getOrDefault(key, List.of()); }
    List<String> skipped(String key) { return routes.skipped.getOrDefault(key, List.of()); }
    boolean known(String key) { return routes.known.contains(key); }

    // An unstocked substitute made only by spending at least as many of the same
    // ingredient cannot improve a shortage (for example, four logs into three wood).
    boolean redundant(String substitute, String input) {
        if (stock.containsKey(substitute) || routes.returned.contains(substitute)) return false;
        var alternatives = recipes(substitute);
        return !alternatives.isEmpty() && alternatives.stream().allMatch(recipe ->
                recipe.cells().size() >= recipe.result().count()
                && recipe.cells().values().stream().allMatch(slot ->
                        inputs(slot).equals(List.of(input)) && slot.alternatives().get(input).isEmpty()));
    }

    boolean canReturn(String key) { return routes.returned.contains(key); }

    synchronized long ceiling(String key) {
        if (cost.isEmpty()) computeBounds();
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
        for (String key : routes.reachable) {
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
                    supply = routes.returned.contains(input) ? Long.MAX_VALUE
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
        cost.put(key, routes.returned.contains(key) ? 0L : cheapest);
    }
}
