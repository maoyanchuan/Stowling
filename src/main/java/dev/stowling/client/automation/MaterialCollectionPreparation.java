package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.MaterialBatch;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.v2.model.MaterialRequirements.DeliveryMode;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

/** Prepares one run up to (but excluding) its first withdrawal. */
final class MaterialCollectionPreparation implements TaskModuleExecutor {
    record Result(List<ResourceReference> sources, List<ContainerTarget> destinations,
            List<ContainerTarget> deliveryArea, DeliveryMode mode,
            Map<String, Integer> required, Map<String, Integer> existing,
            Map<String, Integer> remaining, boolean boxedDelivery, boolean singleMaterialBoxes) {
        ResourceReference source() { return sources.isEmpty() ? null : sources.getFirst(); }
    }

    @FunctionalInterface
    interface RegionScan {
        CompletableFuture<WorldScanResult> scan(String dimension, AreaBounds area,
                WorldScanModule.Targets targets);
    }

    private static final WorldScanModule.Targets CONTAINERS =
            new WorldScanModule.Targets(TemporaryContainerResolver.TYPES, Set.of(), false);
    private static final String SELECT_SOURCE = "请选择取货分类区或区域";

    private final TaskExecutionContext context;
    private final Map<String, String> parameters;
    private final String dimension;
    private final RegionScan scanner;
    private final Supplier<List<BlockPosition>> emptyBoxPoints;
    private final Supplier<WarehouseModule> warehouse;
    private Map<String, Integer> required;
    private List<ResourceReference> sources = List.of();
    private List<ContainerTarget> destinations = List.of();
    private CompletableFuture<WorldScanResult> scan;
    private WarehouseModule.Stocktake stocktake;
    private TaskModuleResult terminal;
    private Result result;
    private String stopReason;
    private DeliveryMode mode;
    private int waitingTicks;
    boolean waitingForSpace() { return waitingTicks > 0; }
    private boolean checkedDestinations;
    private boolean resuming;
    static final String WAIT_FOR_SPACE = "独立交付已暂停，请清空交付箱，约 30 秒后自动复查";

    static MaterialCollectionPreparation create(Minecraft minecraft, TaskExecutionContext context,
            TaskStep step, WarehouseLocations locations) {
        String dimension = minecraft.level == null ? null
                : minecraft.level.dimension().identifier().toString();
        return new MaterialCollectionPreparation(context, step.parameters(), dimension,
                new WorldScanModule(minecraft)::scan,
                () -> locations.taskStorage(context).emptyBoxContainers(),
                () -> context.storageAutomation().warehouseManagement(context));
    }

    MaterialCollectionPreparation(TaskExecutionContext context, Map<String, String> parameters,
            String dimension, RegionScan scanner, Supplier<List<BlockPosition>> emptyBoxPoints,
            Supplier<WarehouseModule> warehouse) {
        this.context = context;
        this.parameters = Map.copyOf(parameters);
        this.dimension = dimension;
        this.scanner = scanner;
        this.emptyBoxPoints = emptyBoxPoints;
        this.warehouse = warehouse;
    }

    /** Only available after SUCCEEDED. An empty remaining map completes the material task. */
    Result result() {
        if (result == null) throw new IllegalStateException("尚无已确认的材料盘点结果");
        return result;
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        try {
            if (required == null) {
                mode = MaterialRequirements.deliveryMode(parameters);
                required = requirements(parameters);
                MaterialBatch.of(context.workspace().progress()).begin(dimension, required);
                if (required.isEmpty()) return finish(Map.of());
                sources = MaterialRequirements.sources(parameters);
                if (sources.isEmpty() || sources.stream().anyMatch(ref -> ref.type() == ResourceType.FOLDER)) {
                    return fail(SELECT_SOURCE);
                }
                if (dimension == null) return fail("请先进入交付容器所在维度");
                resolveDestination();
            }
            if (scan != null) {
                if (!scan.isDone()) return TaskModuleResult.waiting("正在扫描交付区域");
                var observed = scan.join();
                scan = null;
                if (!observed.succeeded()) return fail(observed.error());
                destinations = containers(observed, Set.copyOf(emptyBoxPoints.get()));
                if (destinations.isEmpty()) return fail("交付区域没有可用的箱子或木桶");
            }
            if (stopReason == null && !context.navigation().isInDimension(dimension)) {
                stop("已离开材料收集所在维度");
                if (terminal != null) return terminal;
            }
            if (!checkedDestinations) {
                var workspace = context.workspace();
                var delivered = MaterialBatch.of(workspace.progress()).byPosition(workspace.progress());
                var missing = new java.util.LinkedHashSet<>(delivered.keySet());
                destinations.forEach(t -> missing.remove(workspace.warehouse().position(t)));
                if (!missing.isEmpty()) return fail("交付箱已消失，请核对 " + missing);
                resuming = !delivered.isEmpty();
                checkedDestinations = true;
            }
            if (mode == DeliveryMode.APPEND && !resuming) return finish(priorDeliveries());
            if (waitingTicks > 0) {
                waitingTicks--;
                return TaskModuleResult.waiting(WAIT_FOR_SPACE);
            }
            TaskModuleResult progress;
            if (stocktake == null) {
                stocktake = warehouse.get().forUse(WarehouseModule.ItemUse.MATERIAL)
                        .stocktake(destinations);
                progress = stocktake.start();
            } else {
                progress = stocktake.tick();
            }
            return switch (progress.state()) {
                case RUNNING, WAITING -> progress;
                case SUCCEEDED -> stopReason == null
                        ? finish(mode == DeliveryMode.TOP_UP ? stocktake.totals() : priorDeliveries()) : fail(stopReason);
                case FAILED -> terminal = progress;
                case SKIPPED -> fail(progress.message());
            };
        } catch (RuntimeException failure) {
            return fail(failure.getMessage() == null ? "材料盘点失败" : failure.getMessage());
        }
    }

    private static Map<String, Integer> requirements(Map<String, String> parameters) {
        var options = new LinkedHashMap<>(parameters);
        options.put(MaterialRequirements.COLLECT_SHULKER_BOXES, "false");
        var items = new LinkedHashMap<>(MaterialRequirements.forCollection(options));
        Integer water = items.remove(MaterialRequirements.WATER_BOTTLE);
        if (water != null) {
            try {
                items.merge("minecraft:potion", water, Math::addExact);
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("合并后的药水数量过大", overflow);
            }
        }
        return Collections.unmodifiableMap(items);
    }

    private void resolveDestination() {
        var encoded = parameters.get("targetRef");
        if (encoded == null) throw new IllegalArgumentException("请选择材料交付位置");
        var ref = ResourceReference.parse(encoded);
        if (ref.type() == ResourceType.COORDINATE) {
            var point = context.coordinates().get(ref.uuid());
            if (point == null) throw new IllegalArgumentException("交付坐标不存在");
            if (point.dimension() != null && !point.dimension().equals(dimension)) {
                throw new IllegalArgumentException("请先进入交付容器所在维度");
            }
            var target = new ContainerTarget(new BlockPosition(point.x(), point.y(), point.z()), "container");
            var stock = context.workspace().warehouse();
            var delivery = stock.position(target);
            if (emptyBoxPoints.get().stream().anyMatch(p ->
                    delivery.equals(stock.position(new ContainerTarget(p, "container"))))) {
                throw new IllegalArgumentException("交付箱与空盒仓库重叠，请更换交付位置");
            }
            destinations = List.of(target);
        } else if (ref.type() == ResourceType.REGION) {
            var region = context.regions().get(ref.uuid());
            if (region == null) throw new IllegalArgumentException("交付区域不存在");
            scan = scanRegion(scanner, dimension, region);
        } else {
            throw new IllegalArgumentException("材料交付位置必须是点位或普通区域");
        }
    }

    static CompletableFuture<WorldScanResult> scanRegion(RegionScan scanner, String dimension,
            RegionDefinition region) {
        var area = new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ());
        return scanner.scan(dimension, area, CONTAINERS);
    }

    static List<ContainerTarget> containers(WorldScanResult observed, Set<BlockPosition> excluded) {
        if (!observed.succeeded()) throw new IllegalStateException(observed.error());
        return ContainerTarget.distinct(observed.blocks().stream().map(hit ->
                new ContainerTarget(position(hit.position()), hit.type(), null, null,
                        hit.partner() == null ? null : position(hit.partner())))
                .filter(target -> target.entrances().stream().noneMatch(excluded::contains)).toList());
    }

    private static BlockPosition position(BlockPos p) {
        return new BlockPosition(p.getX(), p.getY(), p.getZ());
    }

    private Map<String, Integer> priorDeliveries() {
        return MaterialBatch.of(context.workspace().progress()).delivered(context.workspace(), destinations);
    }

    private boolean eligible(ContainerTarget target) {
        var stock = context.workspace().warehouse();
        var delivered = context.workspace().progress().deliveredTo(stock.position(target));
        return stock.contents(target).filter(items -> CheckedDeposit.accepts(items, delivered)).isPresent();
    }

    private TaskModuleResult finish(Map<String, Integer> totals) {
        var existing = new LinkedHashMap<String, Integer>();
        var remaining = new LinkedHashMap<String, Integer>();
        required.forEach((id, wanted) -> {
            int count = totals.getOrDefault(id, 0);
            existing.put(id, count);
            if (count < wanted) remaining.put(id, wanted - count);
        });
        boolean boxed = Boolean.parseBoolean(parameters.get(MaterialRequirements.BOXED_DELIVERY));
        var allowed = destinations;
        if (resuming && mode == DeliveryMode.INDEPENDENT) {
            var workspace = context.workspace();
            for (var target : destinations) {
                var position = workspace.warehouse().position(target);
                var expected = workspace.progress().deliveredTo(position);
                if (expected.isEmpty()) continue;
                var actual = workspace.warehouse().contents(target).orElseThrow();
                if (!expected.equals(actual)) {
                    workspace.recordAnomaly(null, "交付复查", position + (eligible(target)
                            ? " 材料减少，按已交付数量继续，不重复补交"
                            : " 混入其他货物或数量增加，本次跳过该箱"));
                }
            }
        }
        if (mode == DeliveryMode.INDEPENDENT) {
            allowed = destinations.stream().filter(this::eligible).toList();
            if (allowed.isEmpty() && !remaining.isEmpty()) {
                stocktake = null;
                waitingTicks = 600;
                return TaskModuleResult.waiting(WAIT_FOR_SPACE);
            }
        }
        MaterialBatch.of(context.workspace().progress()).plan(context.workspace(), destinations,
                mode == DeliveryMode.TOP_UP ? existing : Map.of());
        result = new Result(sources, allowed, destinations, mode, required, Collections.unmodifiableMap(existing),
                Collections.unmodifiableMap(remaining), boxed, boxed && Boolean.parseBoolean(
                        parameters.get(MaterialRequirements.SINGLE_MATERIAL_BOXES)));
        String message = remaining.isEmpty() ? "交付箱已备齐材料，已完成" : "交付箱盘点完成，仍需补齐材料";
        return terminal = TaskModuleResult.succeeded(required.isEmpty() ? "无需收集、已完成" : message);
    }

    private TaskModuleResult fail(String reason) {
        return terminal = TaskModuleResult.failed(reason);
    }

    private void stop(String reason) {
        if (terminal != null || stopReason != null) return;
        stopReason = reason;
        if (stocktake == null) fail(reason);
        else stocktake.requestStop();
    }

    @Override
    public void requestStop() {
        stop("已取消材料盘点");
    }

    @Override
    public boolean safeToStop() {
        return terminal != null || stocktake == null || stocktake.safeToStop();
    }

    @Override
    public void cancel() {
        requestStop();
    }
}
