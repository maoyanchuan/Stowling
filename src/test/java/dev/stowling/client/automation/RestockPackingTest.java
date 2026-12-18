package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.CraftingRecipeSnapshot.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RestockPackingTest {
    private static final ContainerTarget CHEST = new ContainerTarget(new BlockPosition(1, 0, 0), "chest");
    private static final ContainerTarget OTHER = new ContainerTarget(new BlockPosition(2, 0, 0), "barrel");
    private static final String BOX = "minecraft:blue_shulker_box#s1@stowling:mixed_contents";
    private static final RestockPacking.Space SPACE = new RestockPacking.Space(27, 3, 18);
    private static Recipe recipe(String result, int n, String... keys) {
        var cells = new HashMap<Integer, Slot>();
        for (var key : keys) cells.put(cells.size(), new Slot(Map.of(key, Optional.empty())));
        return new Recipe(Layout.SHAPED, Math.min(3, keys.length), Math.ceilDiv(keys.length, 3), cells, new Amount(result, n));
    }
    private static RestockStock.Stack box(Map<String, Integer> contents) {
        return new RestockStock.Stack(BOX, 1, 1, contents);
    }
    private static RestockSources.Ledger inventory(RestockStock.Stack... stacks) {
        return RestockSources.inventory(List.of(CHEST), c -> Optional.of(new RestockStock(54, List.of(stacks))));
    }

    private static RestockPacking.Plan plan(String target, int count, RestockSources.Ledger stock,
            RestockPacking.Space space, Recipe... recipes) {
        var book = new CraftingRecipeSnapshot(3, List.of(recipes), List.of());
        var nav = new NavigationPort() {
            public NavigationStatus start(BlockPosition p) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition p) { throw new AssertionError(); }
            public void cancel() { throw new AssertionError(); }
        };
        var module = new CraftingModule(() -> book, nav, new PlayerInventoryManager(Optional::empty),
                request -> { throw new AssertionError(); }, RestockPackingTest::limit);
        var stations = EnumSet.noneOf(WorkstationType.class);
        for (var recipe : recipes) stations.add(recipe.layout().workstation());
        return RestockPacking.plan(module, book, stations,
                new RestockTargets.Gap(target, limit(target), (long)count * 27 * limit(target),
                        count * 27 * limit(target), "", List.of(new RestockTargets.Room(
                            CHEST.withStandingArea(null, new dev.stowling.v2.model.StoragePolicy(
                                dev.stowling.v2.model.StorageMode.BOX_ONLY, 0, true, null)), 0, List.of(), count)),
                        List.of()), stock, space, RestockPackingTest::limit);
    }

    private static int limit(String key) { return key.equals("bucket") ? 16 : 64; }

    private static final Recipe PLANKS = recipe("plank", 4, "log");
    private static final Recipe SLABS = recipe("slab", 6, "plank", "plank", "plank");
    private static final Recipe BARREL = recipe("barrel", 1,
            "plank", "slab", "plank", "plank", "plank", "plank", "slab", "plank");

    @Test void sharedPlanksAreSplitInTheRecipeRatioForEachFullBatch() {
        var space = new RestockPacking.Space(27, 7, 27);
        var cut = new Recipe(Layout.STONECUTTING, 1, 1,
                recipe("slab", 2, "plank").cells(), new Amount("slab", 2));
        for (var slabs : List.of(SLABS, cut)) {
            var plan = plan("barrel", 3, inventory(Collections.nCopies(6,
                    box(Map.of("log", 1728))).toArray(RestockStock.Stack[]::new)),
                    space, PLANKS, slabs, BARREL);
            assertEquals(5184, plan.items());
            assertEquals(27, plan.cycles().size());
            for (var cycle : plan.cycles()) {
                var batch = cycle.batch();
                assertEquals(Map.of("log", 336), batch.withdraw());
                assertEquals(List.of(1344L, 384L, 192L), batch.craft().steps().stream()
                        .map(CraftingPlan.Step::produced).toList());
                assertEquals(24, batch.peakSlots());
                assertTrue(batch.carry().isEmpty());
                assertTrue(batch.release().isEmpty());
            }
            verifyPhysicalDraws(plan, space);
        }
    }

    @Test void partialPlankStackCannotBeCountedAsFreedBeforeTheLastSlabs() {
        var space = new RestockPacking.Space(27, 7, 27);
        var stock = inventory(box(Map.of("log", 373)));
        var plan = plan("barrel", 1, stock, space, PLANKS, SLABS, BARREL);
        assertEquals(List.of(192, 21), plan.cycles().stream().map(c -> c.batch().pack()).toList());
        assertEquals(Map.of("plank", 1), plan.cycles().getLast().batch().release());
        verifyPhysicalDraws(plan, space);
    }

    @Test void existingSlabsAndPlanksReduceOnlyTheMissingIngredients() {
        var space = new RestockPacking.Space(25, 1, 25);
        var stock = inventory(box(Map.of("log", 288, "plank", 96, "slab", 192)));
        var plan = plan("barrel", 1, stock, space, PLANKS, SLABS, BARREL);
        assertEquals(192, plan.items());
        assertEquals(1, plan.cycles().size());
        var batch = plan.cycles().getFirst().batch();
        assertEquals(25, batch.peakSlots());
        assertEquals(stock.available(), batch.withdraw());
        assertEquals(List.of(1152L, 192L, 192L), batch.craft().steps().stream()
                .map(CraftingPlan.Step::produced).toList());
        verifyPhysicalDraws(plan, space);

        var tight = new RestockPacking.Space(24, 1, 24);
        var split = plan("barrel", 1, stock, tight, PLANKS, SLABS, BARREL);
        assertEquals(192, split.items());
        assertEquals(2, split.cycles().size());
        verifyPhysicalDraws(split, tight);
    }

    @Test void shortageAndPartialSecondBoxPackAllAvailableItems() {
        var recipe = recipe("product", 9, "block");
        var fail = plan("product", 1, inventory(box(Map.of("block", 191))), SPACE, recipe);
        assertEquals(191 * 9, fail.items());
        var partial = plan("product", 2, inventory(box(Map.of("block", 193))), SPACE, recipe);
        assertEquals(2, partial.productBoxes());
        assertEquals(193 * 9, partial.items());
        assertEquals(Map.of(), partial.trips().getFirst().loans().getFirst().returnContents());
    }

    @Test void earlyEmptyCanPackFirstBatchAndDenseBoxBeatsSparseBox() {
        var space = new RestockPacking.Space(27, 2, 27);
        var plan = plan("product", 1, inventory(box(Map.of("raw", 60)), box(Map.of("raw", 64))),
                space, recipe("product", 27, "raw"));
        // This entire source fits as one expanded load.
        assertEquals(1, plan.trips().getFirst().loans().size());
        var loan = plan.trips().getFirst().loans().getFirst();
        assertEquals(1, loan.box().ordinal());
        assertTrue(loan.reusable());
        assertEquals(0, plan.extraBoxes());
        assertEquals(1, plan.cycles().size());
        verifyPhysicalDraws(plan, space);
    }

    @Test void boxCapacityAndCraftRatiosDetermineEveryLoad() {
        var space = new RestockPacking.Space(27, 3, 27);
        for (int yield : List.of(1, 2, 9)) {
            int total = 3456 / yield;
            var stock = inventory(box(Map.of("raw", Math.min(total, 1728))),
                    box(Map.of("raw", Math.max(total - 1728, 1))));
            var plan = plan("product", 2, stock, space, recipe("product", yield, "raw"));
            int left = total;
            for (var cycle : plan.cycles()) {
                int input = Math.min(left, (27 / yield) * 64);
                assertEquals(Map.of("raw", input), cycle.batch().withdraw());
                assertEquals(input * yield, cycle.batch().pack());
                left -= input;
            }
            assertEquals(0, left);
            verifyPhysicalDraws(plan, space);
        }
    }

    @Test void restrictedWorkspaceBringsOneExtraBoxToPackBeforeTheNextDraw() {
        var stock = inventory(box(Map.of("raw", 1728)), box(Map.of("raw", 1728)));
        var recipe = recipe("product", 1, "raw");
        var restricted = new RestockPacking.Space(26, 0, 25);
        var fallback = plan("product", 2, stock, restricted, recipe);
        assertEquals(2, fallback.productBoxes());
        assertEquals(1, fallback.extraBoxes());
        assertEquals(1, fallback.trips().stream().mapToInt(RestockPacking.Trip::extraBoxes).sum());
        verifyPhysicalDraws(fallback, restricted);
    }

    @Test void tailFitsTheFinishedProductButWouldCrowdOutTheNextIntermediate() {
        var space = new RestockPacking.Space(18, 2, 18);
        var plan = plan("product", 1, inventory(box(Map.of("log", 864))), space,
                PLANKS, recipe("product", 1, "plank", "plank"));
        var first = plan.cycles().getFirst();
        assertEquals(576, first.batch().pack());
        assertEquals(288, first.batch().withdraw().get("log"));
        // Nine stacks of product plus nine of logs fit now. The next 18 stacks of
        // planks would still have to share the backpack with the third cycle's logs.
        assertEquals(1, plan.extraBoxes());
        assertTrue(first.beforePacking().isEmpty());
        verifyPhysicalDraws(plan, space);
    }

    @Test void mixedSourceCanStageSeveralIngredientsButMustLeaveUnrelatedContentsAlone() {
        var space = new RestockPacking.Space(27, 1, 27);
        var product = recipe("product", 1, "plank", "board");
        var board = recipe("board", 4, "wood");
        var mixed = inventory(box(Map.of("log", 416, "wood", 416)));
        var plan = plan("product", 1, mixed, space, PLANKS, board, product);
        assertEquals(0, plan.extraBoxes());
        assertEquals(2, plan.cycles().getFirst().beforePacking().size());
        verifyPhysicalDraws(plan, space);
        var leftovers = inventory(box(Map.of("log", 416, "wood", 416, "other", 1)));
        var fallback = plan("product", 1, leftovers, space, PLANKS, board, product);
        assertEquals(1, fallback.extraBoxes());
        assertTrue(fallback.cycles().stream().allMatch(c -> c.beforePacking().isEmpty()));
        verifyPhysicalDraws(fallback, space);
    }

    @Test void packsEveryExpansionBatchBeforeTakingMoreFromTheSource() {
        var space = new RestockPacking.Space(20, 1, 20);
        var many = plan("product", 4, inventory(box(Map.of("raw", 1728))), space, recipe("product", 4, "raw"));
        assertEquals(4, many.extraBoxes());
        assertEquals(1, many.trips().size());
        assertEquals(5, many.extraBoxes() + many.trips().getFirst().loans().size());
        verifyPhysicalDraws(many, space);
    }

    @Test void usesBoxedIntermediatesBeforeExpandingBlocks() {
        var plan = plan("product", 1, inventory(box(Map.of("iron", 864)), box(Map.of("iron", 864)),
                box(Map.of("iron_block", 192))), SPACE, recipe("iron", 9, "iron_block"), recipe("product", 1, "iron"));
        var loans = plan.trips().stream().flatMap(t -> t.loans().stream()).toList();
        assertEquals(2, loans.size());
        assertTrue(loans.stream().allMatch(loan -> loan.take().equals(Map.of("iron", 864))));

        var mixed = plan("product", 1, inventory(box(Map.of("iron", 576)), box(Map.of("iron", 576)),
                box(Map.of("iron", 576)), box(Map.of("iron_block", 128))), SPACE,
                recipe("iron", 9, "iron_block"), recipe("product", 1, "iron"));
        assertEquals(Collections.nCopies(3, Map.of("iron", 576)),
                mixed.trips().stream().flatMap(t -> t.loans().stream()).map(RestockPacking.Loan::take).toList());
    }

    @Test void pistonCyclesFitEvenDuringExpansionAndReturnsRetainProvenance() {
        var cells = new HashMap<>(recipe("piston", 1, "plank", "plank", "plank", "stone", "iron",
                "stone", "stone", "dust", "stone").cells());
        // A returned item with stack limit 16 stresses capacity in addition to the piston chain.
        cells.put(7, new Slot(Map.of("dust", Optional.of(new Amount("bucket", 1)))));
        var piston = new Recipe(Layout.SHAPED, 3, 3, cells, new Amount("piston", 1));
        var logs = box(Map.of("log", 1297, "other", 1));
        var chests = Map.of(CHEST, new RestockStock(54, List.of(logs, box(Map.of("stone", 1728)),
                box(Map.of("stone", 1728)), box(Map.of("stone", 1728)), box(Map.of("stone", 1728)))),
                OTHER, new RestockStock(54, List.of(box(Map.of("iron_block", 192, "red_block", 191)),
                        new RestockStock.Stack("red_block", 2, 64, Map.of()))));
        var ledger = RestockSources.inventory(List.of(CHEST, OTHER), t -> Optional.of(chests.get(t)));
        var plan = plan("piston", 1, ledger, SPACE, recipe("plank", 4, "log"), recipe("iron", 9, "iron_block"),
                recipe("dust", 9, "red_block"), piston);
        assertEquals(1728, plan.cycles().stream().mapToInt(c -> c.batch().pack()).sum());
        assertTrue(plan.cycles().size() > 1);
        verifyPhysicalDraws(plan, SPACE);
        assertEquals(1728, plan.cycles().stream().mapToInt(c -> c.batch().release().getOrDefault("bucket", 0)).sum());
        assertTrue(plan.cycles().stream().flatMap(c -> c.loose().stream()).allMatch(l -> OTHER.equals(l.source())));
        var loan = plan.trips().stream().flatMap(t -> t.loans().stream())
                .filter(l -> l.take().containsKey("log")).findFirst().orElseThrow();
        assertEquals(CHEST, loan.box().source());
        assertEquals(BOX, loan.box().key());
        assertEquals(Map.of("log", 1, "other", 1), loan.returnContents());
        assertEquals(1, plan.cycles().stream().flatMap(c -> c.loose().stream()).mapToInt(RestockSources.Loose::count).sum());
    }

    private static void verifyPhysicalDraws(RestockPacking.Plan plan, RestockPacking.Space space) {
        var held = new HashMap<String, Integer>();
        var boxContents = new HashMap<RestockPacking.Loan, Map<String, Integer>>();
        plan.trips().forEach(t -> t.loans().forEach(l -> boxContents.put(l, new HashMap<>(l.box().contents()))));
        int packed = 0;
        for (var c : plan.cycles()) {
            var batch = c.batch();
            java.util.function.Consumer<RestockPacking.Draw> draw = d -> {
                assertTrue(boxContents.get(d.loan()).merge(d.key(), -d.count(), Integer::sum) >= 0);
                held.merge(d.key(), d.count(), Integer::sum);
            };
            c.draws().forEach(draw);
            c.loose().forEach(l -> held.merge(l.key(), l.count(), Integer::sum));
            for (var step : batch.craft().steps()) {
                int wave = step.returned().isEmpty()
                        ? step.inputs().values().stream().mapToInt(RestockPackingTest::limit).min().orElseThrow() : 1;
                for (int left = step.crafts(); left > 0;) {
                    int n = Math.min(left, wave);
                    step.inputs().values().forEach(k -> assertTrue(held.merge(k, -n, Integer::sum) >= 0));
                    step.returned().forEach((k, count) -> held.merge(k, (int)(count / step.crafts()) * n, Integer::sum));
                    held.merge(step.resultPerCraft().itemKey(), step.resultPerCraft().count() * n, Integer::sum);
                    assertTrue(RestockCraftBatches.slots(held, RestockPackingTest::limit) <= space.workspace());
                    left -= n;
                }
            }
            batch.release().forEach((k, n) -> {
                if (!k.equals(batch.craft().targetKey())) held.merge(k, -n, Integer::sum);
            });
            c.beforePacking().forEach(draw);
            assertTrue(RestockCraftBatches.slots(held, RestockPackingTest::limit) <= space.workspace());
            held.merge(batch.craft().targetKey(), -batch.pack(), Integer::sum);
            held.merge(batch.craft().targetKey(), -batch.release().getOrDefault(batch.craft().targetKey(),0), Integer::sum);
            packed += batch.pack();
            long empties = boxContents.values().stream().filter(m -> m.values().stream().allMatch(n -> n == 0)).count();
            assertTrue(Math.ceilDiv(packed, 1728) <= plan.extraBoxes() + empties);
        }
        assertTrue(held.values().stream().allMatch(n -> n == 0));
        boxContents.forEach((loan, contents) -> {
            contents.values().removeIf(n -> n == 0);
            assertEquals(loan.returnContents(), contents);
        });
    }
}

