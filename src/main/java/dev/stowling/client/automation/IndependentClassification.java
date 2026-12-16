package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryRuleResult;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.ClassificationRouting;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.modules.*;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;

/** Independent task. All operations run on the client thread, one warehouse or sample visit at a time. */
final class IndependentClassification implements TaskModuleExecutor.Yieldable {
    record Plan(Map<ContainerTarget, ClassificationManifest> source, ClassificationBatch backpack,
            Map<UUID, CategoryRuleResult> zones, boolean preprocessSourceBoxes) {}

    private final Minecraft client;
    private final TaskExecutionContext context;
    private final TaskStep step;
    private final ResourceReference sourceRef;
    private final ClassificationRouting routing;
    private final MinecraftWarehouseManagement warehouses;
    private final MinecraftContainerModule containers;
    private final ShulkerOperationsPort boxes;
    private final java.util.function.Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> placement;
    private final WorldScanModule scanner;
    private final String dimension;
    private final ArrayDeque<ResourceReference> remainingZones;
    private Map<ContainerTarget, ClassificationManifest> source;
    private final Map<UUID, CategoryRuleResult> zones = new LinkedHashMap<>();
    private List<ContainerTarget> candidates;
    private WarehouseModule.Stocktake stocktake;
    private ClassificationZoneSurvey survey;
    private final ArrayDeque<ContainerTarget> samples = new ArrayDeque<>();
    private WarehouseVisit visit;
    private MinecraftContainerModule.StorageRequest sampleRead;
    private boolean stopping;
    private boolean stopSent;
    private boolean refreshingSources;
    private final Set<BlockPosition> skipped = new LinkedHashSet<>();
    private TaskModuleResult terminal;
    private ClassificationRound round;

    public void requestYield(boolean immediate) {
        if (round != null) round.requestYield();
    }
    public boolean yielded() { return round != null && round.yielded(); }

    public void resumeAfterFood() {
        if (!yielded()) return;
        if (round.sourcesChangedDuringPause()) resumeTurn();
        else round.resumeTurn();
    }

    public void resumeTurn() {
        if (!yielded()) return;
        round.resumeTurn();
        refreshingSources = true;
        candidates = null;
        skipped.clear();
    }

    IndependentClassification(Minecraft client, TaskExecutionContext context, TaskStep step, ClassificationRouting routing,
            MinecraftWarehouseManagement warehouses, MinecraftContainerModule containers,
            ShulkerOperationsPort boxes,
            java.util.function.Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> placement) {
        this.client = client;
        this.context = context;
        this.step = step;
        sourceRef = ResourceReference.parse(step.parameters().get(ConfigValidator.CACHE_LOCATION_REF));
        this.routing = routing;
        this.warehouses = warehouses;
        this.containers = containers;
        this.boxes = boxes;
        this.placement = placement;
        scanner = new WorldScanModule(client);
        dimension = client.level == null ? null : client.level.dimension().identifier().toString();
        remainingZones = new ArrayDeque<>(ContainerCacheRefresh.readTargets(step.parameters()));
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
            String reason = failure.getMessage() == null ? "分类执行失败" : failure.getMessage();
            return terminal = round == null ? TaskModuleResult.failed(reason) : round.finish(reason, Map.of(), true);
        }
    }

    private TaskModuleResult advance() {
        if (round != null && !refreshingSources) {
            if (!context.navigation().isInDimension(dimension)) {
                return terminal = round.finish("已离开分类任务所在维度", Map.of(), true);
            }
            var result = round.tick();
            if (!pending(result)) terminal = result;
            return result;
        }
        if (stopping) return settleStop();
        if (dimension == null || !context.navigation().isInDimension(dimension)) {
            cancel();
            return terminal = preparationFailed(TaskModuleResult.failed("已离开分类任务所在维度"));
        }
        if (candidates == null) {
            candidates = sourceContainers();
            stocktake = context.storageAutomation().warehouseManagement(context).stocktakeBestEffort(candidates);
        }
        if (stocktake != null) {
            var result = stocktake.tick();
            if (pending(result)) return result;
            if (!result.unconfirmed().isEmpty() || stocktake.cancelled()
                    || result.state() == TaskModuleState.FAILED && !stocktake.hasFailures()) {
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
                warehouses.lastSlotRead(context, target).ifPresentOrElse(
                        snapshot -> source.put(target, ClassificationManifest.from(snapshot)),
                        () -> skip(target, "缺少本轮表层盘点明细"));
            }
            stocktake = null;
        }
        if (!remainingZones.isEmpty()) return surveyNext();
        var backpack = ClassificationBatch.inspect(context);
        var plan = new Plan(java.util.Collections.unmodifiableMap(source), backpack,
                java.util.Collections.unmodifiableMap(zones),
                Boolean.parseBoolean(step.parameters().get("sourceBoxPreprocessingEnabled")));
        if (refreshingSources) {
            round.applyStocktake(plan, skipped);
            refreshingSources = false;
            return TaskModuleResult.running("待分类区已重新盘点，继续分类");
        }
        var destination = context.workspace().cleanupPolicy().destinationRef();
        var interruption = destination == null || destination.equals(sourceRef.encode())
                ? null : ResourceReference.parse(destination);
        round = new ClassificationRound(client, context, plan, routing, interruption,
                warehouses, containers, boxes, placement, skipped);
        return TaskModuleResult.running("盘点完成，准备认领本轮分类货");
    }

    private TaskModuleResult preparationFailed(TaskModuleResult result) {
        return round == null ? result : round.finish(result.message(), result.unconfirmed(), true);
    }

    private List<ContainerTarget> sourceContainers() {
        var locations = List.of(sourceRef);
        if (sourceRef.type() == ResourceType.WAREHOUSE) {
            var warehouse = context.warehouses().get(sourceRef.uuid());
            if (warehouse == null) throw new IllegalArgumentException("待分类仓库不存在");
            locations = warehouse.members().stream().map(ResourceReference::parse).toList();
        }
        var targets = new java.util.ArrayList<ContainerTarget>();
        var types = new WorldScanModule.Targets(TemporaryContainerResolver.TYPES, java.util.Set.of(), false);
        for (var location : locations) {
            AreaBounds bounds;
            if (location.type() == ResourceType.REGION) {
                var area = context.regions().get(location.uuid());
                if (area == null) throw new IllegalArgumentException("待分类区域不存在");
                bounds = new AreaBounds(area.firstX(), area.firstY(), area.firstZ(),
                        area.secondX(), area.secondY(), area.secondZ());
            } else {
                var point = context.coordinates().get(location.uuid());
                if (point == null) throw new IllegalArgumentException("待分类容器坐标不存在");
                if (!CacheLocations.inCurrentDimension(context, point)) continue;
                bounds = new AreaBounds(point.x(), point.y(), point.z(), point.x(), point.y(), point.z());
            }
            var result = scanner.scan(dimension, bounds, types).join();
            targets.addAll(MaterialCollectionPreparation.containers(result, java.util.Set.of()));
        }
        if (targets.isEmpty() && sourceRef.type() != ResourceType.REGION) {
            throw new IllegalStateException("待分类来源在当前维度没有可用容器");
        }
        return ContainerTarget.distinct(targets);
    }

    private void skip(ContainerTarget target, String reason) {
        skipped.add(target.position());
        context.workspace().recordAnomaly(target.position(), "待分类区盘点", "未核对来源箱，" + reason);
    }

    private TaskModuleResult surveyNext() {
        var ref = remainingZones.element();
        if (survey == null) {
            var zone = context.categoryZones().get(ref.uuid());
            if (zone == null) return terminal = TaskModuleResult.failed("引用的分类区不存在");
            survey = new ClassificationZoneSurvey(scanner::scan, zone, dimension, client.level.getMinY(), client.level.getMaxY());
            samples.addAll(survey.samples());
        }
        if (!samples.isEmpty()) {
            var target = samples.element();
            if (visit == null) {
                visit = new WarehouseVisit(context.navigation(), target, () -> {
                    sampleRead = containers.interact(context, target, new ContainerInteraction(
                            ContainerInteraction.Operation.OPEN, ResourceReference.output("marker"), "", 0));
                    return sampleRead;
                });
            }
            var result = visit.tick();
            if (pending(result)) return result;
            if (result.state() != TaskModuleState.SUCCEEDED) return terminal = result;
            if (!sampleRead.hasFinalObservation()) return terminal = TaskModuleResult.failed("未取得样品箱表层明细");
            survey.recordSample(target, sampleRead.contents().stream().filter(stack -> !stack.isEmpty())
                    .map(MinecraftItemIdentity::base).distinct().toList());
            visit = null;
            sampleRead = null;
            samples.remove();
            return TaskModuleResult.running("已读取样品箱 " + target.position());
        }
        zones.put(ref.uuid(), survey.resolve());
        remainingZones.remove();
        survey = null;
        return TaskModuleResult.running("已识别分类区");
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
        TaskModuleExecutor active = visit != null ? visit : stocktake;
        if (active != null && !stopSent) {
            active.requestStop();
            stopSent = true;
        }
        if (active != null && !active.safeToStop()) {
            var result = active.tick();
            if (pending(result)) return result;
            if (!result.unconfirmed().isEmpty()) return terminal = preparationFailed(result);
        }
        if (round != null) return terminal = round.finish("分类已停止", Map.of(), false);
        return terminal = TaskModuleResult.succeeded("分类已停止，尚未搬运物品");
    }

    @Override
    public boolean safeToStop() { return terminal != null; }

    @Override
    public void cancel() {
        requestStop();
        if (visit != null) visit.cancel();
        if (stocktake != null) stocktake.cancel();
    }
}
