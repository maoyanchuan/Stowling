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
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;

/** Planning and threshold queries share the same resumable recipe search. */
public final class CraftingPlanner {
    public enum Status { COMPUTING, ENOUGH, INSUFFICIENT }

    public static final class Query {
        private final Search search;

        Query(CraftingPlanningContext context, String key, int count) {
            if (key.isBlank() || count < 1) throw new IllegalArgumentException("目标或数量无效");
            search = new Search(context, key, count, CraftingPlanRequest.DEFAULT_MAX_DEPTH, Mode.THRESHOLD);
        }

        /** One unit executes one queued search transition. A terminal answer is stable. */
        public Status advance(int budget) {
            if (budget < 1) throw new IllegalArgumentException("步数必须为正");
            search.advance(budget);
            if (search.bestCount >= search.targetCount) return Status.ENOUGH;
            return search.pending.isEmpty() ? Status.INSUFFICIENT : Status.COMPUTING;
        }
    }

    private enum Mode { PLAN, THRESHOLD, CAPACITY }

    private CraftingRecipeSnapshot current;
    private final LinkedHashMap<CraftingPlanningContext.RouteKey, CraftingPlanningContext.Routes> routes =
            new LinkedHashMap<>(8, 0.75f, true);

    synchronized CraftingPlanningContext prepare(CraftingRecipeSnapshot snapshot,
            Map<String, Integer> stock, Set<WorkstationType> stations) {
        if (current != snapshot) {
            routes.clear();
            current = snapshot;
        }
        var context = new CraftingPlanningContext(snapshot, stock, stations, routes);
        // Keep recent ingredient sets for the whole order and its smaller batches.
        if (routes.size() > 8) routes.pollFirstEntry();
        return context;
    }

    public CraftingPlan plan(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request) {
        return solve(snapshot, request, Mode.PLAN).plan();
    }

    /** Independent of targetCount. Empty means a repeatable series of crafts replenishes its inputs. */
    public OptionalLong maximum(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request) {
        var search = solve(snapshot, request, Mode.CAPACITY);
        return search.unbounded ? OptionalLong.empty() : OptionalLong.of(search.bestCount);
    }

    private Search solve(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request, Mode mode) {
        var context = prepare(snapshot, request.available(), request.workstations());
        var search = new Search(context, request.targetKey(), request.targetCount(), request.maxDepth(), mode);
        while (!search.finished()) search.advance(1024);
        return search;
    }

    private record History(History previous, Recipe recipe, Map<Integer, String> inputs, int crafts) {}
    private record Operation(Recipe recipe, Map<Integer, String> inputs) {
        Step step(int crafts) {
            return new Step(recipe.layout().workstation(), inputs, recipe.result(), crafts,
                    returns(recipe, inputs, crafts), recipe.displayId());
        }
    }

    /** Only combine runs if all their inputs can be reserved together. Keep the proven
     * history when byproducts or shared ingredients require an interleaved sequence. */
    private static List<Step> grouped(Map<Operation, Long> runs, Map<String, Long> base, List<Step> original) {
        if (runs.size() == original.size()) return original;
        var stock = new HashMap<>(base);
        var grouped = new ArrayList<Step>();
        while (!runs.isEmpty()) {
            int before = runs.size();
            for (var it = runs.entrySet().iterator(); it.hasNext();) {
                var entry = it.next();
                if (entry.getValue() > Integer.MAX_VALUE) return original;
                int count = entry.getValue().intValue();
                var op = entry.getKey();
                var needed = new HashMap<String, Long>();
                op.inputs().values().forEach(key -> add(needed, key, count));
                if (needed.entrySet().stream().anyMatch(e -> stock.getOrDefault(e.getKey(), 0L) < e.getValue())) continue;
                needed.forEach((key,n) -> add(stock, key, -n));
                var step = op.step(count);
                add(stock, step.resultPerCraft().itemKey(), step.produced());
                step.returned().forEach((key,n) -> add(stock, key, n));
                grouped.add(step);
                it.remove();
            }
            if (runs.size() == before) return original;
        }
        return grouped;
    }

    private record State(Map<String, Long> stock, History history) {}

    // Only capacity queries need to detect a repeatable sequence on the current route.
    private record Trail(Trail previous, Map<String, Long> stock, long minimumSize) {}

    private static void add(Map<String, Long> amounts, String key, long delta) {
        long value = amounts.getOrDefault(key, 0L) + delta;
        if (value == 0) amounts.remove(key);
        else amounts.put(key, value);
    }

    static Map<String, Long> returns(Recipe recipe, Map<Integer, String> inputs, int crafts) {
        Map<String, Long> result = new HashMap<>();
        inputs.forEach((cell, key) -> recipe.cells().get(cell).alternatives().get(key)
                .ifPresent(item -> add(result, item.itemKey(), (long) item.count() * crafts)));
        return result;
    }

    private static final class Search {
        final CraftingPlanningContext context;
        final String targetKey;
        final int targetCount;
        final int maxDepth;
        final Mode mode;
        final Deque<Runnable> pending = new ArrayDeque<>();
        final Map<Map<String, Long>, Long> visited = new HashMap<>();
        final Set<Obstacle> obstacles = new LinkedHashSet<>();
        long bestCount;
        final long ceiling;
        History best;
        boolean batched;
        boolean unbounded;

        Search(CraftingPlanningContext context, String targetKey, int targetCount, int maxDepth, Mode mode) {
            this.context = context;
            this.targetKey = targetKey;
            this.targetCount = targetCount;
            this.maxDepth = maxDepth;
            this.mode = mode;
            if (mode == Mode.PLAN && tryBatch()) {
                ceiling = bestCount;
                return;
            }
            ceiling = context.ceiling(targetKey);
            if (mode == Mode.THRESHOLD && ceiling < targetCount) return;
            pending.push(() -> {
                var stock = new HashMap<>(context.stock);
                stock.remove(targetKey);
                root(new State(stock, null), 0, null);
            });
        }

        // Try the preferred route once for the entire order. A failed guess cannot
        // establish a shortage unless we can also prove the maximum attainable count.
        private boolean tryBatch() {
            var batch = new Batch();
            if (!batch.make(targetKey, targetCount)) {
                if (batch.shortage == null) return false;
                var partial = affordable(batch);
                if (partial == null) return false;
                batch = partial;
            }
            best = batch.history;
            bestCount = batch.stock.get(targetKey);
            batched = true;
            return true;
        }

        private Batch affordable(Batch failed) {
            // For mixed routes only accept a plan reaching the proven upper bound.
            if (!failed.fixed) {
                long limit = context.ceiling(targetKey);
                if (limit <= 0 || limit >= targetCount) return null;
                var partial = new Batch();
                if (!partial.make(targetKey, limit)) return null;
                obstacles.add(new Obstacle(failed.shortage, "原料不足"));
                return partial;
            }
            // Fixed demand is monotone. Find the last affordable batch in logarithmic time.
            long low = 0, high = targetCount - 1;
            Batch bestBatch = null;
            while (low < high) {
                long count = (low + high + 1) / 2;
                var probe = new Batch();
                if (probe.make(targetKey, count)) {
                    low = probe.stock.get(targetKey);
                    bestBatch = probe;
                } else {
                    if (!probe.fixed || probe.shortage == null) return null;
                    failed = probe;
                    high = count - 1;
                }
            }
            if (bestBatch != null) obstacles.add(new Obstacle(failed.shortage, "原料不足"));
            return bestBatch;
        }

        private final class Batch {
            final Map<String, Long> stock = new HashMap<>(context.stock);
            final Set<String> path = new HashSet<>();
            History history;
            String shortage;
            boolean fixed = true;
            int expansions;

            Batch() {
                stock.remove(targetKey);
            }

            boolean make(String key, long needed) {
                if (path.size() >= maxDepth || ++expansions > 256 || !path.add(key)) return false;
                var choices = context.recipes(key);
                if (choices.isEmpty()) {
                    shortage = key;
                    return false;
                }
                fixed &= choices.size() == 1;
                Recipe recipe = choices.getFirst();
                long runs = Math.ceilDiv(needed, recipe.result().count());
                if (runs > Integer.MAX_VALUE) return false;
                var inputs = new LinkedHashMap<Integer, String>();
                var demand = new LinkedHashMap<String, Long>();
                for (int cell : recipe.cells().keySet().stream().sorted().toList()) {
                    Slot slot = recipe.cells().get(cell);
                    var options = context.inputs(slot);
                    String input = options.size() == 1 ? options.getFirst()
                            : inputOrder(recipe, cell, inputs, stock).getFirst();
                    if (path.contains(input) || slot.alternatives().get(input).isPresent()) return false;
                    if (context.canReturn(input)) fixed = false;
                    for (String other : options) {
                        if (!other.equals(input) && (slot.alternatives().get(other).isPresent()
                                || !context.redundant(other, input))) fixed = false;
                    }
                    inputs.put(cell, input);
                    add(demand, input, runs);
                }
                // Combine repeated cells before rounding. Siblings share leftover intermediates.
                for (var entry : demand.entrySet()) {
                    String input = entry.getKey();
                    long count = entry.getValue();
                    long missing = count - stock.getOrDefault(input, 0L);
                    if (missing > 0 && !make(input, missing)) return false;
                    add(stock, input, -count);
                }
                add(stock, key, runs * recipe.result().count());
                history = new History(history, recipe, inputs, (int) runs);
                path.remove(key);
                return true;
            }
        }

        boolean finished() {
            return pending.isEmpty() || unbounded || (mode != Mode.CAPACITY && bestCount >= targetCount);
        }

        void advance(int budget) {
            for (int i = 0; i < budget && !finished(); i++) pending.pop().run();
        }

        // Keep sibling branches lazy, so a transition never expands a whole recipe subtree.
        <T> void each(Iterator<T> choices, Consumer<T> visit) {
            if (!choices.hasNext()) return;
            pending.push(new Runnable() {
                public void run() {
                    T choice = choices.next();
                    if (choices.hasNext()) pending.push(this);
                    visit.accept(choice);
                }
            });
        }

        void root(State state, long produced, Trail trail) {
            if (produced > bestCount) {
                bestCount = produced;
                best = state.history();
                obstacles.clear();
            }
            if (mode != Mode.CAPACITY && produced >= targetCount) return;
            if (produced == ceiling) {
                pending.clear();
                if (mode == Mode.CAPACITY) return;
                // Explore just the next craft to explain the shortage at this proven maximum.
            }
            long size = mode == Mode.CAPACITY ? state.stock().values().stream().mapToLong(Long::longValue).sum() : 0;
            if (mode == Mode.CAPACITY && trail != null && size >= trail.minimumSize()) {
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
            Trail next = mode == Mode.CAPACITY ? new Trail(trail, state.stock(),
                    trail == null ? size : Math.min(size, trail.minimumSize())) : null;
            Consumer<State> done = finished -> {
                var last = finished.history();
                long count = produced + (long) last.crafts() * last.recipe().result().count();
                pending.push(() -> root(finished, count, next));
            };
            expand(targetKey, state, Set.of(), produced, 1, done);
            // A full batch is a constructive shortcut. Its failure leaves all single-craft
            // alternatives queued, including routes mixing ingredients or workstations.
            if (mode == Mode.THRESHOLD && targetCount - produced > 1) {
                expand(targetKey, state, Set.of(), produced, targetCount - produced, done);
            }
        }

        void fail(long produced, String key, String message) {
            if (produced == bestCount && mode == Mode.PLAN) obstacles.add(new Obstacle(key, message));
        }

        void unavailable(long produced, String key, boolean ingredient) {
            if (mode != Mode.PLAN || produced != bestCount) return;
            var missing = context.missing(key);
            for (String input : missing) fail(produced, input, "缺少可达原料");
            if (missing.isEmpty()) {
                String reason = context.known(key) ? "可用工位不包含配方所需工位" : "当前无已知方案";
                fail(produced, key, ingredient ? "缺少原料，" + reason : reason);
            }
            context.skipped(key).forEach(reason -> fail(produced, key, reason));
        }

        void expand(String key, State state, Set<String> ancestors, long produced, long needed, Consumer<State> done) {
            var choices = context.recipes(key);
            if (choices.isEmpty()) {
                unavailable(produced, key, !ancestors.isEmpty());
                return;
            }
            if (ancestors.size() >= maxDepth) {
                fail(produced, key, "超过最大配方展开深度");
                return;
            }
            Set<String> path = new HashSet<>(ancestors);
            path.add(key);
            each(choices.iterator(), recipe -> {
                int runs = Math.toIntExact(Math.ceilDiv(needed, recipe.result().count()));
                var cells = recipe.cells().keySet().stream().sorted().toList();
                var attempt = new Attempt(recipe, runs, path, produced, done, new HashSet<>());
                fill(attempt, cells, state, Map.of());
                if (needed == 1 && ancestors.isEmpty()) offerStockBatch(recipe, state, produced, done);
            });
        }

        // Try the largest executable batch for this route before its single-craft branch.
        // Do not commit the opening inventory: another route may need some of the same stock.
        void offerStockBatch(Recipe recipe, State state, long produced, Consumer<State> done) {
            long runs = mode == Mode.CAPACITY ? Integer.MAX_VALUE
                    : Math.ceilDiv(targetCount - produced, recipe.result().count());
            if (runs <= 1) return;
            var inputs = new HashMap<Integer, String>();
            var consumed = new HashMap<String, Long>();
            for (var cell : recipe.cells().entrySet()) {
                var options = context.inputs(cell.getValue());
                if (options.size() != 1) return;
                String key = options.getFirst();
                if (targetKey.equals(key) || cell.getValue().alternatives().get(key).isPresent()) return;
                inputs.put(cell.getKey(), key);
                add(consumed, key, 1);
            }
            for (var input : consumed.entrySet()) {
                runs = Math.min(runs, state.stock().getOrDefault(input.getKey(), 0L) / input.getValue());
            }
            if (runs <= 1) return;
            int crafts = Math.toIntExact(runs);
            var stock = new HashMap<>(state.stock());
            consumed.forEach((key, count) -> add(stock, key, -count * crafts));
            done.accept(new State(stock, new History(state.history(), recipe, inputs, crafts)));
        }

        // The memo belongs to this recipe invocation: parent continuation, path, outstanding
        // quantity and root progress are fixed. Earlier slot selections affect feasibility
        // only via reserved stock and returns due when the recipe completes.
        private record Partial(Map<String, Long> stock, List<Integer> remaining, Map<String, Long> returnsDue) {}
        private record Attempt(Recipe recipe, int runs, Set<String> path, long produced,
                Consumer<State> done, Set<Partial> seen) {}

        void fill(Attempt attempt, List<Integer> cells, State state, Map<Integer, String> inputs) {
            var recipe = attempt.recipe();
            int runs = attempt.runs();
            var due = returns(recipe, inputs, runs);
            if (!attempt.seen().add(new Partial(state.stock(), cells, due))) return;
            if (cells.isEmpty()) {
                var stock = new HashMap<>(state.stock());
                due.forEach((key, count) -> add(stock, key, count));
                if (attempt.path().size() > 1) add(stock, recipe.result().itemKey(), (long) runs * recipe.result().count());
                stock.remove(targetKey);
                attempt.done().accept(new State(stock, new History(state.history(), recipe, inputs, runs)));
                return;
            }
            each(cellOrder(recipe, cells, attempt.path()).iterator(), cell -> {
                var remaining = cells.stream().filter(other -> !other.equals(cell)).toList();
                var keys = inputOrder(recipe, cell, inputs, state.stock());
                // Supply through another recipe even when this key is stocked: its returns
                // can fund a sibling. Consume on-hand options first (LIFO).
                each(keys.iterator(), key -> {
                    if (attempt.path().contains(key)) {
                        fail(attempt.produced(), key, "配方路径循环拆合");
                        return;
                    }
                    long have = state.stock().getOrDefault(key, 0L);
                    if (have >= runs && context.recipes(key).isEmpty()) return;
                    expand(key, state, attempt.path(), attempt.produced(), Math.max(1, runs - have), supplied -> {
                        if (supplied.stock().getOrDefault(key, 0L) >= runs)
                            take(attempt, cell, key, remaining, supplied, inputs);
                    });
                });
                each(keys.iterator(), key -> {
                    if (!attempt.path().contains(key) && state.stock().getOrDefault(key, 0L) >= runs)
                        take(attempt, cell, key, remaining, state, inputs);
                });
            });
        }

        List<Integer> cellOrder(Recipe recipe, List<Integer> cells, Set<String> path) {
            List<Integer> order = new ArrayList<>();
            Set<Slot> tried = new HashSet<>();
            for (int cell : cells) {
                Slot slot = recipe.cells().get(cell);
                if (tried.add(slot) && (order.isEmpty() || context.inputs(slot).stream()
                        .anyMatch(key -> !context.recipes(key).isEmpty() && !path.contains(key)))) order.add(cell);
            }
            return order;
        }

        List<String> inputOrder(Recipe recipe, int cell, Map<Integer, String> inputs, Map<String, Long> stock) {
            Slot slot = recipe.cells().get(cell);
            String previous = inputs.entrySet().stream().filter(e -> recipe.cells().get(e.getKey()).equals(slot))
                    .max(Map.Entry.comparingByKey()).map(Map.Entry::getValue).orElse("");
            return context.inputs(slot).stream().sorted(Comparator
                    .<String, Boolean>comparing(key -> !(key.equals(previous) && stock.containsKey(key)))
                    .thenComparing(Comparator.comparingLong((String key) -> stock.getOrDefault(key, 0L)).reversed())
                    .thenComparing(Comparator.naturalOrder())).toList();
        }

        void take(Attempt attempt, int cell, String key, List<Integer> remaining, State supplied,
                Map<Integer, String> inputs) {
            var stock = new HashMap<>(supplied.stock());
            add(stock, key, -attempt.runs());
            var selected = new HashMap<>(inputs);
            selected.put(cell, key);
            pending.push(() -> fill(attempt, remaining, new State(stock, supplied.history()), selected));
        }

        CraftingPlan plan() {
            Deque<History> history = new ArrayDeque<>();
            for (History h = best; h != null; h = h.previous()) history.push(h);
            List<Step> steps = new ArrayList<>();
            var runsByRecipe = new LinkedHashMap<Operation, Long>();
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
                        // Batch production happens before the entire consuming step. Reserve
                        // existing intermediates first, even if rounding made spare new ones.
                        long reused = batched
                                ? Math.max(0, runs - (context.stock.getOrDefault(key, 0L) - base.getOrDefault(key, 0L)))
                                : Math.min(fresh.getOrDefault(key, 0L), runs);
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
                runsByRecipe.merge(new Operation(recipe, inputs), (long)crafts, Long::sum);
                steps.add(new Step(recipe.layout().workstation(), inputs, recipe.result(), crafts, returned, recipe.displayId()));
            }
            add(fresh, targetKey, -Math.min(targetCount, bestCount));
            if (dev.stowling.v2.runtime.TaskTrace.active()) {
                dev.stowling.v2.runtime.TaskTrace.event("DECISION", "craft.plan",
                        "目标=" + targetKey + "，需求=" + targetCount + "，可制作=" + bestCount
                                + "，限制=" + obstacles.stream().limit(4).toList() + "，原料=" + base);
            }
            return new CraftingPlan(context.snapshot.generation(), targetKey, targetCount, bestCount,
                    grouped(runsByRecipe, base, steps), base, fresh, allReturns, List.copyOf(obstacles));
        }
    }
}
