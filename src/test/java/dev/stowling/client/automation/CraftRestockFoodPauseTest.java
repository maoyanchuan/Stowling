package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.schedule.StopOutcome;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CraftRestockFoodPauseTest {
    private final CraftRestockRoundTest.World world = new CraftRestockRoundTest.World();
    private final List<CraftRestockResult> saved = new ArrayList<>();
    private final List<UUID> startedRounds = new ArrayList<>();
    private boolean backpackReadable = true, mealFinished;
    private StopOutcome navigationStop = StopOutcome.PENDING;
    private int mealsStarted;
    private final TaskDefinition restock = new TaskDefinition(UUID.randomUUID(), "补货",
            List.of(TaskStep.action(UUID.randomUUID(), TaskDefinition.AUTO_CRAFT_RESTOCK, Map.of(
                    "targetRef", "category-zone:" + UUID.randomUUID(), "workAreaRef", "region:" + UUID.randomUUID(),
                    "emptyBoxSourceRef", "region:" + UUID.randomUUID(),
                    "sources", "[{\"kind\":\"REGION\",\"ref\":\"region:" + UUID.randomUUID() + "\"}]" ))));
    private final TaskDefinition meal = meal(), secondMeal = meal();
    private final AppConfig config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(),
            List.of(restock, meal, secondMeal), List.of(), List.of());
    private final TaskRunManager manager;

    CraftRestockFoodPauseTest() {
        CraftRestockRoundTest.multilevel(world);
        var navigation = new NavigationPort() {
            public NavigationStatus start(BlockPosition target) { return NavigationStatus.ARRIVED; }
            public NavigationStatus status(BlockPosition target) { return NavigationStatus.ARRIVED; }
            public void cancel() {}
            public StopOutcome requestStop() { return navigationStop; }
            public StopOutcome pollStop() { return navigationStop; }
        };
        var observer = new DroppedItemObserverPort() {
            public List<DroppedItem> observe(BlockPosition center, int radius) { return List.of(); }
            public List<DroppedItem> observe(RegionDefinition region) { return List.of(); }
            public Optional<Map<String, Integer>> playerItemCounts() {
                return backpackReadable ? Optional.of(world.bag) : Optional.empty();
            }
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        var registry = new TaskModuleRuntimeRegistry(navigation, observer, ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(), List.of(
                factory(TaskDefinition.AUTO_CRAFT_RESTOCK, context -> {
                    var runId = context.workspace().runId();
                    startedRounds.add(runId);
                    var options = new CraftRestockConfig(List.of(), List.of(), null, null, null, null, null,
                            null, 1, false, null, null);
                    return new CraftRestockRound(runId, options, world, saved::add);
                }),
                factory("EAT_FOOD", context -> new TaskModuleExecutor() {
                    public TaskModuleResult start() { mealsStarted++; return tick(); }
                    public TaskModuleResult tick() {
                        return mealFinished ? TaskModuleResult.succeeded("吃完") : TaskModuleResult.waiting("进食中");
                    }
                    public void cancel() {}
                })));
        manager = new TaskRunManager(navigation, registry);
    }

    private static TaskDefinition meal() {
        return new TaskDefinition(UUID.randomUUID(), "进食", TaskPriority.URGENT, false,
                List.of(TaskStep.action(UUID.randomUUID(), "EAT_FOOD", Map.of())), null, null,
                false, false, null, null, new AutoEatOptions(false, null, 64));
    }

    private static TaskModuleRuntimeFactory factory(String id, Function<TaskExecutionContext, TaskModuleExecutor> action) {
        return new TaskModuleRuntimeFactory() {
            public String moduleId() { return id; }
            public TaskModuleExecutor create(TaskStep step, TaskExecutionContext context) { return action.apply(context); }
        };
    }

    private TaskRunState state(UUID id) {
        return manager.runs().stream().filter(s -> s.runId().equals(id)).findFirst().orElseThrow().state();
    }

    private UUID requestMealDuringInspection() {
        var run = manager.start(restock, config, null);
        manager.tick();
        manager.tick();
        assertEquals(1, world.inspections.size(), manager.runs().toString());
        manager.start(meal, config, null);
        manager.tick();
        manager.tick();
        assertEquals(run.runId(), manager.status().orElseThrow().runId());
        assertEquals(0, mealsStarted);
        return run.runId();
    }

    private void startMeal() {
        navigationStop = StopOutcome.CLEAN;
        manager.tick();
        manager.tick();
        assertEquals(1, mealsStarted);
        assertEquals(meal.id(), manager.status().orElseThrow().taskId());
    }

    @Test void workstationResidueBlocksCleanupEvenWithoutQueuedTasks() {
        world.residue = true;
        navigationStop = StopOutcome.CLEAN;
        var run = manager.start(restock, config, null);
        for (int i = 0; i < 500; i++) manager.tick();
        assertEquals(TaskRunState.INTERRUPTION_FAILED, state(run.runId()));
        assertTrue(manager.status().orElseThrow().message().contains("工位残留"));
        assertEquals("craft", world.events.getLast());
        assertEquals(1, world.crafts);
    }

    @Test void uncertainDeliveryBlocksHandoffToMeal() {
        world.uncertainDelivery = true;
        navigationStop = StopOutcome.CLEAN;
        var run = manager.start(restock, config, null);
        for (int i = 0; i < 500 && world.currentCraft == null; i++) manager.tick();
        assertNotNull(world.currentCraft);
        manager.start(meal, config, null);
        for (int i = 0; i < 500 && state(run.runId()) != TaskRunState.INTERRUPTION_FAILED; i++) manager.tick();
        assertEquals(TaskRunState.INTERRUPTION_FAILED, state(run.runId()));
        assertEquals(0, mealsStarted);
    }

    @Test void resumesTheOriginalRoundOnlyAfterAllMealsAndAReadableBackpack() {
        var id = requestMealDuringInspection();
        startMeal();
        manager.start(secondMeal, config, null);
        mealFinished = true;
        backpackReadable = false;
        manager.tick();
        manager.tick();
        assertEquals(2, mealsStarted);
        assertEquals(TaskRunState.WAITING, state(id));
        assertEquals(1, world.inspections.size());
        assertTrue(saved.isEmpty());
        backpackReadable = true;
        for (int tick = 0; tick < 1000 && state(id) != TaskRunState.SUCCEEDED; tick++) manager.tick();
        assertEquals(TaskRunState.SUCCEEDED, state(id));
        assertEquals(List.of(id), startedRounds);
        assertEquals(List.of(id), saved.stream().map(CraftRestockResult::runId).toList());
        assertEquals(Map.of("product", 1), saved.getFirst().restockedBoxes());
        assertEquals(2, world.inspections.size());
    }

    @Test void cancelWhileEatingFinishesOnNextTickEvenWithUnreadableBackpack() {
        var id = requestMealDuringInspection();
        startMeal();
        backpackReadable = false;
        manager.cancel(id);
        manager.tick();
        assertEquals(TaskRunState.CANCELLED, state(id));
        assertEquals(meal.id(), manager.status().orElseThrow().taskId());
        assertTrue(manager.pendingTask(restock.id()).isEmpty());
        mealFinished = true;
        backpackReadable = true;
        manager.tick();
        manager.tick();
        assertEquals(List.of(id), startedRounds);
        assertEquals(List.of(id), saved.stream().map(CraftRestockResult::runId).toList());
        assertEquals(1, world.inspections.size());
    }

    @Test void cancelWhileWaitingForNavigationStopEndsBeforeFoodTakesOver() {
        var id = requestMealDuringInspection();
        manager.cancel(id);
        manager.tick();
        assertEquals(0, mealsStarted);
        navigationStop = StopOutcome.CLEAN;
        manager.tick();
        assertEquals(TaskRunState.CANCELLED, state(id));
        manager.tick();
        assertEquals(1, mealsStarted);
        assertEquals(1, world.inspections.size());
        assertEquals(List.of(id), saved.stream().map(CraftRestockResult::runId).toList());
    }
}
