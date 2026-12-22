package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.DyeColor;

/** Scans a whole selection before handing its physical containers to the warehouse. */
final class ContainerInventoryRefresh implements TaskModuleExecutor.Yieldable {
    interface Scanner {
        CompletableFuture<WorldScanResult> scan(String dimension, AreaBounds area, WorldScanModule.Targets types);
    }

    private record Section(AreaBounds area, CategoryBindingDefinition binding) {}

    private static final WorldScanModule.Targets TYPES = containerTypes();
    private static final int MAX_SECTIONS_PER_TICK = 64;
    private static final long SCAN_BUDGET_NANOS = 2_000_000L;
    private final TaskExecutionContext context;
    private final Iterator<ResourceReference> selections;
    private final String currentDimension;
    private final Scanner scanner;
    private final WarehouseModule warehouse;
    private final LongSupplier nanoTime;
    private final Set<BlockPosition> visited = new HashSet<>();
    private final ArrayDeque<Section> sections = new ArrayDeque<>();
    private final Map<BlockPosition, ContainerTarget> candidates = new LinkedHashMap<>();
    private final List<String> issues = new ArrayList<>();
    private List<AreaBounds> markers = List.of();
    private String name;
    private String dimension;
    private boolean warehouseSelection;
    private CompletableFuture<WorldScanResult> scan;
    private WarehouseModule.Stocktake stocktake;
    private int areaTotal;
    private final boolean smart;
    private final Map<BlockPosition, ContainerTarget> due = new LinkedHashMap<>();
    private int skippedSections;
    private int reused;
    private int refreshed;
    private int skippedAreas;
    private int skippedContainers;
    private boolean stopping;
    private boolean yielding;
    private boolean paused;
    private boolean draining;
    private final Map<BlockPosition, dev.stowling.automation.ContainerStockSnapshot> previous = new LinkedHashMap<>();

    public void requestYield(boolean immediate) {
        // A queued task can already be waiting when this turn starts. Let an async
        // section scan finish so resuming never cancels the same scan on every turn.
        if (stopping || yielding || !immediate && scan != null) return;
        yielding = true;
        if (immediate && stocktake != null && !stocktake.safeToStop()) {
            draining = true;
            stocktake.requestStop();
        }
    }

    public boolean yielded() { return paused; }

    public void resumeTurn() {
        yielding = paused = false;
        if (stocktake == null && !candidates.isEmpty() && sections.isEmpty()) beginStocktake();
    }

    private void beginStocktake() {
        previous.clear();
        candidates.forEach((pos, target) -> previous.put(pos,
                context.workspace().warehouse().lastSlotRead(target).orElse(null)));
        stocktake = warehouse.stocktakeBestEffort(List.copyOf(candidates.values()));
    }
    private TaskModuleResult terminal;

    ContainerInventoryRefresh(TaskExecutionContext context, List<ResourceReference> selections,
            String currentDimension, Scanner scanner, WarehouseModule warehouse) {
        this(context, selections, currentDimension, scanner, warehouse, System::nanoTime, false);
    }

    ContainerInventoryRefresh(TaskExecutionContext context, List<ResourceReference> selections,
            String currentDimension, Scanner scanner, WarehouseModule warehouse, LongSupplier nanoTime, boolean smart) {
        this.smart = smart;
        this.context = context;
        this.selections = selections.iterator();
        this.currentDimension = currentDimension;
        this.scanner = scanner;
        this.warehouse = warehouse;
        this.nanoTime = nanoTime;
    }

    private static WorldScanModule.Targets containerTypes() {
        var types = new HashSet<>(Set.of("minecraft:chest", "minecraft:barrel", "minecraft:shulker_box"));
        for (var color : DyeColor.values()) types.add("minecraft:" + color.getName() + "_shulker_box");
        return new WorldScanModule.Targets(types, Set.of(), false);
    }

    @Override
    public TaskModuleResult start() {
        if (!selections.hasNext()) return terminal = TaskModuleResult.failed("未选择需要刷新的区域、仓库或分类区");
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (yielding && !stopping && !draining && (stocktake == null || stocktake.safeToStop())) {
            if (scan != null) {
                scan.cancel(false);
                scan = null;
            }
            paused = true;
            return TaskModuleResult.waiting("已暂停盘点，保留已刷新记录");
        }
        if (stocktake != null) return pollStocktake();
        if (stopping) return finish();
        if (sections.isEmpty()) {
            if (!selections.hasNext()) {
                if (due.isEmpty()) return finish();
                name = "自适应缓存";
                candidates.putAll(due);
                due.clear();
                areaTotal = candidates.size();
                beginStocktake();
                return TaskModuleResult.running(areaProgress());
            }
            return select(selections.next());
        }
        long started = nanoTime.getAsLong();
        for (int i = 0; i < MAX_SECTIONS_PER_TICK; i++) {
            var section = sections.element();
            WorldScanResult result;
            try {
                if (scan == null) scan = scanner.scan(dimension, section.area(), TYPES);
                if (stopping) {
                    scan.cancel(false);
                    return finish();
                }
                result = scan.getNow(null);
            } catch (RuntimeException failure) {
                var cause = failure instanceof CompletionException && failure.getCause() != null
                        ? failure.getCause() : failure;
                result = WorldScanResult.failure(cause.getMessage() == null ? cause.toString() : cause.getMessage());
            }
            if (result == null) return TaskModuleResult.waiting(areaLabel());
            scan = null;
            if (!result.succeeded()) {
                if (!warehouseSelection && (!smart || section.binding() == null)) return skipArea(result.error());
                skippedSections++;
                issues.add("「" + name + "」储存区 " + section.area() + " " + result.error());
            } else {
                collect(result, section.binding());
            }
            sections.remove();
            if (sections.isEmpty() || nanoTime.getAsLong() - started >= SCAN_BUDGET_NANOS) break;
        }
        if (sections.isEmpty()) {
            visited.addAll(candidates.keySet());
            if (smart) {
                var pending = warehouse.dueForRefresh(List.copyOf(candidates.values()));
                reused += candidates.size() - pending.size();
                for (var target : pending) due.put(target.physicalPosition(), target);
                candidates.clear();
                return TaskModuleResult.running("待刷新 " + due.size() + " 箱，沿用 " + reused + " 箱");
            }
            areaTotal = candidates.size();
            beginStocktake();
            return TaskModuleResult.running(areaProgress());
        }
        return TaskModuleResult.running(areaLabel());
    }

    private TaskModuleResult select(ResourceReference ref) {
        name = ref.encode();
        dimension = currentDimension;
        markers = List.of();
        warehouseSelection = ref.type() == ResourceType.WAREHOUSE;
        if (ref.type() == ResourceType.REGION) {
            var region = context.regions().get(ref.uuid());
            if (region == null) return skipArea("区域不存在");
            name = region.name();
            sections.add(regionSection(region));
        } else if (warehouseSelection) {
            var saved = context.warehouses().get(ref.uuid());
            if (saved == null) return skipArea("仓库不存在");
            name = saved.name();
            for (var member : saved.members()) {
                var location = ResourceReference.parse(member);
                if (location.type() == ResourceType.REGION) {
                    var region = context.regions().get(location.uuid());
                    if (region == null) return skipArea("成员区域不存在：" + member);
                    sections.add(regionSection(region));
                } else {
                    var point = context.coordinates().get(location.uuid());
                    if (point == null) return skipArea("成员点位不存在：" + member);
                    if (point.dimension() != null && !point.dimension().equals(currentDimension)) continue;
                    sections.add(new Section(new AreaBounds(point.x(), point.y(), point.z(),
                            point.x(), point.y(), point.z()), null));
                }
            }
            if (sections.isEmpty()) return skipArea("当前维度没有仓库成员");
        } else {
            var zone = context.categoryZones().get(ref.uuid());
            if (zone == null) return skipArea("分类区不存在");
            name = zone.name();
            if (zone.scan() != null) dimension = zone.scan().dimension();
            markers = zone.bindings().stream().map(CategoryBindingDefinition::markerArea).distinct().toList();
            for (var binding : zone.bindings()) sections.add(new Section(binding.storageArea(), binding));
        }
        return TaskModuleResult.running(areaLabel());
    }

    private static Section regionSection(RegionDefinition region) {
        return new Section(new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ()), null);
    }

    private void collect(WorldScanResult result, CategoryBindingDefinition binding) {
        for (var hit : result.blocks()) {
            var target = new ContainerTarget(position(hit.position()), hit.type(), null, null,
                    hit.partner() == null ? null : position(hit.partner()));
            var key = target.physicalPosition();
            if (visited.contains(key) || target.entrances().stream()
                    .anyMatch(p -> markers.stream().anyMatch(area -> area.contains(p)))) continue;
            var existing = candidates.get(key);
            if (existing != null && existing.classificationStanding()) continue;
            var standing = standingArea(target, binding);
            if (standing != null) {
                target = target.withStandingArea(standing, binding.storagePolicy()).forClassificationStanding();
            }
            if (existing == null || standing != null) candidates.put(key, target);
        }
    }

    private static AreaBounds standingArea(ContainerTarget target, CategoryBindingDefinition binding) {
        if (binding == null || !binding.standingPlan().enabled()) return null;
        for (var point : binding.standingPlan().points()) {
            if (point.usesSubregions() && target.entrances().stream().noneMatch(point.storageArea()::contains)) {
                continue;
            }
            var feet = point.feetArea();
            var legacy = binding.standingArea();
            // Old whole-binding plans store one point at the first corner of the saved range.
            if (!point.usesSubregions() && legacy != null && legacy.firstX() == feet.firstX()
                    && legacy.firstY() == feet.firstY() && legacy.firstZ() == feet.firstZ()) return legacy;
            return feet;
        }
        return null;
    }

    private static BlockPosition position(BlockPos p) {
        return new BlockPosition(p.getX(), p.getY(), p.getZ());
    }

    private TaskModuleResult skipArea(String reason) {
        String detail = "「" + name + "」" + reason;
        issues.add(detail);
        skippedAreas++;
        sections.clear();
        candidates.clear();
        scan = null;
        return TaskModuleResult.running("已跳过" + detail);
    }

    private String areaLabel() {
        return "刷新「" + name + "」";
    }

    private String areaProgress() {
        // After a yield, candidates contains only the remaining part of this area.
        int processed = areaTotal - candidates.size() + stocktake.successfulCount() + stocktake.failures().size();
        return areaLabel() + " " + processed + "/" + areaTotal;
    }

    private TaskModuleResult pollStocktake() {
        var result = stocktake.tick();
        String progress = areaProgress();
        if (result.state() == TaskModuleState.WAITING) return TaskModuleResult.waiting(progress);
        if (result.state() == TaskModuleState.RUNNING) {
            return result.message().startsWith("已跳过容器 ") ? result : TaskModuleResult.running(progress);
        }
        refreshed += stocktake.successfulCount();
        if (stocktake.successfulCount() > 0) {
            dev.stowling.v2.runtime.TaskTrace.milestone("「" + name + "」已刷新 " + stocktake.successfulCount() + " 个容器");
        }
        for (var failure : stocktake.failures()) {
            candidates.remove(failure.target().physicalPosition());
            var p = failure.target().position();
            issues.add("「" + name + "」(" + p.x() + ", " + p.y() + ", " + p.z() + ") " + failure.reason());
            skippedContainers++;
        }
        stocktake = null;
        if (draining && !stopping) {
            // The warehouse publishes a fresh slot snapshot for each confirmed read.
            candidates.entrySet().removeIf(e -> context.workspace().warehouse().lastSlotRead(e.getValue())
                    .filter(snapshot -> snapshot != previous.get(e.getKey())).isPresent());
            draining = false;
        } else candidates.clear();
        previous.clear();
        return stopping ? finish() : TaskModuleResult.running(progress);
    }

    private TaskModuleResult finish() {
        String summary = "已刷新 " + refreshed + " 个容器";
        if (smart) summary += "，沿用 " + reused + " 个近期记录";
        if (skippedSections > 0) summary += "，未扫描 " + skippedSections + " 片储存区";
        if (!issues.isEmpty()) {
            summary += "，跳过 " + skippedAreas + " 个区域、" + skippedContainers + " 个容器。"
                    + String.join("；", issues);
        } else if (!stopping && refreshed == 0 && reused == 0) {
            summary += "，范围内无符合条件的容器";
        }
        if (stopping) return terminal = TaskModuleResult.succeeded("已取消，" + summary);
        return terminal = refreshed == 0 && !issues.isEmpty()
                ? TaskModuleResult.failed(summary) : TaskModuleResult.succeeded(summary);
    }

    @Override
    public void requestStop() {
        if (stopping) return;
        stopping = true;
        if (stocktake != null) stocktake.requestStop();
        if (scan != null) scan.cancel(false);
    }

    @Override
    public boolean safeToStop() {
        return !stopping || terminal != null;
    }

    @Override
    public void cancel() {
        requestStop();
    }
}
