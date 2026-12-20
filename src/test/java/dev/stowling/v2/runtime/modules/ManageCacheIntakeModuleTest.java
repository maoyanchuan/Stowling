package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.ShulkerOperationsPort.ShulkerHandle;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.EmptyBoxWarehousePolicy;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.TaskRunState;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.TaskAnomalyLog;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ManageCacheIntakeModuleTest {
    private static final String STONE = "minecraft:stone";
    private static final String BOX = "minecraft:shulker_box#packed";
    private static final ContainerTarget CACHE =
            new ContainerTarget(new BlockPosition(0, 64, 0), "minecraft:chest");

    @Test
    void capacityUsesTotalSlotsInsteadOfAveragingEachContainersPercentage() {
        var workspace = new TaskRunWorkspace();
        var barrel = new ContainerTarget(new BlockPosition(1, 64, 0), "minecraft:barrel");
        workspace.recordCacheCapacity(CACHE, 54, 43);
        workspace.recordCacheCapacity(barrel, 27, 21);
        assertFalse(workspace.cacheAtThreshold(List.of(CACHE, barrel), 80));
        workspace.recordCacheCapacity(barrel, 27, 22);
        assertTrue(workspace.cacheAtThreshold(List.of(CACHE, barrel), 80));
        workspace.recordCacheCapacity(CACHE, 54, 1);
        assertFalse(workspace.cacheAtThreshold(List.of(CACHE, barrel), 80));
    }

    @Test
    void belowThresholdStoresLooseItemsAndKeepsCollecting() {
        var scenario = new Scenario(79, false);
        assertEquals(TaskModuleState.SUCCEEDED, scenario.run("PACK_FIRST", true).state());
        assertEquals(List.of("scan", "store"), scenario.events);
        assertTrue(scenario.workspace.managedItems().isEmpty());
    }

    @Test
    void atThresholdPacksBeforeStoringWithoutStartingClassification() {
        var scenario = new Scenario(80, false);
        assertEquals(TaskModuleState.SUCCEEDED, scenario.run("PACK_FIRST", true).state());
        assertEquals(List.of("scan", "pack"), scenario.events);
    }

    @Test
    void packedBoxesThatCannotFitTriggerClassificationInsideTheCollectingRun() {
        var scenario = new Scenario(100, true);
        assertEquals(TaskModuleState.SUCCEEDED, scenario.run("PACK_FIRST", true).state());
        assertEquals(List.of("scan", "pack", "classify", "store"), scenario.events);
        assertTrue(scenario.workspace.managedItems().isEmpty());
    }

    @Test
    void classificationFirstFreesCacheAtTheThresholdEvenWhenTheBatchStillFits() {
        var scenario = new Scenario(80, false);
        assertEquals(TaskModuleState.SUCCEEDED, scenario.run("CLASSIFY_FIRST", true).state());
        assertEquals(List.of("scan", "store", "classify", "store"), scenario.events);
    }

    @Test
    void disabledClassificationKeepsThePackedCargoWhenCacheIsCompletelyFull() {
        var scenario = new Scenario(100, true);
        TaskModuleResult result = scenario.run("PACK_FIRST", false);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().contains("请启用分类"));
        assertEquals(Map.of(BOX, 1), scenario.workspace.managedItems());
    }

    @Test
    void inlineLostBoxAlwaysUsesItsRecoveryOwnerAndHandsBackOtherCargoBeforeSkipping() {
        var scenario = new Scenario(100, true);
        var log = new TaskAnomalyLog();
        UUID taskId = UUID.randomUUID();
        UUID runId = scenario.workspace.inventoryAccount().ownerId();
        scenario.workspace.configureAnomalies(log, taskId, "Pickup", runId, "overworld",
                java.time.Clock.systemUTC());
        var module = scenario.startBoxRecovery();
        UUID child = scenario.sorting.inventoryAccount().ownerId();
        assertNotEquals(runId, child);
        assertEquals(child, scenario.workspace.currentRecoveryOwner());

        scenario.sorting.inventoryAccount().recordWithdrawn(STONE, 3);
        scenario.sorting.recordLostShulker(CACHE.position(), "丢盒");
        scenario.recoveryResult = TaskModuleResult.skipped("丢盒");
        assertEquals(scenario.recoveryResult.state(), module.tick().state());
        assertEquals(Map.of(BOX, 1, STONE, 3), scenario.workspace.managedItems());
        assertTrue(scenario.sorting.managedItems().isEmpty());
        assertEquals(List.of(child, runId), scenario.adoption);
        assertEquals(runId, scenario.workspace.currentRecoveryOwner());
        assertEquals(1, log.list().size());
        assertEquals(taskId, log.list().getFirst().taskId());
        assertEquals(runId, log.list().getFirst().runId());
        assertEquals("DANGER", log.list().getFirst().severity());
    }

    @Test
    void forceStopReleasesBothOwnersWhileInlineRecoveryCannotStopSafely() {
        var scenario = new Scenario(100, true);
        var registry = TaskModuleRuntimeRegistry.unavailablePorts(scenario);
        scenario.recoveryResult = TaskModuleResult.waiting("回收中");
        var child = new TaskDefinition(UUID.randomUUID(), "Child", List.of(scenario.classificationStep));
        var parent = new TaskDefinition(UUID.randomUUID(), "Parent", List.of(
                TaskStep.action(UUID.randomUUID(), EmptyBoxWarehousePolicy.SETTLE_MODULE, Map.of()),
                TaskStep.action(UUID.randomUUID(), "MANAGE_CACHE_INTAKE", Map.of(
                        "cacheIntakeMode", "CLASSIFY_FIRST", "cacheThresholdPercent", "80",
                        "classificationTaskRef", "task:" + child.id()))));
        registry.setStorageAutomation(scenario);
        var manager = new TaskRunManager(scenario, registry);
        var run = manager.startOnce(parent, new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(), List.of(parent, child)));
        for (int tick = 0; tick < 20 && scenario.sorting == null; tick++) manager.tick();
        UUID inline = scenario.sorting.inventoryAccount().ownerId();
        assertNotEquals(run.runId(), inline);
        assertEquals(List.of(inline), scenario.activeBoxes.stream().map(ShulkerHandle::owner).toList());
        manager.forceStop(run.runId());
        manager.tick();
        assertEquals(TaskRunState.CANCELLED, manager.runs().getFirst().state());
        assertTrue(scenario.activeBoxes.isEmpty());
        assertTrue(scenario.released.containsAll(List.of(run.runId(), inline)));
    }

    private static final class Scenario implements StorageAutomationPort, NavigationPort {
        private final TaskRunWorkspace workspace = new TaskRunWorkspace();
        private final List<String> events = new ArrayList<>();
        private final int occupied;
        private boolean blocked;
        private TaskRunWorkspace sorting;
        private final TaskStep classificationStep = TaskStep.action(UUID.randomUUID(),
                AutoClassifyDefinition.CLASSIFICATION_MODULE, Map.of("cacheLocationRef", "region:" + UUID.randomUUID()));
        private final List<ShulkerHandle> activeBoxes = new ArrayList<>();
        private final List<UUID> released = new ArrayList<>();
        private TaskModuleResult recoveryResult;
        private List<UUID> adoption;

        private Scenario(int occupied, boolean blocked) {
            this.occupied = occupied;
            this.blocked = blocked;
            workspace.inventoryAccount().recordCollected(STONE, 64);
            workspace.setContainerScan(ContainerScanResult.success(List.of(CACHE)));
        }

        private TaskModuleResult run(String mode, boolean classificationEnabled) {
            var module = module(mode, classificationEnabled);
            TaskModuleResult result = module.start();
            for (int tick = 0; tick < 30 && (result.state() == TaskModuleState.RUNNING
                    || result.state() == TaskModuleState.WAITING); tick++) {
                result = module.tick();
            }
            return result;
        }

        private ManageCacheIntakeModule startBoxRecovery() {
            recoveryResult = TaskModuleResult.waiting("回收中");
            var module = module("PACK_FIRST", true);
            for (int tick = 0; sorting == null && tick < 10; tick++) module.tick();
            org.junit.jupiter.api.Assertions.assertNotNull(sorting);
            return module;
        }

        private ManageCacheIntakeModule module(String mode, boolean classificationEnabled) {
            var registry = TaskModuleRuntimeRegistry.unavailablePorts(this);
            var task = new TaskDefinition(UUID.randomUUID(), "Classify", TaskPriority.BACKGROUND,
                    false, List.of(classificationStep));
            workspace.configureTasks(Map.of(task.id(), task));
            var inventory = new PlayerInventoryManager(() -> Optional.of(
                    new PlayerInventorySnapshot(workspace.managedItems())));
            var context = new TaskExecutionContext(this, registry.droppedItems(),
                    registry.containerRegions(), registry.containerTransfers(),
                    registry.containerWithdrawals(), registry.containerInspections(),
                    registry.categoryMarkerCache(), registry.foodConsumption(),
                    registry.categoryZones(), Map.of(), Map.of(), Map.of(), workspace,
                    inventory, this);
            return new ManageCacheIntakeModule(context, TaskStep.action(UUID.randomUUID(),
                    "MANAGE_CACHE_INTAKE", Map.of("cacheIntakeMode", mode,
                            "cacheThresholdPercent", "80", "classificationTaskRef",
                            classificationEnabled ? "task:" + task.id() : "")));
        }

        @Override
        public TaskModuleExecutor settleEmptyBoxes(TaskExecutionContext context) {
            return action(() -> {
                context.workspace().setContainerScan(ContainerScanResult.success(List.of(CACHE)));
                context.workspace().recordCacheCapacity(CACHE, 100, occupied);
            });
        }

        @Override
        public TaskModuleExecutor classifyItems(TaskExecutionContext context, TaskStep step) {
            assertEquals(classificationStep, step);
            events.add("classify");
            sorting = context.workspace();
            assertEquals(new ShulkerPolicy(false, false, false, false, true, false),
                    context.shulkerPolicy());
            if (recoveryResult == null) return action(() -> blocked = false);
            activeBoxes.add(new ShulkerHandle(UUID.randomUUID(), sorting.inventoryAccount().ownerId(),
                    "overworld", CACHE.position(), BOX, Map.of(STONE, 64), null, true));
            return new TaskModuleExecutor() {
                public TaskModuleResult start() { return recoveryResult; }
                public TaskModuleResult tick() { return recoveryResult; }
                public boolean safeToStop() { return recoveryResult.state() != TaskModuleState.WAITING; }
                public void requestStop() {}
                public void cancel() {}
            };
        }

        @Override
        public void releaseTemporaryResources(UUID owner) {
            released.add(owner);
            activeBoxes.removeIf(handle -> handle.owner().equals(owner));
        }

        @Override
        public void adoptTemporaryResources(UUID previousOwner, UUID nextOwner) {
            adoption = List.of(previousOwner, nextOwner);
        }

        @Override
        public TaskModuleExecutor scanCacheContents(TaskExecutionContext context,
                List<ContainerTarget> containers) {
            return action(() -> {
                events.add("scan");
                workspace.recordCacheCapacity(CACHE, 100, occupied);
            });
        }

        @Override
        public TaskModuleExecutor storeCacheIntake(TaskExecutionContext context,
                List<ContainerTarget> containers, boolean pack) {
            return action(() -> {
                events.add(pack ? "pack" : "store");
                if (pack && workspace.managedItems().containsKey(STONE)) {
                    workspace.consumeDeposit("managed", workspace.managedItems(), Map.of());
                    workspace.inventoryAccount().recordWithdrawn(BOX, 1);
                }
                if (!blocked) {
                    workspace.consumeDeposit("managed", workspace.managedItems(), Map.of());
                }
            });
        }

        private static TaskModuleExecutor action(Runnable body) {
            return new TaskModuleExecutor() {
                @Override
                public TaskModuleResult start() {
                    return tick();
                }

                @Override
                public TaskModuleResult tick() {
                    body.run();
                    return TaskModuleResult.succeeded("done");
                }

                @Override
                public void cancel() {
                }
            };
        }

        @Override
        public NavigationStatus start(BlockPosition target) {
            throw new AssertionError("unexpected navigation during cache intake");
        }

        @Override
        public dev.stowling.schedule.StopOutcome requestStop() {
            cancel();
            return dev.stowling.schedule.StopOutcome.CLEAN;
        }

        @Override
        public NavigationStatus status(BlockPosition target) {
            return NavigationStatus.ARRIVED;
        }

        @Override
        public void cancel() {
        }

        @Override
        public TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
                Map<String, Integer> items) {
            throw new AssertionError("unexpected category packing");
        }

        @Override
        public TaskModuleExecutor cleanup(TaskExecutionContext context) {
            throw new AssertionError("unexpected cleanup");
        }
    }
}
