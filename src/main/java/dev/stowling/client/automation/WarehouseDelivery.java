package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.runtime.modules.*;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.Minecraft;

/** One managed delivery, from source survey through the last confirmed deposit or safe stop. */
final class WarehouseDelivery implements WarehouseModule.RangeTransfer {
    enum Resume { EXCLUSIVE_PAUSE, SHARED_TURN }
    enum FailurePolicy { STOP, SKIP_UNREADABLE }
    record Request(ResourceReference source, List<ResourceReference> zones, FailurePolicy failures,
            boolean preprocessSourceBoxes, WarehouseDeliveryPolicy policy) {
        /** Build the common classified-storage request from task declarations. */
        Request(ResourceReference source, List<ResourceReference> zones,
                dev.stowling.v2.model.ClassificationRouting routing, boolean preprocessSourceBoxes,
                ResourceReference interruption) {
            this(source, zones, FailurePolicy.SKIP_UNREADABLE, preprocessSourceBoxes,
                    classifiedPolicy(routing, interruption));
        }

        private static WarehouseDeliveryPolicy classifiedPolicy(
                dev.stowling.v2.model.ClassificationRouting routing,
                ResourceReference interruption) {
            return new WarehouseDeliveryPolicy(List.of(),
                    routing.overflowTargets().stream().map(target ->
                            new WarehouseDeliveryPolicy.Target(target.ref(), target.mode())).toList(),
                    routing.unclassifiableTarget() == null ? null
                            : new WarehouseDeliveryPolicy.Target(routing.unclassifiableTarget().ref(),
                                    routing.unclassifiableTarget().mode()),
                    true, WarehouseDeliveryPolicy.Priority.MATCHED_FIRST,
                    WarehouseDeliveryPolicy.LocalFallback.BEFORE_SHARED,
                    new WarehouseDeliveryPolicy.Pause(interruption, interruption != null, true),
                    new WarehouseDeliveryPolicy.Labels("分类", "待分类区", "已分", "不可分类位置"));
        }

        static Request toRange(WarehouseModule.RangeDeposit range) {
            var policy = new WarehouseDeliveryPolicy(List.of(), List.of(), null, range.includeUnlocked(),
                    WarehouseDeliveryPolicy.Priority.ROUTE_COST, WarehouseDeliveryPolicy.LocalFallback.DISABLED,
                    new WarehouseDeliveryPolicy.Pause(null, false, false),
                    new WarehouseDeliveryPolicy.Labels("存货", "货源", "已存入", "目的地"), range);
            return new Request(range.source(), List.of(), FailurePolicy.STOP, false, policy);
        }

        Request {
            zones = List.copyOf(zones);
            java.util.Objects.requireNonNull(failures);
            if (source != null && source.equals(policy.pause().destination())) {
                policy = policy.returnToSource();
            }
            if (!zones.isEmpty() && !policy.fixedTargets().isEmpty()) {
                throw new IllegalArgumentException("不能同时指定固定箱和标记分区");
            }
        }
    }

    private final Minecraft client;
    private final TaskExecutionContext context;
    private final Request request;
    private final WarehouseDeliveryPolicy.Labels labels;
    private final MinecraftWarehouseManagement warehouses;
    private final MinecraftContainerModule containers;
    private final ShulkerOperationsPort boxes;
    private final java.util.function.Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> placement;
    private final String dimension;
    private final WarehouseZoneSurvey survey;
    private WarehouseCatalog catalog;
    private Map<ContainerTarget, ClassificationManifest> source;
    private List<ContainerTarget> candidates;
    private List<CacheLocations.Location> destinations = List.of();
    private Set<ContainerTarget> deferredReads;
    private WarehouseModule.Stocktake stocktake;
    private boolean stopping;
    private boolean stopSent;
    private boolean refreshingSources;
    private boolean yieldPending;
    private final Set<BlockPosition> skipped = new LinkedHashSet<>();
    private TaskModuleResult terminal;
    private WarehouseDistribution round;
    private Map<String, Integer> preparingCargo = Map.of();

    @Override
    public WarehouseModule.Quantities quantities() {
        if (round != null) return round.quantities();
        var range = request.policy().range();
        var items = range == null || range.items() == null ? preparingCargo : range.items();
        return new WarehouseModule.Quantities(Map.of(), items, Map.of());
    }

    @Override
    public Map<BlockPosition, Map<String, Integer>> confirmedByContainer() {
        return round == null ? Map.of() : round.confirmedByContainer();
    }

    @Override
    public Map<BlockPosition, Map<String, Integer>> ownDeposits() {
        if (round != null) return round.ownDeposits();
        var range = request.policy().range();
        return range != null && range.requireEmptyContainers() ? range.priorOwnDeposits() : Map.of();
    }

    @Override
    public Optional<String> failureReason() {
        return terminal != null && terminal.state() == TaskModuleState.FAILED
                ? Optional.of(terminal.message()) : Optional.empty();
    }

    @Override
    public boolean rangeFull() {
        return round != null && round.rangeFull();
    }

    void requestYield() {
        if (round != null && !refreshingSources) round.requestYield();
        else yieldPending = true;
    }
    boolean yielded() { return round != null && round.yielded(); }

    void resume(Resume reason) {
        if (!yielded()) return;
        boolean reuse = reason == Resume.EXCLUSIVE_PAUSE && request.policy().pause().reuseIfUnchanged()
                && !round.sourcesChangedDuringPause();
        round.resumeTurn();
        if (reuse) return;
        refreshingSources = true;
        candidates = null;
        skipped.clear();
    }

    WarehouseDelivery(Minecraft client, TaskExecutionContext context, Request request,
            MinecraftWarehouseManagement warehouses, MinecraftContainerModule containers,
            ShulkerOperationsPort boxes,
            java.util.function.Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> placement) {
        this.client = client;
        this.context = context;
        this.request = request;
        labels = request.policy().labels();
        this.warehouses = warehouses;
        this.containers = containers;
        this.boxes = boxes;
        this.placement = placement;
        dimension = client.level == null ? null : client.level.dimension().identifier().toString();
        if (request.zones().isEmpty()) {
            survey = null;
            catalog = new WarehouseCatalog(request.policy().fixedTargets());
        } else {
            survey = new WarehouseZoneSurvey(client, context, containers, new WorldScanModule(client), dimension,
                    request.zones());
        }
    }

    @Override
    public TaskModuleResult start() { return tick(); }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        try {
            return advance();
        } catch (RuntimeException failure) {
            cancel();
            String reason = failure.getMessage() == null ? labels.operation() + "执行失败" : failure.getMessage();
            return terminal = round == null ? TaskModuleResult.failed(reason) : round.finish(reason, Map.of(), true);
        }
    }

    private TaskModuleResult advance() {
        var range = request.policy().range();
        if (range != null && range.items() != null && range.items().isEmpty())
            return terminal = TaskModuleResult.succeeded("存货清单为空");
        if (round != null && !refreshingSources) {
            if (!context.navigation().isInDimension(dimension)) {
                return terminal = round.finish("已离开" + labels.operation() + "任务所在维度", Map.of(), true);
            }
            var result = round.tick();
            if (!pending(result)) terminal = result;
            return result;
        }
        if (stopping) return settleStop();
        if (dimension == null || !context.navigation().isInDimension(dimension)) {
            cancel();
            return terminal = preparationFailed(TaskModuleResult.failed("已离开" + labels.operation() + "任务所在维度"));
        }
        if (candidates == null) {
            if (range != null && range.items() == null) {
                // A missing destination can end the request before the first stocktake.
                var batch = ClassificationBatch.inspect(context);
                preparingCargo = new LinkedHashMap<>(range.includeUnlocked() ? batch.items()
                        : context.inventory().backpackContents().orElseThrow().availableFrom(context.workspace().managedItems()));
                if (!range.depositRemainingEmptyBoxes()) preparingCargo.keySet().removeIf(ItemIdentity::isEmptyBox);
            }
            candidates = ContainerTarget.distinct(sourceContainers());
            var warehouse = context.storageAutomation().warehouseManagement(context);
            if (range != null) {
                destinations = warehouse.resolveRange(range.destinations()).stream()
                        .filter(bin -> range.allowsDestination(bin.target()))
                        .filter(bin -> candidates.stream().noneMatch(source ->
                                source.physicalPosition().equals(bin.target().physicalPosition()))).toList();
                if (destinations.isEmpty()) return terminal = preparationFailed(TaskModuleResult.failed("没有可用的存货目的箱"));
            }
            deferredReads = new LinkedHashSet<>();
            if (request.failures() == FailurePolicy.STOP) {
                stocktake = warehouse.stocktake(candidates);
            } else {
                for (var target : candidates) {
                    if (round != null && !round.confirmedDuringPause(target)) continue;
                    var recent = context.workspace().warehouse().recentRead(target);
                    // An empty or shell-only source might never get a withdrawal visit.
                    if (recent.filter(CacheSnapshot.class::isInstance).filter(snapshot -> snapshot.counts()
                            .keySet().stream().anyMatch(key -> !dev.stowling.automation.ItemIdentity.isEmptyBox(key)))
                            .isPresent()) deferredReads.add(target);
                }
                context.workspace().warehouse().reportCache(candidates, deferredReads.stream()
                        .map(ContainerTarget::physicalPosition).collect(java.util.stream.Collectors.toSet()),
                        "空箱、仅空盒或恢复时需核实");
                stocktake = warehouse.stocktakeBestEffort(candidates.stream()
                        .filter(target -> !deferredReads.contains(target)).toList());
            }
        }
        if (stocktake != null) {
            var result = stocktake.tick();
            if (pending(result)) return result;
            if (!result.unconfirmed().isEmpty() || stocktake.cancelled()
                    || result.state() == TaskModuleState.FAILED && (request.failures() == FailurePolicy.STOP || !stocktake.hasFailures())) {
                return terminal = preparationFailed(result);
            }
            source = new LinkedHashMap<>();
            var failed = new java.util.HashSet<ContainerTarget>();
            for (var failure : stocktake.failures()) {
                failed.add(failure.target());
                skip(failure.target(), failure.reason());
            }
            for (var target : candidates) {
                if (failed.contains(target)) continue;
                var read = warehouses.lastSlotRead(context, target);
                if (read.isPresent()) source.put(target, ClassificationManifest.from(read.get()));
                else if (request.failures() == FailurePolicy.STOP) {
                    return terminal = preparationFailed(TaskModuleResult.failed("缺少本轮盘点明细 " + target.position()));
                } else skip(target, "缺少本轮表层盘点明细");
            }
            stocktake = null;
        }
        if (catalog == null) {
            var checked = survey.tick();
            if (pending(checked)) return checked;
            if (checked.state() != TaskModuleState.SUCCEEDED) return terminal = preparationFailed(checked);
            catalog = survey.catalog();
        }
        var backpack = ClassificationBatch.inspect(context);
        var plan = new WarehouseDistribution.Order(java.util.Collections.unmodifiableMap(source), backpack,
                catalog, request.preprocessSourceBoxes(), Set.copyOf(deferredReads), destinations);
        if (refreshingSources) {
            round.applyStocktake(plan, skipped);
            refreshingSources = false;
        } else {
            round = new WarehouseDistribution(client, context, plan, request.policy(),
                    warehouses, containers, boxes, placement, skipped);
        }
        if (yieldPending) round.requestYield();
        yieldPending = false;
        return TaskModuleResult.running(labels.source() + "盘点完成，准备" + labels.operation());
    }

    private TaskModuleResult preparationFailed(TaskModuleResult result) {
        return round == null ? result : round.finish(result.message(), result.unconfirmed(), true);
    }

    private List<ContainerTarget> sourceContainers() {
        if (request.source() == null) return List.of();
        var scan = CacheLocations.scan(context, request.source(), TemporaryContainerResolver.TYPES,
                1_000_000, true);
        if (!scan.succeeded()) throw new IllegalStateException(scan.message());
        return scan.containers();
    }

    private void skip(ContainerTarget target, String reason) {
        skipped.add(target.position());
        context.workspace().recordAnomaly(target.position(), labels.source() + "盘点", "未核对来源箱，" + reason);
    }

    private static boolean pending(TaskModuleResult result) {
        return result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING;
    }

    @Override
    public void requestStop() {
        stopping = true;
        if (round != null) round.requestStop();
    }

    private TaskModuleResult settleStop() {
        TaskModuleExecutor active = stocktake == null ? survey : stocktake;
        if (active != null && !stopSent) {
            active.requestStop();
            stopSent = true;
        }
        if (active != null && !active.safeToStop()) {
            var result = active.tick();
            if (pending(result)) return result;
            if (!result.unconfirmed().isEmpty()) return terminal = preparationFailed(result);
        }
        if (round != null) return terminal = round.finish(labels.operation() + "已停止", Map.of(), false);
        return terminal = TaskModuleResult.succeeded(labels.operation() + "已停止，尚未搬运物品");
    }

    @Override
    public boolean safeToStop() { return terminal != null; }

    @Override
    public void cancel() {
        requestStop();
        if (survey != null) survey.cancel();
        if (stocktake != null) stocktake.cancel();
    }
}
