package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryPositionDraft;
import dev.stowling.v2.model.CategoryStandingPlan;
import dev.stowling.v2.model.CategoryStandingPoint;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.runtime.TaskRunState;
import dev.stowling.v2.runtime.modules.StorageAutomationPort;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import dev.stowling.v2.scan.CategoryScanDefinition;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ContainerInventoryRefreshTest {
    private static final String WORLD = "minecraft:overworld";
    private final List<RegionDefinition> regions = new ArrayList<>();
    private final List<CategoryZoneDefinition> zones = new ArrayList<>();
    private final Map<AreaBounds, WorldScanResult> observations = new HashMap<>();
    private final Map<AreaBounds, CompletableFuture<WorldScanResult>> pendingScans = new HashMap<>();
    private long nanosPerScan;
    private final List<AreaBounds> scanned = new ArrayList<>();
    private final List<String> dimensions = new ArrayList<>();
    private final List<ContainerTarget> opened = new ArrayList<>();
    private final List<String> events = new ArrayList<>();
    private final Set<Integer> blocked = new HashSet<>();
    private final Set<Integer> unreadable = new HashSet<>();
    private final Set<Integer> missingContents = new HashSet<>();
    private Integer walkingTo;
    private Integer waitingForReceipt;
    private int stops;
    private TaskExecutionContext context;
    private TaskRunManager manager;
    private UUID runId;

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
    }

    private static AreaBounds area(int first, int last) {
        return new AreaBounds(first, 64, 0, last, 64, 0);
    }

    private static BlockPosition at(int x) {
        return new BlockPosition(x, 64, 0);
    }

    private String region(String name, int first, int last) {
        var region = new RegionDefinition(UUID.randomUUID(), name, first, 64, 0, last, 64, 0);
        regions.add(region);
        return "region:" + region.id();
    }

    private static WorldScanResult.BlockHit chest(int x, Integer partner) {
        return new WorldScanResult.BlockHit("minecraft:chest", new BlockPos(x, 64, 0), null,
                partner == null ? null : new BlockPos(partner, 64, 0), Map.of());
    }

    private static WorldScanResult.BlockHit single(String id, int x) {
        return new WorldScanResult.BlockHit("minecraft:" + id, new BlockPos(x, 64, 0), null, null, Map.of());
    }

    private void observe(AreaBounds area, WorldScanResult.BlockHit... hits) {
        observations.put(area, new WorldScanResult("", List.of(hits), List.of()));
    }

    @Test
    void cancellingBeforeTheFirstScanReportsZero() {
        start(Map.of("targetRef", region("未开始", 0, 1)));
        manager.cancel(runId);
        var result = finish();
        assertEquals(TaskRunState.CANCELLED, result.state());
        assertEquals("已取消，已刷新 0 个容器", result.message());
        assertTrue(events.isEmpty());
    }

    private CompletableFuture<WorldScanResult> scan(String dimension, AreaBounds area, WorldScanModule.Targets types) {
        var expected = new HashSet<>(Set.of("minecraft:chest", "minecraft:barrel", "minecraft:shulker_box"));
        for (var color : List.of("white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
                "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black")) {
            expected.add("minecraft:" + color + "_shulker_box");
        }
        assertEquals(new WorldScanModule.Targets(expected, Set.of(), false), types);
        scanned.add(area);
        dimensions.add(dimension);
        events.add("scan " + area.firstX());
        if (pendingScans.containsKey(area)) return pendingScans.get(area);
        return CompletableFuture.completedFuture(WORLD.equals(dimension)
                ? observations.get(area) : WorldScanResult.failure("维度不符"));
    }

    private final NavigationPort navigation = new NavigationPort() {
        public NavigationStatus start(BlockPosition target) { throw new AssertionError("意外移动到 " + target); }
        public NavigationStatus status(BlockPosition target) { return NavigationStatus.NAVIGATING; }
        public void cancel() { stops++; }
        public dev.stowling.schedule.StopOutcome requestStop() {
            cancel();
            return dev.stowling.schedule.StopOutcome.CLEAN;
        }
        public boolean isWithinInteractionRange(BlockPosition pos, AreaBounds feet, boolean avoid, boolean designated) {
            assertEquals(feet != null, designated);
            return !blocked.contains(pos.x()) && !Integer.valueOf(pos.x()).equals(walkingTo);
        }
        public NavigationStatus startInteraction(BlockPosition pos, AreaBounds feet) {
            events.add("walk " + pos.x());
            return blocked.contains(pos.x()) ? NavigationStatus.FAILED : NavigationStatus.NAVIGATING;
        }
    };

    private WarehouseModule.StockRead open(ContainerTarget target) {
        int x = target.position().x();
        return new WarehouseModule.StockRead() {
            public TaskModuleResult start() {
                opened.add(target);
                events.add("open " + x);
                if (unreadable.contains(x)) return TaskModuleResult.failed("打不开");
                if (Integer.valueOf(x).equals(waitingForReceipt)) return TaskModuleResult.waiting("等待开箱回执");
                return TaskModuleResult.succeeded("读完");
            }
            public TaskModuleResult tick() { return TaskModuleResult.succeeded("最终回执已读完"); }
            public Optional<ContainerStockSnapshot> snapshot() {
                return missingContents.contains(x) ? Optional.empty() : Optional.of(CacheSnapshot.EMPTY);
            }
            public void cancel() { stops++; }
        };
    }

    private void start(Map<String, String> parameters) {
        start(parameters, List.of(), CoordinateCatalog.EMPTY);
    }

    private void start(Map<String, String> parameters, List<CoordinatePoint> points, CoordinateCatalog catalog) {
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        ports.setStorageAutomation(new StorageAutomationPort() {
            public TaskModuleExecutor refreshContainerCache(TaskExecutionContext ctx, TaskStep step) {
                context = ctx;
                var options = ContainerCacheRefresh.from(step.parameters());
                var warehouse = WarehouseModule.forContext(ctx, (target, request, use) -> open(target));
                return new ContainerInventoryRefresh(ctx, options.targets(), WORLD,
                        ContainerInventoryRefreshTest.this::scan, warehouse, () -> scanned.size() * nanosPerScan, options.smartRefresh());
            }
            public TaskModuleExecutor deposit(TaskExecutionContext ctx, ContainerTarget target, Map<String, Integer> items) {
                throw new AssertionError();
            }
            public TaskModuleExecutor cleanup(TaskExecutionContext ctx) { throw new AssertionError(); }
        });
        manager = new TaskRunManager(navigation, ports);
        var step = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE, parameters);
        var task = new TaskDefinition(UUID.randomUUID(), "刷新缓存", List.of(step));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, points, List.of(task), regions, zones);
        runId = manager.startOnce(task, config.withCoordinateCatalog(catalog)).runId();
    }

    private TaskRunSnapshot finish() {
        for (int i = 0; i < 100 && manager.busy(); i++) manager.tick();
        assertFalse(manager.busy());
        return manager.runs().stream().filter(r -> r.runId().equals(runId)).findFirst().orElseThrow();
    }

    @Test
    void warehouseScansAllMembersBeforeOpeningEachPhysicalChestOnceEvenAfterFailures() {
        var shelf = region("货架", 1, 3);
        var unloaded = region("未加载", 5, 6);
        var half = new CoordinatePoint(UUID.randomUUID(), "另一半", 4, 64, 0);
        var barrel = new CoordinatePoint(UUID.randomUUID(), "木桶", 8, 64, 0, WORLD, 5);
        var nether = new CoordinatePoint(UUID.randomUUID(), "异维度", 9, 64, 0, "minecraft:the_nether", null);
        var id = UUID.randomUUID();
        var catalog = CoordinateCatalog.EMPTY.editWarehouse(id, "材料库", List.of(shelf, unloaded,
                "coordinate:" + half.id(), "coordinate:" + barrel.id(), "coordinate:" + nether.id()));
        observe(area(1, 3), chest(1, null), chest(3, 4));
        observations.put(area(5, 6), WorldScanResult.failure("区块尚未加载"));
        observe(area(4, 4), chest(4, 3));
        observe(area(8, 8), single("barrel", 8));
        unreadable.add(1);
        start(Map.of("targetRef", "warehouse:" + id), List.of(half, barrel, nether), catalog);
        var result = finish();
        assertEquals(TaskRunState.SUCCEEDED, result.state());
        assertTrue(result.message().contains("已刷新 2 个容器"), result.message());
        assertTrue(result.message().contains("区块尚未加载"));
        assertTrue(result.message().contains("打不开"));
        assertEquals(List.of("scan 1", "scan 5", "scan 4", "scan 8", "open 1", "open 3", "open 8"), events);
        assertEquals(List.of(at(3), at(4)), opened.get(1).entrances());
    }

    @Test
    void folderWarehouseAndOverlappingRegionShareOneSmartRefreshAndReuseCount() {
        var shelf = region("货架", 1, 2);
        var half = new CoordinatePoint(UUID.randomUUID(), "另一半", 3, 64, 0);
        var folder = UUID.randomUUID();
        var id = UUID.randomUUID();
        var catalog = CoordinateCatalog.EMPTY.editFolder(folder, "建材")
                .editWarehouse(id, "石材仓", List.of(shelf, "coordinate:" + half.id()))
                .move("warehouse:" + id, folder);
        observe(area(1, 2), chest(1, null), chest(2, 3));
        observe(area(3, 3), chest(3, 2));
        start(Map.of("targetRefs", new Gson().toJson(List.of("folder:" + folder, shelf)),
                "smartRefresh", "true"), List.of(half), catalog);
        manager.tick();
        context.workspace().warehouse().observe(new ContainerTarget(at(1), "minecraft:chest"), CacheSnapshot.EMPTY);
        var result = finish();
        assertEquals("已刷新 1 个容器，沿用 1 个近期记录", result.message());
        assertTrue(scanned.contains(area(3, 3)));
        assertEquals(List.of(at(2)), opened.stream().map(ContainerTarget::physicalPosition).toList());
    }

    @Test
    void smartRefreshKeepsLoadedShelvesWhenAnotherSectionFails() {
        var first = new CategoryBindingDefinition(UUID.randomUUID(), area(0, 0), area(1, 1), "DIRECT_BLOCK_ID");
        var other = new CategoryBindingDefinition(UUID.randomUUID(), area(8, 8), area(9, 9), "DIRECT_BLOCK_ID");
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "材料", List.of(first, other));
        zones.add(zone);
        observe(first.storageArea(), chest(1, null));
        observations.put(other.storageArea(), WorldScanResult.failure("区块尚未加载"));
        start(Map.of("targetRef", "category-zone:" + zone.id(), "smartRefresh", "true"));
        var result = finish();
        assertTrue(result.message().contains("未扫描 1 片储存区"));
        assertEquals(List.of("scan 1", "scan 9", "open 1"), events);
    }

    @Test
    void smartRefreshReusesConfirmedBinsButVisitsUnknownOnes() {
        var ref = region("建材", 1, 2);
        observe(area(1, 2), chest(1, null), chest(2, null));
        start(Map.of("targetRef", ref, "smartRefresh", "true"));
        manager.tick();
        context.workspace().warehouse().observe(new ContainerTarget(at(1), "minecraft:chest"),
                CacheSnapshot.EMPTY);
        var result = finish();
        assertEquals("已刷新 1 个容器，沿用 1 个近期记录", result.message());
        assertEquals(List.of("scan 1", "open 2"), events);
    }

    private List<AreaBounds> startBindingScans(int count) {
        var bindings = new ArrayList<CategoryBindingDefinition>();
        for (int x = 1; x <= count; x++) {
            var storage = area(x, x);
            bindings.add(new CategoryBindingDefinition(UUID.randomUUID(), area(0, 0), storage, "DIRECT_BLOCK_ID"));
            observe(storage, chest(x, null));
        }
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "分类区", bindings);
        zones.add(zone);
        start(Map.of("targetRef", "category-zone:" + zone.id()));
        for (int i = 0; i < 5 && scanned.isEmpty(); i++) manager.tick();
        return bindings.stream().map(CategoryBindingDefinition::storageArea).toList();
    }

    @ParameterizedTest
    @CsvSource({"3, 0, 3", "65, 0, 64", "3, 1000000, 2"})
    void batchesReadyBindingsWithinCountAndTimeLimits(int count, long scanCost, int firstBatch) {
        nanosPerScan = scanCost;
        var areas = startBindingScans(count);
        assertEquals(areas.subList(0, firstBatch), scanned);
        if (firstBatch < count) manager.tick();
        assertEquals(areas, scanned);
        assertTrue(opened.isEmpty());
        manager.tick();
        assertEquals(List.of(at(1)), opened.stream().map(ContainerTarget::position).toList());
        assertEquals(TaskRunState.SUCCEEDED, finish().state());
        assertEquals(areas, scanned);
        assertEquals(areas.stream().map(a -> at(a.firstX())).toList(),
                opened.stream().map(ContainerTarget::position).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pendingBindingIsReusedUntilCompletedOrCancelled(boolean cancel) {
        var pending = new CompletableFuture<WorldScanResult>();
        pendingScans.put(area(2, 2), pending);
        var areas = startBindingScans(3);
        assertEquals(areas.subList(0, 2), scanned);
        manager.tick();
        assertEquals(areas.subList(0, 2), scanned);
        assertTrue(opened.isEmpty());
        if (cancel) {
            manager.cancel(runId);
            var result = finish();
            assertTrue(pending.isCancelled());
            assertEquals(TaskRunState.CANCELLED, result.state());
            assertEquals("已取消，已刷新 0 个容器", result.message());
            assertEquals(areas.subList(0, 2), scanned);
            assertTrue(opened.isEmpty());
        } else {
            pending.complete(observations.get(area(2, 2)));
            manager.tick();
            assertEquals(areas, scanned);
            assertTrue(opened.isEmpty());
            assertEquals(TaskRunState.SUCCEEDED, finish().state());
            assertEquals(List.of(at(1), at(2), at(3)), opened.stream().map(ContainerTarget::position).toList());
        }
    }

    @Test
    void showsOneCounterPerAreaWhileOpeningAndResetsAfterDeduplication() {
        var first = region("石材区", 1, 3);
        var second = region("木材区", 3, 4);
        observe(area(1, 3), chest(1, 2), chest(2, 1), chest(3, null));
        observe(area(3, 4), chest(3, null), chest(4, null));
        waitingForReceipt = 3;
        start(Map.of("targetRefs", new Gson().toJson(List.of(first, second))));
        var progress = new ArrayList<String>();
        for (int i = 0; i < 20 && manager.busy(); i++) {
            manager.tick();
            if (!manager.busy() || scanned.isEmpty()) continue;
            var run = manager.status().orElseThrow();
            if (run.state() == TaskRunState.WAITING) assertEquals("刷新「石材区」 1/2", run.message());
            if (progress.isEmpty() || !progress.getLast().equals(run.message())) progress.add(run.message());
        }
        assertEquals(List.of("刷新「石材区」 0/2", "刷新「石材区」 1/2", "刷新「石材区」 2/2",
                "刷新「木材区」", "刷新「木材区」 0/1", "刷新「木材区」 1/1"), progress);
        assertEquals("已刷新 3 个容器", finish().message());
    }

    @Test
    void refreshesOrdinaryAndCategorySelectionsInOrderWithTheirStancesAndBothChestHalves() {
        var first = region("西区", 0, 1);
        var last = region("东区", 20, 21);
        var sample = area(50, 51);
        var plan = new CategoryStandingPlan(true, List.of(
                new CategoryStandingPoint(new CategoryPositionDraft(30, 63, 0), sample, area(4, 4), false),
                new CategoryStandingPoint(new CategoryPositionDraft(32, 63, 0), sample, area(6, 6), false)));
        var main = new CategoryBindingDefinition(UUID.randomUUID(), sample, area(2, 12), "DIRECT_BLOCK_ID",
                List.of(), List.of(), null, null, false, "", false, null, plan);
        var legacy = new CategoryBindingDefinition(UUID.randomUUID(), area(10, 11), area(13, 15),
                "DIRECT_BLOCK_ID", List.of(), List.of(), area(40, 42));
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "分类区", List.of(main, legacy));
        zones.add(zone);
        observe(area(0, 1), chest(1, 2));
        observe(main.storageArea(), chest(2, 1), chest(3, 4), single("barrel", 6), single("shulker_box", 8),
                chest(9, 10), chest(11, 12));
        observe(legacy.storageArea(), chest(13, null));
        observe(area(20, 21), single("red_shulker_box", 20));
        start(Map.of("targetRefs", new Gson().toJson(List.of(first, "category-zone:" + zone.id(), first, last)),
                "targetRef", last, "scanMarkers", "true", "includeMarkersInInventory", "true",
                "chests", "false", "barrels", "false", "shulkerBoxes", "false", "otherContainers", "true"));
        var result = finish();
        assertEquals(TaskRunState.SUCCEEDED, result.state());
        assertEquals("已刷新 6 个容器", result.message());
        assertEquals(List.of("scan 0", "open 1", "scan 2", "scan 13", "open 3", "open 6",
                "open 13", "open 8", "scan 20", "open 20"), events);
        assertEquals(List.of(WORLD, WORLD, WORLD, WORLD), dimensions);
        assertEquals(List.of(at(1), at(2)), opened.getFirst().entrances());
        assertEquals(List.of(at(3), at(4)), opened.get(1).entrances());
        assertEquals(java.util.Arrays.asList(null, area(30, 30), area(32, 32), area(40, 42), null, null),
                opened.stream().map(ContainerTarget::standingArea).toList());
        assertEquals(List.of(false, true, true, true, false, false),
                opened.stream().map(ContainerTarget::classificationStanding).toList());
    }

    @Test
    void reportsEveryFailedSelectionAndChestAndKeepsTheirOldInventory() {
        var missing = "region:" + UUID.randomUUID();
        var binding = new CategoryBindingDefinition(UUID.randomUUID(), area(0, 0), area(1, 1), "DIRECT_BLOCK_ID");
        var saved = new CategoryScanDefinition(area(0, 3), "minecraft:the_nether", "X", 2, 0, 2,
                List.of(binding), List.of(), List.of());
        var wrong = new CategoryZoneDefinition(UUID.randomUUID(), "地狱", List.of(binding), null, null, null, saved);
        var second = new CategoryBindingDefinition(UUID.randomUUID(), area(8, 8), area(9, 9), "DIRECT_BLOCK_ID");
        var third = new CategoryBindingDefinition(UUID.randomUUID(), area(10, 10), area(11, 11), "DIRECT_BLOCK_ID");
        var partial = new CategoryZoneDefinition(UUID.randomUUID(), "未加载区", List.of(binding, second, third));
        zones.addAll(List.of(wrong, partial));
        var mixed = region("混合区", 1, 5);
        var last = region("后区", 6, 7);
        observe(binding.storageArea(), chest(1, null));
        observations.put(second.storageArea(), WorldScanResult.failure("区块 0, 0 尚未加载"));
        observe(area(1, 5), chest(1, null), chest(2, null), chest(3, null), chest(4, null), chest(5, null));
        observe(area(6, 7), chest(6, null));
        unreadable.add(2);
        blocked.add(3);
        missingContents.add(4);
        start(Map.of("targetRefs", new Gson().toJson(List.of(missing, "category-zone:" + wrong.id(),
                "category-zone:" + partial.id(), mixed, last))));
        manager.tick();
        var old = new ContainerTarget(at(2), "minecraft:chest");
        context.workspace().warehouse().observe(old, Map.of("minecraft:glass", 8));
        var result = finish();
        assertEquals(TaskRunState.SUCCEEDED, result.state());
        for (var detail : List.of("已刷新 3 个容器", "跳过 3 个区域、3 个容器", missing, "区域不存在", "「地狱」维度不符",
                "「未加载区」区块 0, 0 尚未加载", "「混合区」(2, 64, 0) 打不开", "「混合区」(3, 64, 0) 无法到达",
                "「混合区」(4, 64, 0) 未收到")) assertTrue(result.message().contains(detail), result.message());
        assertEquals("minecraft:the_nether", dimensions.getFirst());
        assertEquals(List.of(binding.storageArea(), binding.storageArea(), second.storageArea(), area(1, 5), area(6, 7)),
                scanned);
        assertEquals(List.of(1, 2, 4, 5, 6), opened.stream().map(t -> t.position().x()).toList());
        assertEquals(Map.of("minecraft:glass", 8), context.workspace().warehouse().contents(old).orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellingStopsTheCurrentVisitImmediatelyAndRetainsItsFinalReceipt(boolean duringOpen) {
        var first = region("当前区域", 1, 4);
        var later = region("后区", 8, 8);
        observe(area(1, 4), chest(1, null), chest(2, null), chest(3, null));
        if (duringOpen) waitingForReceipt = 2;
        else walkingTo = 2;
        start(Map.of("targetRefs", new Gson().toJson(List.of(first, later))));
        var stage = duringOpen ? "open 2" : "walk 2";
        for (int i = 0; i < 20 && !events.contains(stage); i++) manager.tick();
        assertTrue(events.contains(stage));
        manager.cancel(runId);
        assertEquals(1, stops);
        var result = finish();
        assertEquals(TaskRunState.CANCELLED, result.state());
        assertEquals("已取消，已刷新 " + (duringOpen ? 2 : 1) + " 个容器", result.message());
        assertEquals(List.of(area(1, 4)), scanned);
        assertEquals(List.of("scan 1", "open 1", stage), events);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void yieldsToNextTaskWithoutReopeningConfirmedChests(boolean duringOpen) {
        var selected = region("当前区域", 1, 4);
        observe(area(1, 4), chest(1, null), chest(2, null), chest(3, null));
        if (duringOpen) waitingForReceipt = 2;
        else walkingTo = 2;
        start(Map.of("targetRef", selected));
        var stage = duringOpen ? "open 2" : "walk 2";
        for (int i = 0; i < 20 && !events.contains(stage); i++) manager.tick();
        assertTrue(events.contains(stage));
        var next = new TaskDefinition(UUID.randomUUID(), "下一任务", List.of(
                TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE, Map.of("targetRef", selected))));
        var second = manager.start(next, List.of(), regions, zones);
        for (int i = 0; i < 10 && manager.status().orElseThrow().runId().equals(runId); i++) manager.tick();
        assertEquals(second.runId(), manager.status().orElseThrow().runId());
        assertEquals(runId, manager.queued().getLast().runId());
        manager.cancel(second.runId());
        walkingTo = null;
        for (int i = 0; i < 10 && opened.size() < 3; i++) manager.tick();
        assertEquals("刷新「当前区域」 3/3", manager.status().orElseThrow().message());
        assertEquals("已刷新 3 个容器", finish().message());
        assertEquals(List.of(1, 2, 3), opened.stream().map(target -> target.position().x()).toList());
    }

    @Test
    void everyChestFailed() {
        var selected = region("坏箱区", 2, 2);
        observe(area(2, 2), chest(2, null));
        unreadable.add(2);
        start(Map.of("targetRef", selected));
        var result = finish();
        assertEquals(TaskRunState.FAILED, result.state());
        assertTrue(stops > 0);
        assertEquals("已刷新 0 个容器，跳过 0 个区域、1 个容器。「坏箱区」(2, 64, 0) 打不开", result.message());
    }

    @Test
    void emptySelectionAndEmptyScanHaveDifferentOutcomes() {
        start(Map.of());
        var missing = finish();
        assertEquals(TaskRunState.FAILED, missing.state());
        assertTrue(missing.message().contains("未选择需要刷新的区域、仓库或分类区"), missing.message());
        var empty = region("空区", 0, 1);
        observe(area(0, 1));
        start(Map.of("targetRef", empty));
        var result = finish();
        assertEquals(TaskRunState.SUCCEEDED, result.state());
        assertTrue(result.message().contains("范围内无符合条件的容器"));
    }
}
