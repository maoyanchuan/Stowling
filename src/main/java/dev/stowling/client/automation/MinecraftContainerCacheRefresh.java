package dev.stowling.client.automation;

import dev.stowling.automation.CoordinateMovement;
import dev.stowling.automation.ContainerInspectionResult;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryStandingSubregions;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.runtime.TaskTrace;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

/** Legacy sample reads for the classification task. */
final class MinecraftContainerCacheRefresh implements TaskModuleExecutor {
    private static final int CHUNK_TIMEOUT_TICKS = 2400;

    private final RefreshWorld world;
    private final TaskExecutionContext context;
    private final ContainerCacheRefresh options;
    private final Map<UUID, Map<BlockPosition, Set<String>>> markerReads = new LinkedHashMap<>();
    private final Map<UUID, Set<BlockPosition>> observedMarkers = new LinkedHashMap<>();
    private final Set<BlockPosition> markerPositions = new LinkedHashSet<>();
    private final Set<BlockPosition> visited = new HashSet<>();
    private final Deque<RegionDefinition> chunks = new ArrayDeque<>();
    private final Deque<ContainerTarget> containers = new ArrayDeque<>();

    private List<CategoryBindingDefinition> bindings = List.of();
    private List<CategoryBindingDefinition> markerBindings = List.of();
    private List<AreaBounds> storageAreas = List.of();
    private List<AreaBounds> scanAreas;
    private String scope;
    private final CoordinateMovement travel;
    private BlockPosition travelTarget;
    private int travelTicks;
    private ContainerTarget selected;
    private boolean inspecting;
    private int succeeded;
    private int failures;
    private boolean missingChunks;
    private String firstFailure;
    private TaskModuleResult terminal;
    private boolean stopRequested;

    MinecraftContainerCacheRefresh(Minecraft minecraft, MinecraftContainerRegionScanner scanner,
            TaskExecutionContext context, ContainerCacheRefresh options) {
        this(context, options, new ClientWorld(minecraft, scanner, minecraft.level));
    }

    MinecraftContainerCacheRefresh(TaskExecutionContext context, ContainerCacheRefresh options,
            RefreshWorld world) {
        travel = CoordinateMovement.horizontal(context.navigation());
        this.world = world;
        this.context = context;
        this.options = options;
    }

    @Override
    public TaskModuleResult start() {
        if (!world.available()) {
            return TaskModuleResult.failed("进入游戏世界后才能刷新容器缓存");
        }
        scope = world.scope();
        var target = options.target();
        var zone = context.categoryZones().get(target.uuid());
        bindings = CategoryStandingSubregions.segments(zone,
                context.workspace().classificationTask()).stream()
                .map(CategoryStandingSubregions.Segment::binding).toList();
        storageAreas = bindings.stream().map(CategoryBindingDefinition::storageArea).distinct().toList();
        markerBindings = bindings.stream().filter(binding ->
                ContainerContentsCategoryRule.ID.equals(binding.ruleId())).toList();
        scanAreas = markerBindings.stream().map(CategoryBindingDefinition::markerArea).distinct().toList();
        if (scanAreas.isEmpty()) return TaskModuleResult.succeeded("选区没有需要刷新的容器");
        String name = zone.name();
        var player = world.position();
        scanAreas.stream().flatMap(area -> ContainerCacheRefreshPlan.chunks(
                        target.uuid(), name, area).stream())
                .distinct()
                .sorted(Comparator.comparingDouble(chunk -> {
                    var center = ContainerCacheRefreshPlan.chunkCenter(chunk);
                    return Math.hypot((long) center.x() - player.x(),
                            (long) center.z() - player.z());
                }))
                .forEach(chunks::addLast);
        for (var binding : markerBindings) {
            var cached = context.categoryMarkerCache().contents(binding.id()).orElse(Map.of());
            markerReads.put(binding.id(), new LinkedHashMap<>(cached));
            observedMarkers.put(binding.id(), new HashSet<>());
        }
        return TaskModuleResult.running("准备扫描选区「" + name + "」");
    }

    @Override
    public TaskModuleResult tick() {
        if (stopRequested && terminal == null) {
            cancel();
        }
        if (terminal != null) {
            return terminal;
        }
        if (!world.available()) {
            cancel();
            return TaskModuleResult.failed("游戏世界已断开或切换，刷新已结束");
        }
        if (inspecting) {
            return handleInspection(context.containerInspections().pollInspection());
        }
        if (!containers.isEmpty()) {
            return openNext();
        }
        if (!chunks.isEmpty()) {
            return scanNextChunk();
        }
        return finish();
    }

    private TaskModuleResult scanNextChunk() {
        RegionDefinition chunk = chunks.getFirst();
        BlockPosition center = ContainerCacheRefreshPlan.chunkCenter(chunk);
        if (!world.chunkLoaded(center)) {
            return loadChunk(center);
        }
        return scanChunk(chunk);
    }

    private TaskModuleResult scanChunk(RegionDefinition chunk) {
        stopTravel();
        chunks.remove(chunk);
        var scan = world.scan(chunk, options);
        if (!scan.succeeded()) {
            missingChunks = true;
            reportFailure(ContainerCacheRefreshPlan.chunkCenter(chunk), scan.message());
        } else {
            for (ContainerTarget target : scan.containers()) {
                collectTarget(target);
            }
        }
        return TaskModuleResult.running("已刷新 " + succeeded + " 个容器，待扫描 "
                + chunks.size() + " 片区域");
    }

    private TaskModuleResult loadChunk(BlockPosition center) {
        if (travelTarget == null) {
            travelTarget = center;
            travelTicks = 0;
        } else {
            travelTicks++;
        }
        if (travel.tick(center) == NavigationStatus.FAILED || travelTicks > CHUNK_TIMEOUT_TICKS) {
            return skipChunk(center);
        }
        return TaskModuleResult.waiting("正在前往未加载区块 " + center.x() + ", " + center.z());
    }

    private TaskModuleResult skipChunk(BlockPosition center) {
        stopTravel();
        chunks.removeFirst();
        missingChunks = true;
        reportFailure(center, "区块无法加载");
        return TaskModuleResult.running("已跳过无法加载的区块");
    }

    private void stopTravel() {
        if (travelTarget != null) {
            travel.cancel();
            travelTarget = null;
        }
    }

    private void collectTarget(ContainerTarget found) {
        for (var binding : matchingMarkerBindings(found)) {
            found.entrances().stream().filter(binding.markerArea()::contains)
                    .forEach(observedMarkers.get(binding.id())::add);
        }
        if (!MinecraftContainerRegionScanner.enabledRefreshType(found.type(), options)
                || !ContainerCacheRefreshPlan.markVisited(visited, found)) {
            return;
        }
        ContainerTarget target = ContainerCacheRefreshPlan.preferInside(found, scanAreas);
        for (var binding : bindings) {
            if (context.workspace().classificationTask() && touches(target, List.of(binding.markerArea()))
                    && binding.standingArea() != null) {
                target = target.withStandingArea(binding.standingArea(), binding.storagePolicy());
                break;
            }
        }
        containers.addLast(context.workspace().classificationTask()
                ? target.forClassificationStanding() : target);
    }

    private TaskModuleResult openNext() {
        selected = containers.removeFirst();
        inspecting = true;
        return handleInspection(context.containerInspections().startInspection(selected));
    }

    private TaskModuleResult handleInspection(ContainerInspectionResult result) {
        if (result.state() == ContainerTransferState.PENDING) {
            return TaskModuleResult.waiting("已刷新 " + succeeded + " 个 · " + result.message());
        }
        inspecting = false;
        if (result.state() == ContainerTransferState.FAILED) {
            reportFailure(selected.position(), result.message());
            selected = null;
            return TaskModuleResult.running("开箱失败，继续刷新");
        }
        if (!touches(selected, storageAreas) && touches(selected, scanAreas)) {
            markerPositions.addAll(selected.entrances());
        }
        for (var binding : matchingMarkerBindings(selected)) {
            var entries = markerReads.get(binding.id());
            // A double chest contributes one copy of the contents per binding.
            for (BlockPosition entrance : selected.entrances()) {
                entries.remove(entrance);
            }
            markerPosition(selected, binding).ifPresent(position -> entries.put(position, result.itemIds()));
        }
        succeeded++;
        selected = null;
        return TaskModuleResult.running("已刷新 " + succeeded + " 个容器");
    }

    private List<CategoryBindingDefinition> matchingMarkerBindings(ContainerTarget target) {
        if (!ContainerContentsCategoryRule.CONTAINER_TYPES.contains(target.type())) {
            return List.of();
        }
        return markerBindings.stream()
                .filter(binding -> markerPosition(target, binding).isPresent()).toList();
    }

    private static java.util.Optional<BlockPosition> markerPosition(ContainerTarget target,
            CategoryBindingDefinition binding) {
        return target.entrances().stream().filter(binding.markerArea()::contains)
                .min(Comparator.comparingInt(BlockPosition::x).thenComparingInt(BlockPosition::y)
                        .thenComparingInt(BlockPosition::z));
    }

    private static boolean touches(ContainerTarget target, List<AreaBounds> areas) {
        return target.entrances().stream().anyMatch(position ->
                areas.stream().anyMatch(area -> area.contains(position)));
    }

    private void reportFailure(BlockPosition position, String message) {
        failures++;
        String detail = position + " · " + message;
        if (firstFailure == null) {
            firstFailure = detail;
        }
        TaskTrace.event("ERROR", "refresh.container", detail, 0, false);
    }

    private TaskModuleResult finish() {
        if (!missingChunks) {
            markerReads.forEach((binding, entries) ->
                    entries.keySet().retainAll(observedMarkers.get(binding)));
        }
        context.categoryMarkerCache().updateRefresh(markerReads, scope, markerPositions, Map.of());
        String summary = "已刷新 " + succeeded + " 个容器";
        terminal = failures == 0 ? TaskModuleResult.succeeded(summary)
                : TaskModuleResult.failed(summary + "，" + failures + " 处失败。"
                        + "首个失败位置 " + firstFailure);
        return terminal;
    }

    @Override
    public void requestStop() {
        stopRequested = true;
    }

    @Override
    public boolean safeToStop() {
        return !stopRequested || terminal != null;
    }

    @Override
    public void cancel() {
        stopTravel();
        if (inspecting) context.containerInspections().cancelInspection();
        inspecting = false;
        terminal = TaskModuleResult.succeeded("已停止刷新");
    }

    interface RefreshWorld {
        boolean available();

        BlockPosition position();

        String scope();

        boolean chunkLoaded(BlockPosition center);

        ContainerScanResult scan(RegionDefinition chunk, ContainerCacheRefresh options);
    }

    private record ClientWorld(Minecraft minecraft, MinecraftContainerRegionScanner scanner,
            ClientLevel level) implements RefreshWorld {
        @Override
        public boolean available() {
            return level != null && minecraft.level == level && minecraft.player != null
                    && minecraft.player.isAlive() && minecraft.gameMode != null;
        }

        @Override
        public BlockPosition position() {
            var point = minecraft.player.blockPosition();
            return new BlockPosition(point.getX(), point.getY(), point.getZ());
        }

        @Override
        public String scope() {
            return MinecraftWorldScope.identify(minecraft);
        }

        @Override
        public boolean chunkLoaded(BlockPosition center) {
            return level.hasChunk(center.x() >> 4, center.z() >> 4);
        }

        @Override
        public ContainerScanResult scan(RegionDefinition chunk, ContainerCacheRefresh options) {
            return scanner.scanRefresh(chunk, options);
        }
    }
}
