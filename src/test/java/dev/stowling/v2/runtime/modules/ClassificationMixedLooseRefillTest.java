package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.CategoryMarkerCachePort;
import dev.stowling.automation.CategoryZonePort;
import dev.stowling.automation.ContainerInspectionPort;
import dev.stowling.automation.ContainerRegionPort;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerWithdrawalPort;
import dev.stowling.automation.ContainerWithdrawalResult;
import dev.stowling.automation.DroppedItemObserverPort;
import dev.stowling.automation.FoodConsumptionPort;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.TaskAnomalyLog;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ClassificationMixedLooseRefillTest {
    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void anomalyLogStoresNewestFirstSupportsSingleAndFullClearAndRespectsDebugGate() {
        var log = new TaskAnomalyLog();
        var workspaceOff = new TaskRunWorkspace();
        workspaceOff.configureClassificationTask(true, false);
        workspaceOff.configureAnomalies(log, UUID.randomUUID(), "分类", UUID.randomUUID(),
                "minecraft:overworld", FIXED_CLOCK);
        workspaceOff.recordAnomaly(new BlockPosition(231, -19, 1), "混合箱补散货", "不应记录");
        assertTrue(log.list().isEmpty());

        // Non-classification task cannot enable mixedLooseRefillEnabled.
        var nonClassification = new TaskRunWorkspace();
        nonClassification.configureClassificationTask(false, true);
        assertFalse(nonClassification.mixedLooseRefillEnabled());
        nonClassification.configureAnomalies(log, UUID.randomUUID(), "拾取", UUID.randomUUID(),
                "minecraft:overworld", FIXED_CLOCK);
        nonClassification.recordAnomaly(new BlockPosition(1, 2, 3), "拾取", "不应记录");
        assertTrue(log.list().isEmpty());

        var workspaceOn = new TaskRunWorkspace();
        workspaceOn.configureClassificationTask(true, true);
        workspaceOn.configureAnomalies(log, UUID.randomUUID(), "分类", UUID.randomUUID(),
                "minecraft:overworld", FIXED_CLOCK);
        workspaceOn.recordAnomaly(new BlockPosition(231, -19, 1), "混合箱补散货", "原因一");
        workspaceOn.recordAnomaly(null, "中断收尾", "原因二");
        assertEquals(2, log.list().size());
        assertEquals("中断收尾", log.list().getFirst().location());
        assertEquals("231, -19, 1", log.list().get(1).location());

        assertTrue(log.remove(log.list().getFirst().id()));
        assertEquals(1, log.list().size());
        log.clear();
        assertTrue(log.list().isEmpty());
    }

    @Test
    void depositPackingFailureSkipsSafelyWhenDebugOnAndRespectsTemporaryResourceRedLine() {
        var target = new ContainerTarget(new BlockPosition(231, -19, 1), "minecraft:chest", null,
                new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null, false));
        var cache = new ContainerTarget(new BlockPosition(228, -29, -35), "minecraft:chest");
        var step = TaskStep.action(UUID.randomUUID(), ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                Map.of("targetRef", "output:storage", "retryOnFailure", "true",
                        "itemSource", "carried"));

        // Switch OFF: follows baseline classification retry without writing status anomalies.
        var logOff = new TaskAnomalyLog();
        var ctxOff = depositContext(false, logOff, target, cache, false);
        var resultOff = new DepositItemsActionModule(ctxOff, step).start();
        assertEquals(TaskModuleState.SUCCEEDED, resultOff.state());
        assertTrue(logOff.list().isEmpty());

        // Switch ON + no temporary resources: skips safely and records coordinate + reason.
        var logOn = new TaskAnomalyLog();
        var ctxOn = depositContext(true, logOn, target, cache, false);
        var resultOn = new DepositItemsActionModule(ctxOn, step).start();
        assertEquals(TaskModuleState.SUCCEEDED, resultOn.state());
        assertEquals(1, logOn.list().size());
        assertEquals("231, -19, 1", logOn.list().getFirst().location());
        assertTrue(logOn.list().getFirst().reason().contains("无可用潜影盒落点"));

        // Switch ON + temporary shulker still placed (red line): MUST NOT skip, still logs anomaly.
        var logRedLine = new TaskAnomalyLog();
        var ctxRedLine = depositContext(true, logRedLine, target, cache, true);
        var resultRedLine = new DepositItemsActionModule(ctxRedLine, step).start();
        assertEquals(TaskModuleState.FAILED, resultRedLine.state());
        assertEquals(1, logRedLine.list().size());
        assertEquals("231, -19, 1", logRedLine.list().getFirst().location());
    }

    @Test
    void unreachableSourceContainerSkipsOnlyWhenDebugSwitchIsEnabled() {
        var source = new ContainerTarget(new BlockPosition(228, -29, -35), "minecraft:chest");
        var step = TaskStep.action(UUID.randomUUID(), ConfigValidator.MOVE_TO_COORDINATE,
                Map.of("targetRef", "output:container"));

        var logOff = new TaskAnomalyLog();
        var ctxOff = moveContext(false, logOff, source);
        var off = new MoveToCoordinateModule(ctxOff, step).start();
        assertEquals(TaskModuleState.FAILED, off.state());
        assertTrue(logOff.list().isEmpty());

        var logOn = new TaskAnomalyLog();
        var ctxOn = moveContext(true, logOn, source);
        var on = new MoveToCoordinateModule(ctxOn, step).start();
        assertEquals(TaskModuleState.SUCCEEDED, on.state());
        assertFalse(ctxOn.workspace().cacheHasMore());
        assertEquals(1, logOn.list().size());
        assertEquals("228, -29, -35", logOn.list().getFirst().location());
    }

    @Test
    void sourceWithdrawalFailureSkipsSafelyOnlyWhenDebugSwitchIsEnabled() {
        var source = new ContainerTarget(new BlockPosition(228, -29, -35), "minecraft:chest");
        var step = TaskStep.action(UUID.randomUUID(), ConfigValidator.WITHDRAW_ITEMS,
                Map.of("targetRef", "output:container", "itemSource", "classified"));

        var logOff = new TaskAnomalyLog();
        var ctxOff = withdrawContext(false, logOff, source);
        assertEquals(TaskModuleState.FAILED, new WithdrawItemsModule(ctxOff, step).start().state());
        assertTrue(logOff.list().isEmpty());

        var logOn = new TaskAnomalyLog();
        var ctxOn = withdrawContext(true, logOn, source);
        assertEquals(TaskModuleState.SUCCEEDED, new WithdrawItemsModule(ctxOn, step).start().state());
        assertFalse(ctxOn.workspace().cacheHasMore());
        assertEquals(1, logOn.list().size());
        assertEquals("228, -29, -35", logOn.list().getFirst().location());
    }

    private static TaskExecutionContext depositContext(boolean debugOn, TaskAnomalyLog log,
            ContainerTarget target, ContainerTarget cache, boolean hasTempResource) {
        var workspace = new TaskRunWorkspace();
        workspace.configureClassificationTask(true, debugOn);
        workspace.configureAnomalies(log, UUID.randomUUID(), "分类", UUID.randomUUID(),
                "minecraft:overworld", FIXED_CLOCK);
        workspace.setClassificationDemand(Set.of("minecraft:red_sand"));
        workspace.setResolvedCategories(List.of(target),
                Map.of(target, Set.of("minecraft:red_sand")), List.of(cache));
        workspace.selectNextContainer();
        workspace.recordWithdrawn("minecraft:red_sand", 51);
        workspace.selectStorageTarget("carried", true, java.util.Comparator.comparing(
                c -> c.position().toString()));
        StorageAutomationPort automation = new StorageAutomationPort() {
            @Override
            public TaskModuleExecutor deposit(TaskExecutionContext context,
                    ContainerTarget dest, Map<String, Integer> items) {
                return new TaskModuleExecutor() {
                    @Override
                    public TaskModuleResult start() {
                        return TaskModuleResult.failed("无可用潜影盒落点");
                    }
                    @Override
                    public TaskModuleResult tick() {
                        return start();
                    }
                    @Override
                    public void cancel() {
                    }
                    @Override
                    public boolean safeToStop() {
                        return true;
                    }
                };
            }
            @Override
            public TaskModuleExecutor cleanup(TaskExecutionContext context) {
                throw new UnsupportedOperationException();
            }
            @Override
            public boolean hasTemporaryResources(UUID owner) {
                return hasTempResource;
            }
        };
        return baseContext(workspace, failingNav(), failingWithdrawals(), automation);
    }

    private static TaskExecutionContext moveContext(boolean debugOn, TaskAnomalyLog log,
            ContainerTarget source) {
        var workspace = new TaskRunWorkspace();
        workspace.configureClassificationTask(true, debugOn);
        workspace.configureAnomalies(log, UUID.randomUUID(), "分类", UUID.randomUUID(),
                "minecraft:overworld", FIXED_CLOCK);
        workspace.setContainerScan(ContainerScanResult.success(List.of(source)));
        workspace.selectNextContainer();
        workspace.setCacheHasMore(true);
        return baseContext(workspace, failingNav(), failingWithdrawals(),
                StorageAutomationPort.UNAVAILABLE);
    }

    private static TaskExecutionContext withdrawContext(boolean debugOn, TaskAnomalyLog log,
            ContainerTarget source) {
        var workspace = new TaskRunWorkspace();
        workspace.configureClassificationTask(true, debugOn);
        workspace.configureAnomalies(log, UUID.randomUUID(), "分类", UUID.randomUUID(),
                "minecraft:overworld", FIXED_CLOCK);
        workspace.setContainerScan(ContainerScanResult.success(List.of(source)));
        workspace.selectNextContainer();
        workspace.setCacheHasMore(true);
        var dest = new ContainerTarget(new BlockPosition(231, -19, 1), "minecraft:chest");
        workspace.setCategoryMatch(List.of(dest), Map.of(dest, Set.of("minecraft:red_sand")));
        return baseContext(workspace, failingNav(), failingWithdrawals(),
                StorageAutomationPort.UNAVAILABLE);
    }

    private static TaskExecutionContext baseContext(TaskRunWorkspace workspace, NavigationPort nav,
            ContainerWithdrawalPort withdrawals, StorageAutomationPort automation) {
        var base = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        return new TaskExecutionContext(
                nav,
                base.droppedItems(),
                base.containerRegions(),
                base.containerTransfers(),
                withdrawals,
                base.containerInspections(),
                base.categoryMarkerCache(),
                base.foodConsumption(),
                base.categoryZones(),
                Map.of(),
                Map.of(),
                Map.of(),
                workspace,
                base.inventory(),
                automation
        );
    }

    private static NavigationPort failingNav() {
        return new NavigationPort() {
            @Override
            public NavigationStatus start(BlockPosition target) {
                return NavigationStatus.FAILED;
            }
            @Override
            public NavigationStatus status(BlockPosition target) {
                return NavigationStatus.FAILED;
            }
            @Override
            public void cancel() {
            }
        };
    }

    private static ContainerWithdrawalPort failingWithdrawals() {
        var started = new AtomicBoolean();
        return new ContainerWithdrawalPort() {
            @Override
            public ContainerWithdrawalResult startWithdrawal(ContainerTarget container,
                    Set<String> itemIds) {
                started.set(true);
                return ContainerWithdrawalResult.failed("容器打开超时", Map.of(), true);
            }
            @Override
            public ContainerWithdrawalResult pollWithdrawal() {
                return ContainerWithdrawalResult.failed("容器打开超时", Map.of(), true);
            }
            @Override
            public void cancelWithdrawal() {
                started.set(false);
            }
        };
    }
}
