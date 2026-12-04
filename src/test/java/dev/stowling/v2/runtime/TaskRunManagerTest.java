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
import dev.stowling.v2.model.EmptyBoxWarehousePolicy;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.modules.StorageAutomationPort;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeFactory;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class TaskRunManagerTest {
    @ParameterizedTest
    @EnumSource(AutoClassifyDefinition.Kind.class)
    void onlyStandaloneClassificationKeepsClassificationWorkspaceThroughCleanup(AutoClassifyDefinition.Kind kind) {
        var point = UUID.randomUUID();
        var navigation = new RecordingNavigation(NavigationStatus.ARRIVED, NavigationStatus.ARRIVED);
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        List<Boolean> normal = new ArrayList<>();
        List<Boolean> cleanup = new ArrayList<>();
        List<Boolean> reselect = new ArrayList<>();
        ports.setStorageAutomation(new StorageAutomationPort() {
            @Override
            public TaskModuleExecutor settleEmptyBoxes(TaskExecutionContext context) {
                normal.add(context.workspace().classificationTask());
                reselect.add(context.workspace().pickupCacheOpenHandReselectEnabled());
                assertEquals(context.workspace().classificationTask(),
                        context.workspace().packingRecoveryStandBeforePlaceEnabled());
                return ports.create(step(point), context);
            }

            @Override
            public boolean hasTemporaryResources(UUID runId) {
                return normal.size() > cleanup.size();
            }

            @Override
            public TaskModuleExecutor cleanup(TaskExecutionContext context) {
                cleanup.add(context.workspace().classificationTask());
                assertEquals(context.workspace().classificationTask(),
                        context.workspace().packingRecoveryStandBeforePlaceEnabled());
                assertFalse(context.workspace().pickupCacheOpenHandReselectEnabled());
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
                null, null, null, null, null, true, true);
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
        assertEquals(List.of(kind == AutoClassifyDefinition.Kind.PICKUP, false), reselect);
    }

    @Test
    void combinedPickupAndClassificationShareReturnStepsButOnlyPickupCanOpenWithAFullHand() {
        var config = combinedPickupConfig(false);
        var pickup = config.tasks().getFirst();
        var classification = config.tasks().get(1);
        var cleanup = config.tasks().getLast();
        for (var source : List.of(pickup, classification, cleanup)) {
            var probe = new FlowProbe();
            var run = probe.manager.startOnce(source, config);
            probe.manager.tick();
            var workspace = probe.context.workspace();
            boolean collecting = source == pickup;
            assertEquals(collecting ? 2 : 0, countPickupDeposits(pickup.steps(), workspace));
            assertEquals(0, countPickupDeposits(classification.steps(), workspace));
            assertEquals(source == cleanup ? 1 : 0, countPickupDeposits(cleanup.steps(), workspace));
            if (source == cleanup) continue;

            workspace.recordCollected("minecraft:redstone", 1);
            probe.manager.cancel(run.runId());
            probe.manager.tick();
            probe.manager.tick();
            assertEquals(cleanup.steps().getFirst().id(), probe.step.id());
            assertEquals(0, countPickupDeposits(pickup.steps(), workspace));
            assertEquals(collecting ? 1 : 0, countPickupDeposits(cleanup.steps(), workspace));
        }
    }

    @Test
    void globalCleanupDoesNotInheritThePickupWorkspaceDepositPolicy() {
        var config = combinedPickupConfig(true);
        var probe = new FlowProbe();
        var pickup = config.tasks().getFirst();
        var run = probe.manager.startOnce(pickup, config);
        probe.manager.tick();
        var workspace = probe.context.workspace();
        assertEquals(2, countPickupDeposits(pickup.steps(), workspace));
        workspace.recordCollected("minecraft:redstone", 1);
        probe.manager.cancel(run.runId());
        probe.manager.tick();
        probe.manager.tick();
        assertEquals("GLOBAL_INVENTORY_CLEANUP", probe.step.moduleId());
        assertEquals(0, countPickupDeposits(pickup.steps(), workspace));
        assertEquals(0, countPickupDeposits(config.tasks().getLast().steps(), workspace));
    }

    @Test
    void abandonedInventoryRecoveryBorrowsThePickupIdWithoutItsDepositOrReturnPolicy() {
        var config = combinedPickupConfig(false);
        var probe = new FlowProbe();
        probe.manager.refreshTriggers(config);
        var inventory = probe.registry.inventory();
        var abandoned = inventory.account(UUID.randomUUID());
        abandoned.recordWithdrawn("minecraft:redstone", 1);
        inventory.closeAccount(abandoned);
        probe.manager.tick();
        var run = probe.manager.status().orElseThrow();
        var recovery = probe.manager.diagnostics().readRun(run.runId()).context().task();
        assertEquals(config.tasks().getFirst().id(), recovery.id());
        assertEquals(ConfigValidator.SYNC_PLAYER_INVENTORY, probe.step.moduleId());
        var workspace = probe.context.workspace();
        assertEquals(0, countPickupDeposits(recovery.steps(), workspace));
        assertEquals(0, countPickupDeposits(config.tasks().getFirst().steps(), workspace));
        inventory.claimUnexpected(workspace.inventoryAccount(), java.util.Set.of());
        probe.manager.cancel(run.runId());
        probe.manager.tick();
        probe.manager.tick();
        var cleanup = config.tasks().getLast();
        assertEquals(cleanup.steps().getFirst().id(), probe.step.id());
        assertEquals(0, countPickupDeposits(cleanup.steps(), workspace));
    }

    private static int countPickupDeposits(List<TaskStep> steps, TaskRunWorkspace workspace) {
        int count = 0;
        for (TaskStep step : steps) {
            if (workspace.isPickupCacheDeposit(step.id())) {
                assertEquals(ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS, step.moduleId());
                assertEquals("output:container", step.parameters().get(ConfigValidator.TARGET_REF));
                count++;
            }
            count += countPickupDeposits(step.steps(), workspace) + countPickupDeposits(step.otherwise(), workspace);
        }
        return count;
    }

    private static AppConfig combinedPickupConfig(boolean globalCleanup) {
        var point = new CoordinatePoint(UUID.randomUUID(), "Pickup", 0, 64, 0);
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 1);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Storage", List.of(new CategoryBindingDefinition(
                UUID.randomUUID(), new AreaBounds(4, 64, 0, 4, 64, 0), new AreaBounds(4, 64, 1, 4, 64, 1),
                "DIRECT_BLOCK_ID")));
        var owner = new AutoClassifyDefinition(UUID.randomUUID(), "Combined", true, true, true,
                "coordinate:" + point.id(), 8, "region:" + cache.id(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())), TaskPriority.NORMAL);
        var tasks = AutoClassifyTaskFactory.tasks(owner, List.of());
        // Without a global cleanup destination the manager runs the saved CUSTOM interruption.
        if (!globalCleanup) tasks = tasks.stream().map(task -> new TaskDefinition(task.id(), task.name(),
                task.priority(), task.repeatWhenIdle(), task.steps(), task.interruptionMode(),
                task.interruptionTaskRef(), task.defaultInterruptionFlow(), task.requeueAfterInterruption())).toList();
        return new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point), tasks, List.of(cache),
                List.of(zone), List.of(), List.of(), List.of(owner));
    }

    /** Observes the workspace at the first real module of each flow, before it changes inventory. */
    private static final class FlowProbe {
        private TaskExecutionContext context;
        private TaskStep step;
        private final TaskModuleRuntimeRegistry registry;
        private final TaskRunManager manager;

        FlowProbe() {
            var navigation = new RecordingNavigation();
            var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
            var observer = new DroppedItemObserverPort() {
                public List<DroppedItem> observe(BlockPosition center, int radius) { return List.of(); }
                public List<DroppedItem> observe(RegionDefinition region) { return List.of(); }
                public Optional<Map<String, Integer>> playerItemCounts() {
                    return Optional.of(Map.of("minecraft:redstone", 1));
                }
            };
            var factories = new ArrayList<TaskModuleRuntimeFactory>();
            for (String id : List.of(ConfigValidator.COLLECT_DROPPED_ITEMS, ConfigValidator.SCAN_CONTAINERS_IN_REGION,
                    ConfigValidator.SYNC_PLAYER_INVENTORY, "GLOBAL_INVENTORY_CLEANUP")) {
                factories.add(new TaskModuleRuntimeFactory() {
                    public String moduleId() { return id; }

                    public TaskModuleExecutor create(TaskStep current, TaskExecutionContext execution) {
                        step = current;
                        context = execution;
                        return new TaskModuleExecutor() {
                            public TaskModuleResult start() { return TaskModuleResult.waiting("Await cancellation"); }
                            public TaskModuleResult tick() { return start(); }
                            public void cancel() {}
                        };
                    }
                });
            }
            registry = new TaskModuleRuntimeRegistry(navigation, observer, ports.containerRegions(),
                    ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(), factories);
            manager = new TaskRunManager(navigation, registry);
        }
    }

    @Test
    void pickupDiagnosticsIncludeItsUserSettingsAndThePreparedCacheRegion() {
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
                true, List.of(), List.of(), null));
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
                    new StoragePolicy(mode, 50, true, null));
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
        clock.advance(Duration.ofSeconds(1));
        manager.tick();
        assertEquals(1, manager.runs().stream().filter(item -> item.taskId().equals(next.id())).count());
        for (int tick = 0; tick < 8; tick++) manager.tick();
        assertEquals(1, manager.runs().stream().filter(item -> item.taskId().equals(next.id())).count());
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
    void higherPriorityPreemptsAndRestartsInterruptedTaskFromFirstStep() {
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
                TaskRunState.PREEMPTED,
                manager.runs().stream()
                        .filter(run -> run.runId()
                                .equals(firstBackground.runId()))
                        .findFirst()
                        .orElseThrow()
                        .state()
        );
        assertTrue(manager.runs().stream().anyMatch(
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
    void passesConfiguredRadiusToNavigation() {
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

        assertEquals(List.of(7), navigation.radii());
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
