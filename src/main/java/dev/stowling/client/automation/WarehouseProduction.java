package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.client.automation.WarehouseStockOrder.*;
import dev.stowling.client.automation.WarehouseStoragePlan.Step;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.Supplier;

import static dev.stowling.client.automation.WarehouseStockOrder.add;
import static dev.stowling.client.automation.WarehouseStoragePlan.Kind.*;

/** One production lot. Keep each physical input open across all batches which draw from it. */
final class WarehouseProduction {
    record Policy(int batch, long itemStacks, long totalStacks, List<ContainerTarget> materials,
            Map<WorkstationType, CraftingExecutionRequest.Station> stations, ContainerTarget worksite,
            List<ContainerTarget> overflow, List<ContainerTarget> residues) {
        Policy {
            if (batch < 1 || itemStacks < 0 || totalStacks < 0) throw new IllegalArgumentException("生产额度无效");
            materials = ContainerTarget.distinct(materials);
            stations = Map.copyOf(stations);
            overflow = ContainerTarget.distinct(overflow);
            residues = ContainerTarget.distinct(residues);
            Objects.requireNonNull(worksite);
        }

        List<ContainerTarget> locations() {
            var result = new ArrayList<>(materials);
            result.addAll(overflow);
            result.addAll(residues);
            return result;
        }
    }

    private final WarehouseStockOrder order;
    private final Goal goal;
    private final Policy policy;
    private final int deficit;
    private final List<Lot> inputs = new ArrayList<>();
    private final List<Lot> shells = new ArrayList<>();
    private final Map<Lot, Map<String, Integer>> needed = new LinkedHashMap<>();
    private final Map<Lot, Map<String, Integer>> draws = new LinkedHashMap<>();
    private final Deque<Box> empty = new ArrayDeque<>();
    private final List<Output> outputs = new ArrayList<>();
    private CraftingRecipeSnapshot book;
    private CraftingBatchPlan plan;
    private int quota;

    WarehouseProduction(WarehouseStockOrder order, Goal goal, int deficit) {
        this.order = order;
        this.goal = goal;
        this.policy = goal.production();
        this.deficit = deficit;
    }

    private List<Step> capacity(int quantity) {
        var bins = order.storage.new Projection();
        var steps = new ArrayList<Step>();
        int left = quantity;
        var overflow = order.usable(policy.overflow()).stream().filter(t -> goal.destinations().stream()
                .noneMatch(destination -> destination.physicalPosition().equals(t.physicalPosition()))).toList();
        for (var targets : List.of(order.usable(goal.destinations()), overflow)) {
            int wanted = steps.isEmpty() ? Math.min(Math.min(deficit, left),
                    Math.max(0, goal.ceiling() - order.present(goal))) : left;
            if (wanted == 0) break;
            var allocation = bins.allocate(new WarehouseStoragePlan.Request(goal.item(), goal.loose(), wanted, targets));
            for (var step : allocation.steps()) {
                if (step.kind() != STORE && step.kind() != PACK && step.kind() != MERGE) continue;
                steps.add(step);
                left -= step.units();
            }
            if (steps.isEmpty()) break;
        }
        return steps;
    }

    private boolean skip(SkipReason reason) {
        order.limited(goal, reason);
        return false;
    }

    boolean start() {
        quota = order.crafting.remainingProduction(goal.item(), policy.itemStacks(), policy.totalStacks(), order.produced);
        int requested = Math.min(policy.batch(), quota);
        if (requested == 0) return skip(SkipReason.QUOTA);
        var destination = capacity(requested);
        if (destination.isEmpty()) return skip(SkipReason.NO_CAPACITY);
        quota = destination.stream().mapToInt(Step::units).sum();
        if (quota < requested && order.inspect(policy.overflow(), false)) return true;
        for (var box : order.ground) {
            var target = box.placed.target();
            var snapshot = order.read(target);
            var contents = snapshot == null ? box.placed.handle().expectedContents() : snapshot.counts();
            if (contents.isEmpty()) empty.add(box);
            else inputs.add(new Lot(target, box.key, box, contents));
        }
        inputs.addAll(order.lots(policy.materials()).stream().filter(l -> !l.available.isEmpty()).toList());
        var available = new LinkedHashMap<String, Integer>();
        for (var input : inputs) input.available.forEach((k, n) -> add(available, k, n));
        if (available.isEmpty()) {
            if (order.inspect(policy.materials(), false)) return true;
            return skip(SkipReason.NO_MATERIALS);
        }
        book = order.crafting.snapshot();
        var request = new CraftingPlanRequest(goal.item(), Math.min(policy.batch(), quota), available,
                policy.stations().keySet());
        var session = new CraftingPlanner.Session();
        int main = order.operations.space().main();
        order.enqueue(() -> {
            if (!session.advance(() -> plan = order.crafting.planBatches(book, request, main, List.of(), quota)))
                return TaskModuleResult.running("正在核算生产批次");
            if (plan.batches().isEmpty() || plan.limit() == CraftingBatchPlan.Limit.MATERIALS) {
                if (order.inspect(policy.materials(), false)) return TaskModuleResult.succeeded("核对可用原料");
            }
            if (plan.batches().isEmpty()) {
                order.limited(goal, switch (plan.limit()) {
                    case SPACE -> SkipReason.NO_SPACE;
                    case QUOTA -> quota == order.crafting.remainingProduction(goal.item(), policy.itemStacks(),
                            policy.totalStacks(), order.produced) ? SkipReason.QUOTA : SkipReason.NO_CAPACITY;
                    case MATERIALS, NONE -> book.find(goal.item()).candidates().isEmpty()
                            ? SkipReason.NO_RECIPE : SkipReason.NO_MATERIALS;
                });
            } else prepare();
            return TaskModuleResult.succeeded("已核算生产批次");
        });
        return true;
    }

    private boolean prepare() {
        int quantity = Math.toIntExact(plan.produced());
        var destinations = capacity(quantity);
        if (destinations.stream().mapToInt(Step::units).sum() != quantity) return skip(SkipReason.NO_CAPACITY);
        var totals = new LinkedHashMap<String, Integer>();
        for (var batch : plan.batches()) batch.withdraw().forEach((key, count) -> add(totals, key, count));
        for (var input : inputs) {
            var take = new LinkedHashMap<String, Integer>();
            input.available.forEach((key, amount) -> {
                int n = Math.min(amount, totals.getOrDefault(key, 0));
                if (n > 0) {
                    add(take, key, n);
                    add(totals, key, -n);
                }
            });
            if (!take.isEmpty()) needed.put(input, take);
        }
        if (!totals.isEmpty()) return skip(SkipReason.NO_MATERIALS);
        for (var step : destinations) {
            int n = step.units();
            while (n > 0) {
                int count = step.kind() == PACK ? Math.min(goal.full(), n) : n;
                outputs.add(new Output(step, count));
                n -= count;
            }
        }

        // Only borrow the deficit at each prefix. Once drained, a donor becomes a receiver in place.
        int required = 0, reusable = empty.size(), packed = 0, index = 0, fill = 0;
        var simulated = new LinkedHashMap<Lot, Map<String, Integer>>();
        needed.forEach((lot, n) -> simulated.put(lot, new LinkedHashMap<>(n)));
        for (var batch : plan.batches()) {
            var portion = consume(simulated, batch.withdraw());
            for (var lot : portion.keySet()) if (lot.box != null && simulated.get(lot).isEmpty()
                    && needed.get(lot).equals(lot.available)) reusable++;
            int made = Math.toIntExact(batch.craft().produced());
            while (made > 0) {
                var output = outputs.get(index);
                if (fill == 0 && output.step.kind() == PACK) {
                    packed++;
                    required = Math.max(required, packed - reusable);
                }
                int n = Math.min(made, output.capacity - fill);
                made -= n;
                fill += n;
                if (fill == output.capacity) { index++; fill = 0; }
            }
        }
        if (required > 0) {
            for (var lot : order.lots(order.request.shells())) {
                if (lot.box == null || !lot.available.isEmpty()) continue;
                shells.add(lot);
                empty.add(lot.box);
                if (shells.size() == required) break;
            }
            if (shells.size() < required) {
                if (order.inspect(order.request.shells(), false)) return true;
                return skip(SkipReason.NO_SHELLS);
            }
        }
        var space = order.operations.space();
        int boxes = (int) outputs.stream().filter(o -> o.step.kind() != STORE).count();
        int looseSlots = outputs.stream().filter(o -> o.step.kind() == STORE)
                .mapToInt(o -> Math.ceilDiv(o.capacity, goal.stack())).sum();
        if (looseSlots > space.main() || looseSlots + boxes > space.main() + space.hotbar()) return skip(SkipReason.NO_SPACE);
        var checks = order.route(destinations.stream().map(Step::target).distinct().toList(),
                java.util.function.Function.identity()).iterator();
        checkNext(checks, quantity, destinations);
        return true;
    }

    private void checkNext(Iterator<ContainerTarget> checks, int quantity, List<Step> destinations) {
        if (!checks.hasNext()) {
            schedule();
            return;
        }
        order.visit(Access.READ, checks.next(), Map.of());
        order.then(() -> {
            if (order.present(goal) == goal.ceiling() - deficit && capacity(quantity).equals(destinations))
                checkNext(checks, quantity, destinations);
        });
    }

    private static Map<Lot, Map<String, Integer>> consume(Map<Lot, Map<String, Integer>> remaining,
            Map<String, Integer> request) {
        var result = new LinkedHashMap<Lot, Map<String, Integer>>();
        request.forEach((key, count) -> {
            int left = count;
            for (var entry : remaining.entrySet()) {
                var supply = entry.getValue();
                int n = Math.min(left, supply.getOrDefault(key, 0));
                if (n == 0) continue;
                add(supply, key, -n);
                add(result.computeIfAbsent(entry.getKey(), k -> new LinkedHashMap<>()), key, n);
                left -= n;
                if (left == 0) break;
            }
            if (left != 0) throw new IllegalStateException("生产批次与原料清单不符");
        });
        return result;
    }

    private void schedule() {
        needed.forEach((lot, n) -> draws.put(lot, new LinkedHashMap<>(n)));
        var pickup = new LinkedHashMap<ContainerTarget, Deque<Box>>();
        for (var lot : needed.keySet()) {
            if (lot.box != null && lot.box.placed == null)
                pickup.computeIfAbsent(lot.source, k -> new ArrayDeque<>()).add(lot.box);
        }
        for (var lot : shells) pickup.computeIfAbsent(lot.source, k -> new ArrayDeque<>()).add(lot.box);
        for (var output : outputs) {
            if (output.step.kind() != MERGE) continue;
            output.box = new Box(output.step.receiver());
            pickup.computeIfAbsent(output.step.pickup(), k -> new ArrayDeque<>()).add(output.box);
        }
        var goods = new ArrayList<TransportPlanner.Cargo>();
        var points = List.copyOf(pickup.keySet());
        for (int i = 0; i < points.size(); i++) {
            var source = points.get(i);
            goods.add(new TransportPlanner.Cargo(Integer.toString(i), 1, 0, Map.of(WarehouseTrips.stand(source),
                    pickup.get(source).size()), WarehouseTrips.stand(policy.worksite()), null));
        }
        var space = order.operations.space();
        int free = space.main() + space.hotbar();
        var route = GlobalRoutePlanner.transport(goods).plan(order.operations.here(), free, free);
        if (route.status() != TransportPlanner.Status.FINISHED) {
            order.limited(goal, SkipReason.NO_SPACE);
            return;
        }
        var opened = new LinkedHashSet<Box>();
        var loads = route.actions().stream().filter(a -> a.kind() == TransportPlanner.Kind.LOAD).toList();
        int trips = loads.isEmpty() ? 1 : loads.getLast().trip();
        for (int trip = 1; trip <= trips; trip++) {
            order.departure(goal);
            var leg = new ArrayList<Box>();
            for (var action : loads) {
                if (action.trip() != trip) continue;
                var point = points.get(Integer.parseInt(action.id()));
                var items = new LinkedHashMap<String, Integer>();
                for (int i = 0; i < action.count(); i++) {
                    var box = pickup.get(point).removeFirst();
                    leg.add(box);
                    add(items, box.key, 1);
                }
                order.visit(Access.TAKE, point, items);
            }
            // A later load needs all slots back. On the final leg keep the main inventory free for recipes.
            int stage = trip == trips ? Math.max(0, leg.size() - space.hotbar()) : leg.size();
            for (var box : leg.subList(0, stage)) {
                order.place(box, policy.worksite());
                opened.add(box);
            }
        }
        int index = 0;
        for (var batch : plan.batches()) {
            var portion = consume(draws, batch.withdraw());
            var loose = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
            for (var entry : portion.entrySet()) {
                var lot = entry.getKey();
                if (lot.box == null) {
                    entry.getValue().forEach((k, n) -> add(loose.computeIfAbsent(lot.source,
                            t -> new LinkedHashMap<>()), k, n));
                    continue;
                }
                if (opened.add(lot.box)) order.place(lot.box, policy.worksite());
                order.visit(Access.TAKE, () -> lot.box.placed.target(), entry::getValue);
                if (draws.get(lot).isEmpty() && needed.get(lot).equals(lot.available)) empty.add(lot.box);
            }
            for (var point : order.route(List.copyOf(loose.keySet()), java.util.function.Function.identity()))
                order.visit(Access.TAKE, point, loose.get(point));
            craft(batch);
            int made = Math.toIntExact(batch.craft().produced());
            while (made > 0) {
                var output = outputs.get(index);
                int amount = Math.min(made, output.capacity - output.filled);
                if (output.step.kind() != STORE) {
                    if (output.filled == 0) {
                        if (output.box == null) output.box = empty.removeFirst();
                        output.box.destination = output.step.target();
                        if (opened.add(output.box)) order.place(output.box, policy.worksite());
                    }
                    order.visit(Access.STORE, () -> output.box.placed.target(), () -> Map.of(goal.item(), amount));
                }
                made -= amount;
                output.filled += amount;
                if (output.filled == output.capacity) index++;
            }
        }
        for (var output : outputs) if (output.box != null) order.recover(output.box);
        order.then(() -> {
            var shipment = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
            for (var output : outputs) {
                var group = shipment.computeIfAbsent(output.step.target(), k -> new LinkedHashMap<>());
                if (output.box == null) add(group, goal.item(), output.capacity);
                else add(group, output.box.key, 1);
            }
            order.deliver(shipment);
            order.then(() -> {
                order.delivered(goal);
                order.recoverRemaining(policy.residues());
            });
        });
    }

    private void craft(CraftingBatchPlan.Batch batch) {
        order.enqueue(new Supplier<>() {
            Supplier<CraftingExecutionResult> poll;
            public TaskModuleResult get() {
                if (poll == null) poll = order.operations.craft(new CraftingExecutionRequest(
                        book, batch.craft(), policy.stations(), order.account));
                var result = poll.get();
                if (result.state() == CraftingExecutionResult.State.PENDING)
                    return TaskModuleResult.running("等待工位确认");
                result.products().forEach((k, n) -> add(order.held, k, Math.toIntExact(n)));
                result.byproducts().forEach((k, n) -> add(order.held, k, Math.toIntExact(n)));
                result.consumed().forEach((k, n) -> add(order.held, k, -Math.toIntExact(n)));
                long actual = result.products().getOrDefault(goal.item(), 0L);
                order.produced(goal, result);
                if (result.unconfirmedCrafts() > 0)
                    return TaskModuleResult.unconfirmed("工位产量待核对", Map.of(goal.item(), result.unconfirmedCrafts()));
                if (result.state() != CraftingExecutionResult.State.SUCCEEDED || actual != batch.craft().produced())
                    return TaskModuleResult.failed(result.reason());
                return TaskModuleResult.succeeded("已结算生产批次");
            }
        });
    }

    private static final class Output {
        final Step step;
        final int capacity;
        int filled;
        Box box;
        Output(Step step, int capacity) { this.step = step; this.capacity = capacity; }
    }
}
