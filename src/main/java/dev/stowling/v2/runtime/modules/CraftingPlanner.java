package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot.Recipe;
import dev.stowling.automation.CraftingRecipeSnapshot.Slot;
import dev.stowling.automation.WorkstationType;
import dev.stowling.v2.runtime.modules.CraftingPlan.Obstacle;
import dev.stowling.v2.runtime.modules.CraftingPlan.Step;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;

/** All search state belongs to one call. Neither entry point needs a player or a workstation. */
public final class CraftingPlanner {
    public CraftingPlan plan(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request) {
        var search = new Search(snapshot, request, false);
        search.run();
        return search.plan();
    }

    /** Independent of targetCount. Empty means a repeatable series of crafts replenishes its inputs. */
    public OptionalLong maximum(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request) {
        var search = new Search(snapshot, request, true);
        search.run();
        return search.unbounded ? OptionalLong.empty() : OptionalLong.of(search.bestCount);
    }

    private record History(History previous, Recipe recipe, Map<Integer, String> inputs, int crafts) {}
    private record State(Map<String, Long> stock, History history) {}

    // Only capacity queries need to detect a repeatable sequence on the current route.
    private record Trail(Trail previous, Map<String, Long> stock, long minimumSize) {}

    private static void add(Map<String, Long> amounts, String key, long delta) {
        long value = amounts.getOrDefault(key, 0L) + delta;
        if (value == 0) amounts.remove(key);
        else amounts.put(key, value);
    }

    private static Map<String, Long> returns(Recipe recipe, Map<Integer, String> inputs, int crafts) {
        Map<String, Long> result = new HashMap<>();
        inputs.forEach((cell, key) -> recipe.cells().get(cell).alternatives().get(key)
                .ifPresent(item -> add(result, item.itemKey(), (long) item.count() * crafts)));
        return result;
    }

    private static final class Search {
        final CraftingRecipeSnapshot snapshot;
        final CraftingPlanRequest request;
        final boolean capacity;
        final Map<String, List<Recipe>> recipes = new HashMap<>();
        final Set<String> returnKeys = new HashSet<>();
        final Deque<Runnable> pending = new ArrayDeque<>();
        final Map<Map<String, Long>, Long> visited = new HashMap<>();
        final Set<Obstacle> obstacles = new LinkedHashSet<>();
        long bestCount;
        long ceiling;
        History best;
        boolean unbounded;

        Search(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request, boolean capacity) {
            this.snapshot = snapshot;
            this.request = request;
            this.capacity = capacity;
            for (Recipe recipe : snapshot.recipes()) {
                if (request.workstations().contains(recipe.layout().workstation())) {
                    recipes.computeIfAbsent(recipe.result().itemKey(), key -> new ArrayList<>()).add(recipe);
                    recipe.cells().values().forEach(slot -> slot.alternatives().values().forEach(
                            returned -> returned.ifPresent(amount -> returnKeys.add(amount.itemKey()))));
                }
            }
            recipes.values().forEach(list -> list.sort(Comparator.comparing(
                    recipe -> recipe.layout().workstation() != WorkstationType.STONECUTTER)));
        }

        void run() {
            Map<String, Long> stock = new HashMap<>();
            request.available().forEach((key, value) -> {
                if (value > 0 && !key.equals(request.targetKey())) stock.put(key, value.longValue());
            });
            if (directBatch(stock)) return;
            ceiling = supplyCeiling(request.targetKey(), stock, new HashSet<>(), new HashMap<>());
            root(new State(stock, null), 0, null);
            while (!pending.isEmpty() && !unbounded && (capacity || bestCount < request.targetCount())) {
                pending.pop().run();
            }
        }

        // Count each input family independently, so shared stock can only inflate this bound.
        // A cycle or returned input is unconstrained here. Only a replayable plan proves attainability.
        long supplyCeiling(String key, Map<String, Long> stock, Set<String> path, Map<String, Long> known) {
            if (known.containsKey(key)) return known.get(key);
            if (path.size() >= request.maxDepth() || !path.add(key)) return Long.MAX_VALUE;
            long total = stock.getOrDefault(key, 0L);
            for (Recipe recipe : recipes.getOrDefault(key, List.of())) {
                Map<Set<String>, Integer> families = new HashMap<>();
                recipe.cells().values().forEach(slot -> families.merge(slot.alternatives().keySet(), 1, Integer::sum));
                long runs = Long.MAX_VALUE;
                for (var family : families.entrySet()) {
                    long supply = 0;
                    for (String input : family.getKey()) {
                        long amount = returnKeys.contains(input) ? Long.MAX_VALUE : supplyCeiling(input, stock, path, known);
                        supply += Math.min(Long.MAX_VALUE - supply, amount);
                    }
                    runs = Math.min(runs, supply / family.getValue());
                }
                int yield = recipe.result().count();
                if (runs > (Long.MAX_VALUE - total) / yield) {
                    total = Long.MAX_VALUE;
                    break;
                }
                total += runs * yield;
            }
            path.remove(key);
            known.put(key, total);
            return total;
        }

        // The common single fixed recipe from raw stock has a closed-form capacity.
        boolean directBatch(Map<String, Long> stock) {
            var choices = recipes.getOrDefault(request.targetKey(), List.of());
            if (choices.size() != 1) return false;
            var recipe = choices.getFirst();
            Map<Integer, String> inputs = new HashMap<>();
            Map<String, Long> perCraft = new HashMap<>();
            for (var cell : recipe.cells().entrySet()) {
                var alternatives = cell.getValue().alternatives();
                if (alternatives.size() != 1) return false;
                var input = alternatives.entrySet().iterator().next();
                if (input.getValue().isPresent() || recipes.containsKey(input.getKey())) return false;
                inputs.put(cell.getKey(), input.getKey());
                add(perCraft, input.getKey(), 1);
            }
            long crafts = capacity ? Integer.MAX_VALUE
                    : Math.ceilDiv((long) request.targetCount(), recipe.result().count());
            for (var input : perCraft.entrySet()) {
                crafts = Math.min(crafts, stock.getOrDefault(input.getKey(), 0L) / input.getValue());
            }
            bestCount = crafts * recipe.result().count();
            if (crafts > 0) best = new History(null, recipe, inputs, Math.toIntExact(crafts));
            if (!capacity && bestCount < request.targetCount()) {
                for (var input : perCraft.entrySet()) {
                    if (stock.getOrDefault(input.getKey(), 0L) / input.getValue() == crafts) {
                        unavailable(bestCount, input.getKey(), true);
                    }
                }
            }
            return true;
        }

        void root(State state, long produced, Trail trail) {
            if (produced > bestCount) {
                bestCount = produced;
                best = state.history();
                obstacles.clear();
            }
            if (!capacity && produced >= request.targetCount()) return;
            if (produced == ceiling) {
                pending.clear();
                if (capacity) return;
                // Explore just the next craft to explain the shortage at this proven maximum.
            }
            long size = capacity ? state.stock().values().stream().mapToLong(Long::longValue).sum() : 0;
            if (capacity && trail != null && size >= trail.minimumSize()) {
                for (Trail prior = trail; prior != null && size >= prior.minimumSize(); prior = prior.previous()) {
                    if (prior.stock().entrySet().stream().allMatch(e ->
                            state.stock().getOrDefault(e.getKey(), 0L) >= e.getValue())) {
                        unbounded = true;
                        return;
                    }
                }
            }
            if (visited.getOrDefault(state.stock(), -1L) >= produced) return;
            visited.put(state.stock(), produced);
            Trail next = capacity ? new Trail(trail, state.stock(),
                    trail == null ? size : Math.min(size, trail.minimumSize())) : null;
            expand(request.targetKey(), state, Set.of(), produced, finished -> {
                var last = finished.history();
                long count = produced + (long) last.crafts() * last.recipe().result().count();
                pending.push(() -> root(finished, count, next));
            });
        }

        void fail(long produced, String key, String message) {
            if (produced == bestCount && !capacity) obstacles.add(new Obstacle(key, message));
        }

        void unavailable(long produced, String key, boolean ingredient) {
            if (capacity || produced != bestCount) return;
            var lookup = snapshot.find(key);
            String reason = lookup.candidates().isEmpty() ? "当前无已知方案" : "可用工位不包含配方所需工位";
            fail(produced, key, ingredient ? "缺少原料，" + reason : reason);
            lookup.skipped().forEach(skip -> fail(produced, key, skip.reason()));
        }

        void expand(String key, State state, Set<String> ancestors, long produced, Consumer<State> done) {
            var choices = recipes.getOrDefault(key, List.of());
            if (choices.isEmpty()) {
                unavailable(produced, key, !ancestors.isEmpty());
                return;
            }
            if (ancestors.size() >= request.maxDepth()) {
                fail(produced, key, "超过最大配方展开深度");
                return;
            }
            Set<String> path = new HashSet<>(ancestors);
            path.add(key);
            for (Recipe recipe : choices.reversed()) {
                var cells = recipe.cells().keySet().stream().sorted().toList();
                pending.push(() -> fill(recipe, cells, state, Map.of(), path, produced, done));
            }
        }

        void fill(Recipe recipe, List<Integer> cells, State state, Map<Integer, String> inputs,
                Set<String> path, long produced, Consumer<State> done) {
            if (cells.isEmpty()) {
                var stock = new HashMap<>(state.stock());
                returns(recipe, inputs, 1).forEach((key, count) -> add(stock, key, count));
                if (path.size() > 1) add(stock, recipe.result().itemKey(), recipe.result().count());
                // Root production is held aside for delivery. It cannot finance another target craft.
                stock.remove(request.targetKey());
                done.accept(new State(stock, new History(state.history(), recipe, inputs, 1)));
                return;
            }
            // An upstream batch (including its returns) may supply a sibling. Try that sibling
            // first on backtracking. Interchanging identical slots cannot unlock another supply.
            for (int cell : cellOrder(recipe, cells, path).reversed()) {
                var remaining = cells.stream().filter(other -> other != cell).toList();
                var keys = inputOrder(recipe, cell, inputs, state.stock());
                // Push in reverse preference: on-hand options run before upstream expansion.
                for (String key : keys.reversed()) {
                    if (path.contains(key)) {
                        fail(produced, key, "配方路径循环拆合");
                    } else if (!state.stock().containsKey(key) || recipes.containsKey(key)) {
                        pending.push(() -> expand(key, state, path, produced, supplied ->
                                take(recipe, cell, key, remaining, supplied, inputs, path, produced, done)));
                    }
                }
                for (String key : keys.reversed()) {
                    if (state.stock().containsKey(key) && !path.contains(key)) {
                        pending.push(() -> take(recipe, cell, key, remaining, state, inputs, path, produced, done));
                    }
                }
            }
        }

        List<Integer> cellOrder(Recipe recipe, List<Integer> cells, Set<String> path) {
            List<Integer> order = new ArrayList<>();
            Set<Slot> tried = new HashSet<>();
            for (int cell : cells) {
                Slot slot = recipe.cells().get(cell);
                if (tried.add(slot) && (order.isEmpty() || slot.alternatives().keySet().stream()
                        .anyMatch(key -> recipes.containsKey(key) && !path.contains(key)))) order.add(cell);
            }
            return order;
        }

        List<String> inputOrder(Recipe recipe, int cell, Map<Integer, String> inputs, Map<String, Long> stock) {
            Slot slot = recipe.cells().get(cell);
            String previous = inputs.entrySet().stream().filter(e -> recipe.cells().get(e.getKey()).equals(slot))
                    .max(Map.Entry.comparingByKey()).map(Map.Entry::getValue).orElse("");
            return slot.alternatives().keySet().stream().sorted(Comparator
                    .<String, Boolean>comparing(key -> !(key.equals(previous) && stock.containsKey(key)))
                    .thenComparing(Comparator.comparingLong((String key) -> stock.getOrDefault(key, 0L)).reversed())
                    .thenComparing(Comparator.naturalOrder())).toList();
        }

        void take(Recipe recipe, int cell, String key, List<Integer> remaining, State supplied,
                Map<Integer, String> inputs, Set<String> path, long produced, Consumer<State> done) {
            var stock = new HashMap<>(supplied.stock());
            add(stock, key, -1);
            var selected = new HashMap<>(inputs);
            selected.put(cell, key);
            fill(recipe, remaining, new State(stock, supplied.history()), selected, path, produced, done);
        }

        CraftingPlan plan() {
            Deque<History> history = new ArrayDeque<>();
            for (History h = best; h != null; h = h.previous()) history.push(h);
            List<Step> steps = new ArrayList<>();
            Map<String, Long> base = new HashMap<>();
            Map<String, Long> fresh = new HashMap<>();
            Map<String, Long> allReturns = new HashMap<>();
            while (!history.isEmpty()) {
                History first = history.pop();
                int crafts = 0;
                var recipe = first.recipe();
                var inputs = first.inputs();
                // Replay per operation: a previous operation's return may fund the next one.
                History operation = first;
                while (true) {
                    int runs = operation.crafts();
                    crafts += runs;
                    for (String key : inputs.values()) {
                        long reused = Math.min(fresh.getOrDefault(key, 0L), runs);
                        add(fresh, key, -reused);
                        if (runs > reused) add(base, key, runs - reused);
                    }
                    add(fresh, recipe.result().itemKey(), (long) runs * recipe.result().count());
                    returns(recipe, inputs, runs).forEach((key, count) -> add(fresh, key, count));
                    var next = history.peek();
                    if (next == null || next.recipe() != recipe || !next.inputs().equals(inputs)) break;
                    operation = history.pop();
                }
                var returned = returns(recipe, inputs, crafts);
                returned.forEach((key, count) -> add(allReturns, key, count));
                steps.add(new Step(recipe.layout().workstation(), inputs, recipe.result(), crafts, returned));
            }
            add(fresh, request.targetKey(), -Math.min(request.targetCount(), bestCount));
            return new CraftingPlan(snapshot.generation(), request.targetKey(), request.targetCount(), bestCount,
                    steps, base, fresh, allReturns, List.copyOf(obstacles));
        }
    }
}
