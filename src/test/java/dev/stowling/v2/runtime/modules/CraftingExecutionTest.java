package dev.stowling.v2.runtime.modules;

import static dev.stowling.automation.WorkstationType.CRAFTING_TABLE;
import static dev.stowling.automation.WorkstationType.STONECUTTER;
import static dev.stowling.v2.runtime.modules.CraftingExecutionResult.State.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot.Amount;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.WorkstationInteractionPort;
import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationInteractionResult;
import dev.stowling.automation.WorkstationInteractionResult.Residue;
import dev.stowling.automation.WorkstationInteractionResult.State;
import dev.stowling.automation.WorkstationType;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.modules.CraftingExecutionRequest.Station;
import dev.stowling.v2.runtime.modules.CraftingPlan.Step;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CraftingExecutionTest {
    private final BlockPosition table = new BlockPosition(10, 64, 10);
    private final BlockPosition feet = new BlockPosition(10, 64, 11);
    private final BlockPosition cutter = new BlockPosition(20, 64, 20);
    private final Map<WorkstationType, Station> stations = Map.of(
            CRAFTING_TABLE, new Station("world", table, feet), STONECUTTER, new Station("world", cutter));
    private final Step shape = new Step(CRAFTING_TABLE, Map.of(0, "raw", 4, "raw"),
            new Amount("part", 1), 4, Map.of("shell", 4L));
    private final Step cut = new Step(STONECUTTER, Map.of(0, "part"), new Amount("tile", 2), 4, Map.of());
    private final CraftingPlan plan = new CraftingPlan(7, "tile", 8, 8, List.of(shape, cut),
            Map.of("raw", 8L), Map.of(), Map.of("shell", 4L), List.of());
    private final CraftingRecipeSnapshot snapshot = new CraftingRecipeSnapshot(7, List.of(
            new CraftingRecipeSnapshot.Recipe(CraftingRecipeSnapshot.Layout.STONECUTTING, 1, 1,
                    Map.of(0, new CraftingRecipeSnapshot.Slot(Map.of("part", Optional.empty()))),
                    cut.resultPerCraft())), List.of());
    private CraftingRecipeSnapshot current = snapshot;
    private final Navigation nav = new Navigation();
    private final PlayerInventoryAccount account = new PlayerInventoryAccount(UUID.randomUUID());
    private PlayerInventorySnapshot bag = bag(8, 0, 0, 0, 0);
    private final PlayerInventoryManager inventory = new PlayerInventoryManager(() -> Optional.of(bag));
    private final List<WorkstationInteractionRequest> requests = new ArrayList<>();
    private Function<WorkstationInteractionRequest, WorkstationInteractionPort.Batch> responder =
            req -> repeated(success(req));
    private final WorkstationInteractionPort workstations = req -> {
        requests.add(req);
        return responder.apply(req);
    };
    private final CraftingModule module = new CraftingModule(() -> current, nav, inventory,
            workstations, CraftingExecutionTest::size);

    @Test
    void publicRuntimePassesBothPortsToTasksAndOldContextConstructorStillWorks() {
        var legacy = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var workspace = new TaskRunWorkspace();
        var old = new TaskExecutionContext(nav, legacy.droppedItems(), legacy.containerRegions(),
                legacy.containerTransfers(), legacy.containerWithdrawals(), legacy.categoryZones(),
                Map.of(), Map.of(), Map.of(), workspace);
        assertSame(workspace, old.workspace());

        List<TaskExecutionContext> contexts = new ArrayList<>();
        var factory = new TaskModuleRuntimeFactory() {
            public String moduleId() { return "navigate-to-coordinate"; }
            public TaskModuleExecutor create(TaskStep step, TaskExecutionContext context) {
                contexts.add(context);
                return legacy.create(step, context);
            }
        };
        var registry = new TaskModuleRuntimeRegistry(nav, legacy.droppedItems(), legacy.containerRegions(),
                legacy.containerTransfers(), legacy.containerWithdrawals(), legacy.categoryZones(), List.of(factory));
        registry.setCrafting(module);
        assertSame(module, registry.crafting());
        assertSame(workstations, registry.workstations());
        var point = new CoordinatePoint(UUID.randomUUID(), "工位", 0, 64, 0);
        var step = TaskStep.action(UUID.randomUUID(), factory.moduleId(), Map.of("coordinateId", point.id().toString()));
        var task = new TaskDefinition(UUID.randomUUID(), "入口测试", List.of(step));
        var manager = new TaskRunManager(nav, registry);
        manager.start(task, List.of(point));
        manager.tick();
        assertEquals(1, contexts.size());
        assertSame(module, contexts.getFirst().crafting());
        assertSame(workstations, contexts.getFirst().workstations());
    }

    @Test
    void queryingAndPlanningDoNotMoveOrOpenAStation() {
        var request = new CraftingPlanRequest("tile", 4, Map.of("part", 4), Set.of(STONECUTTER));
        assertSame(snapshot, module.snapshot());
        assertTrue(module.plan(snapshot, request).complete());
        assertEquals(OptionalLong.of(8), module.maximum(snapshot, request));
        assertTrue(nav.targets.isEmpty());
        assertTrue(requests.isEmpty());
    }

    @Test
    void waitsForArrivalAndStopsOnNavigationFailureOrMissingStation() {
        nav.status = NavigationStatus.NAVIGATING;
        var execution = start();
        assertEquals(PENDING, execution.poll().state());
        assertEquals(List.of(table), nav.targets);
        assertEquals(new AreaBounds(10, 64, 11, 10, 64, 11), nav.standing);
        assertTrue(requests.isEmpty());
        nav.status = NavigationStatus.FAILED;
        assertEquals(FAILED, execution.poll().state());
        assertTrue(requests.isEmpty());

        var missing = module.start(new CraftingExecutionRequest(snapshot, plan, Map.of(), account));
        assertTrue(missing.poll().reason().contains("未配置工作台"));
        assertEquals(1, nav.targets.size());
    }

    @Test
    void sameSessionRefreshKeepsValidStepsButBlocksChangedRecipesAndReconnect() {
        var order = new CraftingPlanRequest("tile", 4, Map.of("part", 4), Set.of(STONECUTTER));
        var request = new CraftingExecutionRequest(snapshot, module.plan(snapshot, order), stations, account);
        bag = bag(0, 4, 0, 0, 0);
        var recipe = snapshot.recipes().getFirst();
        var changed = new CraftingRecipeSnapshot.Recipe(recipe.layout(), 1, 1, recipe.cells(),
                new Amount("tile", 3));
        current = new CraftingRecipeSnapshot(8, List.of(changed), List.of(), snapshot.session());
        assertEquals(FAILED, module.start(request).poll().state());
        current = new CraftingRecipeSnapshot(9, snapshot.recipes(), List.of());
        assertEquals(FAILED, module.start(request).poll().state());
        assertTrue(requests.isEmpty());
        current = new CraftingRecipeSnapshot(10, snapshot.recipes(), List.of(), snapshot.session());
        var run = module.start(request);
        assertEquals(PENDING, run.poll().state());
        assertEquals(SUCCEEDED, run.poll().state());
        assertEquals(1, requests.size());
    }

    @Test
    void staleAtStartOrOnArrivalNeverOpensStation() {
        invalidate();
        var stale = start();
        current = snapshot;
        assertTrue(stale.poll().reason().contains("快照"));
        assertTrue(nav.targets.isEmpty());

        nav.status = NavigationStatus.NAVIGATING;
        var walking = start();
        walking.poll();
        invalidate();
        nav.status = NavigationStatus.ARRIVED;
        assertEquals(FAILED, walking.poll().state());
        assertTrue(requests.isEmpty());
    }

    @Test
    void staleBetweenStepsStopsBeforeMovingToNextStation() {
        var execution = start();
        execution.poll();
        assertEquals(1, execution.poll().completedSteps());
        invalidate();
        assertTrue(execution.poll().reason().contains("快照"));
        assertEquals(List.of(table), nav.targets);
        assertEquals(1, requests.size());
    }

    @Test
    void sharedMainSlotsLimitProductsAndReturnsBeforeMovingToTheStonecutter() {
        account.recordWithdrawn("raw", 8);
        bag = bag(8, 0, 0, 0, 17);
        var execution = module.start(new CraftingExecutionRequest(snapshot, plan, stations, account, 3));
        int raw = 8, parts = 0, shells = 0, tiles = 0;
        for (int expected : List.of(1, 1, 2, 3, 1)) {
            execution.poll();
            var batch = requests.getLast();
            assertEquals(expected, batch.requestedCrafts());
            if (raw > 0) {
                assertEquals(CRAFTING_TABLE, batch.type());
                assertEquals(shape.inputs(), batch.inputs());
                assertEquals(table, batch.position());
                raw -= 2 * expected;
                parts += expected;
                shells += expected;
            } else {
                assertEquals(STONECUTTER, batch.type());
                assertEquals(cutter, batch.position());
                assertEquals(Map.of(0, "part"), batch.inputs());
                assertEquals(2, batch.resultPerCraft());
                parts -= expected;
                tiles += 2 * expected;
            }
            bag = bag(raw, parts, shells, tiles, 17);
            execution.poll();
        }
        var done = execution.poll();
        assertEquals(SUCCEEDED, done.state());
        assertEquals(2, done.completedSteps());
        assertEquals(8, done.confirmedCrafts());
        assertEquals(Map.of("part", 4L, "tile", 8L), done.products());
        assertEquals(Map.of("raw", 8L, "part", 4L), done.consumed());
        assertEquals(Map.of("shell", 4L), done.byproducts());
        assertEquals(Map.of("tile", 8, "shell", 4), account.managedItems());
        assertEquals(List.of(table, cutter), nav.targets);
        assertNull(nav.standing);
        assertEquals(5, requests.size());
    }

    @Test
    void lockedInputsAndHotbarSpaceCannotFundABatch() {
        inventory.configureProtection(PlayerInventorySnapshot.locks(Set.of(9)), ignored -> {});
        bag = bag(2, 0, 0, 0, 0);
        assertTrue(start().poll().reason().contains("原料不足"));
        bag = bag(2, 0, 0, 0, 25);
        inventory.configureProtection(PlayerInventorySnapshot.protection(Map.of()), ignored -> {});
        assertTrue(start().poll().reason().contains("主背包"));
        assertTrue(requests.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {-2, Residue.CURSOR, 4})
    void terminalUncertaintyOrResidueStopsWithExactOncePartialSettlement(int cell) {
        account.recordWithdrawn("raw", 8);
        int unknown = cell == -2 ? 1 : 0;
        var residues = cell == -2 ? List.<Residue>of() : List.of(new Residue(cell, "shell", 1));
        var receipt = new WorkstationInteractionResult(State.SUCCEEDED, "工作站回执", 4, 2, 2 - unknown, unknown,
                Map.of("raw", 4), Map.of("part", 2), Map.of("shell", 1), residues);
        responder = req -> repeated(receipt);
        var execution = start();
        execution.poll();
        var log = new dev.stowling.v2.runtime.TaskDiagnosticLog();
        var stopped = dev.stowling.v2.runtime.TaskTrace.within(log, UUID.randomUUID(), "TASK", "1", "CRAFT",
                execution::poll);
        var cause = log.read(0, 20).events().stream().filter(e -> e.operation().equals("craft.receipt"))
                .findFirst().orElseThrow();
        assertEquals("CAUSE", cause.kind());
        assertTrue(cause.details().contains("未确认=" + unknown));
        assertTrue(cause.details().contains("残留=" + residues));
        assertEquals(FAILED, stopped.state());
        assertSame(stopped, execution.poll());
        assertSame(stopped, execution.cancel());
        assertEquals(2, stopped.confirmedCrafts());
        assertEquals(unknown, stopped.unconfirmedCrafts());
        assertEquals(residues, stopped.residues());
        assertEquals(Map.of("raw", 4, "part", 2, "shell", 1), account.managedItems());
        assertEquals(Map.of("raw", 4), account.itemsForSource("carried"));
        assertEquals(1, requests.size());
        assertEquals(List.of(table), nav.targets);
    }

    @Test
    void wrongConfirmedReturnsStopBeforeStartingAnotherOperation() {
        responder = req -> repeated(new WorkstationInteractionResult(State.SUCCEEDED, "已入包",4,2,2,0,
                Map.of("raw",4),Map.of("part",2),Map.of(),List.of()));
        var run = start();
        run.poll();
        var result = run.poll();
        assertEquals(FAILED,result.state());
        assertEquals(Map.of("part",2L),result.products());
        assertSame(result,run.poll());
        assertEquals(1,requests.size());
    }

    @Test
    void aCleanPartialReceiptAdvancesOnlyByConfirmedProduction() {
        var before = new WorkstationInteractionResult(State.SUCCEEDED, "部分已确认", 4, 1, 3, 0,
                Map.of("raw", 2), Map.of("part", 1), Map.of("shell", 1), List.of());
        responder = req -> repeated(before);
        var execution = start();
        execution.poll();
        assertEquals(1, execution.poll().confirmedCrafts());
        bag = bag(6, 1, 1, 0, 0);
        responder = req -> repeated(success(req));
        execution.poll();
        assertEquals(3, requests.getLast().requestedCrafts());
        assertEquals(1, execution.poll().completedSteps());
        assertEquals(Map.of("part", 4, "shell", 4), account.managedItems());
    }

    @Test
    void cancelWhileMovingCancelsOnlyTheRoute() {
        nav.status = NavigationStatus.NAVIGATING;
        var execution = start();
        execution.poll();
        var stopped = execution.cancel();
        assertEquals(CANCELLED, stopped.state());
        assertSame(stopped, execution.cancel());
        assertEquals(1, nav.cancels);
        assertTrue(requests.isEmpty());
    }

    @Test
    void cancelPendingBatchDrainsOnceBeforeReturningConfirmedProgress() {
        account.recordCollected("raw", 8);
        List<String> calls = new ArrayList<>();
        var residue = new Residue(Residue.CURSOR, "part", 1);
        responder = req -> new WorkstationInteractionPort.Batch() {
            public WorkstationInteractionResult cancel() {
                calls.add("cancel");
                return new WorkstationInteractionResult(State.PENDING, "等待回包", 4, 2, 1, 1,
                        Map.of("raw", 4), Map.of("part", 1), Map.of("shell", 1), List.of(residue));
            }
            public WorkstationInteractionResult poll() {
                calls.add("poll");
                return new WorkstationInteractionResult(State.CANCELLED, "已停止", 4, 2, 1, 1,
                        Map.of("raw", 4), Map.of("part", 1), Map.of("shell", 1), List.of(residue));
            }
        };
        var execution = start();
        execution.poll();
        assertEquals(PENDING, execution.cancel().state());
        assertEquals(Map.of("raw", 8), account.managedItems());
        var stopped = execution.cancel();
        assertEquals(CANCELLED, stopped.state());
        assertEquals(2, stopped.confirmedCrafts());
        assertEquals(1, stopped.unconfirmedCrafts());
        assertEquals(List.of(residue), stopped.residues());
        assertSame(stopped, execution.poll());
        assertSame(stopped, execution.cancel());
        assertEquals(List.of("cancel", "poll"), calls);
        assertEquals(Map.of("raw", 4, "part", 1, "shell", 1), account.managedItems());
        assertEquals(1, requests.size());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 9})
    void givesStationOneContinuousRequestForTheWholeLoad(int yield) {
        int stacks = 27 / yield;
        int crafts = stacks * 64;
        var slots = new ArrayList<>(IntStream.range(0, 36).mapToObj(PlayerInventorySlot::empty).toList());
        for (int i = 9; i < 9 + stacks; i++)
            slots.set(i, new PlayerInventorySlot(i, "stone", "stone", 64, 64, List.of(), 0, 0));
        bag = new PlayerInventorySnapshot(Map.of("stone", crafts), Map.of(), Map.of(), slots);
        var step = new Step(CRAFTING_TABLE, Map.of(0, "stone"), new Amount("product", yield), crafts, Map.of());
        var single = new CraftingPlan(7, "product", crafts * yield, crafts * yield, List.of(step),
                Map.of("stone", (long) crafts), Map.of(), Map.of(), List.of());
        var crafting = new CraftingModule(() -> snapshot, nav, inventory, workstations, key -> 64);
        var run = crafting.start(new CraftingExecutionRequest(snapshot, single, stations, account));
        run.poll();
        assertEquals(crafts, requests.getFirst().requestedCrafts());
        assertEquals(SUCCEEDED, run.poll().state());
        assertEquals(1, requests.size());
    }

    private void invalidate() {
        current = new CraftingRecipeSnapshot(8, List.of(), List.of());
    }

    private CraftingExecution start() {
        return module.start(new CraftingExecutionRequest(snapshot, plan, stations, account));
    }

    private static WorkstationInteractionPort.Batch repeated(WorkstationInteractionResult receipt) {
        return new WorkstationInteractionPort.Batch() {
            public WorkstationInteractionResult poll() { return receipt; }
            public WorkstationInteractionResult cancel() { return receipt; }
        };
    }

    private static WorkstationInteractionResult success(WorkstationInteractionRequest request) {
        int count = request.requestedCrafts();
        Map<String, Integer> consumed = new HashMap<>();
        request.inputs().values().forEach(key -> consumed.merge(key, count, Integer::sum));
        return new WorkstationInteractionResult(State.SUCCEEDED, "已完成", count, count, 0, 0, consumed,
                Map.of(request.resultKey(), count * request.resultPerCraft()),
                request.hasReturns() ? Map.of("shell", count) : Map.of(), List.of());
    }

    private static int size(String key) {
        return switch (key) {
            case "part" -> 2;
            case "tile" -> 4;
            default -> 1;
        };
    }

    private static PlayerInventorySnapshot bag(int raw, int parts, int shells, int tiles, int filler) {
        var slots = new ArrayList<>(IntStream.range(0, 36).mapToObj(PlayerInventorySlot::empty).toList());
        Map<String, Integer> counts = new HashMap<>();
        int index = 9;
        for (var entry : List.of(Map.entry("raw", raw), Map.entry("part", parts), Map.entry("shell", shells),
                Map.entry("tile", tiles), Map.entry("filler", filler))) {
            String key = entry.getKey();
            if (entry.getValue() > 0) counts.put(key, entry.getValue());
            for (int left = entry.getValue(); left > 0; left -= size(key)) {
                slots.set(index, new PlayerInventorySlot(index, key, key, Math.min(left, size(key)),
                        size(key), List.of(), 0, 0));
                index++;
            }
        }
        return new PlayerInventorySnapshot(counts, Map.of(), Map.of(), slots);
    }

    private static final class Navigation implements NavigationPort {
        NavigationStatus status = NavigationStatus.ARRIVED;
        final List<BlockPosition> targets = new ArrayList<>();
        AreaBounds standing;
        int cancels;

        public NavigationStatus start(BlockPosition target) { return status; }
        public NavigationStatus status(BlockPosition target) { return status; }
        public void cancel() { cancels++; }
        public NavigationStatus startInteraction(BlockPosition target, AreaBounds area) {
            targets.add(target);
            standing = area;
            return status;
        }
        public boolean isWithinInteractionRange(BlockPosition target, AreaBounds area) {
            return status == NavigationStatus.ARRIVED;
        }
    }
}
