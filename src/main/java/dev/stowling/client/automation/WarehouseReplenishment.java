package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.WorkstationInteractionResult.Residue;
import dev.stowling.automation.WorkstationType;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.TaskFlowExecutor;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.*;
import java.util.regex.Pattern;
import static dev.stowling.client.automation.RestockCargo.add;

/** Runs one confirmed operation at a time. A tick never restarts an in-flight request. */
final class WarehouseReplenishment implements TaskModuleExecutor.FoodPausable, TaskFlowExecutor.SiteCheck {
    private enum FoodPause { NONE, REQUESTED, PAUSED }
    private enum Phase { CHECK, INSPECT, CRAFT, WORK }
    private record Step(Phase phase, String message, Supplier<TaskModuleExecutor> start) {}
    private static final Pattern CHEST_COUNT = Pattern.compile("\\d+/[1-9]\\d* 箱");
    private final RestockCraftQuota quota;
    private final UUID runId;
    private final RestockWork game;
    private final Consumer<CraftRestockResult> save;
    private final boolean continuous;
    private final RestockStages stages;
    private List<RestockWork.Target> configuredTargets = List.of();
    private List<RestockWork.Target> craftTargets = List.of();
    private final RestockGroups groups = new RestockGroups();
    private Set<BlockPosition> verified = Set.of();
    private final Set<BlockPosition> failedChecks = new HashSet<>();
    private boolean deliveredThisRound, direct;
    private List<ContainerTarget> sources = List.of();
    // Eligible source positions include complete cache hits and successful physical inspections.
    private final Set<BlockPosition> inspected = new HashSet<>();
    private final Set<BlockPosition> cachedSources = new HashSet<>();
    private final Set<BlockPosition> correctedSources = new HashSet<>();
    private final Set<String> missingMaterials = new HashSet<>();
    private boolean replanAfterReturn;
    private final boolean refreshOnStart;
    private enum SourceCheck {
        START("盘点原料区"), SHORTAGE("缺料复查原料区");
        final String label;
        SourceCheck(String label) { this.label = label; }
    }
    private SourceCheck sourceCheck;
    private boolean shortage, rechecked;
    private record Recheck(Map<String,Integer> available, Set<BlockPosition> cached, String reason) {}
    private Recheck beforeRecheck;
    private ContainerTarget changedSource;
    private record Destination(UUID zone, String item) {}
    private final Set<Destination> unavailable = new HashSet<>();
    private final Deque<Step> steps = new ArrayDeque<>();
    private final Deque<RestockWork.Target> targets = new ArrayDeque<>();
    private final Set<CraftRestockResult.SkippedTarget> skipped = new LinkedHashSet<>();
    private final List<CraftRestockResult.TargetNote> notes = new ArrayList<>();
    private final Map<String,Integer> itemCounts = new LinkedHashMap<>();
    private final Map<String,Integer> restocked = new LinkedHashMap<>();
    private final RestockCargo.Routed surplus = new RestockCargo.Routed(), byproducts = new RestockCargo.Routed();
    private RestockWork.Target target;
    private RestockTargets.Gap gap;
    private ContainerTarget tailDestination;
    private long stageBoxRoom;
    private CraftingRecipeSnapshot book;
    private CraftingRecipeCheck recipeCheck;
    private Set<WorkstationType> stations;
    private RestockSources.Ledger stock;
    private CraftingPlanningContext craftable;
    private final Map<RestockSources.Box, RestockCargo.Box> staged = new HashMap<>();
    private RestockCargo cargo = new RestockCargo();
    private TaskModuleExecutor active;
    private Phase phase;
    private String message;
    private String roundProgress = "", stopReason = "";
    private int tripKinds;
    private TaskModuleResult terminal;
    private boolean turnDue, hauling, deliveredInBatch;
    private FoodPause foodPause = FoodPause.NONE;
    private boolean retryTarget, stopping, settling, unsafe, multiLevel;
    private RestockCargo.Box recovering;
    private boolean cleaningAfterFailure;
    private int reused, delivered, plannedItems;
    private List<ContainerTarget> supplies = List.of();
    private Function<ContainerTarget, Optional<ContainerStockSnapshot>> supplyReads;
    private final Set<ContainerTarget> drawnFrom = new HashSet<>();
    private Map<BlockPosition,RestockStock> targetReads = Map.of();
    private final Map<ContainerTarget,RestockCargo.LooseRoom> spareRooms = new LinkedHashMap<>();

    record Policy(int maxBoxes, int totalBoxes, boolean continuous, List<Integer> boxStages, boolean refreshOnStart) {
        Policy { boxStages = List.copyOf(boxStages); }
    }

    WarehouseReplenishment(UUID runId, Policy config, RestockWork game, Consumer<CraftRestockResult> save) {
        refreshOnStart = config.refreshOnStart();
        this.runId = runId;
        this.game = game;
        this.save = save;
        quota = new RestockCraftQuota(config.maxBoxes(), config.totalBoxes());
        continuous = config.continuous();
        stages = config.boxStages().isEmpty() ? null : new RestockStages(config.boxStages(), quota, continuous);
        next("筛选补货目标", () -> {
            configuredTargets = List.copyOf(game.targets());
            targets.addAll(configuredTargets);
            if (targets.isEmpty()) finish("没有可现场查看的补货目标箱", Map.of());
            else inspectSources(SourceCheck.START);
        });
    }

    private void action(Phase phase, String message, Supplier<TaskModuleExecutor> start) {
        steps.add(new Step(phase, "正在" + message, start));
    }
    private void action(String message, Supplier<TaskModuleExecutor> start) { action(Phase.WORK, message, start); }
    private void checkNext() {
        action(Phase.CHECK, "检查补货库存", () -> { nextTarget(); return null; });
    }
    private void next(String message, Runnable f) { action(message, () -> { f.run(); return null; }); }

    /** Insert the decisions from this receipt before the outstanding schedule. */
    private void expand(Runnable f) {
        var later = new ArrayDeque<>(steps);
        steps.clear();
        f.run();
        steps.addAll(later);
    }

    private void updateRoundProgress() {
        // The quota already combines fractional boxes across stack sizes. Show only whole boxes here.
        if (!continuous) roundProgress = " · " + quota.progress().replaceFirst(
                "本轮合成 (\\d+)(?:\\.\\d+)? / ", "本轮 $1/");
    }

    private String screening() {
        int pending = groups.remaining() + targets.size() + (stages == null ? 0 : stages.deferred());
        return (direct ? "检查现货" : "筛选可合成物品") + " · 剩余 " + pending + " 项";
    }

    private TaskModuleResult running(String message) {
        return TaskModuleResult.running(message + roundProgress);
    }

    private TaskModuleResult waitingForFood() {
        return TaskModuleResult.waiting("本批补货已收尾，等待继续" + roundProgress);
    }

    private TaskModuleResult pending(TaskModuleResult result) {
        String progress = message;
        if (phase == Phase.INSPECT) {
            var count = CHEST_COUNT.matcher(result.message());
            if (count.lookingAt()) progress += " · " + count.group();
        } else if (phase == Phase.CRAFT && result.message().startsWith("正在合成")) {
            progress = result.message();
        }
        return new TaskModuleResult(result.state(), progress + roundProgress);
    }

    public TaskModuleResult start() { return tick(); }
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (pausedForFood()) return waitingForFood();
        try {
            TaskModuleResult r;
            if (book != null && !unsafe) {
                try {
                    if (!recipeCheck.canContinue()) {
                        unsafe = true;
                        stopReason = "配方快照已失效";
                    }
                } catch (RuntimeException unavailable) {
                    unsafe = true;
                    stopReason = "无法核对当前配方快照：" + unavailable.getMessage();
                }
                if (unsafe) {
                    if (active == null) return finish(stopReason, Map.of());
                    active.requestStop();
                }
            }
            if (active != null) r = active.tick();
            else {
                if (stopping && !settling) beginSettlement();
                else if (foodPause == FoodPause.REQUESTED && !settling && !configuredTargets.isEmpty()) {
                    if (target == null || plannedItems == 0 && cargo.boxes.isEmpty() && !hauling) {
                        if (target != null) targets.addFirst(target);
                        return suspendOrFinish();
                    }
                    beginSettlement();
                }
                if (terminal != null) return terminal;
                var step = steps.removeFirst();
                if (step.phase() == Phase.CHECK) {
                    // Batch cheap read-only decisions. Never run a physical operation in this loop.
                    long start = System.nanoTime();
                    int count = 0;
                    do {
                        step.start().get();
                        if (terminal != null) return terminal;
                        if (++count >= 32 || System.nanoTime() - start >= 3_000_000
                                || foodPause != FoodPause.NONE || stopping || steps.isEmpty()
                                || steps.getFirst().phase() != Phase.CHECK) break;
                        step = steps.removeFirst();
                    } while (true);
                    return running("正在" + screening());
                }
                phase = step.phase();
                message = step.message();
                active = step.start().get();
                if (active == null) {
                    if (pausedForFood()) return waitingForFood();
                    return terminal != null ? terminal : running(message);
                }
                r = active.start();
            }
            if (ClassificationTransfers.pending(r)) return pending(r);
            active = null;
            if (!r.unconfirmed().isEmpty() || unsafe)
                return finish(stopReason.isEmpty() ? "待现场核对：" + r.message() : stopReason, r.unconfirmed());
            if (r.state() != TaskModuleState.SUCCEEDED) return failure(r.message());
            return terminal != null ? terminal : running(message);
        } catch (RuntimeException ex) {
            if (active != null) unsafe = true;
            active = null;
            return failure(Objects.toString(ex.getMessage(),ex.getClass().getSimpleName()));
        }
    }

    private TaskModuleResult failure(String why) {
        if (terminal != null) return terminal;
        if (unsafe) return finish("收尾需现场核对：" + why, Map.of());
        if (settling) {
            if (!cleaningAfterFailure) {
                cleaningAfterFailure = true;
                stopping = true;
                stopReason = stopReason.isEmpty() ? why : stopReason + "；" + why;
                steps.clear();
                for (var b : cargo.boxes) if (b.placed != null && b != recovering) recover(b);
                next("归还已确认余料和借盒", () -> {
                    // Rebuild from the current ledger, never replay a withdrawal, craft or delivery.
                    if (cargo.boxes.stream().noneMatch(b -> b.placed != null)) {
                        returnLooseMaterials();
                        retire(cargo.boxes.stream().filter(b -> b.held && b.packed == 0
                                && (b.contents.isEmpty() || b.origin != null)).toList());
                    }
                    next("记录未完成的交付和归还", () -> finish(stopReason, Map.of()));
                });
            } else stopReason += "；" + why;
            return running("正在核对并回收其余地面盒");
        }
        stopReason = why;
        stopping = true;
        beginSettlement();
        return terminal != null ? terminal : running("补货遇到问题，正在收尾");
    }

    public void requestStop() {
        foodPause = FoodPause.NONE;
        if (stopping || settling) { stopping = true; return; }
        stopping = true;
        if (active != null && (phase == Phase.CRAFT || phase == Phase.INSPECT)) active.requestStop();
    }
    public boolean safeToStop() { return terminal != null; }
    public boolean needsSiteCheck() { return unsafe; }
    public void cancel() { requestStop(); }

    @Override public void requestYield(boolean special) {
        // Screening and retiring staged boxes after a skip are not delivery boundaries.
        turnDue = true;
        if (special && (plannedItems == 0 || settling)) requestFoodPause();
    }

    public void requestFoodPause() {
        if (foodPause != FoodPause.NONE || terminal != null || stopping) return;
        foodPause = FoodPause.REQUESTED;
        if (!settling && active != null && phase == Phase.INSPECT)
            active.requestStop();
    }

    public boolean pausedForFood() { return foodPause == FoodPause.PAUSED; }

    private TaskModuleResult suspendOrFinish() {
        steps.clear();
        target = null;
        book = null;
        settling = false;
        if (!hasMoreTargets()) {
            nextTarget();
            return terminal;
        }
        foodPause = FoodPause.PAUSED;
        return waitingForFood();
    }

    public void resumeAfterFood() {
        if (!pausedForFood()) return;
        boolean yielded = turnDue;
        turnDue = false;
        foodPause = FoodPause.NONE;
        if (sourceCheck != null) {
            next("继续盘点原料区", this::inspectRemainingSources);
            return;
        }
        if (stages != null) {
            stages.drain(targets);
            if (direct) stages.resume();
            else stages.reset();
        }
        if (!direct) {
            targets.addAll(groups.pending());
            groups.reset(List.of());
        }
        if (quota.full() || !direct && targets.isEmpty()) {
            next("开始下一轮补货", this::nextTarget);
        } else {
            var pending = yielded ? List.copyOf(targets) : configuredTargets;
            if (!direct) craftTargets = pending;
            next("核对补货库存", () -> recheckDueSources(true, () -> checkReadyGoods(pending)));
        }
    }

    private void inspectSources(SourceCheck check) {
        roundProgress = "";
        book = null;
        stations = null;
        craftable = null;
        target = null;
        groups.reset(List.of());
        if (stages != null) stages.reset();
        craftTargets = configuredTargets;
        supplies = game.supplies();
        supplyReads = game.observationsFromNow();
        drawnFrom.clear();
        if (supplies.isEmpty()) throw new IllegalStateException("打包空盒来源没有可用容器，请检查所选位置");
        sources = game.sources(supplies);
        stock = null;
        direct = true;
        shortage = false;
        rechecked = check != SourceCheck.START;
        cachedSources.clear();
        sourceCheck = check;
        inspected.clear();
        inspectRemainingSources();
    }

    private void inspectRemainingSources() {
        var remaining = sources.stream().filter(t -> !inspected.contains(t.physicalPosition())).toList();
        action(Phase.INSPECT, sourceCheck.label, () -> smartInspect(remaining, true, Set.of(), reads -> {
            if (stopping) return;
            inspected.addAll(reads.keySet());
            if (foodPause == FoodPause.REQUESTED && inspected.size() < sources.size()) return;
            sourceCheck = null;
            missingMaterials.clear();
            stock = RestockSources.inventory(sources, t -> {
                var pos = t.physicalPosition();
                if (!inspected.contains(pos)) return Optional.empty();
                var read = reads.get(pos);
                return read != null ? Optional.of(read) : game.recorded(t);
            });
            if (beforeRecheck != null) {
                var previous = beforeRecheck;
                beforeRecheck = null;
                if (stock.available().entrySet().stream().noneMatch(e -> e.getValue() > previous.available().getOrDefault(e.getKey(), 0))) {
                    finish(stock.available().isEmpty() ? emptySourceReason() : previous.reason(), Map.of());
                    return;
                }
            }
            checkReadyGoods(configuredTargets);
        }));
    }

    private TaskModuleExecutor inspectTargets(Collection<RestockWork.Target> candidates,
            Consumer<Map<BlockPosition, RestockStock>> done) {
        // A specific item can run low before the whole chest is due for inspection.
        var due = new HashSet<BlockPosition>();
        for (var chest : dueDestinations(candidates)) due.add(chest.physicalPosition());
        return smartInspect(RestockGroups.chests(candidates), false, due, done);
    }

    // The warehouse plans one route for just the misses. Never substitute an old read on failure.
    private TaskModuleExecutor smartInspect(List<ContainerTarget> chests, boolean source,
            Set<BlockPosition> due, Consumer<Map<BlockPosition, RestockStock>> done) {
        boolean forceRead = source && sourceCheck == SourceCheck.START && refreshOnStart;
        var plan = WarehouseInspectionPlan.of(chests, chest -> {
            var pos = chest.physicalPosition();
            if (forceRead || due.contains(pos)) return Optional.<RestockStock>empty();
            return game.reusable(chest).filter(read -> !(source && sourceCheck == SourceCheck.SHORTAGE
                    && beforeRecheck.cached().contains(pos) && couldSupplyShortage(read)));
        });
        var reads = new LinkedHashMap<>(plan.reused());
        if (forceRead) {
            dev.stowling.v2.runtime.TaskTrace.event("DECISION", "cache.summary",
                    "每次开始前刷新，需实查 " + plan.pending().size() + " 个原料箱");
        } else game.reportCache(chests, plan.reused().keySet());
        if (source) cachedSources.addAll(reads.keySet());
        var pending = plan.pending();
        if (!reads.isEmpty()) dev.stowling.v2.runtime.TaskTrace.milestone("沿用 " + reads.size() + " 箱，现场核对 " + pending.size() + " 箱");
        if (pending.isEmpty()) {
            done.accept(reads);
            return null;
        }
        return game.inspect(pending, fresh -> {
            reads.putAll(fresh);
            done.accept(reads);
        });
    }

    private boolean couldSupplyShortage(RestockStock read) {
        return read.stacks().stream().anyMatch(s -> missingMaterials.contains(s.key())
                || s.inside().keySet().stream().anyMatch(missingMaterials::contains));
    }

    // Ask the crafting planner which materials limit production, including intermediate recipes.
    private void insufficient(RestockWork.Target t, int needed, Runnable after) {
        shortage = true;
        if (rechecked || book == null || cachedSources.isEmpty()) {
            after.run();
            return;
        }
        calculate(new CraftingPlanner.Session(), t.item(), () -> {
            var plan = game.crafting().plan(book, new CraftingPlanRequest(t.item(), needed, stock.available(), stations));
            plan.obstacles().forEach(o -> missingMaterials.add(o.itemKey()));
            after.run();
        });
    }

    private void checkReadyGoods(List<RestockWork.Target> candidates) {
        direct = true;
        book = null;
        stations = null;
        queuePhase(candidates);
        checkDestinations();
    }

    private List<ContainerTarget> dueDestinations(Collection<RestockWork.Target> candidates) {
        var checks = new ArrayList<ContainerTarget>();
        for (var t : candidates) {
            for (var chest : RestockGroups.chests(List.of(t))) {
                if (game.needsCheck(chest, t.item())) checks.add(chest);
            }
        }
        return ContainerTarget.distinct(checks);
    }

    private void checkDestinations() {
        failedChecks.clear();
        var bins = dueDestinations(targets);
        if (!bins.isEmpty()) {
            action(Phase.INSPECT, "核对可能缺货的储存箱", () -> game.inspect(bins, reads -> {
                for (var chest : bins) {
                    if (!reads.containsKey(chest.physicalPosition())) failedChecks.add(chest.physicalPosition());
                }
                next("检查现货", () -> { updateRoundProgress(); nextTarget(); });
            }));
        } else next("检查现货", () -> { updateRoundProgress(); nextTarget(); });
    }

    private boolean needsRecheck() {
        return !stopping && !quota.full() && shortage && !rechecked;
    }

    private void finishOrRecheck(String reason) {
        if (needsRecheck()) {
            if (stock == null) refreshStock();
            beforeRecheck = new Recheck(Map.copyOf(stock.available()), Set.copyOf(cachedSources), reason);
            inspectSources(SourceCheck.SHORTAGE);
        } else finish(reason, Map.of());
    }

    private String emptySourceReason() {
        return stock.unknown().isEmpty() ? "全部原料来源已确认无可用材料"
                : "已知原料来源无可用材料，部分来源无法打开核实";
    }

    private void outOfMaterials() {
        shortage = true;
        String reason = emptySourceReason();
        clearStaged(() -> finishOrRecheck(reason));
    }

    private void queuePhase(List<RestockWork.Target> candidates) {
        targets.clear();
        for (var t : candidates) {
            if (unavailable.contains(new Destination(t.zone(), t.item()))) continue;
            if (!direct || stock.available().getOrDefault(t.item(), 0) > 0) targets.add(t);
        }
        if (stages != null) stages.begin(targets);
    }

    // Use the warehouse's settled slot records. Never revive a source that failed this round's stocktake.
    private void refreshStock() {
        var ledger = RestockSources.inventory(sources, t -> inspected.contains(t.physicalPosition())
                ? game.recorded(t) : Optional.empty());
        staged.clear();
        var boxes = new ArrayList<>(ledger.boxes());
        var available = new HashMap<>(ledger.available());
        for (var b : cargo.boxes) {
            if (b.placed == null || !b.loan || b.contents.isEmpty()) continue;
            var entry = new RestockSources.Box(b.origin, -1 - staged.size(), b.key, b.contents);
            staged.put(entry, b);
            boxes.add(entry);
            b.contents.forEach((k,n) -> {
                if (WarehouseModule.ItemUse.MATERIAL.stockId(k) != null) available.merge(k,n,Math::addExact);
            });
        }
        stock = new RestockSources.Ledger(boxes, ledger.loose(), available, ledger.unknown());
        craftable = null;
    }

    private boolean hasMoreTargets() {
        if (!quota.full() && (groups.remaining() > 0 || !targets.isEmpty() || direct
                || stages != null && stages.deferred() > 0)) return true;
        return needsRecheck() || continuous && deliveredThisRound && !stopping;
    }

    private void nextTarget() {
        if (book != null) {
            if (book != recipeCheck.verifiedSnapshot()) {
                book = recipeCheck.verifiedSnapshot();
                craftable = null;
            }
            recipeCheck = game.crafting().watch(book, List.of());
        }
        if (stages != null) stages.release(targets);
        if (!stopping && !quota.full() && targets.isEmpty() && !direct && groups.remaining() > 0) {
            clearStaged(this::beginGroup);
            return;
        }
        if (stopping || quota.full() || targets.isEmpty() && !direct) {
            if (!cargo.boxes.isEmpty()) { clearStaged(this::nextTarget); return; }
            if (continuous && deliveredThisRound && !stopping) {
                quota.reset();
                groups.reset(List.of());
                if (stages != null) stages.reset();
                deliveredThisRound = false;
                shortage = false;
                unavailable.clear();
                correctedSources.clear();
                missingMaterials.clear();
                craftTargets = configuredTargets;
                recheckDueSources(true, () -> checkReadyGoods(configuredTargets));
                return;
            }
            finishOrRecheck(quota.full() ? "已达每轮合成总上限" : stopping ? "已停止补货" : "已检查全部补货目标");
            return;
        }
        if (!cargo.boxes.isEmpty() && targets.peekFirst() != target) {
            clearStaged(this::nextTarget);
            return;
        }
        if (stock == null) refreshStock();
        if (stock.available().isEmpty()) {
            outOfMaterials();
            return;
        }
        if (direct && targets.isEmpty()) {
            recheckDueSources(false, () -> {
                direct = false;
                if (stages != null) stages.reset();
                queuePhase(craftTargets);
                groups.reset(targets);
                targets.clear();
                next(screening(), this::beginGroup);
            });
            return;
        }
        target = targets.removeFirst();
        cargo.loans.clear();
        delivered = 0;
        plannedItems = 0;
        retryTarget = false;
        gap = null;
        tailDestination = null;
        spareRooms.clear();
        if (unavailable.contains(new Destination(target.zone(), target.item()))
                || !direct && quota.available(target) == 0
                || direct && stock.available().getOrDefault(target.item(), 0) == 0) {
            clearStaged(this::advanceTarget);
            return;
        }
        if (!direct && stages != null) {
            // Earlier batches may have consumed a shared ingredient since the initial shortlist.
            if (craftable == null) craftable = game.crafting().prepare(book, stock.available(), stations);
            checkMaterials(craftable.query(target.item(), 1), 1, () -> {
                String inventory = "确认" + game.displayName(target.item()) + "的库存";
                action(Phase.INSPECT, inventory, () -> inspectTargets(List.of(target), reads -> {
                    verified = Set.copyOf(reads.keySet());
                    next(inventory, this::selectChest);
                }));
            });
        } else selectChest();
    }

    private void recheckDueSources(boolean resuming, Runnable after) {
        var due = sources.stream().filter(t -> inspected.contains(t.physicalPosition())
                ? game.needsCheck(t, "") : resuming).toList();
        if (due.isEmpty()) {
            if (resuming) refreshStock();
            after.run();
            return;
        }
        action(Phase.INSPECT, "核对到期原料箱", () -> {
            for (var chest : due) {
                inspected.remove(chest.physicalPosition());
                cachedSources.remove(chest.physicalPosition());
            }
            return game.inspect(due, reads -> {
                inspected.addAll(reads.keySet());
                refreshStock();
                after.run();
            });
        });
    }

    private void beginGroup() {
        if (groups.remaining() == 0) { checkNext(); return; }
        if (stock == null) refreshStock();
        if (stock.available().isEmpty()) {
            outOfMaterials();
            return;
        }
        if (stations == null) stations = game.stations();
        if (stations.isEmpty()) {
            for (var t : groups.pending()) if (stock.available().containsKey(t.item()))
                note(t, "现货不足一整盒，没有可用工位");
            finish("没有可用工作台或切石机", Map.of());
            return;
        }
        if (book == null) {
            book = game.crafting().snapshot();
            recipeCheck = game.crafting().watch(book, List.of());
        }
        if (craftable == null) craftable = game.crafting().prepare(book, stock.available(), stations);
        groups.begin(stock.available());
        classifyNext();
    }

    private void classifyNext() {
        action(Phase.CHECK, "筛选可合成物品", () -> {
            if (groups.complete()) {
                if (groups.remaining() == 0) { checkNext(); return null; }
                queuePhase(groups.take());
                var chests = RestockGroups.chests(targets);
                if (chests.isEmpty()) { checkNext(); return null; }
                String names = displayItems(targets.stream().map(RestockWork.Target::item).distinct().limit(3).toList());
                action(Phase.INSPECT, "确认" + names + "的库存", () -> inspectTargets(targets, reads -> {
                    verified = Set.copyOf(reads.keySet());
                    checkNext();
                }));
            } else if (groups.reuse()) {
                classifyNext();
            } else {
                var t = groups.candidate();
                if (book.find(t.item()).candidates().stream().noneMatch(r -> stations.contains(r.layout().workstation()))) {
                    rejectCandidate(t, "没有可用工位配方");
                } else classify(t, craftable.query(t.item(), 1));
            }
            return null;
        });
    }

    private void rejectCandidate(RestockWork.Target t, String reason) {
        note(t, reason);
        groups.removeCandidate();
        classifyNext();
    }

    private void classify(RestockWork.Target t, CraftingPlanner.Query query) {
        switch (query.advance(1024)) {
            case COMPUTING -> next(screening(), () -> classify(t, query));
            case INSUFFICIENT -> {
                insufficient(t, 1, () -> rejectCandidate(t, "原料不足，无法制作所需数量"));
            }
            case ENOUGH -> {
                if (stages != null) {
                    stages.queueCraft(t, readTargets(t, true));
                    groups.removeCandidate();
                } else {
                    calculate(new CraftingPlanner.Session(), t.item(), () -> {
                        groups.include(game.crafting().plan(book,
                                new CraftingPlanRequest(t.item(), 1, stock.available(), stations)));
                        classifyNext();
                    });
                    return;
                }
                classifyNext();
            }
        }
    }

    private void checkMaterials(CraftingPlanner.Query query, int needed, Runnable enough) {
        switch (query.advance(1024)) {
            case COMPUTING -> next("核对" + game.displayName(target.item()) + "的原料", () -> checkMaterials(query, needed, enough));
            case INSUFFICIENT -> {
                insufficient(target, needed, () -> skip("原料不足，无法制作所需数量"
                        + (stock.unknown().isEmpty() ? "" : "（部分来源库存未知）")));
            }
            case ENOUGH -> enough.run();
        }
    }

    private void selectChest() {
        var candidates = target.candidates();
        if (direct && stages == null && candidates.size() > 1) {
            targets.addFirst(new RestockWork.Target(target.zone(), target.item(), target.limit(),
                    candidates.subList(1, candidates.size())));
            target = new RestockWork.Target(target.zone(), target.item(), target.limit(), List.of(candidates.getFirst()));
        }
        var recorded = readTargets(target, direct);
        targetReads = recorded;
        if (stages != null) {
            var choice = direct ? stages.choose(target, recorded) : stages.chooseCraft(target, recorded);
            if (!(direct ? stages.ready(target, choice, targets) : stages.readyToCraft(target, choice))) {
                if (!choice.reason().isEmpty()) note(choice.reason());
                // Reordering an unchecked stage is not a completed turn.
                clearStaged(choice.gap() == null ? this::advanceTarget : () -> {
                    target = null;
                    checkNext();
                });
                return;
            }
            gap = choice.gap();
            stageBoxRoom = choice.boxRoom();
            log("库存合计 " + choice.total() + " 件，"
                    + (choice.stage() == 0 ? "优先补不足 27 组的物品" : "第 " + choice.stage() + " 盒阶段")
                    + "，可补 " + gap.capacity() + " 件");
        } else {
            gap = RestockTargets.assess(target.item(), target.limit(), target.candidates(), direct ? Integer.MAX_VALUE : quota.available(target), recorded);
            if (!direct && gap.wantedItems() > 0) {
                var first = gap.rooms().stream().filter(r -> r.capacity(target.limit()) > 0).findFirst().orElseThrow();
                gap = new RestockTargets.Gap(target.item(), target.limit(), gap.capacity(), gap.wantedItems(),
                        "", List.of(first), gap.unknown());
            }
        }
        if (gap.wantedItems() == 0) { skip("按库存跳过：" + gap.reason()); return; }
        var room = gap.rooms().getFirst();
        if (stages == null) {
            var read = recorded.get(room.target().physicalPosition());
            log("库存记录 " + room.target().position() + " 共 " + read.slots() + " 格，已占 " + read.occupiedSlots()
                    + " 格，可放盒 " + room.fullBoxes() + " 格，可补散货 " + room.loose() + " 件，已有半盒可补 "
                    + room.topUps().stream().mapToLong(RestockTargets.TopUp::capacity).sum() + " 件");
        }
        boolean wholeOnly = room.unpackedSpace() == 0 && room.partialDestination() == null;
        if (wholeOnly && gap.wantedItems() < size()) { skip("本轮剩余额度不足整盒"); return; }
        int ready = stock.available().getOrDefault(target.item(), 0);
        int missing = (wholeOnly ? size() : 1) - ready;
        if (missing <= 0) {
            next(readyGoods(target.item()), this::plan);
        } else if (direct) {
            // A whole-box destination must wait until the crafting pass can complete the box.
            clearStaged(this::advanceTarget);
        } else {
            if (craftable == null) craftable = game.crafting().prepare(book, stock.available(), stations);
            checkMaterials(craftable.query(target.item(), missing), missing, () -> next("安排合成" + game.displayName(target.item()), this::plan));
        }
    }

    private Map<BlockPosition,RestockStock> readTargets(RestockWork.Target t, boolean cached) {
        var recorded = new HashMap<BlockPosition,RestockStock>();
        for (var chest : RestockGroups.chests(List.of(t))) {
            // A failed visit must never resurrect a stale cached slot list.
            if (cached && (failedChecks.contains(chest.physicalPosition())
                    || !direct && game.needsCheck(chest, t.item()))) continue;
            if (cached || verified.contains(chest.physicalPosition()))
                recorded.computeIfAbsent(chest.physicalPosition(), p -> game.recorded(chest).orElse(null));
        }
        return recorded;
    }

    private void note(RestockWork.Target t, String reason) {
        skipped.add(new CraftRestockResult.SkippedTarget(t.zone(), t.item(), reason));
    }
    private void log(String message) {
        notes.add(new CraftRestockResult.TargetNote(target.zone(), target.item(), message));
    }
    private void note(String reason) { note(target, reason); }
    private void advanceTarget() {
        target = null;
        checkNext();
    }
    private void skip(String reason) { note(reason); clearStaged(this::advanceTarget); }

    private void clearStaged(Runnable done) {
        if (cargo.boxes.isEmpty()) { done.run(); return; }
        settling = true;
        retire(List.copyOf(cargo.boxes));
        next("确认工作区已清空", () -> {
            cargo = new RestockCargo();
            staged.clear();
            stock = null;
            settling = false;
            done.run();
        });
    }

    private String displayItems(Collection<String> items) {
        String names = String.join("、", items.stream().limit(2).map(game::displayName).toList());
        return items.size() > 2 ? names + "等物品" : names;
    }

    private String readyGoods(String item) {
        String name = game.displayName(item);
        return tripKinds > 1 ? "集中补充现货 · " + name + "（本趟 " + tripKinds + " 种）" : "补充现货 · " + name;
    }

    private String delivery(String item, int count, String unit) {
        String message = "送回" + game.displayName(item) + " · " + count + " " + unit;
        return tripKinds > 1 ? message + "（本趟 " + tripKinds + " 种）" : message;
    }

    private String withdrawal(String item, int count) {
        return direct || item.equals(target.item()) ? readyGoods(item) : "取出" + game.displayName(item) + " × " + count;
    }

    private boolean planHaul() {
        var space = game.haulSpace();
        if (space == null) return false;
        var manifest = new WarehouseHaul<RestockWork.Target>(stock, space.mainFree(), space.hotbarFree());
        int first = manifest.add(target, gap.rooms().getFirst(), gap.wantedItems(),
                stages == null ? gap.wantedItems() : stageBoxRoom);
        if (first == 0) return false;
        int checked = 0;
        var companions = stages != null && targets.isEmpty() ? stages.companions(target) : targets;
        for (var t : companions) {
            if (++checked > 36) break;
            if (unavailable.contains(new Destination(t.zone(), t.item()))
                    || !stock.available().containsKey(t.item())) continue;
            var candidates = stages == null ? t.candidates().subList(0, 1) : t.candidates();
            var reads = readTargets(new RestockWork.Target(t.zone(), t.item(), t.limit(), candidates), true);
            if (stages != null) {
                var choice = stages.choose(t, reads);
                if (choice.gap() == null || choice.stage() != stages.stage(target)) continue;
                if (manifest.add(t, choice.gap().rooms().getFirst(), choice.gap().wantedItems(),
                        choice.boxRoom()) > 0) stages.include(t, choice.stage());
            } else {
                var room = RestockTargets.assess(t.item(), t.limit(), candidates, Integer.MAX_VALUE, reads);
                if (room.wantedItems() > 0)
                    manifest.add(t, room.rooms().getFirst(), room.wantedItems(), room.wantedItems());
            }
        }
        var trip = manifest.plan();
        if (trip.drops().size() == 1 && trip.unpack().isEmpty() && trip.carry().size() <= 1
                && trip.carry().stream().allMatch(l -> l.sealed() != null)) return false;
        hauling = true;
        tripKinds = trip.kinds();
        log("集中搬运 " + tripKinds + " 种现货，原料区拆 " + trip.unpack().size()
                + " 盒，携带 " + trip.carry().size() + " 盒");
        scheduleHaul(trip);
        return true;
    }

    private List<RestockWork.Target> affected(WarehouseHaul.Load<RestockWork.Target> load) {
        return load.sealed() != null ? List.of(load.sealed().target())
                : load.draws().stream().map(d -> d.drop().target()).toList();
    }

    private void fetchGroup(List<WarehouseHaul.Load<RestockWork.Target>> group,
            Map<WarehouseHaul.Load<RestockWork.Target>,RestockCargo.Box> borrowed) {
        var counts = new LinkedHashMap<String,Integer>();
        for (var load : group) {
            var box = load.box();
            borrowed.put(load, new RestockCargo.Box(box.source(), box.key(), box.contents(), true));
            counts.merge(box.key(), 1, Integer::sum);
        }
        var first = group.getFirst();
        if (group.size() == 1) {
            borrow(borrowed.get(first), affected(first));
            return;
        }
        var source = first.box().source();
        action(readyGoods(affected(first).getFirst().item()), () -> {
            if (game.freeBoxSlots() < group.size())
                return WarehouseVisit.declined("背包空位变化，无法取齐本批盒子");
            var missing = new LinkedHashSet<RestockWork.Target>();
            var transfer = game.borrowBoxes(source, counts, receipt -> {
                var left = new HashMap<>(receipt);
                for (var load : group) {
                    var box = borrowed.get(load);
                    if (left.getOrDefault(box.key, 0) == 0) {
                        missing.addAll(affected(load));
                        continue;
                    }
                    left.merge(box.key, -1, Integer::sum);
                    box.held = true;
                    cargo.boxes.add(box);
                }
            });
            return MinecraftRestockWork.settled(transfer, result -> {
                if (result.state() == TaskModuleState.SUCCEEDED && result.unconfirmed().isEmpty()
                        && !missing.isEmpty()) return missingLoans(source, true, missing);
                return result;
            });
        });
    }

    private void openForHaul(RestockCargo.Box b, ContainerTarget near, boolean storage, String item) {
        Consumer<ShulkerOperationsPort.PlacedBox> done = placed -> { b.placed = placed; b.held = false; };
        Runnable fallback = () -> expand(() -> {
            log((storage ? "储存区" : "原料区") + "没有可用盒位或可达站位，返回工作区拆盒");
            place(b);
        });
        String message = hauling ? readyGoods(item) : "拆开供货盒 · " + game.displayName(item);
        action(message, () -> game.unpackNear(b.key, near, done, () -> {
            if (!storage || near.storagePolicy().packingArea() != null) fallback.run();
            else expand(() -> action("复查储存箱周围空地", () ->
                    game.placeNearChest(b.key, near, done, fallback)));
        }));
    }

    private void scheduleHaul(WarehouseHaul.Trip<RestockWork.Target> trip) {
        var borrowed = new LinkedHashMap<WarehouseHaul.Load<RestockWork.Target>,RestockCargo.Box>();
        int slots = trip.unpack().stream().mapToInt(WarehouseHaul.Load::slots).sum();
        int spare = game.freeBoxSlots() - slots;
        var unpacked = new ArrayList<RestockCargo.Box>();
        for (var load : game.route(trip.unpack(), l -> l.box().source())) {
            if (!borrowed.containsKey(load)) {
                var group = trip.sourceBatch(load, spare);
                fetchGroup(group, borrowed);
            }
            var b = borrowed.get(load);
            openForHaul(b, b.origin, false, load.draws().getFirst().drop().target().item());
            for (var draw : load.draws()) takeForHaul(b, draw.drop(), draw.count());
            unpacked.add(b);
            recover(b);
            slots -= load.slots();
            int reserve = slots + 1;
            next("核对拆盒空间", () -> {
                if (game.freeBoxSlots() < reserve) expand(() -> {
                    returnEmpties(unpacked);
                    for (var box : unpacked) if (box.held && !box.contents.isEmpty()) returnBox(box);
                });
            });
        }
        retire(unpacked);
        next("安排整盒取货路线", () -> expand(() -> {
            var pending = trip.carry().stream().filter(l -> !borrowed.containsKey(l)).toList();
            for (var load : game.route(pending, l -> l.box().source())) {
                if (!borrowed.containsKey(load)) fetchGroup(trip.carriedFrom(load.box().source()), borrowed);
            }
        }));
        routeWithdrawals(trip.loose(), WarehouseHaul.Loose::source, l -> {
            var origin = new RestockCargo.Origin(l.source(), l.drop().target().item());
            withdraw(l.drop().target(), l.source(), origin.key(), l.count(), n -> add(cargo.raw, origin, n));
        });
        next("安排配送路线", () -> expand(() -> deliverHaul(trip, borrowed)));
    }

    private void deliverHaul(WarehouseHaul.Trip<RestockWork.Target> trip,
            Map<WarehouseHaul.Load<RestockWork.Target>,RestockCargo.Box> borrowed) {
        for (var drop : game.route(trip.direct(), WarehouseHaul.Drop::chest)) {
            var sealed = borrowed.entrySet().stream().filter(e -> e.getKey().sealed() == drop)
                    .map(Map.Entry::getValue).toList();
            if (!sealed.isEmpty()) {
                action(delivery(drop.target().item(), sealed.size(), "盒"), () ->
                        depositHeld(drop.chest(), sealed, moved ->
                                confirmDrop(drop, drop.count(), moved * 27 * drop.target().limit())));
            } else {
                deliverLoose(drop, trip.directCount(drop));
            }
        }
        next("核对储存区拆盒路线", () -> expand(() -> unpackHaul(trip, borrowed)));
    }

    private TaskModuleExecutor depositHeld(ContainerTarget chest, List<RestockCargo.Box> boxes, IntConsumer done) {
        var counts = new LinkedHashMap<String,Integer>();
        boxes.forEach(b -> counts.merge(b.key, 1, Integer::sum));
        return game.depositBoxes(chest, counts, receipt -> {
            var left = new HashMap<>(receipt);
            int moved = 0;
            for (var box : boxes) if (left.getOrDefault(box.key, 0) > 0) {
                box.held = false;
                left.merge(box.key, -1, Integer::sum);
                moved++;
            }
            done.accept(moved);
        });
    }

    private void unpackHaul(WarehouseHaul.Trip<RestockWork.Target> trip,
            Map<WarehouseHaul.Load<RestockWork.Target>,RestockCargo.Box> borrowed) {
        for (var load : game.route(trip.donors(), l -> l.draws().getFirst().drop().chest())) {
            next("核对供货盒去向", () -> expand(() -> {
                var draws = load.draws().stream().filter(d -> {
                    var t = d.drop().target();
                    return !unavailable.contains(new Destination(t.zone(), t.item()));
                }).toList();
                if (draws.isEmpty()) return;
                var b = borrowed.get(load);
                var first = draws.getFirst().drop();
                openForHaul(b, first.chest(), true, first.target().item());
                for (var draw : draws) unpackAtStorage(b, draw.drop(), draw.count());
                recover(b, "回收储存区供货盒");
            }));
        }
        next("集中归还余料盒", this::beginSettlement);
    }

    private void takeForHaul(RestockCargo.Box b, WarehouseHaul.Drop<RestockWork.Target> drop, int count) {
        String item = drop.target().item();
        action(readyGoods(item), () -> exact(count, cb -> game.take(b.placed.target(), item, count, cb), n -> {
            add(b.contents, item, -n);
            add(cargo.raw, new RestockCargo.Origin(b.origin, item), n);
        }));
    }

    private void unpackAtStorage(RestockCargo.Box b, WarehouseHaul.Drop<RestockWork.Target> drop, int left) {
        next("核对储存区拆盒空间", () -> expand(() -> {
            var t = drop.target();
            if (unavailable.contains(new Destination(t.zone(), t.item()))) return;
            int n = Math.min(left, game.pickupRoom(t.item(), t.limit(), 1));
            if (n <= 0) throw new IllegalStateException("无法同时存放散货和回收盒");
            takeForHaul(b, drop, n);
            deliverLoose(drop, n);
            if (n < left) unpackAtStorage(b, drop, left - n);
        }));
    }

    private void deliverLoose(WarehouseHaul.Drop<RestockWork.Target> drop, int count) {
        String item = drop.target().item();
        action(delivery(item, count, "件"), () -> game.deposit(List.of(drop.chest()), item, count, moved -> {
            int left = moved;
            for (var origin : List.copyOf(cargo.raw.keySet())) if (origin.key().equals(item)) {
                int n = Math.min(left, cargo.raw.get(origin));
                add(cargo.raw, origin, -n);
                left -= n;
            }
            confirmDrop(drop, count, moved);
        }));
    }

    private void confirmDrop(WarehouseHaul.Drop<RestockWork.Target> drop, int wanted, int moved) {
        var t = drop.target();
        received(t, moved);
        if (moved < wanted) {
            unavailable.add(new Destination(t.zone(), t.item()));
            note(t, "目标箱空间变化，实际存入 " + moved + " 件");
        }
    }

    private void calculate(CraftingPlanner.Session session, String item, Runnable calculation) {
        if (!session.advance(calculation)) {
            next("计算" + game.displayName(item) + "的合成方案", () -> calculate(session, item, calculation));
        }
    }

    private void plan() {
        if (direct && cargo.boxes.isEmpty() && planHaul()) return;
        int wanted = size();
        var room = gap.rooms().getFirst();
        if (room.loose() > 0) wanted = Math.min(wanted, room.loose());
        else if (!room.topUps().isEmpty()) wanted = room.topUps().getFirst().capacity();
        // A matching sealed full box can move intact even without an empty packing shell.
        if (room.unpackedSpace() == 0 && room.fullBoxes() > 0 && gap.wantedItems() >= size()) {
            for (var box : stock.boxes()) {
                if (box.ordinal() < 0 || !box.contents().equals(Map.of(target.item(), size()))) continue;
                var ready = new RestockCargo.Box(box.source(), box.key(), box.contents(), true);
                plannedItems = size();
                retryTarget = gap.wantedItems() > size();
                log("从原料区直接交付一整盒成品");
                borrow(ready);
                next(readyGoods(target.item()), () -> { ready.packed = size(); beginSettlement(); });
                return;
            }
        }
        boolean craftingBatch = !direct && (stock.available().getOrDefault(target.item(), 0) == 0
                || stages != null && room.unpackedSpace() == 0 && stock.available().getOrDefault(target.item(), 0) < size());
        if (stages != null && craftingBatch) {
            var space = game.haulSpace();
            int carryBoxes = space == null ? 1 : Math.max(1,
                    space.hotbarFree() + space.mainFree() - Math.min(4, space.mainFree()) - 1);
            int allowance = quota.available(target);
            var all = RestockTargets.assess(target.item(), target.limit(), target.candidates(), allowance, targetReads);
            // Storage capacity limits the delivery, never the requested production batch.
            var batch = RestockTargets.unpackedBatch(gap, all.rooms(), carryBoxes, allowance, stageBoxRoom);
            wanted = Math.min(allowance, carryBoxes * size());
            gap = new RestockTargets.Gap(target.item(), target.limit(), batch.capacity(), wanted, "",
                    batch.rooms(), batch.unknown(), batch.tailDestination());
            tailDestination = batch.tailDestination();
        } else if (craftingBatch && room.unpackedSpace() > 0) {
            int allowance = quota.available(target);
            var all = RestockTargets.assess(target.item(), target.limit(), target.candidates(), allowance, targetReads);
            var batch = RestockTargets.unpackedBatch(gap, all.rooms(), 1, allowance, allowance);
            wanted = batch.wantedItems();
            tailDestination = batch.tailDestination();
            retryTarget = gap.wantedItems() > wanted || gap.capacity() > batch.capacity();
            gap = batch;
        }
        if (!direct) wanted = Math.min(wanted, quota.available(target));
        int requested = wanted;
        calculate(new CraftingPlanner.Session(), target.item(), () -> planBatch(requested));
    }

    private void planBatch(int wanted) {
        RestockPacking.Plan plan;
        try { plan = game.plan(gap.withItemLimit(wanted), stock, book); }
        catch (IllegalStateException e) {
            if (wanted <= size()) { skip(e.getMessage()); return; }
            try { plan = game.plan(gap.withItemLimit(size()), stock, book); }
            catch (IllegalStateException single) { skip(single.getMessage()); return; }
        }
        if (plan.productBoxes() == 0) {
            String reason = plan.reason() + (stock.unknown().isEmpty() ? "" : "（部分来源库存未知）");
            if (direct) skip(reason);
            else insufficient(target, 1, () -> skip(reason));
            return;
        }
        boolean retry = gap.wantedItems() > plan.items() && (plan.items() >= Math.min(gap.wantedItems(), wanted)
                || stock.available().getOrDefault(target.item(), 0) > 0);
        if (!direct) {
            // A recipe can produce several items per click. Shrink before taking materials.
            int limit = quota.available(target);
            for (long output = plannedOutput(plan); output > limit; output = plannedOutput(plan)) {
                long smaller = plan.items() - (output - limit);
                if (smaller <= 0) { skip("本轮额度不足一次合成"); return; }
                plan = game.plan(gap.withItemLimit((int) smaller), stock, book);
                if (plan.productBoxes() == 0 || plan.items() > smaller) { skip("剩余额度不足"); return; }
            }
        }
        retryTarget |= retry;
        preparePacking(plan);
    }

    private long plannedOutput(RestockPacking.Plan plan) {
        return plan.cycles().stream().flatMap(c -> c.batch().craft().steps().stream())
                .filter(step -> target.item().equals(step.resultPerCraft().itemKey()))
                .mapToLong(CraftingPlan.Step::produced).sum();
    }

    private void preparePacking(RestockPacking.Plan plan) {
        int empties = (int)cargo.boxes.stream().filter(b -> b.placed != null && b.contents.isEmpty()).count();
        int missing = Math.max(0, plan.extraBoxes() - empties);
        if (missing == 0) { schedule(plan); return; }
        action(Phase.INSPECT, "确认打包空盒的库存", () -> smartInspect(supplies, false, Set.of(), reads -> {
            if (foodPause == FoodPause.REQUESTED || stopping) return;
            var stocked = supplies.stream().filter(source -> {
                var read = reads.get(source.physicalPosition());
                return read != null && read.stacks().stream().anyMatch(s -> ItemIdentity.isEmptyBox(s.key()));
            }).toList();
            int available = stocked.stream().flatMap(t -> reads.get(t.physicalPosition()).stacks().stream())
                    .filter(s -> ItemIdentity.isEmptyBox(s.key())).mapToInt(RestockStock.Stack::count).sum();
            calculate(new CraftingPlanner.Session(), target.item(), () -> {
                var chosen = plan;
                // If a full trip needs more empty shells than are available, try smaller loads.
                for (int n = plan.productBoxes() - 1; n > 0 && chosen.extraBoxes() > available + empties; n--) {
                    var smaller = game.plan(gap.withItemLimit(n * size()), stock, book);
                    if (smaller.items() > 0 && (direct || plannedOutput(smaller) <= quota.available(target))) chosen = smaller;
                }
                int needed = Math.max(0, chosen.extraBoxes() - empties);
                if (needed > available) {
                    if (tailDestination != null && chosen.cycles().size() == 1) {
                        var loose = game.plan(gap.withItemLimit(chosen.items()).withoutTail(), stock, book);
                        tailDestination = null;
                        if (loose.carryLoose()) { schedule(loose); return; }
                    }
                    // A workstation cycle can be tiny when intermediate materials fill the backpack.
                    // Never turn this cycle into a separate trip just because packing is unavailable.
                    skip("缺周转空盒，还需 " + (needed - available) + " 只，未取料");
                    return;
                }
                var batch = chosen;
                if (batch != plan) retryTarget = true;
                if (needed == 0) { schedule(batch); return; }
                plannedItems = batch.items();
                action("领取打包空盒", () -> {
                    var pickupReads = game.observationsFromNow();
                    return exact(needed, counted ->
                        game.supply(stocked.reversed(), needed, keys -> {
                            drawnFrom.clear();
                            for (var source : stocked) {
                                var before = reads.get(source.physicalPosition());
                                pickupReads.apply(source).filter(s -> s.occupiedSlots() < before.occupiedSlots())
                                        .ifPresent(s -> drawnFrom.add(source));
                            }
                            keys.forEach((key,n) -> {
                                for (int i = 0; i < n; i++) {
                                    var box = new RestockCargo.Box(null,key,Map.of(),false);
                                    box.held = true;
                                    cargo.boxes.add(box);
                                }
                            });
                            counted.accept(keys.values().stream().mapToInt(Integer::intValue).sum());
                        }), ignored -> {});
                });
                next("安排本批搬运", () -> schedule(batch));
            });
        }));
    }

    private void schedule(RestockPacking.Plan plan) {
        if (book != null) recipeCheck = game.crafting().watch(book, plan.cycles().stream()
                .flatMap(c -> c.batch().craft().steps().stream()).toList());
        var primary = RestockTargets.deliver(gap, plan.items(), Map.of(), Map.of());
        plannedItems = Math.toIntExact(plan.items() - primary.remainder().getOrDefault(target.item(), 0L));
        if (plan.carryLoose() || plan.items() <= plannedItems) tailDestination = null;
        int ready = plan.cycles().stream().filter(c -> c.batch().craft().steps().isEmpty()).mapToInt(c -> c.batch().pack()).sum();
        log("原料区现货 " + ready + " 件，计划制作 " + (plan.items() - ready) + " 件，计划入箱 " + plannedItems + " 件");
        var reserved = new HashMap<ContainerTarget,Integer>();
        primary.allocations().forEach(a -> reserved.merge(a.target(), a.loose(), Integer::sum));
        for (var room : gap.rooms()) if (room.loose()>0) {
            spareRooms.put(room.target(),new RestockCargo.LooseRoom(targetReads.get(room.target().physicalPosition()),
                    target.item(),target.limit(),room.loose(),reserved.getOrDefault(room.target(),0)));
        }
        // Stage the box cargo from each trip at the workstation. Loose cargo stays in its source
        // until its cycle needs it, so multiple trips never accumulate loose stacks in the backpack.
        var packing = cargo.boxes.stream().filter(b -> b.contents.isEmpty()).limit(plan.extraBoxes()).toList();
        var used = new HashSet<>(packing);
        for (var trip : plan.trips()) for (var loan : trip.loans()) {
            var b = staged.get(loan.box());
            if (b == null) b = new RestockCargo.Box(loan.box().source(),loan.box().key(),loan.box().contents(),true);
            used.add(b);
            cargo.loans.put(loan,b);
        }
        retire(cargo.boxes.stream().filter(b -> !used.contains(b)).toList());
        var toBorrow = new ArrayDeque<>(cargo.loans.values().stream().filter(b -> b.placed == null).toList());
        next("按可用背包格搬盒", () -> expand(() -> haul(toBorrow, packing)));
        for (var c : plan.cycles()) {
            routeWithdrawals(c.loose(), RestockSources.Loose::source, l -> {
                var origin = new RestockCargo.Origin(l.source(),l.key());
                withdraw(target, l.source(),l.key(),l.count(),n -> add(cargo.raw,origin,n));
            });
            for (var d : c.draws()) draw(d);
            if (c.batch().craft().steps().isEmpty()) {
                next(readyGoods(target.item()), () -> {
                    int left = c.batch().pack();
                    for (var origin : List.copyOf(cargo.raw.keySet())) {
                        if (!origin.key().equals(target.item())) continue;
                        int take = Math.min(left, cargo.raw.get(origin));
                        add(cargo.raw, origin, -take);
                        add(cargo.products, target.item(), take);
                        left -= take;
                    }
                    if (left != 0) throw new IllegalStateException("原料区现货数量未确认");
                    if (!plan.carryLoose()) expand(() -> pack(c.batch().pack()));
                });
                continue;
            }
            action(Phase.CRAFT, "合成" + game.displayName(target.item()), () -> game.craft(book,c.batch().craft(),receipt -> {
                if (receipt.unconfirmedCrafts() != 0 || !receipt.residues().isEmpty()) {
                    unsafe = true;
                    var details = new StringJoiner("；");
                    if (receipt.reason() != null && !receipt.reason().isBlank()) details.add(receipt.reason());
                    details.add("制作次数未确认 " + receipt.unconfirmedCrafts());
                    for (var residue : receipt.residues()) {
                        String location = residue.cell() == Residue.CURSOR ? "光标残留" : "工位残留（格 " + (residue.cell() + 1) + "）";
                        details.add(location + " " + residue.itemKey() + " × " + residue.count());
                    }
                    stopReason = details.toString();
                }
                try {
                    cargo.settleCraft(c.batch(),receipt);
                    quota.produced(target, receipt.products().getOrDefault(target.item(), 0L));
                    updateRoundProgress();
                } catch (ArithmeticException | IllegalStateException mismatch) {
                    unsafe = true;
                    throw mismatch;
                }
                var craftSteps = c.batch().craft().steps();
                if (craftSteps.size() > 1 && receipt.confirmedCrafts() > craftSteps.getFirst().crafts())
                    multiLevel = true;
                if (!unsafe && receipt.state() == CraftingExecutionResult.State.SUCCEEDED
                        && !matchesPlan(c.batch().craft(),receipt)) {
                    unsafe = true;
                    stopReason = "实耗、实产或返还与小批配方不符";
                }
            }));
            // The final cycle can send its returns together with the actual undelivered products.
            if (c != plan.cycles().getLast() && !c.batch().release().isEmpty()) {
                next("分流本批余料", () -> expand(() -> release(c.batch().release())));
            }
            if (plan.carryLoose()) continue;
            for (var draw : c.beforePacking()) draw(draw);
            next("装盒 · " + game.displayName(target.item()), () -> expand(() -> pack(c.batch().pack())));
        }
        next("回收工作区临时盒",this::beginSettlement);
    }

    private static boolean matchesPlan(CraftingPlan plan, CraftingExecutionResult r) {
        var inputs = new LinkedHashMap<String,Long>();
        var outputs = new LinkedHashMap<String,Long>();
        for (var step : plan.steps()) {
            step.inputs().values().forEach(k -> inputs.merge(k,(long)step.crafts(),Long::sum));
            outputs.merge(step.resultPerCraft().itemKey(),step.produced(),Long::sum);
        }
        return inputs.equals(r.consumed()) && outputs.equals(r.products()) && plan.returned().equals(r.byproducts());
    }

    private void borrow(RestockCargo.Box b) {
        borrow(b, List.of(target));
    }

    private String borrowMessage(RestockCargo.Box b, List<RestockWork.Target> affected) {
        if (!b.loan) return "取回待补的半盒 · " + game.displayName(target.item());
        if (direct) return readyGoods(affected.getFirst().item());
        var materials = cargo.loans.entrySet().stream().filter(e -> e.getValue() == b)
                .map(e -> e.getKey().take()).findFirst().orElse(b.contents);
        if (materials.containsKey(target.item())) return readyGoods(target.item());
        return "取用原料盒 · " + displayItems(materials.keySet());
    }

    private void borrow(RestockCargo.Box b, List<RestockWork.Target> affected) {
        action(borrowMessage(b, affected), () -> MinecraftRestockWork.settled(game.borrow(b.origin,b.key), result -> {
            if (!result.unconfirmed().isEmpty()) return result;
            if (result.state() == TaskModuleState.SUCCEEDED) {
                b.held = true;
                if (!cargo.boxes.contains(b)) cargo.boxes.add(b);
            } else if (result.state() == TaskModuleState.FAILED && "指定的潜影盒未完成搬运".equals(result.message())) {
                return missingLoans(b.origin, b.loan, affected);
            }
            return result;
        }));
    }

    private TaskModuleResult missingLoans(ContainerTarget source, boolean loan, Collection<RestockWork.Target> affected) {
        if (loan) changed(source);
        for (var t : affected) {
            note(t, "未取到指定潜影盒，跳过本批 " + source.position());
            if (!replanAfterReturn) unavailable.add(new Destination(t.zone(), t.item()));
        }
        retryTarget = false;
        steps.clear();
        settling = true;
        for (var box : cargo.boxes) if (box.placed != null) recoverForReturn(box, cargo.boxes);
        next("归还本批已取物品", this::returns);
        return TaskModuleResult.succeeded("未取到指定潜影盒，跳过本批");
    }

    private void place(RestockCargo.Box b) {
        action("放置工作区临时盒", () -> game.place(b.key,placed -> { b.placed=placed; b.held=false; }));
    }

    private void haul(Deque<RestockCargo.Box> remaining, List<RestockCargo.Box> packing) {
        var load = new ArrayList<RestockCargo.Box>();
        packing.stream().filter(b -> b.held).forEach(load::add);
        int free = game.freeBoxSlots();
        var batch = new ArrayList<RestockCargo.Box>();
        while (free-- > 0 && !remaining.isEmpty()) batch.add(remaining.removeFirst());
        for (var b : game.route(batch, box -> box.origin)) borrow(b);
        // Keep the original allocation order at the workstation.
        load.addAll(batch);
        if (!remaining.isEmpty() && load.isEmpty()) throw new IllegalStateException("没有可搬盒的空格");
        for (var b : load) stageBox(b,false);
        if (!remaining.isEmpty()) next("核对下一趟搬盒空间", () -> expand(() -> haul(remaining,List.of())));
    }

    private void stageBox(RestockCargo.Box box, boolean needed) {
        action("放置工作区临时盒", () -> {
            if (box.placed != null) return null;
            if (!box.held) {
                expand(() -> { borrow(box); stageBox(box, needed); });
                return null;
            }
            return game.place(box.key, placed -> { box.placed = placed; box.held = false; }, () -> expand(() -> {
                if (!needed && box.loan && !box.contents.isEmpty()) {
                    returnBox(box);
                    return;
                }
                var other = cargo.boxes.stream().filter(b -> b.placed != null && b != box)
                        .min(Comparator.comparingInt(b -> b.contents.isEmpty() || b.packed > 0 ? 1 : 0))
                        .orElseThrow(() -> new IllegalStateException("工作区没有可用盒位"));
                recover(other);
                if (other.loan && other.packed == 0 && !other.contents.isEmpty()) returnBox(other);
                // Try the newly vacated site once. A changed or unreachable site goes to settlement.
                place(box);
            }));
        });
    }

    private void returnBox(RestockCargo.Box b) {
        action("归还剩余原料 · " + displayItems(b.contents.keySet()), () -> {
            if (!b.held) return null;
            return after(game.giveBack(b.origin,b.key), () -> b.held=false);
        });
    }

    private void returnHaul(List<RestockCargo.Box> pending) {
        var groups = new LinkedHashMap<BlockPosition,List<RestockCargo.Box>>();
        for (var b : pending) if (!b.contents.isEmpty())
            groups.computeIfAbsent(b.origin.physicalPosition(), k -> new ArrayList<>()).add(b);
        for (var batch : game.route(List.copyOf(groups.values()), g -> g.getFirst().origin)) {
            var first = batch.getFirst();
            if (batch.size() == 1) returnBox(first);
            else action("归还余料盒", () -> MinecraftRestockWork.settled(
                    depositHeld(first.origin, batch, moved -> {}), result -> {
                        if (result.state() == TaskModuleState.SUCCEEDED && result.unconfirmed().isEmpty()
                                && batch.stream().anyMatch(b -> b.held))
                            return TaskModuleResult.failed("原箱未收齐余料盒 " + first.origin.position());
                        return result;
                    }));
        }
    }

    // The same list can contain delivered boxes, source loans, and empty shells.
    // Only pool shells after pickup has confirmed their actual item identity.
    private void retire(List<RestockCargo.Box> boxes) {
        if (boxes.isEmpty()) return;
        next("核对待归还的盒子", () -> expand(() -> {
            var pending = boxes.stream().filter(b -> b.held || b.placed != null).toList();
            if (hauling && pending.stream().noneMatch(b -> b.placed != null)) returnHaul(pending);
            else for (var b : pending) {
                if (b.placed != null) recoverForReturn(b, boxes);
                if (!b.contents.isEmpty()) returnBox(b);
            }
            next("核对多余空盒", () -> expand(() -> returnEmpties(boxes)));
            next("核对已归还的盒子", () -> {
                for (var b : boxes) {
                    if (b.held || b.placed != null) throw new IllegalStateException("盒子仍待核对");
                    cargo.boxes.remove(b);
                }
            });
        }));
    }

    private void recoverForReturn(RestockCargo.Box b, List<RestockCargo.Box> boxes) {
        next("核对回收空位", () -> {
            if (b.placed == null || game.freeBoxSlots() > 0) return;
            expand(() -> {
                returnEmpties(boxes);
                next("确认回收空位", () -> {
                    if (game.freeBoxSlots() > 0) return;
                    // Only return an unused loan. Packed boxes still have a delivery pending.
                    boxes.stream().filter(other -> other.held && other.loan && other.packed == 0
                            && !other.contents.isEmpty()).findFirst().ifPresent(other -> expand(() -> returnBox(other)));
                });
            });
        });
        recover(b);
    }

    private int knownSpace(ContainerTarget chest) {
        return supplyReads.apply(chest).map(s -> s.slots() - s.occupiedSlots()).orElse(-1);
    }

    private List<ContainerTarget> returnOrder(int count) {
        return WarehouseRoute.bySpace(game.route(supplies, t -> t), count, this::knownSpace, drawnFrom);
    }

    private void returnEmpties(List<RestockCargo.Box> boxes) {
        returnEmpties(boxes, null);
    }

    private void returnEmpties(List<RestockCargo.Box> boxes, ContainerTarget onWay) {
        var byKey = new LinkedHashMap<String, List<RestockCargo.Box>>();
        for (var b : boxes) {
            if (b.held && b.contents.isEmpty() && b.packed == 0)
                byKey.computeIfAbsent(b.key, k -> new ArrayList<>()).add(b);
        }
        byKey.forEach((key, batch) -> action(onWay == null ? "归还多余空盒" : "顺路归还空盒", () -> {
            IntConsumer received = n -> {
                for (int i = 0; i < n; i++) batch.get(i).held = false;
            };
            // A changed chest may take only part of the load. Carry the remainder through delivery.
            if (onWay != null) return game.depositInOrder(List.of(onWay), key, batch.size(), received);
            return exact(batch.size(), cb -> game.depositInOrder(returnOrder(batch.size()), key, batch.size(), cb), received);
        }));
    }

    private void recover(RestockCargo.Box b) {
        recover(b, "回收工作区临时盒");
    }

    private void recover(RestockCargo.Box b, String message) {
        action(message, () -> {
            if (b.placed == null) return null;
            recovering = b;
            return after(game.recover(b.placed, r -> {
                b.key = r.actualBoxItemKey();
                b.placed = null;
                b.held = true;
                if (!b.contents.equals(r.contents())) {
                    unsafe = true;
                    throw new IllegalStateException("回收盒内容与已确认的进出数量不符");
                }
            }), () -> {
                if (b.placed != null) throw new IllegalStateException("缺少临时盒的回收回执");
                recovering = null;
            });
        });
    }

    private TaskModuleExecutor after(TaskModuleExecutor job, Runnable done) {
        return MinecraftRestockWork.settled(job,r -> {
            if (r.state() == TaskModuleState.SUCCEEDED && r.unconfirmed().isEmpty()) done.run();
            return r;
        });
    }

    private <T> void routeWithdrawals(List<T> visits, Function<T, ContainerTarget> source, Consumer<T> take) {
        if (visits.size() < 2) {
            visits.forEach(take);
            return;
        }
        // Plan after earlier loans and crafting steps have settled. Never reorder the cycles.
        next("安排本批取料路线", () -> expand(() -> game.route(visits, source).forEach(take)));
    }

    private void changed(ContainerTarget source) {
        changedSource = source;
        var pos = source.physicalPosition();
        replanAfterReturn = cachedSources.remove(pos) && correctedSources.add(pos);
    }

    private void withdraw(RestockWork.Target affected, ContainerTarget from, String key, int n, IntConsumer done) {
        action(withdrawal(key, n), () -> {
            int[] actual = {0};
            return MinecraftRestockWork.settled(game.take(from, key, n, moved -> {
                actual[0] = moved;
                done.accept(moved);
            }), result -> {
                if (result.state() != TaskModuleState.SUCCEEDED || !result.unconfirmed().isEmpty()
                        || actual[0] == n) return result;
                if (actual[0] > n) return TaskModuleResult.failed("取料超过请求数量");
                note(affected, "原料箱库存变化，计划取 " + n + " 件，实际取 " + actual[0] + " 件");
                changed(from);
                if (!replanAfterReturn) unavailable.add(new Destination(affected.zone(), affected.item()));
                retryTarget = false;
                beginSettlement();
                return result;
            });
        });
    }

    private TaskModuleExecutor exact(int wanted, Function<IntConsumer,TaskModuleExecutor> start, IntConsumer moved) {
        int[] actual = {0};
        return MinecraftRestockWork.settled(start.apply(n -> { actual[0]=n; moved.accept(n); }), r -> {
            if (r.state() == TaskModuleState.SUCCEEDED && r.unconfirmed().isEmpty() && wanted != actual[0])
                return TaskModuleResult.failed("请求 " + wanted + "，实际确认 " + actual[0]);
            return r;
        });
    }

    private void draw(RestockPacking.Draw d) {
        var b = cargo.loans.get(d.loan());
        stageBox(b, true);
        action(withdrawal(d.key(), d.count()), () -> exact(d.count(), cb ->
                game.take(b.placed.target(),d.key(),d.count(),cb), n -> {
            add(b.contents,d.key(),-n);
            add(cargo.raw,new RestockCargo.Origin(b.origin,d.key()),n);
        }));
    }

    private int size() { return 27 * target.limit(); }
    private void pack(int left) {
        // Finish the open product box before starting a newly emptied material box.
        var packingOrder = cargo.boxes.stream().sorted(Comparator.comparingInt(
                (RestockCargo.Box b) -> b.packed).reversed()).toList();
        for (var b : packingOrder) {
            if (left == 0) break;
            if (b.placed == null && !b.held || b.packed == 0 && !b.contents.isEmpty()) continue;
            int n = Math.min(left,size()-b.packed);
            if (n == 0) continue;
            left -= n;
            if (b.placed == null) stageBox(b,true);
            action("装盒 · " + game.displayName(target.item()), () -> exact(n, cb ->
                    game.deposit(List.of(b.placed.target()),target.item(),n,cb), moved -> {
                if (moved > 0 && b.loan && !b.reused) { b.reused=true; reused++; }
                b.packed+=moved;
                add(b.contents,target.item(),moved);
                add(cargo.products,target.item(),-moved);
            }));
        }
        if (left != 0) throw new IllegalStateException("没有足够的已确认空盒空间");
    }

    private void beginSettlement() {
        steps.clear();
        settling = true;
        if (target == null) { finish(stopReason.isEmpty() ? "已停止补货" : stopReason,Map.of()); return; }
        if (hauling) {
            // All undelivered stacks still have an origin. Never treat them as crafted products.
            for (var b : cargo.boxes) if (b.placed != null) recoverForReturn(b, cargo.boxes);
            next("归还未交付现货", this::returns);
            return;
        }
        if (foodPause == FoodPause.REQUESTED || stopping && stopReason.isEmpty()) {
            // A craft receipt can arrive before its scheduled packing step.
            int space = cargo.boxes.stream().filter(b -> b.placed != null && (b.contents.isEmpty() || b.packed > 0))
                    .mapToInt(b -> size() - b.packed).sum();
            int packed = cargo.boxes.stream().mapToInt(b -> b.packed).sum();
            int remaining = Math.max(0, plannedItems - packed);
            pack(Math.min(remaining, Math.min(space, cargo.products.getOrDefault(target.item(), 0))));
        }
        next("核对待收成品盒", () -> expand(() -> {
            for (var b : cargo.boxes) {
                if (b.placed == null) continue;
                if (stopping || turnDue || foodPause == FoodPause.REQUESTED) recoverForReturn(b, cargo.boxes);
                else if (b.packed > 0) recover(b);
            }
            if (!stopping && !turnDue && foodPause == FoodPause.NONE
                    && cargo.boxes.stream().anyMatch(b -> b.placed != null && b.packed == 0))
                next("核对随行盒位", () -> expand(this::collectForDelivery));
        }));
        next("安排送回" + game.displayName(target.item()),this::deliver);
    }

    private boolean mayContinueTarget() {
        return retryTarget && (direct || quota.available(target) > 0)
                && !turnDue && !stopping && foodPause == FoodPause.NONE;
    }

    private void collectForDelivery() {
        boolean continuing = mayContinueTarget();
        boolean keepEmpty = continuing;
        // Keep working room for borrowing a partial box and unpacking loose deliveries.
        int reserve = gap != null && gap.rooms().stream().anyMatch(r -> r.unpackedSpace() > 0) ? 2 : 0;
        int free = game.freeBoxSlots() - reserve;
        for (var b : cargo.boxes) {
            if (free <= 0) break;
            if (b.placed == null || b.packed > 0) continue;
            if (continuing && b.loan && !b.contents.isEmpty()) continue;
            if (keepEmpty && b.contents.isEmpty()) {
                keepEmpty = false;
                continue;
            }
            recover(b);
            free--;
        }
    }

    private void returnOnWay(ContainerTarget destination) {
        var empties = cargo.boxes.stream().filter(b -> b.held && b.packed == 0 && b.contents.isEmpty()).toList();
        if (empties.isEmpty() || stopping || turnDue || foodPause != FoodPause.NONE) return;
        var first = returnOrder(empties.size()).getFirst();
        if (knownSpace(first) < empties.size()
                || !game.route(List.of(destination, first), t -> t).getFirst().equals(first)) return;
        returnEmpties(empties, first);
    }

    private void deliver() {
        String item = target.item();
        int total = cargo.products.getOrDefault(item,0) + cargo.boxes.stream().mapToInt(b -> b.packed).sum();
        if (gap != null && total > 0) {
            var delivery = RestockTargets.deliver(gap,Math.min(total,plannedItems),Map.of(),Map.of());
            var full = new ArrayDeque<>(cargo.boxes.stream().filter(b -> b.packed == size()).toList());
            var shipments = new LinkedHashMap<ContainerTarget,List<RestockCargo.Box>>();
            // Reserve the actual full boxes before opening any for loose delivery.
            for (var allocation : delivery.allocations()) {
                if (allocation.partialBoxItems() > 0) {
                    var partial = cargo.boxes.stream().filter(b -> b.packed == allocation.partialBoxItems()).findFirst();
                    partial.ifPresent(b -> shipments.computeIfAbsent(allocation.partialDestination(), k -> new ArrayList<>()).add(b));
                }
                for (int i=0; i<allocation.fullBoxes() && !full.isEmpty(); i++) {
                    var b = full.removeFirst();
                    shipments.computeIfAbsent(allocation.target(), k -> new ArrayList<>()).add(b);
                }
            }
            if (!shipments.isEmpty()) returnOnWay(shipments.keySet().iterator().next());
            shipments.forEach(this::sendBoxes);
            for (var allocation : delivery.allocations()) {
                if (allocation.loose()>0) sendLoose(allocation.target(),allocation.loose());
                for (var fill : allocation.topUps()) {
                    next("补满半盒 · " + game.displayName(item), () -> expand(() -> topUp(allocation.target(),fill)));
                }
            }
        }
        next("核对剩余成品盒", () -> expand(() -> {
            if (tailDestination != null && delivered == plannedItems) {
                for (var b : cargo.boxes) if (b.held && b.packed > 0 && b.packed < size()) {
                    sendBoxes(tailDestination, List.of(b));
                    break;
                }
            }
            next("分流余物并归还借货",this::returns);
        }));
    }

    private void sendBoxes(ContainerTarget destination, List<RestockCargo.Box> boxes) {
        var counts = new LinkedHashMap<String,Integer>();
        for (var box : boxes) counts.merge(box.key, 1, Integer::sum);
        action(delivery(target.item(), boxes.size(), "盒"), () ->
                game.depositBoxes(destination, counts, confirmed -> {
                    var left = new HashMap<>(confirmed);
                    for (var box : boxes) {
                        if (left.getOrDefault(box.key, 0) == 0) continue;
                        left.merge(box.key, -1, Integer::sum);
                        box.held = false;
                        delivered += box.packed;
                        box.packed = 0;
                    }
                }));
    }

    private void topUp(ContainerTarget destination, RestockTargets.TopUp fill) {
        // The warehouse must confirm the exact cached box before it can be opened.
        int originalCapacity = gap.rooms().stream().filter(room -> room.target().equals(destination))
                .flatMap(room -> room.topUps().stream()).filter(box -> box.boxKey().equals(fill.boxKey()))
                .findFirst().orElseThrow().capacity();
        var b = new RestockCargo.Box(destination,fill.boxKey(),Map.of(target.item(),size()-originalCapacity),false);
        borrow(b);
        var merge = new BoxMerge(b, fill.capacity());
        merge.placeBox(b);
        merge.nextBatch();
        recover(b, "回收补好的目标盒");
        action(delivery(target.item(), 1, "盒"), () -> after(game.giveBack(destination,b.key), () -> {
            b.held=false; delivered+=b.packed; b.packed=0;
        }));
    }

    private final class BoxMerge {
        final RestockCargo.Box receiver;
        int remaining;
        RestockCargo.Box donor;
        boolean atWorkshop;

        BoxMerge(RestockCargo.Box receiver, int remaining) {
            this.receiver = receiver;
            this.remaining = remaining;
        }

        void placeBox(RestockCargo.Box box) {
            action("放置合盒用潜影盒", () -> game.placeForMerge(box.key, atWorkshop ? null : receiver.origin, placed -> {
                box.placed = placed;
                box.held = false;
            }, () -> expand(() -> {
                log("储存区缺少合盒用的盒位或可达站位，返回工作区合盒");
                atWorkshop = true;
                if (receiver.placed != null) {
                    recover(receiver, "回收储存区目标盒");
                    placeBox(receiver);
                }
                placeBox(box);
            })));
        }

        void nextBatch() {
            next("填补目标半盒", () -> expand(this::transfer));
        }

        void transfer() {
            int loose = cargo.products.getOrDefault(target.item(), 0);
            if (remaining > loose && donor == null) {
                donor = cargo.boxes.stream().filter(b -> b != receiver && b.held && b.packed > 0)
                        .findFirst().orElseThrow(() -> new IllegalStateException("可交付成品与确认数量不符"));
                placeBox(donor);
                nextBatch();
                return;
            }
            int draw = 0;
            if (donor != null && remaining > loose) {
                int needed = Math.min(remaining - loose, donor.packed);
                draw = Math.min(needed, game.pickupRoom(target.item(), target.limit(), 0));
                // Empty the donor in this visit if its tail and both recovered boxes also fit.
                if (tailDestination == null && donor.packed > needed && donor.packed <= game.pickupRoom(target.item(), target.limit(), 2))
                    draw = donor.packed;
            }
            int batch = Math.min(remaining, loose + draw);
            if (batch == 0) throw new IllegalStateException("主背包没有可用空间搬运成品");
            if (draw > 0) drawProduct(donor, draw);
            action("装盒 · " + game.displayName(target.item()), () -> exact(batch, cb -> game.deposit(List.of(receiver.placed.target()), target.item(), batch, cb),
                    moved -> {
                        add(cargo.products, target.item(), -moved);
                        add(receiver.contents, target.item(), moved);
                        receiver.packed += moved;
                        remaining -= moved;
                    }));
            next("核对合盒余量", () -> expand(() -> {
                if (donor != null && (remaining == 0 || donor.packed == 0)) {
                    // Bring the tail along for the next delivery or normal surplus routing when both boxes still fit.
                    if (tailDestination == null && donor.packed > 0 && donor.packed <= game.pickupRoom(target.item(), target.limit(), 2))
                        drawProduct(donor, donor.packed);
                    recover(donor, "回收供货盒");
                    donor = null;
                }
                if (remaining > 0) nextBatch();
            }));
        }
    }

    private void drawProduct(RestockCargo.Box b, int draw) {
        action("取出" + game.displayName(target.item()) + " × " + draw, () -> exact(draw,cb -> game.take(b.placed.target(),target.item(),draw,cb),moved -> {
            b.packed-=moved; add(b.contents,target.item(),-moved); add(cargo.products,target.item(),moved);
        }));
    }

    private void sendLoose(ContainerTarget destination, int amount) {
        next(delivery(target.item(), amount, "件"), () -> expand(() -> {
            int n = Math.min(amount, cargo.products.getOrDefault(target.item(), 0));
            if (n == 0) {
                var box = cargo.boxes.stream().filter(b -> b.held && b.packed > 0).findFirst()
                        .orElseThrow(() -> new IllegalStateException("可交付成品与确认数量不符"));
                openForHaul(box, destination, true, target.item());
                int fromBox = Math.min(amount, box.packed);
                int before = delivered;
                unpackProduct(destination, box, fromBox);
                next("核对储存区供货盒余量", () -> expand(() -> {
                    if (box.packed > 0 && tailDestination == null) drawTail(box);
                    recover(box, "回收储存区供货盒");
                    if (amount > fromBox && delivered - before == fromBox)
                        sendLoose(destination, amount - fromBox);
                }));
            } else depositProduct(destination, n, () -> {
                if (amount > n) sendLoose(destination, amount - n);
            });
        }));
    }

    private void drawTail(RestockCargo.Box box) {
        int draw = Math.min(box.packed, game.pickupRoom(target.item(), target.limit(), 1));
        if (draw <= 0) return;
        drawProduct(box, draw);
    }

    private void unpackProduct(ContainerTarget destination, RestockCargo.Box box, int left) {
        next("按背包空间拆出成品", () -> expand(() -> {
            int n = Math.min(Math.min(left, box.packed), game.pickupRoom(target.item(), target.limit(), 1));
            if (n <= 0) throw new IllegalStateException("没有可用于拆盒的背包空间");
            drawProduct(box, n);
            depositProduct(destination, n, () -> {
                if (left > n) unpackProduct(destination, box, left - n);
            });
        }));
    }

    private void depositProduct(ContainerTarget destination, int n, Runnable more) {
        action(delivery(target.item(), n, "件"), () -> game.deposit(List.of(destination), target.item(), n, moved -> {
            add(cargo.products, target.item(), -moved);
            delivered += moved;
            if (moved == n) expand(more);
        }));
    }

    private void returns() {
        for (var b : cargo.boxes) if (b.held && b.packed>0) {
            // An untouched direct shipment can go back to its own chest intact.
            if (b.loan && !b.reused && b.packed == size()) continue;
            if (!direct && stages != null && b.packed == size()) {
                action("放置超产成品 · " + game.displayName(target.item()), () -> game.deposit(sources, b.key, 1, moved -> {
                    if (moved != 1) return;
                    add(surplus.sources, target.item(), b.packed);
                    log("整盒送回原料区 " + target.item() + " × " + b.packed);
                    b.held = false;
                    b.packed = 0;
                }));
            }
            next("拆出未入箱成品", () -> { if (b.held) expand(() -> unpackRemainder(b)); });
        }
        next("分流超产和副产物", () -> expand(() -> route(cargo.products, cargo.returns)));
        returnLooseMaterials();
        boolean another = mayContinueTarget() && delivered > 0 && delivered >= plannedItems;
        next("核对送存后的空盒", () -> expand(() -> {
            var retiring = new ArrayList<RestockCargo.Box>();
            boolean keepEmpty = another;
            for (var b : cargo.boxes) {
                if (another && b.placed != null && b.loan && !b.contents.isEmpty()) continue;
                if (keepEmpty && b.placed != null && b.contents.isEmpty()) {
                    keepEmpty = false;
                    continue;
                }
                retiring.add(b);
            }
            retire(retiring);
        }));
        if (changedSource != null) {
            var source = changedSource;
            changedSource = null;
            action(Phase.INSPECT, "复查库存变化的原料箱", () -> {
                if (stopping) return null;
                inspected.remove(source.physicalPosition());
                return game.inspect(List.of(source), reads -> inspected.addAll(reads.keySet()));
            });
        }
        next("结算本目标", () -> {
            boolean wasHauling = hauling;
            hauling = false;
            tripKinds = 0;
            boolean remainingGap = gap != null && gap.capacity() > delivered;
            boolean completed = plannedItems > 0 && delivered >= plannedItems;
            if (plannedItems > 0 && !completed) {
                note("计划 " + plannedItems + " 件，实际交付 " + delivered + " 件");
                if (!replanAfterReturn && foodPause == FoodPause.NONE && !stopping)
                    unavailable.add(new Destination(target.zone(), target.item()));
            }
            credit();
            if (turnDue && deliveredInBatch && !stopping) requestFoodPause();
            deliveredInBatch = false;
            if (stopping) { clearStaged(() -> finish(stopReason.isEmpty() ? "已取消并完成收尾" : stopReason,Map.of())); return; }
            stock = null;
            if (replanAfterReturn) {
                replanAfterReturn = false;
                target = null;
                settling = false;
                groups.reset(List.of());
                if (stages != null) stages.reset();
                craftTargets = configuredTargets;
                refreshStock();
                checkReadyGoods(configuredTargets);
                return;
            }
            if (foodPause == FoodPause.REQUESTED) {
                if ((remainingGap || retryTarget || stages != null) && (direct || quota.available(target) > 0)
                        && targets.peekFirst() != target)
                    targets.addFirst(target);
                clearStaged(this::suspendOrFinish);
                return;
            }
            settling = false;
            if (completed && !direct && stages != null) {
                stages.queueCraft(target, readTargets(target, false));
            } else if ((wasHauling || completed && (retryTarget || stages != null))
                    && (direct || quota.available(target) > 0)) targets.addFirst(target);
            if (cargo.boxes.isEmpty()) target = null;
            if (!direct && target == null && !quota.full() && hasMoreTargets()) {
                recheckDueSources(false, this::checkNext);
            } else nextTarget();
        });
    }

    private void returnLooseMaterials() {
        var returns = new LinkedHashMap<>(cargo.raw);
        for (var e : game.route(List.copyOf(returns.entrySet()), entry -> entry.getKey().source())) {
            var origin = e.getKey();
            action("归还剩余原料 · " + game.displayName(origin.key()), () -> exact(e.getValue(),cb ->
                    game.deposit(List.of(origin.source()),origin.key(),e.getValue(),cb),n -> add(cargo.raw,origin,-n)));
        }
    }

    private void unpackRemainder(RestockCargo.Box b) {
        if ((!cargo.products.isEmpty() || !cargo.returns.isEmpty())
                && game.pickupRoom(target.item(), target.limit(), 0) <= 0) {
            route(cargo.products, cargo.returns);
        }
        if (direct) place(b);
        else openForHaul(b, gap.rooms().getFirst().target(), true, target.item());
        next("核对超产成品可用空间", () -> expand(() -> unpackBatch(b)));
    }

    private void unpackBatch(RestockCargo.Box box) {
        int n = Math.min(box.packed, game.pickupRoom(target.item(), target.limit(), 1));
        if (n <= 0) throw new IllegalStateException("背包没有拆出余货的空间");
        drawProduct(box, n);
        if (n == box.packed) {
            recover(box, direct ? "回收工作区临时盒" : "回收储存区供货盒");
        } else {
            next("送存本批余货", () -> expand(() -> route(cargo.products, cargo.returns)));
            next("继续拆出余货", () -> expand(() -> unpackBatch(box)));
        }
    }

    private void release(Map<String,Integer> release) {
        var products = new LinkedHashMap<String,Integer>();
        var returns = new LinkedHashMap<String,Integer>();
        release.forEach((key, n) -> {
            if (key.equals(target.item())) return;
            int returned = Math.min(n, cargo.returns.getOrDefault(key, 0));
            add(returns, key, returned);
            add(products, key, n - returned);
        });
        route(products, returns);
    }

    private void route(Map<String,Integer> products, Map<String,Integer> returns) {
        if (products.isEmpty() && returns.isEmpty()) return;
        var extra = new LinkedHashMap<>(products);
        var returned = new LinkedHashMap<>(returns);
        if (!direct && extra.containsKey(target.item())) {
            offerToTargets(target.item(), extra, cargo.products, surplus);
        }
        for (var key : returned.keySet()) offerToTargets(key, returned, cargo.returns, byproducts);
        if (!extra.isEmpty()) {
            action("送回原料区", () -> {
                var items = new LinkedHashMap<>(extra);
                if (!direct && stages == null) items.remove(target.item());
                return sendRange(RestockWork.Range.SOURCES, items, extra, returned);
            });
            // Only category sources without a spatial storage policy still use fixed chests.
            for (var key : extra.keySet()) {
                if (!direct && stages == null && key.equals(target.item())) continue;
                action("归还剩余原料 · " + game.displayName(key), () -> {
                    int n = extra.getOrDefault(key, 0);
                    if (n == 0 || game.fixedSources().isEmpty()) return null;
                    return game.deposit(game.fixedSources(), key, n, moved ->
                            record(extra, cargo.products, surplus.sources, key, moved));
                });
            }
        }
        action("送存溢出物品", () -> {
            var items = new LinkedHashMap<>(extra);
            returned.forEach((key, n) -> add(items, key, n));
            return sendRange(RestockWork.Range.OVERFLOW, items, extra, returned);
        });
        next("核对留包余货", () -> {
            if ((!extra.isEmpty() || !returned.isEmpty()) && (turnDue || foodPause == FoodPause.REQUESTED))
                throw new IllegalStateException("无法清空背包，请核对余货 " + extra + " " + returned);
        });
    }

    private void offerToTargets(String key, Map<String,Integer> pending, Map<String,Integer> held,
            RestockCargo.Routed routed) {
        String message = (routed == byproducts ? "归还副产物" : "放置超产成品") + " · " + game.displayName(key);
        for (var e : spareRooms.entrySet()) {
            action(message, () -> {
                int limit = game.stackLimit(key);
                int amount = Math.min(pending.getOrDefault(key, 0), e.getValue().capacity(key, limit));
                if (amount == 0) return null;
                return game.deposit(List.of(e.getKey()), key, amount, moved -> {
                    e.getValue().received(key, moved, limit);
                    record(pending, held, routed.target, key, moved);
                });
            });
        }
    }

    private static void record(Map<String,Integer> pending, Map<String,Integer> held,
            Map<String,Integer> destination, String key, int n) {
        add(pending, key, -n);
        add(held, key, -n);
        add(destination, key, n);
    }

    private TaskModuleExecutor sendRange(RestockWork.Range destination, Map<String,Integer> items,
            Map<String,Integer> extra, Map<String,Integer> returned) {
        if (items.isEmpty()) return null;
        boolean overflow = destination == RestockWork.Range.OVERFLOW;
        String label = overflow ? "溢出区" : "原料区";
        var before = game.managedItems();
        Optional<WarehouseModule.RangeTransfer> request;
        try {
            request = game.depositRange(destination, items);
        } catch (IllegalStateException | IllegalArgumentException error) {
            retain(extra, returned);
            throw new IllegalStateException(label + "送存失败：" + error.getMessage(), error);
        }
        if (request.isEmpty()) {
            if (overflow) retain(extra, returned);
            return null;
        }
        var transfer = request.get();
        return MinecraftRestockWork.settled(transfer, result -> {
            var receipt = transfer.quantities();
            receipt.confirmed().forEach((key, count) -> {
                int made = Math.min(count, extra.getOrDefault(key, 0));
                record(extra, cargo.products, overflow ? surplus.overflow : surplus.sources, key, made);
                record(returned, cargo.returns, byproducts.overflow, key, count - made);
            });
            if (!result.unconfirmed().isEmpty() || !receipt.unconfirmed().isEmpty()) {
                // An uncertain packed box is reported under the original cargo keys in the receipt.
                receipt.unconfirmed().forEach((key, n) -> {
                    int made = Math.min(n, extra.getOrDefault(key, 0));
                    add(extra, key, -made);
                    add(returned, key, made - n);
                });
                retain(extra, returned);
                return TaskModuleResult.unconfirmed(label + "送存待核对：" + result.message(),
                        result.unconfirmed().isEmpty() ? receipt.unconfirmed() : result.unconfirmed());
            }
            reconcileShells(before, game.managedItems());
            if (result.state() == TaskModuleState.FAILED && !transfer.rangeFull()) {
                retain(extra, returned);
                return TaskModuleResult.failed(label + "送存失败：" + transfer.failureReason().orElse(result.message()));
            }
            if (overflow) retain(extra, returned);
            if (transfer.rangeFull()) log(label + "已满，已存入 " + transfer.confirmedTotal() + " 件"
                    + transfer.failureReason().map(reason -> "，" + reason).orElse(""));
            return TaskModuleResult.succeeded(result.message());
        });
    }

    private void retain(Map<String,Integer> extra, Map<String,Integer> returned) {
        extra.forEach((key,n) -> { add(cargo.products,key,-n); add(surplus.inventory,key,n); });
        returned.forEach((key,n) -> { add(cargo.returns,key,-n); add(byproducts.inventory,key,n); });
    }

    // A range may use carried shells or leave unused loans after combining a batch.
    private void reconcileShells(Map<String,Integer> before, Map<String,Integer> after) {
        var keys = new HashSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (var key : keys) {
            if (!ItemIdentity.isEmptyBox(key)) continue;
            int change = after.getOrDefault(key, 0) - before.getOrDefault(key, 0);
            for (var box : cargo.boxes) {
                if (change >= 0) break;
                if (box.held && box.contents.isEmpty() && box.key.equals(key)) {
                    box.held = false;
                    change++;
                }
            }
            for (int i = 0; i < change; i++) {
                var box = new RestockCargo.Box(null, key, Map.of(), false);
                box.held = true;
                cargo.boxes.add(box);
            }
        }
    }

    private void received(RestockWork.Target t, int count) {
        if (count > 0) {
            dev.stowling.v2.runtime.TaskTrace.milestone("已入库" + game.displayName(t.item()) + " × " + count);
            deliveredInBatch = deliveredThisRound = true;
            shortage = rechecked = false;
        }
        notes.add(new CraftRestockResult.TargetNote(t.zone(), t.item(), "实际交付 " + count + " 件"));
        add(itemCounts, t.item(), count);
        int size = 27 * t.limit();
        int boxes = itemCounts.getOrDefault(t.item(), 0) / size;
        if (boxes > 0) restocked.put(t.item(), boxes);
    }

    private void credit() {
        if (target == null || plannedItems == 0) return;
        int main = tailDestination == null ? Math.min(delivered, plannedItems) : delivered;
        received(target, main);
        add(surplus.target, target.item(), delivered-main);
        plannedItems = 0;
        delivered = 0;
    }

    private Map<String,String> itemNames(CraftRestockResult.Destinations surplus,
            CraftRestockResult.Destinations byproducts) {
        var keys = new LinkedHashSet<>(itemCounts.keySet());
        keys.addAll(restocked.keySet());
        for (var routes : List.of(surplus, byproducts)) {
            keys.addAll(routes.target().keySet());
            keys.addAll(routes.robotWarehouse().keySet());
            keys.addAll(routes.overflow().keySet());
            keys.addAll(routes.inventory().keySet());
            keys.addAll(routes.sources().keySet());
        }
        skipped.forEach(t -> keys.add(t.itemId()));
        notes.forEach(t -> keys.add(t.itemId()));
        var names = new LinkedHashMap<String,String>();
        for (String key : keys) names.put(key, game.displayName(key));
        return names;
    }

    private TaskModuleResult finish(String reason, Map<String,Integer> unknown) {
        if (terminal != null) return terminal;
        steps.clear();
        credit();
        var ground = cargo.boxes.stream().filter(b -> b.placed!=null).map(b -> b.placed.target().position() + " " + b.contents).toList();
        long totalItems = itemCounts.values().stream().mapToLong(Integer::longValue).sum();
        if (target != null) log(reason);
        // A failed recovery can add a second reason while settling a failed craft.
        if (stages != null) stages.drain(targets);
        targets.addAll(groups.pending());
        String summary = (stopReason.isEmpty() || stopReason.equals(reason) ? "" : stopReason + "；")
                + reason + (continuous ? "" : "；" + quota.progress()) + "；已补 " + totalItems + " 件，复用 " + reused + " 只原料盒"
                + (targets.isEmpty() ? "" : "；剩余 " + targets.size() + (stages == null ? " 个目标未检查" : " 个目标待处理"))
                + (ground.isEmpty() ? "" : "；待回收盒 " + ground);
        boolean failed = unsafe || !unknown.isEmpty() || !ground.isEmpty() || !stopReason.isEmpty();
        var extra = surplus.result();
        var returned = byproducts.result();
        var result = new CraftRestockResult(runId,System.currentTimeMillis(),summary,restocked,multiLevel,!failed && !continuous && quota.reachedLimit(),
                reused,extra,returned,List.copyOf(skipped),itemCounts,notes,itemNames(extra, returned));
        terminal = new TaskModuleResult(failed ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED,summary,unknown);
        try { save.accept(result); }
        catch (RuntimeException e) {
            terminal = new TaskModuleResult(TaskModuleState.FAILED, summary + "；结果保存失败：" + e.getMessage(), unknown);
        }
        return terminal;
    }
}
