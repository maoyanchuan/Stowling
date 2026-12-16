package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipeSnapshot.Recipe;
import dev.stowling.v2.runtime.modules.CraftingPlanner.History;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bound a whole order using interchangeable inputs, then build a witness for that bound.
 * Shared ancestors can make the estimate optimistic. Only a complete allocation of all
 * the underlying inputs proves feasibility. Otherwise leave the general search intact.
 */
final class CraftingPool {
    private record Group(List<Integer> cells, List<String> options, Set<String> stockOnly) {}
    private record Route(Recipe recipe, List<Group> groups) {}
    private record Run(Recipe recipe, Map<Integer, String> inputs, int count) {}

    private final CraftingPlanningContext context;
    private final int depth;
    private final Map<String, List<Route>> graph = new LinkedHashMap<>();
    private final Map<String, Integer> heights = new HashMap<>();
    private final Set<String> visiting = new HashSet<>();
    private final Map<String, Long> supply = new HashMap<>();
    private final Map<String, Long> required = new HashMap<>();
    private final List<Run> runs = new ArrayList<>();
    private boolean mixed;
    private Route root;
    private int edges;

    CraftingPool(CraftingPlanningContext context, int depth) {
        this.context = context;
        this.depth = depth;
    }

    // Only a single final recipe fixes the number of mandatory inputs per run.
    boolean prepare(String target) {
        if (context.recipes(target).size() != 1 || !visit(target) || !mixed) return false;
        root = graph.remove(target).getFirst();
        return true;
    }

    private boolean visit(String key) {
        if (graph.containsKey(key)) return true;
        if (!visiting.add(key) || visiting.size() > depth + 1) return false;
        int height = 0;
        var routes = new ArrayList<Route>();
        for (var recipe : context.recipes(key)) {
            var groups = new LinkedHashMap<List<String>, List<Integer>>();
            for (int cell : recipe.cells().keySet().stream().sorted().toList()) {
                var slot = recipe.cells().get(cell);
                var options = context.inputs(slot);
                if ((edges += options.size()) > 512) return false;
                for (String input : options) {
                    if (slot.alternatives().get(input).isPresent() || !visit(input)) return false;
                    height = Math.max(height, heights.get(input) + 1);
                }
                mixed |= options.size() > 1;
                groups.computeIfAbsent(options, ignored -> new ArrayList<>()).add(cell);
            }
            var grouped = new ArrayList<Group>();
            groups.forEach((options, cells) -> {
                var stockOnly = new HashSet<String>();
                for (String input : options) {
                    // A conversion entirely inside this family that never increases
                    // its size cannot add supply. Existing converted items still count.
                    if (!graph.get(input).isEmpty() && graph.get(input).stream().allMatch(r ->
                            r.recipe.cells().size() >= r.recipe.result().count()
                            && r.groups.stream().allMatch(g -> options.containsAll(g.options)))) {
                        stockOnly.add(input);
                    }
                }
                grouped.add(new Group(cells, options, stockOnly));
            });
            grouped.sort(Comparator.comparingInt(g -> g.options.size()));
            routes.add(new Route(recipe, grouped));
        }
        visiting.remove(key);
        mixed |= routes.size() > 1;
        heights.put(key, height);
        graph.put(key, routes);
        return height <= depth;
    }

    private static long plus(long a, long b) {
        return a + Math.min(Long.MAX_VALUE - a, b);
    }

    private long onHand(String key) {
        return context.stock.getOrDefault(key, 0L);
    }

    private long free(Group group, String key) {
        long total = group.stockOnly.contains(key)
                ? onHand(key) : supply.getOrDefault(key, 0L);
        return Math.max(0, total - required.getOrDefault(key, 0L));
    }

    private long capacity(Route route) {
        long limit = Long.MAX_VALUE;
        for (var group : route.groups) {
            long total = 0;
            for (String option : group.options) total = plus(total, free(group, option));
            limit = Math.min(limit, total / group.cells.size());
        }
        return limit;
    }

    // Reserve mandatory inputs before crediting them to downstream substitutes.
    // No competing route is charged here, so failure proves an upper bound.
    String shortage(long count) {
        required.clear();
        supply.clear();
        for (var group : root.groups) {
            if (group.options.size() == 1) {
                required.put(group.options.getFirst(), count * group.cells.size());
            }
        }
        for (var entry : graph.entrySet()) {
            String key = entry.getKey();
            long total = onHand(key);
            for (var route : entry.getValue()) {
                long n = capacity(route);
                int yield = route.recipe.result().count();
                total = plus(total, n > Long.MAX_VALUE / yield ? Long.MAX_VALUE : n * yield);
            }
            if (total < required.getOrDefault(key, 0L)) return key;
            supply.put(key, total);
        }
        for (var group : root.groups) {
            if (group.options.size() == 1) continue;
            long total = 0;
            for (String key : group.options) total = plus(total, free(group, key));
            if (total < count * group.cells.size()) return group.options.getFirst();
        }
        return null;
    }

    // Allocate intermediates from consumers down to their inputs, replay in reverse.
    History allocate(int count) {
        required.clear();
        if (!assign(root, count)) return null;
        for (var key : new ArrayList<>(graph.keySet()).reversed()) {
            long missing = required.getOrDefault(key, 0L) - onHand(key);
            if (missing <= 0) continue;
            for (var route : graph.get(key)) {
                int yield = route.recipe.result().count();
                long n = Math.min(capacity(route), Math.ceilDiv(missing, yield));
                if (n == 0) continue;
                if (n > Integer.MAX_VALUE || !assign(route, (int)n)) return null;
                missing -= n * yield;
                if (missing <= 0) break;
            }
            if (missing > 0) return null;
        }
        History history = null;
        for (var run : runs.reversed()) {
            history = new History(history, run.recipe, run.inputs, run.count);
        }
        return history;
    }

    private boolean assign(Route route, int count) {
        var allocations = new LinkedHashMap<Group, LinkedHashMap<String, Long>>();
        for (var group : route.groups) {
            long left = (long) count * group.cells.size();
            var amounts = new LinkedHashMap<String, Long>();
            allocations.put(group, amounts);
            // Pool existing intermediates first, then compare producible quantities.
            for (boolean existing : List.of(true, false)) {
                if (left == 0) break;
                var choices = new ArrayList<>(group.options);
                var available = new HashMap<String, Long>();
                for (String key : choices) {
                    long n = free(group, key);
                    if (existing) n = Math.min(n, onHand(key) - required.getOrDefault(key, 0L));
                    available.put(key, n);
                }
                choices.sort(Comparator.<String>comparingLong(available::get).reversed()
                        .thenComparing(Comparator.naturalOrder()));
                for (String key : choices) {
                    long take = Math.min(left, available.get(key));
                    if (take <= 0) continue;
                    required.merge(key, take, Long::sum);
                    amounts.merge(key, take, Long::sum);
                    left -= take;
                    if (left == 0) break;
                }
            }
            if (left > 0) return false;
        }
        // Split only where an identity changes. A boundary craft may mix materials.
        while (count > 0) {
            int batch = count;
            for (var entry : allocations.entrySet()) {
                long full = entry.getValue().firstEntry().getValue() / entry.getKey().cells.size();
                batch = (int) Math.min(batch, Math.max(1, full));
            }
            var inputs = new HashMap<Integer, String>();
            for (var entry : allocations.entrySet()) {
                var amounts = entry.getValue();
                for (int cell : entry.getKey().cells) {
                    var first = amounts.firstEntry();
                    inputs.put(cell, first.getKey());
                    if (first.getValue() == batch) amounts.pollFirstEntry();
                    else amounts.put(first.getKey(), first.getValue() - batch);
                }
            }
            runs.add(new Run(route.recipe, Map.copyOf(inputs), batch));
            count -= batch;
        }
        return true;
    }
}
