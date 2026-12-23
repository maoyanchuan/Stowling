package dev.stowling.v2.runtime.modules;

import static dev.stowling.automation.WorkstationType.CRAFTING_TABLE;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.*;
import dev.stowling.automation.CraftingRecipeSnapshot.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class CraftingBatchPlanTest {
    private static Recipe recipe(String key, int yield, String... inputs) {
        var cells = new HashMap<Integer, Slot>();
        for (String input : inputs) cells.put(cells.size(), new Slot(Map.of(input, Optional.empty())));
        return new Recipe(Layout.SHAPED, Math.min(3, inputs.length), Math.ceilDiv(inputs.length, 3),
                cells, new Amount(key, yield));
    }

    private static final CraftingRecipeSnapshot BARRELS = new CraftingRecipeSnapshot(1, List.of(
            recipe("plank", 4, "log"), recipe("slab", 6, "plank", "plank", "plank"),
            recipe("barrel", 1, "plank", "slab", "plank", "plank", "plank", "plank", "slab", "plank")), List.of());

    private static CraftingPlanRequest order(String key, int count, Map<String, Integer> stock) {
        return new CraftingPlanRequest(key, count, stock, Set.of(CRAFTING_TABLE));
    }

    private final World world = new World(BARRELS);

    @Test void sharedIntermediatesFitWithoutReopeningOrMoving() {
        var result = world.module.planBatches(BARRELS, order("barrel", 192, Map.of("log", 336)), 27, List.of(), 192);
        assertEquals(CraftingBatchPlan.Limit.NONE, result.limit());
        assertEquals(192, result.produced());
        assertEquals(1, result.batches().size());
        var batch = result.batches().getFirst();
        assertEquals(Map.of("log", 336), batch.withdraw());
        assertEquals(List.of(1344L, 384L, 192L), batch.craft().steps().stream().map(CraftingPlan.Step::produced).toList());
        assertEquals(List.of(21, 24, 24), batch.stepPeaks());
        assertEquals(24, batch.peakSlots());
        world.assertIdle();
    }

    @Test void largeOrderCanResumePlanningWithoutIssuingAnyActions() {
        var request = order("barrel", 5184, Map.of("log", 10368));
        var session = new CraftingPlanner.Session();
        var results = new ArrayList<CraftingBatchPlan>();
        for (int i = 0; i < 500 && results.isEmpty(); i++)
            session.advance(() -> results.add(world.module.planBatches(BARRELS, request, 27, List.of(), 5184)));
        assertEquals(1, results.size());
        var plan = results.getFirst();
        assertEquals(5184, plan.produced());
        assertEquals(27, plan.batches().size());
        for (var batch : plan.batches()) {
            assertEquals(Map.of("log", 336), batch.withdraw());
            assertEquals(192, batch.output());
            assertEquals(24, batch.peakSlots());
            assertTrue(batch.carry().isEmpty() && batch.release().isEmpty());
        }
        world.assertIdle();
    }

    @Test void separateTailsDoNotCreateAnImaginaryFreeSlot() {
        var result = world.module.planBatches(BARRELS, order("barrel", 213, Map.of("log", 373)), 27, List.of(), 213);
        assertEquals(List.of(192, 21), result.batches().stream().map(CraftingBatchPlan.Batch::output).toList());
        assertEquals(Map.of("plank", 1), result.batches().getLast().release());
        var book = new CraftingRecipeSnapshot(2, List.of(recipe("part", 1, "raw")), List.of());
        var request = order("part", 1, Map.of("raw", 3));
        var split = List.of(new Amount("raw", 2), new Amount("raw", 1));
        var tight = world.module.planBatches(book, request, 2, split, 1);
        assertEquals(CraftingBatchPlan.Limit.SPACE, tight.limit());
        assertTrue(tight.batches().isEmpty());
        var room = world.module.planBatches(book, request, 3, split, 1);
        assertEquals(3, room.batches().getFirst().peakSlots());
        assertTrue(room.batches().getFirst().withdraw().isEmpty());
        assertThrows(IllegalArgumentException.class, () ->
                world.module.planBatches(book, request, 3, List.of(new Amount("raw", 4)), 1));
        world.assertIdle();
    }

    @Test void onlyTheMissingInputIsRequestedAfterCarryingIntermediateStock() {
        var book = new CraftingRecipeSnapshot(3, List.of(recipe("part", 4, "raw"),
                recipe("panel", 1, "part", "part", "part")), List.of());
        var result = world.module.planBatches(book, order("panel", 43, Map.of("raw", 33)),
                2, List.of(new Amount("raw", 1)), 43);
        assertEquals(43, result.produced());
        assertEquals(2, result.batches().size());
        var first = result.batches().getFirst();
        assertEquals(Map.of("raw", 31), first.withdraw());
        assertEquals(Map.of("part", 2), first.carry());
        var last = result.batches().getLast();
        assertEquals(Map.of("raw", 1), last.withdraw());
        assertEquals(Map.of("part", 3), last.release());
        world.assertIdle();
    }

    @Test void actualYieldAndMixedStackSizesRespectTheRemainingBudget() {
        assertEquals(59, world.module.remainingProduction("plank", 2, 1, Map.of("bucket", 1L, "plank", 1L)));
        assertEquals(3, world.module.remainingProduction("plank", 1, 3, Map.of("plank", 61L)));
        var request = order("plank", 8, Map.of("log", 2));
        var blocked = world.module.planBatches(BARRELS, request, 27, List.of(), 3);
        assertEquals(CraftingBatchPlan.Limit.QUOTA, blocked.limit());
        assertTrue(blocked.batches().isEmpty());
        var partial = world.module.planBatches(BARRELS, request, 27, List.of(), 7);
        assertEquals(4, partial.produced());
        assertEquals(CraftingBatchPlan.Limit.QUOTA, partial.limit());
        var rounded = world.module.planBatches(BARRELS, order("plank", 3, Map.of("log", 1)), 27, List.of(), 4);
        assertEquals(4, rounded.produced());
        assertEquals(3, rounded.batches().getFirst().output());
        assertEquals(Map.of("plank", 1), rounded.batches().getFirst().release());
        world.assertIdle();
    }

    @Test void aLastIndivisibleCraftReleasesUnusedIntermediatesInsteadOfReservingThemForever() {
        var book = new CraftingRecipeSnapshot(6, List.of(recipe("part", 4, "raw"),
                recipe("tile", 2, "part", "part", "part")), List.of());
        var plan = world.module.planBatches(book, order("tile", 85, Map.of("raw", 33)), 2, List.of(), 85);
        assertEquals(CraftingBatchPlan.Limit.QUOTA, plan.limit());
        assertEquals(84, plan.produced());
        // In two slots the remaining parts and a second output stack cannot coexist.
        assertEquals(List.of(64, 20), plan.batches().stream().map(CraftingBatchPlan.Batch::output).toList());
        assertEquals(Map.of("raw", 24), plan.batches().getFirst().withdraw());
        var last = plan.batches().getLast();
        assertEquals(Map.of("raw", 8), last.withdraw());
        assertTrue(last.carry().isEmpty());
        assertEquals(Map.of("part", 2), last.release());
        world.assertIdle();
    }

    @Test void shortageStillOffersOnlyExecutableWorkAndPreservesDepthAndObstacles() {
        var request = order("barrel", 300, Map.of("log", 336));
        var partial = world.module.planBatches(BARRELS, request, 27, List.of(), 300);
        assertEquals(CraftingBatchPlan.Limit.MATERIALS, partial.limit());
        assertEquals(192, partial.produced());
        assertTrue(partial.batches().getFirst().craft().complete());
        assertFalse(partial.obstacles().isEmpty());
        var shallow = new CraftingPlanRequest("barrel", 300, request.available(), request.workstations(), 1);
        assertTrue(world.module.planBatches(BARRELS, shallow, 27, List.of(), 300).batches().isEmpty());
        world.assertIdle();
    }

    @Test void returnsNeedRoomBeforeInputSlotsCanBeUsed() {
        var recipe = new Recipe(Layout.SHAPED, 1, 1,
                Map.of(0, new Slot(Map.of("milk", Optional.of(new Amount("bucket", 1))))), new Amount("food", 1));
        var book = new CraftingRecipeSnapshot(4, List.of(recipe), List.of());
        var request = order("food", 1, Map.of("milk", 1));
        assertEquals(CraftingBatchPlan.Limit.SPACE, world.module.planBatches(book, request, 2, List.of(), 1).limit());
        var batch = world.module.planBatches(book, request, 3, List.of(), 1).batches().getFirst();
        assertEquals(3, batch.peakSlots());
        assertEquals(Map.of("bucket", 1), batch.release());
        world.assertIdle();
    }

    @Test void cancellationBetweenStepsResumesFromConfirmedStockWithoutReopeningTheFirstOperation() {
        var book = new CraftingRecipeSnapshot(5, List.of(recipe("part", 2, "raw"),
                recipe("tile", 1, "part", "part")), List.of());
        var normal = run(book, false);
        var resumed = run(book, true);
        assertEquals(List.of("part", "tile"), normal.opened);
        assertEquals(normal.opened, resumed.opened);
        assertEquals(normal.moves, resumed.moves);
        assertEquals(0, resumed.opens + resumed.placements + resumed.recoveries);
    }

    private static World run(CraftingRecipeSnapshot book, boolean interrupt) {
        var game = new World(book);
        var account = new PlayerInventoryAccount(UUID.randomUUID());
        account.recordWithdrawn("raw", 4);
        var stations = Map.of(CRAFTING_TABLE, new CraftingExecutionRequest.Station("world", new BlockPosition(3, 64, 2)));
        var plan = game.module.planBatches(book, order("tile", 4, Map.of("raw", 4)), 27, List.of(), 4);
        game.assertIdle();
        game.bag = bag("raw", 4);
        var run = game.module.start(new CraftingExecutionRequest(book, plan.batches().getFirst().craft(), stations, account));
        assertEquals(CraftingExecutionResult.State.PENDING, run.poll().state());
        assertEquals(1, run.poll().completedSteps());
        assertEquals(Map.of("part", 8), account.managedItems());
        game.bag = bag("part", 8);
        if (interrupt) {
            var stopped = run.cancel();
            assertEquals(CraftingExecutionResult.State.CANCELLED, stopped.state());
            assertEquals(1, stopped.completedSteps());
            assertSame(stopped, run.poll());
            var remaining = game.module.planBatches(book, order("tile", 4, account.managedItems()),
                    27, List.of(new Amount("part", 8)), 4);
            var next = remaining.batches().getFirst();
            assertTrue(next.withdraw().isEmpty());
            assertEquals(1, next.craft().steps().size());
            assertEquals(List.of("part"), game.opened);
            run = game.module.start(new CraftingExecutionRequest(book, next.craft(), stations, account));
        }
        assertEquals(CraftingExecutionResult.State.PENDING, run.poll().state());
        assertEquals(CraftingExecutionResult.State.SUCCEEDED, run.poll().state());
        assertEquals(Map.of("tile", 4), account.managedItems());
        return game;
    }

    private static PlayerInventorySnapshot bag(String key, int n) {
        var slots = new ArrayList<>(IntStream.range(0, 36).mapToObj(PlayerInventorySlot::empty).toList());
        slots.set(9, new PlayerInventorySlot(9, key, key, n, 64, List.of(), 0, 0));
        return new PlayerInventorySnapshot(Map.of(key, n), Map.of(), Map.of(), slots);
    }

    private static final class World implements NavigationPort, WorkstationInteractionPort,
            ContainerInspectionPort, ShulkerOperationsPort {
        final List<String> opened = new ArrayList<>();
        int moves, opens, placements, recoveries, observations;
        PlayerInventorySnapshot bag;
        final CraftingModule module;

        World(CraftingRecipeSnapshot book) {
            module = new CraftingModule(() -> book, this, new PlayerInventoryManager(() -> {
                observations++;
                return Optional.ofNullable(bag);
            }), this, key -> key.equals("bucket") ? 16 : 64);
        }

        void assertIdle() {
            assertEquals(0, moves);
            assertEquals(0, opens);
            assertEquals(0, placements);
            assertEquals(0, recoveries);
            assertEquals(0, observations);
            assertTrue(opened.isEmpty());
        }

        public NavigationStatus start(BlockPosition p) { moves++; return NavigationStatus.ARRIVED; }
        public NavigationStatus startInteraction(BlockPosition p, AreaBounds area) { return start(p); }
        public boolean isWithinInteractionRange(BlockPosition p, AreaBounds area) { return true; }
        public NavigationStatus status(BlockPosition p) { return NavigationStatus.ARRIVED; }
        public void cancel() {}
        public ContainerInspectionResult startInspection(ContainerTarget target) { opens++; throw new AssertionError(); }
        public ContainerInspectionResult pollInspection() { throw new AssertionError(); }
        public void cancelInspection() { throw new AssertionError(); }
        public SiteCheckResult checkPlacementAvailability(SiteCheckRequest request) { throw new AssertionError(); }
        public CompletionStage<PlaceResult> place(PlaceRequest request) { placements++; throw new AssertionError(); }
        public CompletionStage<RecoverResult> recover(RecoverRequest request) { recoveries++; throw new AssertionError(); }

        public Batch start(WorkstationInteractionRequest request) {
            opened.add(request.resultKey());
            int n = request.requestedCrafts();
            var used = new HashMap<String, Integer>();
            request.inputs().values().forEach(k -> used.merge(k, n, Integer::sum));
            var result = new WorkstationInteractionResult(WorkstationInteractionResult.State.SUCCEEDED,
                    "已完成", n, n, 0, 0, used, Map.of(request.resultKey(), n * request.resultPerCraft()), Map.of(), List.of());
            return new Batch() {
                public WorkstationInteractionResult poll() { return result; }
                public WorkstationInteractionResult cancel() { throw new AssertionError(); }
            };
        }
    }
}
