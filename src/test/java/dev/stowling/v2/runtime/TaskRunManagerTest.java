package dev.stowling.v2.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.DroppedItemObserverPort;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PickupReceipt;
import dev.stowling.automation.WorldObservation;
import dev.stowling.client.automation.WorldScanResult;
import dev.stowling.domain.BlockPosition;
import dev.stowling.schedule.StopOutcome;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.AutoClassifyAreaDefinition;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.AutoClassifyTaskFactory;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.CraftRestockConfig;
import dev.stowling.v2.model.CraftRestockResult;
import dev.stowling.v2.model.EmptyBoxWarehousePolicy;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskSchedule;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.runtime.modules.PickupScan;
import dev.stowling.v2.runtime.modules.StorageAutomationPort;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeFactory;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class TaskRunManagerTest {
    @Test void activityRetainsLast300EvenForIdenticalBatchesAndFoldsWarnings() {
        var log = new TaskActivityLog(() -> {});
        var run = new TaskRunSnapshot(UUID.randomUUID(), UUID.randomUUID(), "补货", TaskPriority.NORMAL,
                false, TaskRunState.RUNNING, 0, 1, "正在装盒", Instant.EPOCH, Instant.EPOCH);
        for (int i = 0; i < 302; i++) {
            log.record(run, TaskActivityLog.Kind.STAGE, "已入库石头 × 64", Instant.EPOCH);
        }
        var first = log.entries();
        assertEquals(300, first.size());
        assertEquals(3, first.getFirst().id());
        var warning = new TaskAnomalyRecord(UUID.randomUUID(), run.taskId(), run.taskName(),
                run.runId(), "工作区", "", "空盒不足", Instant.EPOCH);
        log.warning(warning);
        log.warning(warning);
        assertEquals(300, log.entries().size());
        assertEquals(4, log.entries().getFirst().id());
        assertEquals(TaskActivityLog.Kind.WARNING, log.entries().getLast().kind());
        assertEquals(302, first.getLast().id());
    }

    @Test
    void optionalMealStaysAtTailAndSpecialMealWaitsForMovement() {
        var point = UUID.randomUUID();
        var nav = new RecordingNavigation(NavigationStatus.NAVIGATING, NavigationStatus.NAVIGATING);
        var manager = new TaskRunManager(nav);
        var first = task(step(point));
        var second = task(step(point));
        var normalMeal = new TaskDefinition(UUID.randomUUID(), "普通进食", TaskPriority.URGENT, false,
                List.of(TaskStep.action(UUID.randomUUID(), ConfigValidator.AUTO_EAT, Map.of())), null, null,
                false, false, null, null, new dev.stowling.v2.model.AutoEatOptions(false, null, 64, null, false));
        var special = task(new TaskStep(UUID.randomUUID(), ConfigValidator.AUTO_EAT, Map.of()));
        manager.start(first, coordinates(point));
        manager.tick();
        manager.start(second, coordinates(point));
        manager.start(normalMeal, coordinates(point));
        var meal = manager.start(special, coordinates(point));
        var queued = manager.diagnostics().readRun(meal.runId()).events().getFirst();
        assertEquals("QUEUED", queued.operation());
        assertTrue(queued.details().contains(manager.status().orElseThrow().runId().toString()));
        assertEquals(first.id(), manager.status().orElseThrow().taskId());
        assertEquals(TaskRunState.RUNNING, manager.status().orElseThrow().state());
        assertEquals(List.of(special.id(), second.id(), normalMeal.id()),
                manager.queued().stream().map(TaskRunSnapshot::taskId).toList());
    }

    @Test
    void schedulesRestockOnceAndOrdersAllOrdinaryWorkByArrival() {
        var clock = new MutableClock();
        var point = UUID.randomUUID();
        var nav = new RecordingNavigation(NavigationStatus.NAVIGATING, NavigationStatus.NAVIGATING);
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var drop = new WorldScanResult.EntityHit("minecraft:item",
                UUID.randomUUID(), Vec3.ZERO, BlockPos.ZERO,
                null, null, new WorldScanResult.Item("minecraft:stone", 1));
        ports.setPickupScan(new PickupScan() {
            @Override
            public WorldScanResult drops(CoordinatePoint target, int radius) {
                return new WorldScanResult("", List.of(), List.of(drop));
            }
        });
        var manager = new TaskRunManager(nav, ports, () -> new WorldObservation(
                true, true, "overworld", Optional.empty()), clock);
        var classify = task("分类", TaskPriority.URGENT, false,
                new TaskStep(UUID.randomUUID(), AutoClassifyDefinition.CLASSIFICATION_MODULE, Map.of()));
        var current = new TaskDefinition(UUID.randomUUID(), "工作中", List.of(
                TaskStep.createTask(UUID.randomUUID(), Map.of("taskRef", "task:" + classify.id())), step(point)));
        var pickup = task(new TaskStep(UUID.randomUUID(), ConfigValidator.DROPPED_ITEM_PICKUP, Map.of()));
        var refresh = task(new TaskStep(UUID.randomUUID(), "REFRESH_CONTAINER_CACHE", Map.of()));
        var restock = task(new TaskStep(UUID.randomUUID(), TaskDefinition.AUTO_CRAFT_RESTOCK, Map.of()));
        var manualRestock = task("手动补货", TaskPriority.BACKGROUND, false, restock.steps().getFirst());
        var move = task(step(point));
        var meal = task("进食", TaskPriority.BACKGROUND, false,
                new TaskStep(UUID.randomUUID(), ConfigValidator.AUTO_EAT, Map.of()));
        var minute = new TaskSchedule(TaskSchedule.Mode.INTERVAL, null, null, 1, null)
                .activate(null, clock.instant());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point),
                List.of(current, classify, restock, pickup, refresh, manualRestock, move, meal),
                List.of(), List.of(), List.of(
                TaskTriggerDefinition.droppedItems(UUID.randomUUID(), "掉落物", pickup.id(),
                        TaskPriority.URGENT, 1, 100, point, null),
                TaskTriggerDefinition.scheduled(UUID.randomUUID(), "刷新", refresh.id(), minute),
                TaskTriggerDefinition.scheduled(UUID.randomUUID(), "补货", restock.id(), minute)));
        manager.refreshTriggers(config);
        var running = manager.startOnce(current, config);
        manager.tick();
        clock.advance(Duration.ofMinutes(1));
        manager.tick();
        var restockRun = manager.pendingTask(restock.id()).orElseThrow();
        manager.startOnce(manualRestock, config);
        manager.start(move, config, TaskPriority.URGENT);
        clock.advance(Duration.ofMinutes(1));
        manager.tick();
        assertEquals(running.runId(), manager.status().orElseThrow().runId());
        assertEquals(TaskRunState.RUNNING, manager.status().orElseThrow().state());
        assertEquals(restockRun.runId(), manager.pendingTask(restock.id()).orElseThrow().runId());
        assertEquals(List.of(pickup.id(), classify.id(), refresh.id(), restock.id(), manualRestock.id(), move.id()),
                manager.queued().stream().map(TaskRunSnapshot::taskId).toList());
        manager.start(meal, config, null);
        assertEquals(TaskRunState.INTERRUPTING, manager.status().orElseThrow().state());
        assertEquals(meal.id(), manager.queued().getFirst().taskId());
        manager.tick();
        assertEquals(meal.id(), manager.status().orElseThrow().taskId());
        for (var task : List.of(meal, pickup, classify, refresh)) {
            assertEquals(task.id(), manager.status().orElseThrow().taskId());
            manager.cancel(manager.status().orElseThrow().runId());
            manager.tick();
        }
        assertEquals(restockRun.runId(), manager.status().orElseThrow().runId());
        clock.advance(Duration.ofMinutes(1));
        manager.tick();
        assertEquals(1, manager.runs().stream().filter(run -> run.taskId().equals(restock.id())).count());
    }

    @Test void syncTracksFoldedAnomaliesScanRetentionAndRealClears() {
        var tracker = new dev.stowling.v2.control.SyncVersionTracker();
        var anomalies = new TaskAnomalyLog(() -> tracker.changed(
                dev.stowling.v2.control.SyncVersionTracker.Domain.ANOMALIES));
        var scans = new dev.stowling.v2.scan.CategoryScanDiagnosticLog(() -> tracker.changed(
                dev.stowling.v2.control.SyncVersionTracker.Domain.SCANS));
        UUID id = UUID.randomUUID();
        var first = anomalies.record(id, "task", id, null, "", "", "failed", Instant.EPOCH);
        assertEquals(first.id(), anomalies.record(id, "task", id, null, "", "", "failed", Instant.EPOCH).id());
        assertEquals(2, tracker.snapshot().versions().get("anomalies").longValue());
        assertTrue(anomalies.remove(first.id()));
        anomalies.clear();
        assertEquals(3, tracker.snapshot().versions().get("anomalies").longValue());
        for (int i = 0; i < 4; i++) {
            scans.begin("PREVIEW", new AreaBounds(0, 0, 0, 1, 1, 1), null, null, Map.of())
                    .finish(null, new IllegalStateException("offline"));
        }
        assertEquals(4, tracker.snapshot().versions().get("scans").longValue());
        assertEquals(3, scans.history().scans().size());
        scans.clear();
        scans.clear();
        assertEquals(5, tracker.snapshot().versions().get("scans").longValue());
    }

    @Test void syncChangesForQueueProgressAndLogRemovalButIgnoresIdenticalTicks() {
        UUID point = UUID.randomUUID();
        var nav = new RecordingNavigation(NavigationStatus.NAVIGATING, NavigationStatus.NAVIGATING,
                NavigationStatus.NAVIGATING, NavigationStatus.ARRIVED);
        var manager = new TaskRunManager(nav);
        var tracker = manager.syncVersions();
        var idle = tracker.snapshot();
        manager.tick();
        assertEquals(idle, tracker.snapshot());
        var task = task(step(point));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point), List.of(task));
        manager.startOnce(task, config);
        var started = tracker.snapshot();
        assertTrue(started.active());
        assertTrue(started.versions().get("backpack") > idle.versions().get("backpack"));
        manager.tick();
        manager.tick();
        var moving = tracker.snapshot();
        manager.tick();
        assertEquals(moving.versions().get("runtime"), tracker.snapshot().versions().get("runtime"));
        var other = task(step(point));
        manager.startOnce(other, new AppConfig(config.schemaVersion(), coordinates(point), List.of(other)));
        assertTrue(tracker.snapshot().versions().get("runtime") > moving.versions().get("runtime"));
        for (int i = 0; i < 25; i++) manager.tick();
        var completed = tracker.snapshot();
        assertEquals(List.of("START", "RESULT", "START", "RESULT"),
                manager.activity().stream().map(event -> event.kind().name()).toList());
        assertTrue(manager.activity().get(1).message().startsWith("已到达"));
        assertFalse(completed.active());
        assertTrue(completed.versions().get("backpack") > started.versions().get("backpack"));
        manager.clearFinishedRuns();
        for (String field : List.of("runtime", "diagnostics")) {
            assertTrue(tracker.snapshot().versions().get(field) > completed.versions().get(field));
        }
        var cleared = tracker.snapshot();
        assertTrue(manager.activity().isEmpty());
        manager.clearFinishedRuns();
        assertEquals(cleared, tracker.snapshot());
    }

    @ParameterizedTest
    @EnumSource(AutoClassifyDefinition.Kind.class)
    void onlyStandaloneClassificationKeepsClassificationWorkspaceThroughCleanup(AutoClassifyDefinition.Kind kind) {
        var point = UUID.randomUUID();
        var navigation = new RecordingNavigation(NavigationStatus.ARRIVED, NavigationStatus.ARRIVED);
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        List<Boolean> normal = new ArrayList<>();
        List<Boolean> cleanup = new ArrayList<>();
        ports.setStorageAutomation(new StorageAutomationPort() {
            @Override
            public TaskModuleExecutor settleEmptyBoxes(TaskExecutionContext context) {
                normal.add(context.workspace().classificationTask());
                boolean standalone = context.workspace().classificationTask();
                assertEquals(new ShulkerPolicy(standalone, standalone, standalone, standalone, true, standalone),
                        context.shulkerPolicy());
                return ports.create(step(point), context);
            }

            @Override
            public boolean hasTemporaryResources(UUID runId) {
                return normal.size() > cleanup.size();
            }

            @Override
            public TaskModuleExecutor cleanup(TaskExecutionContext context) {
                cleanup.add(context.workspace().classificationTask());
                boolean standalone = context.workspace().classificationTask();
                assertEquals(new ShulkerPolicy(standalone, standalone, standalone, standalone, true, standalone),
                        context.shulkerPolicy());
                return ports.create(step(point), context);
            }

            @Override
            public TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
                    Map<String, Integer> items) {
                throw new AssertionError("Unexpected deposit");
            }
        });
        var manager = new TaskRunManager(navigation, ports);
        var owner = new AutoClassifyDefinition(UUID.randomUUID(), kind.name(), false, true, true,
                "coordinate:" + point, null, "region:" + UUID.randomUUID(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + UUID.randomUUID())),
                TaskPriority.NORMAL, false, null, null, null, null, kind, null,
                null, null, null, null, null, true);
        var action = TaskStep.action(UUID.randomUUID(), EmptyBoxWarehousePolicy.SETTLE_MODULE, Map.of());
        var taskId = kind == AutoClassifyDefinition.Kind.PICKUP ? owner.id() : owner.classificationTaskId();
        var task = new TaskDefinition(taskId, owner.name(), List.of(action));
        var other = new TaskDefinition(UUID.randomUUID(), "Other task", List.of(action));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point), List.of(task, other),
                List.of(), List.of(), List.of(), List.of(), List.of(owner));
        var withoutOwner = new AppConfig(config.schemaVersion(), config.coordinates(), config.tasks());
        for (var current : List.of(task, other)) {
            var run = manager.startOnce(current, config);
            manager.tick();
            manager.refreshTriggers(withoutOwner);
            manager.cancel(run.runId());
            for (int tick = 0; tick < 8; tick++) manager.tick();
            assertEquals(TaskRunState.CANCELLED, manager.runs().stream()
                    .filter(snapshot -> snapshot.runId().equals(run.runId())).findFirst().orElseThrow().state());
        }
        assertEquals(List.of(kind == AutoClassifyDefinition.Kind.CLASSIFICATION, false), normal);
        assertEquals(normal, cleanup);
    }

    @Test
    void legacyUnstackableSortSubmitsOneWarehouseRequestWithoutManualVisits() {
        var source = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 1);
        var target = new RegionDefinition(UUID.randomUUID(), "Tools", 4, 64, 0, 5, 64, 1);
        var steps = dev.stowling.v2.model.TaskFlowTemplates.sortUnstackable(
                "region:" + source.id(), "region:" + target.id());
        var task = new TaskDefinition(UUID.randomUUID(), "Sort", steps);
        var navigation = new RecordingNavigation();
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        var requests = new ArrayList<TaskStep>();
        ports.setStorageAutomation(new StorageAutomationPort() {
            public TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
                    Map<String, Integer> items) { throw new AssertionError("unexpected deposit"); }
            public TaskModuleExecutor cleanup(TaskExecutionContext context) {
                throw new AssertionError("unexpected cleanup");
            }
            public TaskModuleExecutor classifyItems(TaskExecutionContext context, TaskStep step) {
                requests.add(step);
                var zone = dev.stowling.v2.model.ContainerCacheRefresh.readTargets(step.parameters()).getFirst();
                assertEquals(new AreaBounds(4, 64, 0, 5, 64, 1),
                        context.categoryZones().get(zone.uuid()).bindings().getFirst().storageArea());
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() { return TaskModuleResult.succeeded("done"); }
                    public TaskModuleResult tick() { throw new AssertionError("repeated classification"); }
                    public void cancel() {}
                };
            }
        });
        var runs = new TaskRunManager(navigation, ports);
        var run = runs.start(task, List.of(), List.of(source, target));
        runs.tick();
        assertEquals(1, run.totalSteps());
        assertEquals(1, requests.size());
        assertEquals(steps.getFirst().id(), requests.getFirst().id());
        assertEquals(TaskRunState.SUCCEEDED, runs.runs().getFirst().state());
        assertTrue(navigation.positions().isEmpty());
    }

    @Test
    void pickupDiagnosticsIncludeItsUserSettingsAndThePreparedCacheRegion() throws Exception {
        var point = new CoordinatePoint(UUID.randomUUID(), "Drops", 5, -43, 32);
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 3, -44, 32, 7, -43, 32);
        var definition = new AutoClassifyDefinition(UUID.randomUUID(), "Pickup settings", true,
                true, false, "coordinate:" + point.id(), 8, "region:" + cache.id(), List.of(),
                TaskPriority.URGENT);
        var tasks = dev.stowling.v2.model.AutoClassifyTaskFactory.tasks(definition, List.of());
        var manager = new TaskRunManager(new RecordingNavigation());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point), tasks,
                List.of(cache), List.of(), List.of(), List.of(), List.of(definition));

        var run = manager.start(tasks.getFirst(), config, null);
        var context = manager.diagnostics().readRun(run.runId()).context();

        assertEquals(definition, context.taskSettings());
        assertEquals(8, context.taskSettings().pickupRadius());
        assertEquals("region:" + cache.id(), context.taskSettings().cacheLocationRef());
        assertEquals(List.of(cache), context.regions());
        assertEquals(List.of(point), context.coordinates());
        assertEquals(tasks.getLast().id(), context.interruptionTask().id());
        try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(
                manager.diagnostics().download().bytes()))) {
            var files = new java.util.HashMap<String, String>();
            for (var file = zip.getNextEntry(); file != null; file = zip.getNextEntry()) {
                files.put(file.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
            String settings = files.get("启动配置.json");
            assertTrue(settings.contains("Pickup settings"));
            assertTrue(settings.contains("region:" + cache.id()));
            assertFalse(settings.contains("\"categoryZones\"") || settings.contains("\"coordinates\""));
            assertTrue(files.get("事件记录.tsv").contains("排队"));
        }
    }

    @Test
    void exportedConfigurationIsFrozenForEachRunAfterSettingsAndCoordinatesChange() {
        UUID point = UUID.randomUUID();
        var task = task(step(point));
        var manager = new TaskRunManager(new RecordingNavigation(
                NavigationStatus.ARRIVED, NavigationStatus.ARRIVED));
        var settings = new java.util.concurrent.atomic.AtomicReference<>(
                dev.stowling.v2.model.StorageAutomationSettings.DEFAULT);
        manager.configureDiagnostics(Map.of("stowling", "first-version"), settings::get);
        var original = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point),
                List.of(task));
        var first = manager.start(task, original, TaskPriority.URGENT);
        for (int tick = 0; tick < 4; tick++) manager.tick();
        var firstContext = manager.diagnostics().readRun(first.runId()).context();

        settings.set(new dev.stowling.v2.model.StorageAutomationSettings(
                true, List.of(new BlockPosition(4, 64, 0)), List.of(), null));
        manager.configureDiagnostics(Map.of("stowling", "second-version"), settings::get);
        var edited = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(new CoordinatePoint(point, "Edited", 40, 70, 20)), List.of(task));
        manager.refreshTriggers(edited);
        var second = manager.start(task, edited, TaskPriority.NORMAL);
        var secondContext = manager.diagnostics().readRun(second.runId()).context();

        assertEquals("first-version", firstContext.versions().get("stowling"));
        assertEquals(0, firstContext.coordinates().getFirst().x());
        assertFalse(firstContext.storageSettings().cleanupEnabled());
        assertEquals(TaskPriority.URGENT, firstContext.run().priority());
        assertEquals(task.id(), firstContext.task().id());
        assertEquals("second-version", secondContext.versions().get("stowling"));
        assertEquals(40, secondContext.coordinates().getFirst().x());
        assertTrue(secondContext.storageSettings().cleanupEnabled());
        assertEquals(firstContext, manager.diagnostics().readRun(first.runId()).context());
        assertEquals(null, manager.diagnostics().read(0, 100).context());
    }

    @Test
    void classificationUsesCurrentCoordinatePoliciesForEveryBinding() {
        var navigation = new RecordingNavigation();
        var unavailable = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        List<CategoryZoneDefinition> resolved = new ArrayList<>();
        var registry = new TaskModuleRuntimeRegistry(navigation, unavailable.droppedItems(),
                unavailable.containerRegions(), unavailable.containerTransfers(),
                unavailable.containerWithdrawals(), (zone, types, volume) -> {
                    resolved.add(zone);
                    return dev.stowling.automation.CategoryZoneResult.failure("Captured layout");
                }, dev.stowling.v2.runtime.modules.StandardTaskModuleFactories.create());
        var point = new CoordinatePoint(UUID.randomUUID(), "Drops", 0, 64, 0);
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 1);
        UUID zoneId = UUID.randomUUID();
        String zoneRef = "category-zone:" + zoneId;
        var owner = new AutoClassifyDefinition(UUID.randomUUID(), "Classification", false,
                true, true, "coordinate:" + point.id(), 8, "region:" + cache.id(),
                List.of(new AutoClassifyAreaDefinition(zoneRef)), TaskPriority.NORMAL);
        var task = new TaskDefinition(owner.classificationTaskId(), "Resolve coordinates",
                List.of(TaskStep.action(UUID.randomUUID(),
                        ConfigValidator.RESOLVE_CONTAINER_CATEGORIES,
                        Map.of(ConfigValidator.CATEGORY_ZONE_REF, zoneRef,
                                ConfigValidator.ALLOW_EMPTY_CONTAINER_SCAN, "true"))));
        var area = new AreaBounds(5, 64, 0, 5, 64, 0);
        var independent = new dev.stowling.v2.model.CategoryZoneOptions("selection", "marker",
                "box", "inside-box", "", false, "");
        var local = new CategoryBindingDefinition(UUID.randomUUID(), area, area,
                "DIRECT_BLOCK_ID", List.of(), List.of(), null, independent.storagePolicy(null),
                false, "Independent", true, independent);
        for (StorageMode mode : StorageMode.values()) {
            var manager = new TaskRunManager(navigation, registry);
            var shared = new CategoryBindingDefinition(UUID.randomUUID(), area, area,
                    "DIRECT_BLOCK_ID", List.of(), List.of(), null,
                    new StoragePolicy(mode, 50, true, null, false,
                            mode == StorageMode.PER_ITEM_MIXED ? 1 : null, null));
            var zone = new CategoryZoneDefinition(zoneId, "Storage", List.of(shared, local));
            var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point),
                    List.of(task), List.of(cache), List.of(zone), List.of(), List.of(),
                    List.of(owner));
            manager.start(task, config, null);
            for (int tick = 0; tick < 4; tick++) manager.tick();
            assertEquals(zone, resolved.getLast());
            assertEquals(mode, resolved.getLast().bindings().getFirst().storagePolicy().mode());
            assertEquals(local, resolved.getLast().bindings().getLast());
        }
        assertEquals(StorageMode.values().length, resolved.size());
    }

    @ParameterizedTest
    @EnumSource(value = TaskRunState.class, names = {"SUCCEEDED", "FAILED", "CANCELLED"})
    void craftRestockHoldsUnverifiedReceiptsEvenWithGlobalCleanupEnabled(TaskRunState expected) {
        var navigation = new RecordingNavigation();
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        var pending = Map.of("minecraft:stone", 2);
        ports.setStorageAutomation(new StorageAutomationPort() {
            public boolean cleanupEnabled() { return true; }
            public boolean hasTemporaryResources(UUID runId) { return true; }
            public TaskModuleExecutor cleanup(TaskExecutionContext context) {
                throw new AssertionError("unexpected global cleanup");
            }
            public TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
                    Map<String, Integer> items) { throw new AssertionError("unexpected deposit"); }
            public TaskModuleExecutor craftRestock(TaskExecutionContext context, CraftRestockConfig config,
                    Consumer<CraftRestockResult> save) {
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() {
                        context.workspace().recordManagedAcquired("minecraft:stone", 1);
                        return TaskModuleResult.waiting("补货中");
                    }
                    public TaskModuleResult tick() {
                        return expected == TaskRunState.SUCCEEDED ? TaskModuleResult.succeeded("补货完成")
                                : TaskModuleResult.unconfirmed("地面盒待核对", pending);
                    }
                    public boolean safeToStop() { return false; }
                    public void cancel() {}
                };
            }
        });
        var manager = new TaskRunManager(navigation, ports);
        var restock = task(new TaskStep(UUID.randomUUID(), TaskDefinition.AUTO_CRAFT_RESTOCK, Map.of(
                "targetRefs", "[\"category-zone:" + UUID.randomUUID() + "\"]",
                "sources", "[{\"kind\":\"REGION\",\"ref\":\"region:" + UUID.randomUUID() + "\"}]",
                "emptyBoxSourceRef", "region:" + UUID.randomUUID(),
                "workAreaRef", "region:" + UUID.randomUUID())));
        var run = manager.start(restock, List.of());
        manager.tick();
        assertEquals(TaskRunState.WAITING, manager.status().orElseThrow().state());
        if (expected == TaskRunState.CANCELLED) manager.cancel(run.runId());
        manager.tick();
        var finished = manager.runs().getFirst();
        assertEquals(expected == TaskRunState.SUCCEEDED ? expected : TaskRunState.INTERRUPTION_FAILED, finished.state());
        assertEquals(expected == TaskRunState.SUCCEEDED ? Map.of() : pending, finished.storageToVerify());
        assertTrue(navigation.positions().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void independentClassificationPublishesItsLastReceiptEvenWhenCancelled(boolean cancel) {
        var navigation = new RecordingNavigation();
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        var unknown = Map.of("minecraft:glass", 3);
        ports.setStorageAutomation(new StorageAutomationPort() {
            public TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
                    Map<String, Integer> items) { throw new AssertionError("unexpected deposit"); }
            public TaskModuleExecutor classifyItems(TaskExecutionContext context, TaskStep step) {
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() { return TaskModuleResult.waiting("waiting"); }
                    public TaskModuleResult tick() { return TaskModuleResult.unconfirmed("核对来源箱", unknown); }
                    public boolean safeToStop() { return false; }
                    public void cancel() {}
                };
            }
            public boolean cleanupEnabled() { return true; }
            public TaskModuleExecutor cleanup(TaskExecutionContext context) {
                throw new AssertionError("unexpected global cleanup");
            }
        });
        var runs = new TaskRunManager(navigation, ports);
        var point = UUID.randomUUID();
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Target", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(0, 64, 0, 0, 64, 0),
                        new AreaBounds(1, 64, 0, 1, 64, 0), "DIRECT_BLOCK_ID")));
        var owner = new AutoClassifyDefinition(UUID.randomUUID(), "Classification", false, false, true,
                null, null, "coordinate:" + point, List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())),
                TaskPriority.NORMAL, false, null, null, null, null, AutoClassifyDefinition.Kind.CLASSIFICATION, null);
        var tasks = AutoClassifyTaskFactory.tasks(owner, List.of());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point), tasks,
                List.of(), List.of(zone), List.of(), List.of(), List.of(owner));
        var run = runs.startOnce(tasks.getFirst(), config);
        runs.tick();
        if (cancel) runs.cancel(run.runId());
        runs.tick();
        var finished = runs.runs().stream().filter(r -> r.runId().equals(run.runId())).findFirst().orElseThrow();
        assertEquals(TaskRunState.INTERRUPTION_FAILED, finished.state());
        assertTrue(runs.busy());
        assertEquals(unknown, finished.storageToVerify());
        assertTrue(finished.message().contains("核对来源箱"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"立即", "延时", "关闭", "取消", "失败", "余货"})
    void classificationQueuesSavedOrganizationAsSeparateRun(String outcome) {
        var point = UUID.randomUUID();
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "分类区", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(0, 64, 0, 0, 64, 0),
                        new AreaBounds(1, 64, 0, 1, 64, 0), "DIRECT_BLOCK_ID")));
        var organize = task("整理异常箱", TaskPriority.NORMAL, false,
                TaskStep.action(UUID.randomUUID(), TaskDefinition.ORGANIZE_ZONES,
                        Map.of("allZones", "true", "cachedOnly", "true")));
        var owner = new AutoClassifyDefinition(UUID.randomUUID(), "分类", false, false, true,
                null, null, "coordinate:" + point, List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())),
                TaskPriority.NORMAL, false, null, null, null, null, AutoClassifyDefinition.Kind.CLASSIFICATION,
                "task:" + organize.id(), 1, outcome.equals("延时") ? 4 : 0, !outcome.equals("关闭"));
        var tasks = new ArrayList<>(AutoClassifyTaskFactory.tasks(owner, List.of()));
        tasks.add(organize);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point), tasks,
                List.of(), List.of(zone), List.of(), List.of(), List.of(owner));
        var nav = new RecordingNavigation();
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var accounts = new ArrayList<UUID>();
        var factories = List.of(AutoClassifyDefinition.CLASSIFICATION_MODULE, TaskDefinition.ORGANIZE_ZONES)
                .stream().map(id -> (TaskModuleRuntimeFactory) new TaskModuleRuntimeFactory() {
                    public String moduleId() { return id; }
                    public TaskModuleExecutor create(TaskStep step, TaskExecutionContext context) {
                        accounts.add(context.workspace().inventoryAccount().ownerId());
                        if (id.equals(TaskDefinition.ORGANIZE_ZONES)) {
                            assertEquals("true", step.parameters().get("cachedOnly"));
                            assertFalse(context.workspace().hasManagedItems());
                        }
                        return new TaskModuleExecutor() {
                            public TaskModuleResult start() { return TaskModuleResult.running("执行中"); }
                            public TaskModuleResult tick() {
                                if (outcome.equals("失败")) return TaskModuleResult.failed("需要核对");
                                if (outcome.equals("余货")) context.workspace().recordManagedAcquired("minecraft:stone", 1);
                                return TaskModuleResult.succeeded(id.equals(TaskDefinition.ORGANIZE_ZONES)
                                        ? "已整理" : "分类结束。已分 64 件");
                            }
                            public void cancel() {}
                        };
                    }
                }).toList();
        var registry = new TaskModuleRuntimeRegistry(nav, ports.droppedItems(), ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(), factories);
        var clock = new MutableClock();
        var runs = new TaskRunManager(nav, registry, WorldObservation::disconnected, clock);
        runs.refreshTriggers(config);
        var first = runs.startOnce(tasks.getFirst(), config);
        runs.tick();
        if (outcome.equals("取消")) runs.cancelTask(owner.id());
        runs.tick();
        if (outcome.equals("延时")) {
            assertFalse(runs.busy());
            clock.advance(Duration.ofSeconds(3));
            runs.tick();
            assertFalse(runs.runs().stream().anyMatch(r -> r.taskId().equals(organize.id())));
        }
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 8; i++) runs.tick();
        var created = runs.runs().stream().filter(r -> r.taskId().equals(organize.id())).toList();
        boolean expected = outcome.equals("立即") || outcome.equals("延时");
        assertEquals(expected ? 1 : 0, created.size());
        if (expected) {
            assertFalse(first.runId().equals(created.getFirst().runId()));
            assertEquals(2, accounts.stream().distinct().count());
            assertEquals(TaskRunState.SUCCEEDED, created.getFirst().state());
            assertEquals("已整理", created.getFirst().message());
            assertTrue(runs.runs().stream().anyMatch(r -> r.runId().equals(first.runId())
                    && r.message().equals("分类结束。已分 64 件")));
        }
    }

    @Test
    void followUpCountdownStartsAfterSuccessAndDoesNotOccupyTheRobot() {
        UUID point = UUID.randomUUID();
        TaskDefinition next = task("Next task", TaskPriority.URGENT, false, step(point));
        TaskDefinition source = task("Pickup", TaskPriority.NORMAL, false, step(point),
                TaskStep.createTask(UUID.randomUUID(), Map.of(
                        ConfigValidator.TASK_REF, "task:" + next.id(),
                        ConfigValidator.CREATE_AFTER_SUCCESS, "true",
                        ConfigValidator.CREATE_DELAY_SECONDS, "30")));
        TaskDefinition other = task("Other task", TaskPriority.NORMAL, false, step(point));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point),
                List.of(source, next, other));
        var navigation = new RecordingNavigation(NavigationStatus.ARRIVED,
                NavigationStatus.ARRIVED, NavigationStatus.ARRIVED);
        var clock = new MutableClock();
        var manager = new TaskRunManager(navigation,
                TaskModuleRuntimeRegistry.unavailablePorts(navigation),
                dev.stowling.automation.WorldObservation::disconnected, clock);
        var run = manager.start(source, config, null);
        for (int tick = 0; tick < 8; tick++) manager.tick();

        assertEquals(TaskRunState.SUCCEEDED, manager.runs().stream()
                .filter(item -> item.runId().equals(run.runId())).findFirst().orElseThrow().state());
        assertFalse(manager.busy());
        manager.start(other, config, null);
        for (int tick = 0; tick < 8; tick++) manager.tick();
        assertTrue(manager.runs().stream().anyMatch(item -> item.taskId().equals(other.id())
                && item.state() == TaskRunState.SUCCEEDED));
        clock.advance(Duration.ofSeconds(29));
        manager.tick();
        assertFalse(manager.runs().stream().anyMatch(item -> item.taskId().equals(next.id())));
        UUID destination = UUID.randomUUID();
        var edited = new TaskDefinition(next.id(), "Edited", List.of(step(destination)));
        manager.refreshTriggers(new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point, destination),
                List.of(source, edited, other)));
        clock.advance(Duration.ofSeconds(1));
        manager.tick();
        assertEquals(1, manager.runs().stream().filter(item -> item.taskId().equals(next.id())).count());
        for (int tick = 0; tick < 8; tick++) manager.tick();
        assertEquals(1, manager.runs().stream().filter(item -> item.taskId().equals(next.id())).count());
        assertEquals(new BlockPosition(10, 64, 10), navigation.positions.getLast());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void activePickupReceiptsUseTheOriginalPointAndRadius(boolean withSettings) {
        var nav = new RecordingNavigation();
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var backpack = new java.util.HashMap<String, Integer>();
        var observer = new DroppedItemObserverPort() {
            public List<DroppedItem> observe(BlockPosition center, int radius) { return List.of(); }
            public List<DroppedItem> observe(RegionDefinition region) { return List.of(); }
            public Optional<Map<String, Integer>> playerItemCounts() { return Optional.of(Map.copyOf(backpack)); }
        };
        var registry = new TaskModuleRuntimeRegistry(nav, observer, ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(), List.of());
        var runs = new TaskRunManager(nav, registry);
        var points = coordinates(UUID.randomUUID(), UUID.randomUUID());
        UUID id = UUID.randomUUID();
        var original = pickupConfig(id, points, points.getFirst(), 2);
        runs.refreshTriggers(original);
        if (withSettings) runs.startOnce(original.tasks().getFirst(), original);
        else runs.start(original.tasks().getFirst(), points);
        runs.refreshTriggers(pickupConfig(id, points, points.getLast(), 8));
        registry.inventory().observe();

        String world = "minecraft:overworld";
        runs.receivedPickup(new PickupReceipt(UUID.randomUUID(), "minecraft:stone", 1, world, 10.5, 64.5, 10.5));
        runs.receivedPickup(new PickupReceipt(UUID.randomUUID(), "minecraft:stone", 1, world, 3.5, 64.5, .5));
        backpack.put("minecraft:stone", 2);
        registry.inventory().observe();
        assertFalse(registry.inventory().hasCollectedInput(id));
        runs.receivedPickup(new PickupReceipt(UUID.randomUUID(), "minecraft:glass", 1, world, 1.5, 64.5, .5));
        backpack.put("minecraft:glass", 1);
        registry.inventory().observe();
        assertTrue(registry.inventory().hasCollectedInput(id));
    }

    private static AppConfig pickupConfig(UUID id, List<CoordinatePoint> points, CoordinatePoint point, int radius) {
        var definition = new AutoClassifyDefinition(id, "拾取", true, true, false, "coordinate:" + point.id(),
                radius, "coordinate:" + points.getFirst().id(), List.of(), TaskPriority.NORMAL,
                false, null, null, null, null, AutoClassifyDefinition.Kind.PICKUP, null);
        return new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, points, AutoClassifyTaskFactory.tasks(definition, List.of()),
                List.of(), List.of(), AutoClassifyTaskFactory.triggers(definition, List.of()), List.of(), List.of(definition));
    }

    @ParameterizedTest
    @ValueSource(strings = {"范围内已无掉落物", "已拾取并存入（跳过 1 件无法拾取的掉落物）", "已取消", "存箱数量待核实", "背包有余料"})
    void pickupSnapshotPreservesTheOutcomeAndSchedulesOnlyCleanSuccess(String outcome) {
        var coordinate = UUID.randomUUID();
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Storage", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(0, 64, 0, 0, 64, 0),
                        new AreaBounds(0, 64, 1, 0, 64, 1), "DIRECT_BLOCK_ID")));
        String source = "coordinate:" + coordinate;
        var classification = new AutoClassifyDefinition(UUID.randomUUID(), "分类", false, false, true,
                null, null, source, List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())),
                TaskPriority.NORMAL, false, null, null, null, null, AutoClassifyDefinition.Kind.CLASSIFICATION, null);
        var collection = new AutoClassifyDefinition(UUID.randomUUID(), "拾取", false, true, false, source, null,
                source, List.of(), TaskPriority.NORMAL, false, null, null, null, null, AutoClassifyDefinition.Kind.PICKUP,
                "task:" + classification.id(), 1, 4);
        var tasks = new ArrayList<>(AutoClassifyTaskFactory.tasks(collection, List.of()));
        var pickup = tasks.getFirst();
        tasks.addAll(AutoClassifyTaskFactory.tasks(classification, List.of(pickup.name())));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(coordinate), tasks, List.of(),
                List.of(zone), List.of(), List.of(), List.of(collection, classification));
        var nav = new RecordingNavigation();
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var unknown = Map.of("minecraft:stone", 2);
        var factory = new TaskModuleRuntimeFactory() {
            public String moduleId() { return ConfigValidator.DROPPED_ITEM_PICKUP; }
            public TaskModuleExecutor create(TaskStep step, TaskExecutionContext context) {
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() { return TaskModuleResult.running("拾取中"); }
                    public TaskModuleResult tick() {
                        if (outcome.equals("存箱数量待核实")) {
                            return new TaskModuleResult(dev.stowling.v2.runtime.modules.TaskModuleState.FAILED, outcome, unknown);
                        }
                        if (outcome.equals("背包有余料")) context.workspace().recordManagedAcquired("minecraft:stone", 1);
                        return TaskModuleResult.succeeded(outcome);
                    }
                    public void cancel() {}
                };
            }
        };
        var classify = new TaskModuleRuntimeFactory() {
            public String moduleId() { return AutoClassifyDefinition.CLASSIFICATION_MODULE; }
            public TaskModuleExecutor create(TaskStep step, TaskExecutionContext context) {
                assertTrue(context.workspace().classificationTask());
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() { return TaskModuleResult.succeeded("盘点结束"); }
                    public TaskModuleResult tick() { return start(); }
                    public void cancel() {}
                };
            }
        };
        var registry = new TaskModuleRuntimeRegistry(nav, ports.droppedItems(), ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(), List.of(factory, classify));
        var clock = new MutableClock();
        var runs = new TaskRunManager(nav, registry, dev.stowling.automation.WorldObservation::disconnected, clock);
        runs.refreshTriggers(config);
        var run = runs.startOnce(pickup, config);
        runs.tick();
        if (outcome.equals("已取消")) runs.cancelTask(pickup.id());
        runs.tick();
        var finished = runs.runs().stream().filter(r -> r.runId().equals(run.runId())).findFirst().orElseThrow();
        assertTrue(finished.message().contains(outcome), finished::message);
        assertEquals(switch (outcome) {
            case "已取消" -> TaskRunState.CANCELLED;
            case "存箱数量待核实" -> TaskRunState.INTERRUPTION_FAILED;
            default -> TaskRunState.SUCCEEDED;
        }, finished.state());
        assertEquals(outcome.equals("存箱数量待核实") ? unknown : Map.of(), finished.storageToVerify());
        clock.advance(Duration.ofSeconds(3));
        runs.tick();
        assertFalse(runs.runs().stream().anyMatch(r -> r.taskId().equals(classification.id())));
        clock.advance(Duration.ofSeconds(1));
        runs.tick();
        assertEquals(outcome.startsWith("范围内") || outcome.startsWith("已拾取") ? 1 : 0,
                runs.runs().stream().filter(r -> r.taskId().equals(classification.id())
                        && r.state() == TaskRunState.SUCCEEDED && r.message().equals("盘点结束")).count());
    }

    @ParameterizedTest
    @ValueSource(strings = {ConfigValidator.DROPPED_ITEM_PICKUP, AutoClassifyDefinition.CLASSIFICATION_MODULE,
            TaskDefinition.ORGANIZE_ZONES, TaskDefinition.AUTO_CRAFT_RESTOCK})
    void failedCargoRoundSettlesBeforeNextRunEvenWhenQueueWasEmpty(String module) {
        checkFailedCargoCleanup(module, true, true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedRestockUsesOverflowWithOrWithoutGroundBoxes(boolean boxes) {
        checkFailedCargoCleanup(TaskDefinition.AUTO_CRAFT_RESTOCK, false, boxes);
    }

    @Test
    void failedRestockPrefersExplicitDestinationOverOverflow() {
        checkFailedCargoCleanup(TaskDefinition.AUTO_CRAFT_RESTOCK, true, false);
    }

    private void checkFailedCargoCleanup(String module, boolean explicit, boolean boxes) {
        var nav = new RecordingNavigation();
        var base = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var actions = new ArrayList<String>();
        var job = new TaskModuleRuntimeFactory() {
            public String moduleId() { return module; }
            public TaskModuleExecutor create(TaskStep step, TaskExecutionContext context) {
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() {
                        actions.add("取货");
                        context.workspace().recordManagedAcquired("minecraft:stone", 3);
                        return TaskModuleResult.failed("操作受阻");
                    }
                    public TaskModuleResult tick() { throw new AssertionError("不应重新取货"); }
                    public void cancel() {}
                };
            }
        };
        var factories = new ArrayList<>(dev.stowling.v2.runtime.modules.StandardTaskModuleFactories.create());
        factories.removeIf(f -> f.moduleId().equals(module));
        factories.add(job);
        var ports = new TaskModuleRuntimeRegistry(nav, base.droppedItems(), base.containerRegions(),
                base.containerTransfers(), base.containerWithdrawals(), base.categoryZones(), factories);
        var point = UUID.randomUUID();
        var destination = "coordinate:" + point;
        ports.setStorageAutomation(new StorageAutomationPort() {
            public boolean hasTemporaryResources(UUID id) { return boxes && actions.size() == 1; }
            public TaskModuleExecutor deposit(TaskExecutionContext ctx, ContainerTarget target,
                    Map<String, Integer> items) { throw new AssertionError(); }
            public TaskModuleExecutor cleanup(TaskExecutionContext ctx) {
                assertEquals(destination, ctx.workspace().cleanupPolicy().destinationRef());
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() {
                        if (boxes) actions.add("收盒");
                        return TaskModuleResult.running("准备存货");
                    }
                    public TaskModuleResult tick() {
                        assertEquals(Map.of("minecraft:stone", 3), ctx.workspace().managedItems());
                        ctx.workspace().consumeManaged("minecraft:stone", 3);
                        actions.add("存货");
                        return TaskModuleResult.succeeded("已归还");
                    }
                    public void cancel() {}
                };
            }
        });
        var parameters = TaskDefinition.AUTO_CRAFT_RESTOCK.equals(module) ? Map.of(
                "overflowRef", explicit ? "region:" + UUID.randomUUID() : destination,
                "targetRef", "category-zone:" + UUID.randomUUID(), "workAreaRef", "region:" + UUID.randomUUID(),
                "emptyBoxSourceRef", "region:" + UUID.randomUUID(),
                "sources", "[{\"kind\":\"REGION\",\"ref\":\"region:" + UUID.randomUUID() + "\"}]")
                : Map.of("allZones", "true");
        var step = TaskStep.action(UUID.randomUUID(), module, parameters);
        var task = new TaskDefinition(UUID.randomUUID(), "搬运", TaskPriority.NORMAL, false, List.of(step),
                dev.stowling.v2.model.TaskInterruptionMode.NONE, null, false, false, null,
                dev.stowling.v2.model.TaskCleanupPolicy.DEFAULT.withDestination(explicit ? destination : null));
        var manager = new TaskRunManager(nav, ports);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "分类区", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(0, 64, 0, 0, 64, 0),
                        new AreaBounds(1, 64, 0, 1, 64, 0), "DIRECT_BLOCK_ID")));
        manager.startOnce(task, new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point), List.of(task),
                List.of(), List.of(zone), List.of()));
        for (int i = 0; i < 10; i++) manager.tick();
        assertEquals(boxes ? List.of("取货", "收盒", "存货") : List.of("取货", "存货"),
                actions, manager.runs().getFirst()::message);
        assertEquals(explicit ? destination : null, task.cleanupPolicy().destinationRef());
        assertFalse(manager.busy());
        assertEquals(TaskRunState.FAILED, manager.runs().getFirst().state());
        assertTrue(manager.runs().getFirst().message().contains("操作受阻"));
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-23T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
        }
    }

    @Test
    void createsTheSelectedUrgentTaskOnlyAfterTheSourceSucceeds() {
        for (NavigationStatus status : List.of(NavigationStatus.ARRIVED, NavigationStatus.FAILED)) {
            UUID point = UUID.randomUUID();
            TaskDefinition next = task("Next task", TaskPriority.URGENT, false, step(point));
            TaskDefinition pickup = task("Pickup", TaskPriority.NORMAL, false, step(point),
                    TaskStep.createTask(UUID.randomUUID(), Map.of(
                            ConfigValidator.TASK_REF, "task:" + next.id(),
                            ConfigValidator.CREATE_AFTER_SUCCESS, "true")));
            AppConfig config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates(point),
                    List.of(pickup, next));
            var manager = new TaskRunManager(new RecordingNavigation(status, NavigationStatus.ARRIVED));
            var run = manager.start(pickup, config, null);

            for (int tick = 0; tick < 8; tick++) manager.tick();

            var completed = manager.runs().stream().filter(item -> item.runId().equals(run.runId()))
                    .findFirst().orElseThrow();
            boolean succeeded = status == NavigationStatus.ARRIVED;
            assertEquals(succeeded ? TaskRunState.SUCCEEDED : TaskRunState.FAILED,
                    completed.state());
            assertEquals(succeeded, manager.runs().stream()
                    .anyMatch(item -> item.taskId().equals(next.id())));
        }
    }

    @Test
    void runsLinearMovementStepsInOrderAndCoalescesDuplicateRequests() {
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        TaskDefinition task = task(step(firstId), step(secondId));
        RecordingNavigation navigation = new RecordingNavigation(
                NavigationStatus.ARRIVED,
                NavigationStatus.ARRIVED
        );
        TaskRunManager manager = new TaskRunManager(navigation);

        TaskRunSnapshot first = manager.start(
                task,
                coordinates(firstId, secondId)
        );
        TaskRunSnapshot duplicate = manager.start(
                task,
                coordinates(firstId, secondId)
        );
        assertEquals(first.runId(), duplicate.runId());
        for (int tick = 0; tick < 4; tick++) {
            manager.tick();
        }

        assertEquals(
                List.of(
                        new BlockPosition(0, 64, 0),
                        new BlockPosition(10, 64, 10)
                ),
                navigation.positions()
        );
        assertEquals(TaskRunState.SUCCEEDED, manager.runs().getFirst().state());
        assertEquals(2, manager.runs().getFirst().completedSteps());
        assertTrue(manager.status().isEmpty());
    }

    @Test
    void urgentManualTaskWaitsForTheCurrentRoundToFinish() {
        UUID coordinateId = UUID.randomUUID();
        TaskDefinition background = task(
                "Classify",
                TaskPriority.BACKGROUND,
                false,
                step(coordinateId)
        );
        TaskDefinition urgent = task(
                "Emergency",
                TaskPriority.URGENT,
                false,
                step(coordinateId)
        );
        RecordingNavigation navigation = new RecordingNavigation(
                NavigationStatus.ARRIVED,
                NavigationStatus.ARRIVED
        );
        TaskRunManager manager = new TaskRunManager(navigation);

        TaskRunSnapshot firstBackground = manager.start(
                background,
                coordinates(coordinateId)
        );
        manager.tick();
        TaskRunSnapshot urgentRun = manager.start(
                urgent,
                coordinates(coordinateId)
        );
        assertEquals(TaskRunState.QUEUED, urgentRun.state());

        for (int tick = 0; tick < 7; tick++) {
            manager.tick();
        }

        assertEquals(
                List.of(
                        new BlockPosition(0, 64, 0),
                        new BlockPosition(0, 64, 0)
                ),
                navigation.positions()
        );
        assertEquals(
                TaskRunState.SUCCEEDED,
                manager.runs().stream()
                        .filter(run -> run.runId().equals(urgentRun.runId()))
                        .findFirst()
                        .orElseThrow()
                        .state()
        );
        assertEquals(
                TaskRunState.SUCCEEDED,
                manager.runs().stream()
                        .filter(run -> run.runId()
                                .equals(firstBackground.runId()))
                        .findFirst()
                        .orElseThrow()
                        .state()
        );
        assertFalse(manager.runs().stream().anyMatch(
                run -> run.taskId().equals(background.id())
                        && !run.runId().equals(firstBackground.runId())
                        && run.state() == TaskRunState.SUCCEEDED
        ));
    }

    @Test
    void lowerPriorityTaskWaitsWithoutInterruptingActiveRun() {
        UUID coordinateId = UUID.randomUUID();
        TaskDefinition normal = task(
                "Normal",
                TaskPriority.NORMAL,
                false,
                step(coordinateId)
        );
        TaskDefinition background = task(
                "Background",
                TaskPriority.BACKGROUND,
                false,
                step(coordinateId)
        );
        TaskRunManager manager = new TaskRunManager(
                new RecordingNavigation(
                        NavigationStatus.ARRIVED,
                        NavigationStatus.ARRIVED
                )
        );

        manager.start(normal, coordinates(coordinateId));
        manager.tick();
        TaskRunSnapshot backgroundRun = manager.start(
                background,
                coordinates(coordinateId)
        );

        assertEquals(TaskRunState.QUEUED, backgroundRun.state());
        assertEquals(
                TaskRunState.RUNNING,
                manager.status().orElseThrow().state()
        );
        assertEquals(1, manager.queued().size());
    }

    @Test
    void backgroundTaskRequeuesAfterCompletionCooldown() {
        UUID coordinateId = UUID.randomUUID();
        TaskDefinition task = task(
                "Monitor",
                TaskPriority.BACKGROUND,
                true,
                step(coordinateId)
        );
        TaskRunManager manager = new TaskRunManager(
                new RecordingNavigation(NavigationStatus.ARRIVED)
        );

        TaskRunSnapshot firstRun = manager.start(
                task,
                coordinates(coordinateId)
        );
        manager.tick();
        manager.tick();

        assertEquals(
                TaskRunState.SUCCEEDED,
                manager.runs().stream()
                        .filter(run -> run.runId().equals(firstRun.runId()))
                        .findFirst()
                        .orElseThrow()
                        .state()
        );
        assertEquals(1, manager.queued().size());
        for (int tick = 0; tick < 100; tick++) {
            manager.tick();
        }
        assertTrue(manager.status().isPresent());
    }

    @Test
    void failsTheRunWhenNavigationFails() {
        UUID coordinateId = UUID.randomUUID();
        TaskRunManager manager = new TaskRunManager(
                new RecordingNavigation(NavigationStatus.FAILED)
        );

        manager.start(task(step(coordinateId)), coordinates(coordinateId));
        manager.tick();
        manager.tick();

        assertEquals(TaskRunState.FAILED, manager.runs().getFirst().state());
        assertEquals(0, manager.runs().getFirst().completedSteps());
        assertTrue(manager.anomalies().isEmpty());
    }

    @Test
    void laterStepCreationFailurePreservesCompletedProgress() {
        UUID coordinateId = UUID.randomUUID();
        RecordingNavigation navigation = new RecordingNavigation(
                NavigationStatus.ARRIVED
        );
        TaskRunManager manager = new TaskRunManager(navigation);
        TaskStep broken = TaskStep.action(
                UUID.randomUUID(),
                "UNKNOWN_TEST_ACTION",
                Map.of()
        );
        TaskRunSnapshot run = manager.start(
                task(step(coordinateId), broken),
                coordinates(coordinateId)
        );

        manager.tick();
        manager.tick();

        TaskRunSnapshot failed = manager.runs().stream()
                .filter(candidate -> candidate.runId().equals(run.runId()))
                .findFirst()
                .orElseThrow();
        assertEquals(TaskRunState.FAILED, failed.state());
        assertEquals(1, failed.completedSteps());
        assertEquals(2, failed.totalSteps());
        assertTrue(failed.message().contains("第 2 步（UNKNOWN_TEST_ACTION）"));
        assertTrue(manager.status().isEmpty());
    }

    @Test
    void cancelsOnlyTheActiveRun() {
        UUID coordinateId = UUID.randomUUID();
        TaskRunManager manager = new TaskRunManager(
                new RecordingNavigation(NavigationStatus.ARRIVED)
        );
        TaskRunSnapshot run = manager.start(
                task(step(coordinateId)),
                coordinates(coordinateId)
        );

        manager.tick();
        manager.cancel(run.runId());
        manager.tick();

        assertEquals(TaskRunState.CANCELLED, manager.runs().getFirst().state());
        assertTrue(manager.status().isEmpty());
        assertThrows(
                TaskRunNotFoundException.class,
                () -> manager.cancel(run.runId())
        );
    }

    @Test
    void freezesCoordinatesForTheCurrentRun() {
        UUID coordinateId = UUID.randomUUID();
        RecordingNavigation navigation = new RecordingNavigation(
                NavigationStatus.ARRIVED,
                NavigationStatus.ARRIVED
        );
        TaskRunManager manager = new TaskRunManager(navigation);
        TaskDefinition task = task(step(coordinateId));

        manager.start(
                task,
                List.of(new CoordinatePoint(
                        coordinateId,
                        "Original",
                        0,
                        64,
                        0
                ))
        );
        manager.tick();
        manager.tick();
        manager.start(
                task,
                List.of(new CoordinatePoint(
                        coordinateId,
                        "Moved",
                        30,
                        70,
                        -20
                ))
        );
        manager.tick();
        manager.tick();

        assertEquals(
                List.of(
                        new BlockPosition(0, 64, 0),
                        new BlockPosition(30, 70, -20)
                ),
                navigation.positions()
        );
    }

    @Test
    void failsWhenConfiguredDimensionDoesNotMatch() {
        UUID coordinateId = UUID.randomUUID();
        RecordingNavigation navigation = new RecordingNavigation(
                NavigationStatus.ARRIVED
        ).rejectingDimensions();
        TaskRunManager manager = new TaskRunManager(navigation);
        CoordinatePoint target = new CoordinatePoint(
                coordinateId,
                "Nether",
                0,
                64,
                0,
                "minecraft:the_nether",
                null
        );

        manager.start(task(step(coordinateId)), List.of(target));
        manager.tick();

        assertEquals(TaskRunState.FAILED, manager.runs().getFirst().state());
        assertTrue(navigation.positions().isEmpty());
    }

    @Test
    void movingToASavedCoordinateRequiresExactArrivalEvenWithAPickupRadius() {
        UUID coordinateId = UUID.randomUUID();
        RecordingNavigation navigation = new RecordingNavigation(
                NavigationStatus.ARRIVED
        );
        TaskRunManager manager = new TaskRunManager(navigation);
        CoordinatePoint target = new CoordinatePoint(
                coordinateId,
                "Nearby",
                0,
                64,
                0,
                null,
                7
        );

        manager.start(task(step(coordinateId)), List.of(target));
        manager.tick();
        manager.tick();

        assertEquals(List.of(0), navigation.radii());
    }

    private static TaskDefinition task(TaskStep... steps) {
        return new TaskDefinition(
                UUID.randomUUID(),
                "Travel",
                List.of(steps)
        );
    }

    private static TaskDefinition task(
            String name,
            TaskPriority priority,
            boolean repeatWhenIdle,
            TaskStep... steps
    ) {
        return new TaskDefinition(
                UUID.randomUUID(),
                name,
                priority,
                repeatWhenIdle,
                List.of(steps),
                null,
                null,
                false,
                true
        );
    }

    private static TaskStep step(UUID coordinateId) {
        return new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.MOVE_TO_COORDINATE,
                Map.of(ConfigValidator.COORDINATE_ID, coordinateId.toString())
        );
    }

    private static List<CoordinatePoint> coordinates(UUID first, UUID second) {
        return List.of(
                new CoordinatePoint(first, "First", 0, 64, 0),
                new CoordinatePoint(second, "Second", 10, 64, 10)
        );
    }

    private static List<CoordinatePoint> coordinates(UUID coordinateId) {
        return List.of(new CoordinatePoint(
                coordinateId,
                "Target",
                0,
                64,
                0
        ));
    }

    private static final class RecordingNavigation implements NavigationPort {
        private final Deque<NavigationStatus> statuses;
        private final List<BlockPosition> positions = new ArrayList<>();
        private final List<Integer> radii = new ArrayList<>();
        private boolean active;
        private boolean dimensionsAllowed = true;

        private RecordingNavigation(NavigationStatus... statuses) {
            this.statuses = new ArrayDeque<>(List.of(statuses));
        }

        @Override
        public NavigationStatus start(BlockPosition target) {
            positions.add(target);
            active = true;
            return NavigationStatus.NAVIGATING;
        }

        @Override
        public NavigationStatus status(BlockPosition target) {
            return status(target, null);
        }

        @Override
        public NavigationStatus status(BlockPosition target, Integer radius) {
            if (!active || statuses.isEmpty()) {
                return NavigationStatus.FAILED;
            }
            radii.add(radius);
            NavigationStatus status = statuses.removeFirst();
            if (status != NavigationStatus.NAVIGATING) {
                active = false;
            }
            return status;
        }

        @Override
        public boolean isInDimension(String dimension) {
            return dimensionsAllowed;
        }

        @Override
        public void cancel() {
            active = false;
        }

        @Override
        public StopOutcome requestStop() {
            active = false;
            return StopOutcome.CLEAN;
        }

        private List<BlockPosition> positions() {
            return List.copyOf(positions);
        }

        private List<Integer> radii() {
            return List.copyOf(radii);
        }

        private RecordingNavigation rejectingDimensions() {
            dimensionsAllowed = false;
            return this;
        }
    }
}
