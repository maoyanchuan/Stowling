package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.client.automation.WarehouseDepositQuery.Form;
import dev.stowling.client.automation.WarehouseDepositQuery.Load;
import dev.stowling.client.automation.WarehouseStoragePlan.Step;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;

import static dev.stowling.client.automation.WarehouseStoragePlan.Kind.*;

/** One inventory order. A planned withdrawal never counts as carried or delivered. */
final class WarehouseStockOrder implements TaskModuleExecutor.Yieldable {
    enum Refresh { ON_DEMAND, ALL }
    enum Pause { AFTER_ACTION, AFTER_TRIP }
    enum Outcome { ACTIVE, COMPLETE, LIMITED, STOPPED, UNCONFIRMED, FAILED }
    enum Access { READ, TAKE, STORE }
    enum Flow { DELIVERY, SURPLUS, MATERIAL, BYPRODUCT, EMPTY_BOX }
    enum SkipReason { NO_STOCK, NO_CAPACITY, NO_MATERIALS, NO_RECIPE, NO_SHELLS, NO_SPACE, QUOTA }

    /** Threshold starts a run. Optional intermediate levels and the ceiling are in item units. */
    record Goal(String item, int stack, int threshold, int ceiling, List<ContainerTarget> sources,
            List<ContainerTarget> destinations, WarehouseProduction.Policy production, List<Integer> stages) {
        Goal(String item, int stack, int threshold, int ceiling, List<ContainerTarget> sources,
                List<ContainerTarget> destinations, WarehouseProduction.Policy production) {
            this(item, stack, threshold, ceiling, sources, destinations, production, List.of());
        }

        Goal {
            stages = List.copyOf(stages);
            int previous = 0;
            for (int level : stages) {
                if (level <= previous || level > ceiling) throw new IllegalArgumentException("库存阶段须递增且不超过上限");
                previous = level;
            }
            sources = ContainerTarget.distinct(sources);
            destinations = ContainerTarget.distinct(destinations);
            if (stack < 1 || threshold < 1 || ceiling < threshold || destinations.isEmpty()
                    || item.isBlank()) throw new IllegalArgumentException("库存目标无效");
        }
        int full() { return stack * StoragePackingPlanner.BOX_SLOTS; }
        int stage(int current) {
            int i = 0;
            while (i < stages.size() && current >= stages.get(i)) i++;
            return i;
        }
        int nextLevel(int current) {
            int i = stage(current);
            return i < stages.size() ? stages.get(i) : ceiling;
        }
        Load loose() { return new Load(Form.LOOSE, item, stack, false, false, true); }
    }

    record Request(List<Goal> goals, List<ContainerTarget> shells, List<ContainerTarget> returns,
            List<PlacedBox> reusable, Refresh refresh, Pause pause) {
        Request {
            goals = List.copyOf(goals);
            shells = ContainerTarget.distinct(shells);
            returns = ContainerTarget.distinct(returns);
            reusable = List.copyOf(reusable);
            if (reusable.stream().map(b -> b.handle().handleId()).distinct().count() != reusable.size())
                throw new IllegalArgumentException("重复登记周转盒");
        }
    }

    /** One confirmed destination and purpose. A mixed box counts once. A refill credits only the addition. */
    record Receipt(ContainerTarget target, Flow flow, Map<String, Integer> items, int boxes) {
        Receipt { items = Map.copyOf(items); }
    }

    record Summary(Outcome outcome, Map<String, Long> produced, Map<String, Integer> inTransit,
            List<PlacedBox> placed, int trips, Map<Goal, Integer> outstanding, List<Receipt> receipts,
            boolean multiLevel, boolean quotaReached, int reusedSourceBoxes, Map<Goal, SkipReason> skipped) {
        Map<String, Integer> deliveredItems() {
            var counts = new LinkedHashMap<String, Integer>();
            for (var r : receipts) if (r.flow() == Flow.DELIVERY)
                r.items().forEach((key, n) -> add(counts, key, n));
            return Map.copyOf(counts);
        }

        Map<String, Integer> deliveredBoxes() {
            var counts = new LinkedHashMap<String, Integer>();
            for (var r : receipts) if (r.flow() == Flow.DELIVERY && r.boxes() > 0 && r.items().size() == 1)
                add(counts, r.items().keySet().iterator().next(), r.boxes());
            return Map.copyOf(counts);
        }
    }

    interface Operations {
        BlockPosition here();
        TransportPlanner.Space space();
        Supplier<TaskModuleResult> visit(Access access, ContainerTarget target, Map<String, Integer> items,
                Consumer<Map<String, Integer>> receipt);
        Supplier<CraftingExecutionResult> craft(CraftingExecutionRequest request);
    }

    final Request request;
    final WarehouseStock stock;
    final Operations operations;
    final CraftingModule crafting;
    final PlayerInventoryAccount account;
    final WarehouseStoragePlan storage;
    final Map<String, Long> produced = new LinkedHashMap<>();
    final Map<String, Integer> held = new LinkedHashMap<>();
    final List<Box> ground = new ArrayList<>();
    private final ShulkerOperationsPort boxes;
    private final Function<ContainerTarget, PlacementConstraints> sites;
    private final Set<Goal> active = new LinkedHashSet<>();
    private final Map<Goal, SkipReason> limited = new LinkedHashMap<>();
    private final Map<Goal, Integer> rounds = new HashMap<>();
    private final List<Receipt> receipts = new ArrayList<>();
    private final Map<String, Map<String, Integer>> contents = new HashMap<>();
    private final List<Box> packed = new ArrayList<>();
    private final Map<String, Integer> byproducts = new HashMap<>();
    private Goal production;
    private boolean multiLevel, quotaReached;
    private int reusedSourceBoxes;
    private final Set<BlockPosition> exhausted = new HashSet<>();
    private final Deque<Supplier<TaskModuleResult>> actions = new ArrayDeque<>();
    private final Map<Goal, Integer> outstanding = new LinkedHashMap<>();
    private TaskModuleResult terminal;
    private Outcome outcome = Outcome.ACTIVE;
    private List<ContainerTarget> residueTargets;
    private boolean started, pausing, immediate, stopping, pending, settling;
    private int trips;

    WarehouseStockOrder(Request request, WarehouseStock stock, Operations operations, CraftingModule crafting,
            PlayerInventoryAccount account, ShulkerOperationsPort boxes,
            Function<ContainerTarget, PlacementConstraints> sites) {
        this.request = request;
        this.residueTargets = request.returns();
        this.stock = stock;
        this.operations = operations;
        this.crafting = crafting;
        this.account = account;
        this.boxes = boxes;
        this.sites = sites;
        storage = new WarehouseStoragePlan(new WarehouseDepositQuery(stock, stock::recentRead), ref -> List.of());
        for (var placed : request.reusable()) {
            if (!account.ownerId().equals(placed.handle().owner())) throw new IllegalArgumentException("周转盒归属不符");
            var box = new Box(placed.boxItemKey());
            box.placed = placed;
            ground.add(box);
        }
    }

    Summary summary() {
        return new Summary(outcome, Map.copyOf(produced), Map.copyOf(held),
                ground.stream().map(b -> b.placed).toList(), trips, Map.copyOf(outstanding),
                List.copyOf(receipts), multiLevel, quotaReached, reusedSourceBoxes, Map.copyOf(limited));
    }

    public TaskModuleResult start() { return tick(); }
    public void requestYield(boolean immediate) { pausing = true; this.immediate |= immediate; }
    public boolean yielded() {
        return pausing && !pending && (immediate || request.pause() == Pause.AFTER_ACTION || actions.isEmpty());
    }
    public void resumeTurn() { pausing = immediate = false; }
    public void requestStop() { stopping = true; resumeTurn(); }
    public void cancel() { requestStop(); }
    public boolean safeToStop() { return terminal != null; }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (yielded()) return TaskModuleResult.waiting("仓库操作已暂停");
        if (stopping && !pending && !settling) actions.clear();
        if (actions.isEmpty()) {
            if (stopping || settling) {
                if (!ground.isEmpty() || !held.isEmpty()) {
                    if (settling) return fail("仍有未归还物品");
                    settle(residueTargets);
                } else if (stopping) {
                    outcome = Outcome.STOPPED;
                    return terminal = TaskModuleResult.succeeded("仓库操作已停止");
                } else settling = false;
            }
            if (actions.isEmpty() && terminal == null) plan();
        }
        if (terminal != null) return terminal;
        var action = actions.getFirst();
        var result = action.get();
        pending = ClassificationTransfers.pending(result);
        if (!pending) {
            if (actions.peekFirst() == action) actions.removeFirst();
            if (!result.unconfirmed().isEmpty() || result.state() == TaskModuleState.FAILED) {
                outcome = result.unconfirmed().isEmpty() ? Outcome.FAILED : Outcome.UNCONFIRMED;
                return terminal = result;
            }
        }
        return TaskModuleResult.running("正在办理仓库订单");
    }

    private TaskModuleResult fail(String message) {
        outcome = Outcome.FAILED;
        return terminal = TaskModuleResult.failed(message);
    }

    void enqueue(Supplier<TaskModuleResult> action) { actions.addLast(action); }

    void then(Runnable action) {
        enqueue(() -> {
            action.run();
            return TaskModuleResult.succeeded("已更新仓库计划");
        });
    }

    static void add(Map<String, Integer> map, String key, int delta) {
        int value = Math.addExact(map.getOrDefault(key, 0), delta);
        if (value < 0) throw new IllegalStateException("回执超过在途数量 " + key);
        if (value == 0) map.remove(key);
        else map.put(key, value);
    }

    void visit(Access access, ContainerTarget target, Map<String, Integer> items) {
        visit(access, () -> target, () -> items);
    }

    void visit(Access access, Supplier<ContainerTarget> target, Supplier<Map<String, Integer>> items) {
        visit(access, target, items, null);
    }

    private void visit(Access access, Supplier<ContainerTarget> target, Supplier<Map<String, Integer>> items,
            Consumer<Map<String, Integer>> remainder) {
        visit(access, target, items, remainder, false);
    }

    private void visit(Access access, Supplier<ContainerTarget> target, Supplier<Map<String, Integer>> items,
            Consumer<Map<String, Integer>> remainder, boolean returning) {
        enqueue(new Supplier<>() {
            Supplier<TaskModuleResult> poll;
            ContainerTarget point;
            Map<String, Integer> expected, actual;

            public TaskModuleResult get() {
                if (poll == null) {
                    point = target.get();
                    expected = Map.copyOf(items.get());
                    if (access != Access.READ && expected.isEmpty()) return TaskModuleResult.succeeded("无需搬运");
                    if (access == Access.TAKE && expected.keySet().stream().anyMatch(ItemIdentity::isBox)) {
                        var snapshot = read(point);
                        if (snapshot != null) for (var entry : ClassificationManifest.from(snapshot).stacks())
                            if (expected.containsKey(entry.key()) && ItemIdentity.isBox(entry.key()))
                                contents.put(entry.key(), entry.contents());
                    }
                    poll = operations.visit(access, point, expected, moved -> actual = Map.copyOf(moved));
                }
                var result = poll.get();
                if (ClassificationTransfers.pending(result)) return result;
                if (actual != null) actual.forEach((key, n) -> add(held, key, access == Access.TAKE ? n : -n));
                if (actual != null && !actual.isEmpty()) recordTransfer(access, point, actual, returning);
                if (!result.unconfirmed().isEmpty()) return result;
                if (actual == null) return TaskModuleResult.failed("缺少仓库操作回执");
                if (access == Access.READ && read(point) == null) return TaskModuleResult.failed("未取得容器明细");
                if (!expected.equals(actual)) {
                    if (remainder != null && result.unreachableTarget() == null) {
                        var left = new LinkedHashMap<>(expected);
                        actual.forEach((k, n) -> add(left, k, -n));
                        remainder.accept(left);
                        return TaskModuleResult.succeeded("继续办理剩余物品");
                    }
                    if (settling || ground.stream().anyMatch(b -> b.placed.target().equals(point)))
                        return TaskModuleResult.failed("容器实收数量不足");
                    exhausted.add(point.physicalPosition());
                    actions.clear();
                    settle(residueTargets);
                    return TaskModuleResult.succeeded("按实收数量重新规划");
                }
                return result;
            }
        });
    }

    static final class Box {
        String key;
        PlacedBox placed;
        ContainerTarget destination;
        boolean supplied;
        final Map<String, Integer> filled = new LinkedHashMap<>();
        Box(String key) { this.key = key; }
    }

    /** Only the confirmed part of a terminal receipt reaches this method, including partial failures. */
    private void recordTransfer(Access access, ContainerTarget point, Map<String, Integer> actual, boolean returning) {
        for (var box : ground) if (point.equals(box.placed.target())) {
            if (access == Access.TAKE) box.supplied = true;
            if (access == Access.STORE) {
                if (box.supplied && box.filled.isEmpty()) reusedSourceBoxes++;
                actual.forEach((k, n) -> add(box.filled, k, n));
            }
            return;
        }
        if (access != Access.STORE) return;
        Flow flow = returning ? Flow.MATERIAL : production != null && !production.destinations().contains(point)
                ? Flow.SURPLUS : Flow.DELIVERY;
        actual.forEach((key, n) -> {
            if (!ItemIdentity.isBox(key)) {
                int returned = returning ? Math.min(n, byproducts.getOrDefault(key, 0)) : 0;
                if (returned > 0) {
                    add(byproducts, key, -returned);
                    receipts.add(new Receipt(point, Flow.BYPRODUCT, Map.of(key, returned), 0));
                }
                if (n > returned) {
                    var kind = returning && production != null && production.item().equals(key) ? Flow.SURPLUS : flow;
                    receipts.add(new Receipt(point, kind, Map.of(key, n - returned), 0));
                }
                return;
            }
            for (int i = 0; i < n; i++) {
                // A refilled receiver can have exactly the same final key as a newly packed box.
                // Delivery order is selected independently of the order in which they were filled.
                var box = packed.stream().filter(b -> b.key.equals(key) && (returning || point.equals(b.destination)))
                        .findFirst().orElse(null);
                if (box != null) packed.remove(box);
                var items = box == null ? contents.get(key) : box.filled;
                if (items == null) throw new IllegalStateException("缺少已确认盒子的内容明细");
                var kind = items.isEmpty() ? Flow.EMPTY_BOX : returning && box != null && production != null
                        ? Flow.SURPLUS : flow;
                receipts.add(new Receipt(point, kind, items, 1));
            }
        });
    }

    void place(Box box, ContainerTarget anchor) {
        enqueue(new Supplier<>() {
            CompletableFuture<PlaceResult> future;
            public TaskModuleResult get() {
                if (box.placed != null) return TaskModuleResult.succeeded("沿用现场盒");
                if (future == null) {
                    if (!held.containsKey(box.key)) return TaskModuleResult.failed("未取得指定盒");
                    future = boxes.place(new PlaceRequest(account.ownerId(), PlacementMode.TEMPORARY,
                            List.of(box.key), sites.apply(anchor))).toCompletableFuture();
                }
                if (!future.isDone()) return TaskModuleResult.waiting("等待放盒");
                var result = future.join();
                if (result.status() == PlaceStatus.UNCONFIRMED || result.unconfirmed() != null)
                    return TaskModuleResult.unconfirmed("放盒待核对", Map.of(box.key, 1));
                if (result.placed().size() != 1) return TaskModuleResult.failed("未放置周转盒");
                box.placed = result.placed().getFirst();
                ground.add(box);
                add(held, box.key, -1);
                return TaskModuleResult.succeeded("已放盒");
            }
        });
    }

    void recover(Box box) {
        enqueue(new Supplier<>() {
            CompletableFuture<RecoverResult> future;
            public TaskModuleResult get() {
                if (future == null) future = boxes.recover(new RecoverRequest(
                        List.of(box.placed.handle()), true)).toCompletableFuture();
                if (!future.isDone()) return TaskModuleResult.waiting("等待回收");
                var result = future.join();
                if (result.status() == RecoverStatus.UNCONFIRMED)
                    return TaskModuleResult.unconfirmed("回收待核对", Map.of(box.key, 1));
                if (result.recoveredItems().isEmpty()) return TaskModuleResult.failed("无法回收周转盒");
                var receipt = result.recoveredItems().getFirst();
                if (!receipt.handle().handleId().equals(box.placed.handle().handleId()))
                    return TaskModuleResult.unconfirmed("回收登记不符", Map.of(box.key, 1));
                stock.forget(box.placed.target());
                ground.remove(box);
                box.placed = null;
                box.key = receipt.actualBoxItemKey();
                contents.put(box.key, receipt.contents());
                if (!box.filled.isEmpty()) packed.add(box);
                add(held, box.key, 1);
                return TaskModuleResult.succeeded("已收盒");
            }
        });
    }

    CacheSnapshot read(ContainerTarget target) {
        return stock.recentRead(target).filter(CacheSnapshot.class::isInstance)
                .map(CacheSnapshot.class::cast).orElse(null);
    }

    <T> List<T> route(List<T> options, Function<T, ContainerTarget> location) {
        return GlobalRoutePlanner.withChecks(operations.here(), options, List.of(),
                t -> WarehouseTrips.stand(location.apply(t)), 0);
    }

    List<ContainerTarget> usable(List<ContainerTarget> targets) {
        return targets.stream().filter(t -> !exhausted.contains(t.physicalPosition()) && read(t) != null).toList();
    }

    boolean inspect(List<ContainerTarget> targets, boolean force) {
        var pending = WarehouseInspectionPlan.of(targets, t -> force ? Optional.empty() :
                Optional.ofNullable(read(t))).pending();
        if (pending.isEmpty()) return false;
        var order = route(pending, Function.identity());
        for (var point : force ? order : List.of(order.getFirst())) visit(Access.READ, point, Map.of());
        return true;
    }

    private void plan() {
        production = null;
        contents.clear();
        packed.clear();
        byproducts.clear();
        residueTargets = request.returns();
        var targets = request.goals().stream().flatMap(g -> g.destinations().stream()).toList();
        if (!started) {
            started = true;
            if (request.refresh() == Refresh.ALL) {
                var all = new ArrayList<>(targets);
                all.addAll(request.shells());
                all.addAll(request.returns());
                for (var goal : request.goals()) {
                    all.addAll(goal.sources());
                    if (goal.production() != null) all.addAll(goal.production().locations());
                }
                if (inspect(all, true)) return;
            }
        }
        if (inspect(targets, false)) return;
        outstanding.clear();
        var current = new LinkedHashMap<Goal, Integer>();
        for (var goal : request.goals()) {
            int present = present(goal);
            if (present < goal.threshold()) active.add(goal);
            if (active.contains(goal) && present < goal.ceiling()) {
                current.put(goal, present);
                outstanding.put(goal, goal.ceiling() - present);
            }
        }
        limited.keySet().retainAll(current.keySet());
        var priority = new ArrayList<>(current.keySet());
        // A stable sort preserves configuration order on ties. Compare stacks without rounding.
        if (priority.stream().anyMatch(g -> !g.stages().isEmpty())) {
            priority.sort(Comparator.comparingInt((Goal g) -> g.stage(current.get(g)))
                    .thenComparing((a, b) -> Long.compare((long) current.get(a) * b.stack(),
                            (long) current.get(b) * a.stack()))
                    .thenComparingInt(g -> rounds.getOrDefault(g, 0)));
        }
        var levels = new LinkedHashMap<Integer, Map<Goal, Integer>>();
        for (var goal : priority) {
            int n = current.get(goal);
            levels.computeIfAbsent(goal.stage(n), k -> new LinkedHashMap<>()).put(goal, goal.nextLevel(n) - n);
        }
        for (var level : levels.values()) {
            if (dispatch(level)) return;
            if (inspect(level.keySet().stream().flatMap(g -> g.sources().stream()).toList(), false)) return;
            for (var goal : level.keySet()) {
                if (goal.production() == null || limited.containsKey(goal)) continue;
                // Intermediate levels only rank production. Never truncate a batch to the stage gap.
                if (new WarehouseProduction(this, goal, outstanding.get(goal)).start()) return;
            }
        }
        if (!ground.isEmpty() || !held.isEmpty()) {
            settle(request.returns());
            return;
        }
        for (var goal : outstanding.keySet()) {
            if (limited.containsKey(goal)) continue;
            var allocation = storage.new Projection().allocate(new WarehouseStoragePlan.Request(
                    goal.item(), goal.loose(), outstanding.get(goal), usable(goal.destinations())));
            limited.put(goal, allocation.first().kind() == REMAINDER ? SkipReason.NO_CAPACITY : SkipReason.NO_STOCK);
        }
        outcome = outstanding.isEmpty() ? Outcome.COMPLETE : Outcome.LIMITED;
        terminal = TaskModuleResult.succeeded(outcome == Outcome.COMPLETE ? "已达到库存目标" : "库存或容量受限");
    }

    int present(Goal goal) {
        return goal.destinations().stream().mapToInt(t -> count(read(t), goal.item())).sum();
    }

    static int count(CacheSnapshot read, String key) {
        int total = read.counts().getOrDefault(key, 0);
        for (var entry : ClassificationManifest.from(read).stacks())
            total += entry.count() * entry.contents().getOrDefault(key, 0);
        return total;
    }

    /** One physical supply box or surface stack. Mixed contents share a single pickup. */
    static final class Lot {
        final ContainerTarget source;
        final String key;
        final Box box;
        final Map<String, Integer> available;
        final List<Part> parts = new ArrayList<>();
        boolean intact;

        Lot(ContainerTarget source, String key, Box box, Map<String, Integer> contents) {
            this.source = source;
            this.key = key;
            this.box = box;
            available = new LinkedHashMap<>(contents);
        }

        Map<String, Integer> draws() {
            var result = new LinkedHashMap<String, Integer>();
            for (var part : parts) add(result, part.goal.item(), part.count);
            return result;
        }

        int stacks() {
            return parts.stream().mapToInt(p -> Math.ceilDiv(p.count, p.goal.stack())).sum();
        }
    }

    private record Part(Goal goal, int count, Step step) {}

    List<Lot> lots(List<ContainerTarget> sources) {
        var result = new ArrayList<Lot>();
        for (var point : route(usable(ContainerTarget.distinct(sources)), Function.identity())) {
            for (var e : ClassificationManifest.from(read(point)).stacks()) {
                if (e.kind() == ClassificationManifest.Kind.LOOSE)
                    result.add(new Lot(point, e.key(), null, Map.of(e.key(), e.count())));
                else {
                    contents.put(e.key(), e.contents());
                    for (int i = 0; i < e.count(); i++)
                        result.add(new Lot(point, e.key(), new Box(e.key()), e.contents()));
                }
            }
        }
        return result;
    }

    private boolean dispatch(Map<Goal, Integer> level) {
        var sources = lots(level.keySet().stream().flatMap(g -> g.sources().stream()).toList());
        var projection = storage.new Projection();
        var needs = new LinkedHashMap<>(level);
        var space = operations.space();
        for (var goal : level.keySet()) if (goal.production() == null) limited.remove(goal);
        for (var goal : needs.keySet()) {
            var destinations = usable(goal.destinations());
            var eligible = sources.stream().filter(l -> goal.sources().contains(l.source)
                    && destinations.stream().noneMatch(t -> t.physicalPosition().equals(l.source.physicalPosition()))
                    && l.available.containsKey(goal.item())).toList();
            int left = needs.get(goal);
            for (var lot : eligible) {
                int n = lot.available.get(goal.item());
                if (lot.box == null || !lot.parts.isEmpty() || lot.available.size() != 1 || n > left) continue;
                var load = new Load(n == goal.full() ? Form.FULL_BOX : Form.PARTIAL_BOX,
                        goal.item(), goal.stack(), false, false);
                var target = projection.intact(destinations, load);
                if (target == null) continue;
                lot.intact = true;
                lot.parts.add(new Part(goal, n, new Step(STORE, target, null, null, n, 0)));
                lot.available.clear();
                left -= n;
            }
            needs.put(goal, left);
        }
        for (var goal : needs.keySet()) {
            int left = needs.get(goal);
            if (left == 0) continue;
            var eligible = sources.stream().filter(l -> goal.sources().contains(l.source)
                    && goal.destinations().stream().noneMatch(t -> t.physicalPosition().equals(l.source.physicalPosition()))
                    && l.available.containsKey(goal.item())).sorted(Comparator.comparing(l -> l.box != null)).toList();
            int amount = Math.min(left, eligible.stream().mapToInt(l -> l.available.get(goal.item())).sum());
            if (amount <= 0) continue;
            if (space.main() == 0) {
                if (goal.production() == null) limited.put(goal, SkipReason.NO_SPACE);
                continue;
            }
            var allocation = projection.allocate(new WarehouseStoragePlan.Request(goal.item(), goal.loose(),
                    amount, usable(goal.destinations())));
            for (var step : allocation.steps()) {
                if (step.kind() == REMAINDER || step.kind() == CHECK) continue;
                int required = step.units();
                for (var lot : eligible) {
                    int take = Math.min(required, lot.available.getOrDefault(goal.item(), 0));
                    if (take == 0) continue;
                    lot.parts.add(new Part(goal, take, step));
                    add(lot.available, goal.item(), -take);
                    required -= take;
                    if (required == 0) break;
                }
            }
        }
        var candidates = sources.stream().filter(l -> !l.parts.isEmpty()).toList();
        if (candidates.isEmpty()) return false;
        var goods = new ArrayList<TransportPlanner.Cargo>();
        for (int i = 0; i < candidates.size(); i++) {
            var lot = candidates.get(i);
            goods.add(new TransportPlanner.Cargo(Integer.toString(i), 1, 0,
                    Map.of(WarehouseTrips.stand(lot.source), 1),
                    WarehouseTrips.stand(lot.parts.getFirst().step.target()), null));
        }
        var preview = GlobalRoutePlanner.transport(goods).plan(operations.here(),
                space.main() + space.hotbar(), space.main() + space.hotbar());
        var trip = new ArrayList<Lot>();
        int loose = 0, sealed = 0;
        var donors = new ArrayList<Lot>();
        for (var action : preview.actions()) {
            if (action.trip() != 1 || action.kind() != TransportPlanner.Kind.LOAD) continue;
            var lot = candidates.get(Integer.parseInt(action.id()));
            int nextLoose = loose + (lot.box == null ? 1 : 0);
            int nextSealed = sealed + (lot.intact ? 1 : 0);
            if (lot.box != null && !lot.intact) donors.add(lot);
            var fit = GlobalRoutePlanner.load(space.main(), space.hotbar(), nextLoose, donors, Lot::stacks, nextSealed);
            if (fit.isEmpty() || fit.get().sealedBoxes() < nextSealed) {
                donors.remove(lot);
                continue;
            }
            trip.add(lot);
            loose = nextLoose;
            sealed = nextSealed;
        }
        if (trip.isEmpty()) {
            for (var lot : candidates) for (var part : lot.parts)
                if (part.goal.production() == null) limited.put(part.goal, SkipReason.NO_SPACE);
            return false;
        }
        return ship(trip, donors, space);
    }

    private boolean ship(List<Lot> trip, List<Lot> donors, TransportPlanner.Space space) {
        var pickup = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
        var direct = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
        var loose = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
        var work = new IdentityHashMap<Step, Map<String, Integer>>();
        var jobs = new ArrayList<Step>();
        for (var lot : trip) {
            add(pickup.computeIfAbsent(lot.source, k -> new LinkedHashMap<>()), lot.key,
                    lot.box == null ? lot.draws().get(lot.key) : 1);
            for (var part : lot.parts) {
                var step = part.step;
                if (lot.intact) add(direct.computeIfAbsent(step.target(), k -> new LinkedHashMap<>()), lot.key, 1);
                else if (step.kind() == STORE) add(loose.computeIfAbsent(step.target(), k -> new LinkedHashMap<>()),
                        part.goal.item(), part.count);
                else {
                    if (!work.containsKey(step)) jobs.add(step);
                    add(work.computeIfAbsent(step, k -> new LinkedHashMap<>()), part.goal.item(), part.count);
                }
            }
        }
        var packages = new IdentityHashMap<Step, List<Box>>();
        var available = ground.stream().filter(b -> {
            var snapshot = read(b.placed.target());
            return snapshot != null ? snapshot.counts().isEmpty() : b.placed.handle().expectedContents().isEmpty();
        }).iterator();
        var shells = lots(request.shells()).stream().filter(l -> l.box != null && l.available.isEmpty()).iterator();
        for (var job : jobs) {
            if (job.kind() != PACK) continue;
            var planned = new ArrayList<Box>();
            var part = trip.stream().flatMap(l -> l.parts.stream()).filter(p -> p.step == job).findFirst().orElseThrow();
            int boxes = Math.ceilDiv(work.get(job).get(part.goal.item()), part.goal.stack() * StoragePackingPlanner.BOX_SLOTS);
            for (int i = 0; i < boxes; i++) {
                if (available.hasNext()) {
                    planned.add(available.next());
                    continue;
                }
                if (!shells.hasNext()) {
                    if (inspect(request.shells(), false)) return true;
                    if (part.goal.production() == null) limited.put(part.goal, SkipReason.NO_SHELLS);
                    var other = trip.stream().filter(l -> l.parts.stream().noneMatch(p -> p.step.kind() == PACK)).toList();
                    return !other.isEmpty() && ship(other, donors.stream().filter(other::contains).toList(), space);
                }
                var lot = shells.next();
                planned.add(lot.box);
                add(pickup.computeIfAbsent(lot.source, k -> new LinkedHashMap<>()), lot.key, 1);
            }
            packages.put(job, planned);
        }
        int loans = packages.values().stream().flatMap(List::stream).mapToInt(b -> b.placed == null ? 1 : 0).sum();
        if (loans + trip.size() > space.main() + space.hotbar()) {
            var smaller = new ArrayList<>(trip);
            for (var part : smaller.removeLast().parts)
                if (part.goal.production() == null) limited.put(part.goal, SkipReason.NO_SPACE);
            return !smaller.isEmpty() && ship(smaller, donors.stream().filter(smaller::contains).toList(), space);
        }
        trips++;
        for (var target : route(List.copyOf(pickup.keySet()), Function.identity()))
            visit(Access.TAKE, target, pickup.get(target));
        var checks = new LinkedHashSet<ContainerTarget>();
        for (var donor : donors) for (var part : donor.parts) checks.add(part.step.target());
        for (var job : jobs) checks.add(job.target());
        if (donors.isEmpty() && jobs.isEmpty()) {
            loose.forEach((target, items) -> items.forEach((key, count) ->
                    add(direct.computeIfAbsent(target, k -> new LinkedHashMap<>()), key, count)));
            loose.clear();
        }
        var rejected = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
        for (var target : route(List.copyOf(direct.keySet()), Function.identity())) {
            visit(Access.STORE, () -> target, () -> direct.get(target), remaining -> {
                exhausted.add(target.physicalPosition());
                rejected.put(target, remaining);
            });
        }
        if (!direct.isEmpty()) then(() -> {
            if (rejected.isEmpty()) return;
            actions.clear();
            redirect(trip, rejected);
        });
        for (var target : route(List.copyOf(checks), Function.identity())) {
            if (!direct.containsKey(target)) visit(Access.READ, target, Map.of());
        }
        if (!checks.isEmpty()) then(() -> {
            var recheck = storage.new Projection();
            for (var target : checks) {
                var totals = new LinkedHashMap<String, Integer>();
                for (var lot : trip) if (!lot.intact) for (var p : lot.parts)
                    if (p.step.target().equals(target)) add(totals, p.goal.item(), p.count);
                for (var entry : totals.entrySet()) {
                    var item = entry.getKey();
                    int size = trip.stream().flatMap(l -> l.parts.stream()).filter(p -> p.goal.item().equals(item))
                            .findFirst().orElseThrow().goal.stack();
                    var now = recheck.allocate(new WarehouseStoragePlan.Request(item,
                            new Load(Form.LOOSE, item, size, false, false, true), entry.getValue(), List.of(target)));
                    if (now.steps().stream().anyMatch(s -> s.kind() == REMAINDER || s.kind() == CHECK)
                            || jobs.stream().anyMatch(j -> target.equals(j.target()) && j.kind() == MERGE
                                && !read(target).counts().containsKey(j.receiver()))) {
                        exhausted.add(target.physicalPosition());
                        actions.clear();
                        settle(request.returns());
                        return;
                    }
                }
            }
        });
        int unpacked = donors.stream().mapToInt(Lot::stacks).sum() + (int) trip.stream().filter(l -> l.box == null).count();
        if (jobs.isEmpty() && (unpacked > space.main() || unpacked + donors.size() > space.main() + space.hotbar())) {
            deliverInWaves(trip, space);
        } else {
            for (var donor : donors) {
                place(donor.box, donor.parts.getFirst().step.target());
                visit(Access.TAKE, () -> donor.box.placed.target(), donor::draws);
                recover(donor.box);
            }
            deliver(loose);
        }
        for (var job : jobs) {
            var contents = work.get(job);
            if (job.kind() == MERGE) {
                var box = new Box(job.receiver());
                visit(Access.TAKE, job.pickup(), Map.of(box.key, 1));
                pack(box, job.target(), contents);
            } else {
                var item = contents.keySet().iterator().next();
                int count = contents.get(item);
                int full = trip.stream().flatMap(l -> l.parts.stream()).filter(p -> p.step == job)
                        .findFirst().orElseThrow().goal.stack() * StoragePackingPlanner.BOX_SLOTS;
                for (var box : packages.get(job)) {
                    if (count <= 0) break;
                    pack(box, job.target(), Map.of(item, Math.min(count, full)));
                    count -= full;
                }
            }
        }
        then(() -> {
            if (!held.isEmpty()) returnItems(request.returns());
        });
        return true;
    }

    /** A stale capacity estimate does not send confirmed cargo back through the source. */
    private void redirect(List<Lot> trip, Map<ContainerTarget, Map<String, Integer>> rejected) {
        var bins = storage.new Projection();
        var other = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
        for (var lot : trip) {
            if (!lot.intact && lot.box != null) continue;
            for (var part : lot.parts) {
                var remaining = rejected.get(part.step.target());
                if (remaining == null || !remaining.containsKey(lot.key)) continue;
                var goal = part.goal;
                var choices = usable(goal.destinations());
                if (lot.intact) {
                    var load = new Load(part.count == goal.full() ? Form.FULL_BOX : Form.PARTIAL_BOX,
                            goal.item(), goal.stack(), false, false);
                    var target = bins.intact(choices, load);
                    if (target == null) continue;
                    add(other.computeIfAbsent(target, k -> new LinkedHashMap<>()), lot.key, 1);
                    add(remaining, lot.key, -1);
                } else {
                    int left = Math.min(part.count, remaining.get(lot.key));
                    var allocation = bins.allocate(new WarehouseStoragePlan.Request(lot.key, goal.loose(), left, choices));
                    for (var step : allocation.steps()) if (step.kind() == STORE) {
                        add(other.computeIfAbsent(step.target(), k -> new LinkedHashMap<>()), lot.key, step.units());
                        add(remaining, lot.key, -step.units());
                    }
                }
            }
        }
        deliver(other);
        then(() -> returnItems(request.returns()));
    }

    private void deliverInWaves(List<Lot> trip, TransportPlanner.Space space) {
        var surface = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
        for (var lot : trip) if (lot.box == null) for (var p : lot.parts)
            add(surface.computeIfAbsent(p.step.target(), k -> new LinkedHashMap<>()), p.goal.item(), p.count);
        deliver(surface);
        int donors = (int) trip.stream().filter(l -> l.box != null && !l.intact).count();
        int slots = Math.min(space.main(), space.main() + space.hotbar() - donors + 1);
        for (var lot : trip) {
            if (lot.box == null || lot.intact) continue;
            place(lot.box, lot.parts.getFirst().step.target());
            for (var p : lot.parts) {
                int remaining = p.count;
                while (remaining > 0) {
                    int n = Math.min(remaining, slots * p.goal.stack());
                    var batch = Map.of(p.goal.item(), n);
                    visit(Access.TAKE, () -> lot.box.placed.target(), () -> batch);
                    visit(Access.STORE, p.step.target(), batch);
                    remaining -= n;
                }
            }
            recover(lot.box);
        }
    }

    private void pack(Box box, ContainerTarget target, Map<String, Integer> contents) {
        box.destination = target;
        place(box, target);
        visit(Access.STORE, () -> box.placed.target(), () -> contents);
        recover(box);
        visit(Access.STORE, () -> target, () -> Map.of(box.key, 1));
    }

    void deliver(Map<ContainerTarget, Map<String, Integer>> groups) {
        for (var point : route(List.copyOf(groups.keySet()), Function.identity()))
            visit(Access.STORE, point, groups.get(point));
    }

    void departure(Goal goal) {
        production = goal;
        residueTargets = goal.production().residues();
        trips++;
    }

    void delivered(Goal goal) {
        rounds.merge(goal, 1, Math::addExact);
    }
    void limited(Goal goal, SkipReason reason) {
        limited.put(goal, reason);
        if (reason == SkipReason.QUOTA) quotaReached = true;
    }

    void produced(Goal goal, CraftingExecutionResult result) {
        var policy = goal.production();
        long count = result.products().getOrDefault(goal.item(), 0L);
        if (count > 0) {
            produced.merge(goal.item(), count, Math::addExact);
            quotaReached |= crafting.remainingProduction(goal.item(), policy.itemStacks(),
                    policy.totalStacks(), produced) == 0;
        }
        multiLevel |= result.products().entrySet().stream().anyMatch(e -> !e.getKey().equals(goal.item()) && e.getValue() > 0);
        result.byproducts().forEach((key, n) -> add(byproducts, key, Math.toIntExact(n)));
        byproducts.replaceAll((key, n) -> Math.min(n, held.getOrDefault(key, 0)));
    }

    private void settle(List<ContainerTarget> targets) {
        settling = true;
        then(() -> recoverRemaining(targets));
    }

    void recoverRemaining(List<ContainerTarget> targets) {
        if (ground.isEmpty()) {
            returnItems(targets);
            return;
        }
        var free = operations.space();
        int count = Math.min(ground.size(), free.main() + free.hotbar());
        if (count == 0 && held.isEmpty()) {
            fail("没有回收周转盒的空位");
            return;
        }
        for (var box : route(List.copyOf(ground), b -> b.placed.target()).subList(0, count)) recover(box);
        then(() -> {
            returnItems(targets);
            if (!ground.isEmpty()) then(() -> recoverRemaining(targets));
        });
    }

    void returnItems(List<ContainerTarget> targets) {
        if (held.isEmpty()) return;
        if (targets.isEmpty()) {
            fail("没有允许的余物去向");
            return;
        }
        for (var point : route(targets, Function.identity())) {
            visit(Access.STORE, () -> point, () -> Map.copyOf(held), remaining -> { }, true);
        }
        then(() -> {
            if (!held.isEmpty()) fail("允许的余物去向已满");
        });
    }
}
