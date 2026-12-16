package dev.stowling.v2.runtime.modules;

import static dev.stowling.automation.CraftingRecipeSnapshot.Layout.SHAPED;
import static dev.stowling.automation.CraftingRecipeSnapshot.Layout.STONECUTTING;
import static dev.stowling.automation.WorkstationType.CRAFTING_TABLE;
import static dev.stowling.automation.WorkstationType.STONECUTTER;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot.Amount;
import dev.stowling.automation.CraftingRecipeSnapshot.Layout;
import dev.stowling.automation.CraftingRecipeSnapshot.Recipe;
import dev.stowling.automation.CraftingRecipeSnapshot.Slot;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CraftingPlannerTest {
    private final CraftingPlanner planner = new CraftingPlanner();

    private static Slot slot(String... keys) {
        Map<String, Optional<Amount>> options = new HashMap<>();
        for (String key : keys) options.put(key, Optional.empty());
        return new Slot(options);
    }

    private static Recipe recipe(Layout layout, String result, int count, Slot... cells) {
        Map<Integer, Slot> slots = new HashMap<>();
        for (int i = 0; i < cells.length; i++) slots.put(i, cells[i]);
        return new Recipe(layout, Math.min(3, cells.length), (cells.length + 2) / 3, slots, new Amount(result, count));
    }

    private static CraftingRecipeSnapshot book(Recipe... recipes) {
        return new CraftingRecipeSnapshot(47, List.of(recipes), List.of());
    }

    private static CraftingPlanRequest request(String key, int count, Map<String, Integer> stock) {
        return new CraftingPlanRequest(key, count, stock, Set.of(CRAFTING_TABLE, STONECUTTER));
    }

    private static CraftingRecipeSnapshot interchangeableParts() {
        var fiber = slot("red", "blue", "green");
        var strand = slot("strand");
        var red = slot("red");
        var bundle = slot("bundle");
        return book(recipe(SHAPED, "woven", 3, bundle, bundle, bundle, bundle),
                recipe(SHAPED, "red", 4, slot("bundle", "woven")),
                recipe(SHAPED, "blue", 4, slot("blue_source")),
                recipe(SHAPED, "green", 4, slot("green_source")),
                recipe(SHAPED, "strand", 4, fiber, fiber),
                recipe(SHAPED, "strand", 1, slot("thread"), slot("thread")),
                recipe(SHAPED, "kit", 1, strand, red, strand, strand, red, strand));
    }

    @Test
    void poolsMixedFamiliesBeforeSearchingAndProvesTheLargestWholeOrder() {
        var snapshot = interchangeableParts();
        var stock = new HashMap<>(Map.of("bundle", 864, "blue_source", 432, "green_source", 432));
        for (int i = 0; i < 500; i++) stock.put("irrelevant_" + i, 2000);
        var context = prepare(snapshot, stock);
        resolves(context.query("kit", 1728), true, 4);
        resolves(context.query("kit", 1729), false, 4);
        var req = request("kit", 5184, stock);
        var plan = planner.plan(snapshot, req);
        assertEquals(1728, plan.produced());
        assertEquals(OptionalLong.of(1728), planner.maximum(snapshot, req));
        assertEquals(Map.of("bundle", 864L, "blue_source", 432L, "green_source", 432L), plan.baseMaterials());
        assertTrue(plan.leftovers().isEmpty());
        assertFalse(plan.obstacles().isEmpty());
        assertTrue(plan.steps().size() <= 6);
        replay(plan);
    }

    private static void replay(CraftingPlan plan) {
        var stock = new HashMap<>(plan.baseMaterials());
        for (var step : plan.steps()) {
            for (String key : step.inputs().values())
                assertTrue(stock.merge(key, -(long) step.crafts(), Long::sum) >= 0, key);
            stock.merge(step.resultPerCraft().itemKey(), step.produced(), Long::sum);
            step.returned().forEach((key, n) -> stock.merge(key, n, Long::sum));
        }
        stock.merge(plan.targetKey(), -Math.min(plan.produced(), plan.requested()), Long::sum);
        stock.values().removeIf(n -> n == 0);
        assertEquals(plan.leftovers(), stock);
    }

    @Test
    void twelveSourcesShareTheRestrictedMaterialWithoutCountingLossyConversionsTwice() {
        var routes = new java.util.ArrayList<Recipe>();
        var stock = new HashMap<String, Integer>();
        var materials = new String[12];
        for (int i = 0; i < materials.length; i++) {
            materials[i] = "part" + i;
            var raw = slot("raw" + i);
            stock.put("raw" + i, i == 0 ? 864 : 40);
            routes.add(recipe(SHAPED, "packed" + i, 3, raw, raw, raw, raw));
            routes.add(recipe(SHAPED, materials[i], 4, slot("raw" + i, "packed" + i)));
        }
        var family = slot(materials);
        var shared = slot("shared");
        var fixed = slot(materials[0]);
        routes.add(recipe(SHAPED, "shared", 4, family, family));
        routes.add(recipe(SHAPED, "finished", 1, shared, fixed, shared, shared, fixed, shared));
        stock.put("unrelated", 1_000_000);
        var snapshot = book(routes.toArray(Recipe[]::new));
        int maximum = 864 + 11 * 40;
        resolves(prepare(snapshot, stock).query("finished", maximum + 1), false, 4);
        var plan = planner.plan(snapshot, request("finished", 5184, stock));
        assertEquals(maximum, plan.produced());
        assertEquals(12, plan.baseMaterials().size());
        assertTrue(plan.steps().size() <= 25);
        assertTrue(plan.leftovers().isEmpty());
        replay(plan);
    }

    @Test
    void exactlyReservesRestrictedInputsAndMixesAOneCellRemainderAcrossThreeBoxes() {
        var stock = Map.of("red", 10368, "blue", 5183, "green", 5185, "kit", 1);
        var plan = planner.plan(interchangeableParts(), request("kit", 5184, stock));
        assertTrue(plan.complete());
        assertEquals(4, plan.steps().size());
        assertEquals(1, plan.steps().stream().filter(step -> step.inputs().containsValue("blue")
                && step.inputs().containsValue("green")).mapToInt(CraftingPlan.Step::crafts).sum());
        assertEquals(Map.of("red", 10368L, "blue", 5183L, "green", 5185L), plan.baseMaterials());
        replay(plan);
    }

    @Test
    void countsExistingIntermediatesAndDisjointSecondaryRecipesOnlyOnce() {
        var stock = Map.of("red", 128, "blue", 79, "green", 39, "strand", 5, "thread", 30);
        var plan = planner.plan(interchangeableParts(), request("kit", 65, stock));
        assertEquals(64, plan.produced());
        assertEquals(5L, plan.baseMaterials().get("strand"));
        assertEquals(30L, plan.baseMaterials().get("thread"));
        replay(plan);
    }

    @Test
    void overlappingPoolsNeverCountCommonStockTwice() {
        var snapshot = book(recipe(SHAPED, "kit", 1, slot("a", "b"), slot("a", "c")));
        var stock = Map.of("a", 2, "b", 2, "c", 1);
        var plan = planner.plan(snapshot, request("kit", 3, stock));
        assertEquals(2, plan.produced());
        replay(plan);
    }

    @Test
    void threeBoxesOfEachWoodProductUseWholeRecipeRatios() {
        var p = slot("plank");
        var s = slot("stick");
        var log = slot("log");
        var snapshot = book(recipe(SHAPED, "wood", 3, log, log, log, log),
                recipe(SHAPED, "plank", 4, slot("log", "wood")),
                recipe(SHAPED, "stick", 4, p, p),
                recipe(SHAPED, "slab", 6, p, p, p),
                recipe(SHAPED, "stairs", 4, p, p, p, p, p, p),
                recipe(SHAPED, "fence", 3, p, s, p, p, s, p),
                recipe(SHAPED, "door", 3, p, p, p, p, p, p),
                recipe(SHAPED, "trapdoor", 2, p, p, p, p, p, p));
        Map.of("plank", 1296, "slab", 648, "stairs", 1944, "fence", 2160,
                "door", 2592, "trapdoor", 3888).forEach((key, logs) -> {
            var plan = planner.plan(snapshot, request(key, 5184, Map.of("log", logs)));
            assertEquals(5184, plan.produced(), key);
            assertEquals(Map.of("log", logs.longValue()), plan.baseMaterials(), key);
            assertTrue(plan.leftovers().isEmpty(), key);
            assertTrue(plan.steps().size() <= 3, key);
        });
        var partial = planner.plan(snapshot, request("slab", 5184, Map.of("log", 432)));
        assertEquals(3456, partial.produced());
        assertEquals(Map.of("log", 432L), partial.baseMaterials());
        assertFalse(partial.obstacles().isEmpty());
        var fence = planner.plan(snapshot, request("fence", 5184, Map.of("log", 1728, "unrelated", 9000)));
        assertEquals(4146, fence.produced());
        assertEquals(Map.of("log", 1728L), fence.baseMaterials());
        assertEquals(Map.of("plank", 2L), fence.leftovers());
        assertEquals(List.of(1728, 691, 1382), fence.steps().stream().map(CraftingPlan.Step::crafts).toList());
    }

    @Test
    void batchRoutesShareOnlyRecipeDataAcrossReplans() {
        var p = slot("plank");
        var book = book(recipe(SHAPED, "plank", 4, slot("log")), recipe(SHAPED, "slab", 6, p, p, p));
        var first = planner.prepare(book, Map.of("log", 648), Set.of(CRAFTING_TABLE));
        var smaller = planner.prepare(book, Map.of("log", 1, "plank", 0), Set.of(CRAFTING_TABLE));
        assertSame(first.recipes("slab"), smaller.recipes("slab"));
        resolves(first.query("slab", 5184), true, 100);
        resolves(smaller.query("slab", 12), false, 1);
        var mixed = planner.plan(book, request("slab", 5183, Map.of("log", 648, "plank", 5)));
        assertEquals(Map.of("plank", 5L, "log", 647L), mixed.baseMaterials());
        assertEquals(Map.of("slab", 1L, "plank", 1L), mixed.leftovers());
        assertEquals(24, planner.plan(book, request("slab", 24, Map.of("log", 3))).produced());
        var changed = book(recipe(SHAPED, "plank", 2, slot("log")), recipe(SHAPED, "slab", 6, p, p, p));
        assertEquals(12, planner.plan(changed, request("slab", 24, Map.of("log", 3))).produced());
        assertEquals(0, planner.plan(changed, request("slab", 24, Map.of("log", 0))).produced());
    }

    @Test
    void pistonsUseExistingIntermediatesBeforeUnpackingAndKeepOpeningTargets() {
        var plank = slot("plank");
        var stone = slot("stone");
        var snapshot = book(recipe(SHAPED, "plank", 4, slot("log")), recipe(SHAPED, "iron", 9, slot("iron_block")),
                recipe(SHAPED, "dust", 9, slot("redstone_block")),
                recipe(SHAPED, "piston", 1, plank, plank, plank, stone, slot("iron"), stone, stone, slot("dust"), stone));
        var stock = Map.of("piston", 7, "plank", 3, "iron", 1, "dust", 1, "stone", 8, "log", 1,
                "iron_block", 1, "redstone_block", 1);
        var result = planner.plan(snapshot, request("piston", 2, stock));
        assertTrue(result.complete());
        assertEquals(47, result.generation());
        assertEquals(2, result.produced());
        assertEquals(List.of("plank", "iron", "dust", "piston"),
                result.steps().stream().map(s -> s.resultPerCraft().itemKey()).toList());
        assertEquals(Map.of("plank", 3L, "iron", 1L, "dust", 1L, "stone", 8L, "log", 1L, "iron_block", 1L,
                "redstone_block", 1L), result.baseMaterials());
        assertEquals(Map.of("plank", 1L, "iron", 8L, "dust", 8L), result.leftovers());
        assertTrue(result.obstacles().isEmpty());
    }

    @Test
    void groupsComparatorStagesAndOffsetsExistingTorches() {
        var torch = slot("torch");
        var stone = slot("stone");
        var book = book(recipe(SHAPED, "dust", 9, slot("block")),
                recipe(SHAPED, "torch", 1, slot("stick"), slot("dust")),
                recipe(SHAPED, "comparator", 1, torch, torch, torch, slot("quartz"), stone, stone, stone));
        for (int existing : List.of(0, 96)) {
            var plan = planner.plan(book, request("comparator",64,
                    Map.of("block",128, "torch",existing, "stick",192, "stone",192, "quartz",64)));
            int torches = 192 - existing;
            int blocks = Math.ceilDiv(torches,9);
            assertEquals(List.of("dust","torch","comparator"),
                    plan.steps().stream().map(s -> s.resultPerCraft().itemKey()).toList());
            assertEquals(List.of(blocks,torches,64),plan.steps().stream().map(CraftingPlan.Step::crafts).toList());
            assertEquals(Map.of("dust",(long)blocks * 9 - torches),plan.leftovers());
            assertEquals((long)existing, plan.baseMaterials().getOrDefault("torch",0L));
        }
    }

    @Test
    void equalYieldPrefersTableEvenForPartialBatchesAndFallsBackWhenShort() {
        var stone = slot("stone");
        var snapshot = book(recipe(SHAPED, "slab", 6, stone, stone, stone),
                recipe(STONECUTTING, "slab", 2, stone));
        var req = request("slab", 3, Map.of("stone", 9));
        var preferred = planner.plan(snapshot, req);
        assertEquals(CRAFTING_TABLE, preferred.steps().getFirst().workstation());
        assertEquals(6, preferred.produced());
        assertEquals(3, preferred.excess());
        var cut = planner.plan(snapshot, request("slab", 3, Map.of("stone", 2)));
        assertEquals(STONECUTTER, cut.steps().getFirst().workstation());
        assertEquals(Map.of(0, "stone"), cut.steps().getFirst().inputs());
        assertEquals(2, cut.steps().getFirst().crafts());
        assertEquals(4, cut.steps().getFirst().produced());
        assertEquals(1, cut.excess());
        assertEquals(Map.of("slab", 1L), cut.leftovers());
        assertEquals(OptionalLong.of(18), planner.maximum(snapshot, req));
        var table = planner.plan(snapshot, new CraftingPlanRequest("slab", 3, req.available(), Set.of(CRAFTING_TABLE)));
        assertEquals(CRAFTING_TABLE, table.steps().getFirst().workstation());
        assertEquals(6, table.produced());

        var differentInputs = book(recipe(SHAPED, "slab", 1, slot("offcut")), recipe(STONECUTTING, "slab", 2, stone));
        var mixed = planner.plan(differentInputs, request("slab", 3, Map.of("stone", 1, "offcut", 1)));
        assertEquals(List.of(STONECUTTER, CRAFTING_TABLE), mixed.steps().stream().map(CraftingPlan.Step::workstation).toList());
    }

    @Test
    void serverYieldDeterminesStationEvenForIntermediateProducts() {
        var p = slot("plank");
        var stairs = recipe(SHAPED, "stairs", 4, p, p, p, p, p, p);
        var cut = recipe(STONECUTTING, "stairs", 1, p);
        var order = request("stairs", 4, Map.of("plank", 6));
        var saved = planner.plan(book(stairs, cut), order);
        assertEquals(STONECUTTER, saved.steps().getFirst().workstation());
        assertEquals(Map.of("plank", 4L), saved.baseMaterials());
        var custom = recipe(SHAPED, "stairs", 8, p, p, p, p, p, p);
        assertEquals(CRAFTING_TABLE, planner.plan(book(cut, custom), order).steps().getFirst().workstation());
        var table = recipe(SHAPED, "slab", 6, p, p, p);
        var barrel = recipe(SHAPED, "barrel", 1, slot("slab"), slot("slab"), p, p, p, p, p, p);
        var barrels = request("barrel", 3, Map.of("plank", 21));
        var plan = planner.plan(book(recipe(STONECUTTING, "slab", 2, p), table, barrel), barrels);
        assertTrue(plan.complete());
        assertEquals(List.of(CRAFTING_TABLE, CRAFTING_TABLE),
                plan.steps().stream().map(CraftingPlan.Step::workstation).toList());
        var bonus = planner.plan(book(table, recipe(STONECUTTING, "slab", 3, p), barrel), barrels);
        assertEquals(STONECUTTER, bonus.steps().getFirst().workstation());
        assertEquals(Map.of("plank", 20L), bonus.baseMaterials());
    }

    @Test
    void alternativesPreferOneAbundantExactIdentityButBacktrackAcrossCraftsForScarceInputs() {
        var family = slot("oak", "spruce{custom=1}");
        var snapshot = book(recipe(SHAPED, "board", 1, family, family));
        var board = planner.plan(snapshot, request("board", 1, Map.of("oak", 2, "spruce{custom=1}", 3)));
        assertEquals(Map.of(0, "spruce{custom=1}", 1, "spruce{custom=1}"), board.steps().getFirst().inputs());

        // Spending two oak first works once. The second target forces the earlier flexible cell to use spruce.
        var target = book(recipe(SHAPED, "part", 1, family),
                recipe(SHAPED, "target", 1, slot("part"), slot("oak")));
        var req = request("target", 3, Map.of("oak", 2, "spruce{custom=1}", 2));
        var partial = planner.plan(target, req);
        assertFalse(partial.complete());
        assertEquals(2, partial.produced());
        assertEquals(Map.of("oak", 2L, "spruce{custom=1}", 2L), partial.baseMaterials());
        assertEquals(Map.of(0, "spruce{custom=1}"), partial.steps().getFirst().inputs());
        assertFalse(partial.obstacles().isEmpty());
        assertEquals(OptionalLong.of(2), planner.maximum(target, req));
    }

    @Test
    void siblingsShareRoundedBatchesInDependencyOrderAndKeepOnlyFinalSurplus() {
        var p = slot("plank");
        var snapshot = book(recipe(SHAPED, "plank", 4, slot("log")), recipe(SHAPED, "five", 1, p, p, p, p, p),
                recipe(SHAPED, "pair", 1, p, p), recipe(SHAPED, "kit", 1, slot("five"), slot("pair")));
        var five = planner.plan(snapshot, request("five", 1, Map.of("log", 2)));
        assertEquals(Map.of("plank", 3L), five.leftovers());
        var kit = planner.plan(snapshot, request("kit", 1, Map.of("log", 2)));
        assertEquals(List.of("plank", "five", "pair", "kit"),
                kit.steps().stream().map(s -> s.resultPerCraft().itemKey()).toList());
        assertEquals(2, kit.steps().getFirst().crafts());
        assertEquals(Map.of("log", 2L), kit.baseMaterials());
        assertEquals(Map.of("plank", 1L), kit.leftovers());
    }

    @Test
    void conditionalReturnsCanSupplyEarlierNumberedSiblingAndAreCountedOnce() {
        var milk = new Slot(Map.of("milk", Optional.of(new Amount("bucket", 1)), "wheat", Optional.empty()));
        var snapshot = book(recipe(SHAPED, "filling", 1, milk), recipe(SHAPED, "kit", 1, slot("bucket"), slot("filling")));
        var result = planner.plan(snapshot, request("kit", 2, Map.of("milk", 2)));
        assertTrue(result.complete());
        assertEquals(Map.of("milk", 2L), result.baseMaterials());
        assertEquals(Map.of("bucket", 2L), result.returned());
        assertEquals(Map.of("bucket", 2L), result.steps().getFirst().returned());
        assertTrue(result.leftovers().isEmpty());
        var stocked = planner.plan(snapshot, request("kit", 1, Map.of("filling", 1, "milk", 1)));
        assertTrue(stocked.complete());
        assertEquals(Map.of("milk", 1L), stocked.baseMaterials());
        var unused = planner.plan(snapshot, request("filling", 2, Map.of("milk", 2)));
        assertEquals(Map.of("bucket", 2L), unused.steps().getFirst().returned());
        assertEquals(unused.returned(), unused.leftovers());
        assertTrue(planner.plan(snapshot, request("filling", 1, Map.of("wheat", 1))).returned().isEmpty());
    }

    @Test
    void compressionCyclesStopAtRealStockAndDepthCountsOnlyExpandedRecipes() {
        var iron = slot("iron");
        var snapshot = book(recipe(SHAPED, "iron", 9, slot("block")),
                recipe(SHAPED, "block", 1, iron, iron, iron, iron, iron, iron, iron, iron, iron));
        var result = planner.plan(snapshot, request("iron", 10, Map.of("block", 1, "iron", 90)));
        assertEquals(9, result.produced());
        assertEquals(Map.of("block", 1L), result.baseMaterials());
        assertTrue(result.obstacles().stream().anyMatch(o -> o.reason().contains("循环")));
        var deep = book(recipe(SHAPED, "bar", 1, slot("iron")), recipe(SHAPED, "iron", 9, slot("block")));
        var limited = planner.plan(deep, new CraftingPlanRequest("bar", 1, Map.of("block", 1), Set.of(CRAFTING_TABLE), 1));
        assertTrue(limited.steps().isEmpty());
        assertTrue(limited.obstacles().stream().anyMatch(o -> o.reason().contains("深度")));
        assertTrue(planner.plan(deep, request("bar", 1, Map.of("block", 1))).complete());
    }

    @Test
    void shortfallReturnsReachableWholeBatchesAndExplainsUnknownOrDisabledRecipes() {
        var snapshot = book(recipe(STONECUTTING, "slab", 2, slot("stone")));
        var result = planner.plan(snapshot, request("slab", 7, Map.of("stone", 3)));
        assertEquals(6, result.produced());
        assertEquals(3, result.steps().getFirst().crafts());
        assertEquals("stone", result.obstacles().getFirst().itemKey());
        var none = planner.plan(snapshot, request("slab", 1, Map.of()));
        assertEquals(0, none.produced());
        assertTrue(none.steps().isEmpty());
        assertEquals("stone", none.obstacles().getFirst().itemKey());
        var unknown = planner.plan(snapshot, request("unknown", 1, Map.of("unknown", 5)));
        assertTrue(unknown.obstacles().getFirst().reason().contains("无已知方案"));
        var disabled = planner.plan(snapshot, new CraftingPlanRequest("slab", 1, Map.of("stone", 1), Set.of(CRAFTING_TABLE)));
        assertTrue(disabled.obstacles().getFirst().reason().contains("工位"));
    }

    @Test
    void wholeBoxDoesNotDependOnJavaStackDepthAndReusableInputsHaveNoFiniteCapacity() {
        var tool = new Slot(Map.of("mold", Optional.of(new Amount("mold", 1))));
        var snapshot = book(recipe(SHAPED, "part", 1, tool, slot("powder")));
        var req = request("part", 27 * 64 + 1, Map.of("mold", 1, "powder", 27 * 64));
        var result = planner.plan(snapshot, req);
        assertEquals(27 * 64, result.produced());
        assertEquals(1, result.steps().size());
        assertEquals(Map.of("mold", 1L, "powder", 1728L), result.baseMaterials());
        assertEquals(Map.of("mold", 1L), result.leftovers());
        assertEquals(Map.of("mold", 1728L), result.returned());
        assertEquals(OptionalLong.empty(), planner.maximum(book(recipe(SHAPED, "part", 1, tool)), req));
    }

    @Test
    void wholeBoxFromTwoUpstreamSuppliesStopsAtTheAttainableLimit() {
        var snapshot = book(recipe(SHAPED, "plank", 4, slot("log")), recipe(SHAPED, "iron", 9, slot("block")),
                recipe(SHAPED, "part", 1, slot("plank"), slot("iron")));
        var req = request("part", 1729, Map.of("log", 432, "block", 193));
        var result = planner.plan(snapshot, req);
        assertFalse(result.complete());
        assertEquals(1728, result.produced());
        assertEquals(Map.of("log", 432L, "block", 192L), result.baseMaterials());
        assertTrue(result.leftovers().isEmpty());
        assertTrue(result.obstacles().stream().anyMatch(o -> o.itemKey().equals("log")));
        assertEquals(OptionalLong.of(1728), planner.maximum(snapshot, req));
    }

    private static CraftingPlanningContext prepare(CraftingRecipeSnapshot book, Map<String, Integer> stock) {
        return new CraftingPlanningContext(book, stock, Set.of(STONECUTTER, CRAFTING_TABLE));
    }

    private static void resolves(CraftingPlanner.Query query, boolean enough, int stepLimit) {
        var expected = enough ? CraftingPlanner.Status.ENOUGH : CraftingPlanner.Status.INSUFFICIENT;
        for (int i = 0; i < stepLimit; i++) {
            var status = query.advance(1);
            if (status == CraftingPlanner.Status.COMPUTING) continue;
            assertEquals(expected, status);
            assertEquals(status, query.advance(2));
            return;
        }
        fail("Query still computing after " + stepLimit + " transitions");
    }

    private static CraftingRecipeSnapshot stoneRecipes() {
        var stone = slot("stone");
        var brick = slot("brick");
        var cobble = slot("cobble");
        var slab = slot("slab");
        var chiseled = slot("chiseled");
        return book(recipe(SHAPED, "furnace", 1, cobble, cobble, cobble, cobble, cobble, cobble, cobble, cobble),
                recipe(SHAPED, "lodestone", 1, chiseled, chiseled, chiseled, chiseled, chiseled, chiseled,
                        chiseled, chiseled, slot("iron")),
                recipe(STONECUTTING, "cobble", 1, stone), recipe(STONECUTTING, "brick", 1, stone),
                recipe(SHAPED, "brick", 4, stone, stone, stone, stone),
                recipe(STONECUTTING, "slab", 2, stone), recipe(SHAPED, "slab", 6, brick, brick, brick),
                recipe(STONECUTTING, "chiseled", 1, brick), recipe(SHAPED, "chiseled", 1, slab, slab),
                recipe(STONECUTTING, "stairs", 1, brick), recipe(SHAPED, "stairs", 4, brick, brick, brick, brick, brick, brick),
                recipe(SHAPED, "plate", 1, stone, stone), recipe(SHAPED, "plank", 4, slot("log")),
                recipe(SHAPED, "pick", 1, cobble, cobble, cobble, slot("stick"), slot("stick")));
    }

    @Test
    void oneStoneBoxFiltersTargetsAndChecksWholeBoxThresholdsWithinFixedBudgets() {
        var context = prepare(stoneRecipes(), Map.of("stone", 1728, "iron", 0));
        assertEquals(Set.of("stone", "cobble", "furnace", "brick", "slab", "chiseled", "stairs", "plate"),
                context.reachableItems());
        for (String key : List.of("lodestone", "plank", "pick", "iron", "furnace", "plate", "stone"))
            resolves(context.query(key, 1728), false, 1);
        for (String key : List.of("brick", "slab", "chiseled", "stairs"))
            resolves(context.query(key, 1728), true, 80);
        resolves(context.query("furnace", 216), true, 200);
        resolves(context.query("plate", 864), true, 40);
        var tableOnly = new CraftingPlanningContext(stoneRecipes(), Map.of("stone", 1728), Set.of(CRAFTING_TABLE));
        assertFalse(tableOnly.reachableItems().contains("cobble"));
        assertFalse(tableOnly.reachableItems().contains("furnace"));
    }

    @Test
    void equivalentIntermediateRoutesAreMergedEvenWhenTheMissingSlotIsIndividuallyReachable() {
        var stone = slot("stone");
        var brick = slot("brick");
        var book = book(recipe(STONECUTTING, "brick", 1, stone), recipe(SHAPED, "brick", 1, stone),
                recipe(Layout.SHAPELESS, "brick", 1, stone), recipe(SHAPED, "iron", 1, stone),
                recipe(SHAPED, "target", 1, brick, brick, brick, brick, brick, brick, brick, brick, slot("iron")));
        var stock = Map.of("stone", 8, "unrelated", 1);
        var query = prepare(book, stock).query("target", 1);
        assertEquals(CraftingPlanner.Status.COMPUTING, query.advance(1));
        resolves(query, planner.plan(book, request("target", 1, stock)).complete(), 1800);
        resolves(prepare(book, Map.of("stone", 9)).query("target", 1), true, 300);
    }

    @Test
    void batchFailureLeavesOtherStationsAndMixedAllocationsAvailable() {
        var stone = slot("stone");
        var book = book(recipe(STONECUTTING, "part", 1, slot("offcut")), recipe(SHAPED, "part", 4, stone, stone));
        resolves(prepare(book, Map.of("offcut", 1, "stone", 864)).query("part", 1728), true, 60);
        resolves(prepare(book, Map.of("offcut", 864, "stone", 432)).query("part", 1728), true, 180);
    }

    @Test
    void incrementalQueriesBacktrackAndAgreeWithSynchronousNetProduction() {
        var family = slot("oak", "spruce");
        var book = book(recipe(SHAPED, "part", 1, family), recipe(SHAPED, "kit", 1, slot("part"), slot("oak")));
        var stock = Map.of("oak", 2, "spruce", 2, "kit", 1728);
        var context = prepare(book, stock);
        for (int count : List.of(2, 3)) {
            var query = context.query("kit", count);
            if (count == 2) assertEquals(CraftingPlanner.Status.COMPUTING, query.advance(1));
            resolves(query, planner.plan(book, request("kit", count, stock)).complete(), 1000);
        }
    }

    @Test
    void forwardClosureOnlyAddsReturnsFromReachableChoicesAndRevisitsUnlockedSlots() {
        var container = new Slot(Map.of("milk", Optional.of(new Amount("bucket", 1)),
                "water", Optional.of(new Amount("bottle", 1)), "wheat", Optional.empty()));
        var book = book(recipe(SHAPED, "dough", 1, container), recipe(SHAPED, "milk", 1, slot("cow")),
                recipe(SHAPED, "kit", 1, slot("bucket"), slot("dough")));
        var context = prepare(book, Map.of("cow", 2, "wheat", 1));
        assertTrue(context.reachableItems().containsAll(Set.of("bucket", "kit")));
        assertFalse(context.reachableItems().contains("bottle"));
        resolves(context.query("kit", 2), true, 600);
    }
}
