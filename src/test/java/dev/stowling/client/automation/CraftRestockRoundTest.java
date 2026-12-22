package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.CraftingRecipeSnapshot.*;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.VanillaPackResourcesBuilder;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.stowling.client.automation.IndependentClassificationWorld.BIN;
import static dev.stowling.client.automation.IndependentClassificationWorld.NEXT;
import static dev.stowling.client.automation.IndependentClassificationWorld.PARTIAL;
import static dev.stowling.client.automation.MaterialCollectionWorld.SITE;
import static dev.stowling.v2.model.RegionStorageMode.*;
import static org.junit.jupiter.api.Assertions.*;

class CraftRestockRoundTest {
    private static final String PRODUCT = "product", RAW = "raw", EMPTY = "minecraft:shulker_box";
    private static final ContainerTarget SOURCE = chest(1), SUPPLY = chest(2),
            OVERFLOW = chest(4), TARGET = chest(5);
    private static final ContainerTarget BOX_TARGET = TARGET.withStandingArea(null,
            new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
    private static final ContainerTarget OTHER_SOURCE = chest(40);
    private static final int BOX_SIZE = 27 * 16;
    private final World world = new World();
    private final UUID runId = UUID.randomUUID();
    private final List<CraftRestockResult> saved = new ArrayList<>();

    private static ContainerTarget chest(int x) { return new ContainerTarget(new BlockPosition(x,64,0),"chest"); }
    private static int limit(String key) { return ItemIdentity.isBox(key) ? 1 : PRODUCT.equals(key) ? 16 : 64; }
    private static Recipe recipe(String input, String result, int count, String returned) {
        var remainder = Optional.ofNullable(returned).map(key -> new Amount(key,1));
        return new Recipe(Layout.SHAPED,1,1,Map.of(0,new Slot(Map.of(input,remainder))),new Amount(result,count));
    }
    private static final NavigationPort NAV = new NavigationPort() {
        public NavigationStatus start(BlockPosition p) { throw new AssertionError(); }
        public NavigationStatus status(BlockPosition p) { throw new AssertionError(); }
        public void cancel() { throw new AssertionError(); }
    };

    private CraftRestockRound round(int max) {
        return round(max, false);
    }

    private CraftRestockRound round(int max, boolean continuous) {
        return new CraftRestockRound(runId,new CraftRestockConfig(List.of(),List.of(),null,null,null,null,null,null,
                max,continuous,null,null),world,saved::add);
    }

    private CraftRestockRound staged(int max, boolean continuous, Integer... stages) {
        return new CraftRestockRound(runId,new CraftRestockConfig(List.of(),List.of(),null,null,null,null,null,null,
                max,continuous,null,null,List.of(stages),9),world,saved::add);
    }

    private CraftRestockResult finish(TaskModuleExecutor round, TaskModuleState expected) {
        for (int i=0; i<20000; i++) {
            var r = round.tick();
            if (ClassificationTransfers.pending(r)) continue;
            assertEquals(expected,r.state(),r.message());
            assertTrue(round.safeToStop());
            assertSame(r,round.tick());
            assertEquals(1,saved.size());
            assertEquals(runId,saved.getFirst().runId());
            return saved.getFirst();
        }
        throw new AssertionError("补货未结束 " + world.events);
    }

    @Test void chineseNamesFollowResourcesAndFallBackToHoverNameThenBaseId(@TempDir Path assets) throws Exception {
        MinecraftTestBootstrap.initialize();
        var file = Files.createDirectories(assets.resolve("minecraft/lang")).resolve("zh_cn.json");
        Files.writeString(file, """
                {"block.minecraft.stone_pressure_plate":"石质压力板","item.minecraft.bucket":"桶"}
                """);
        var pack = new VanillaPackResourcesBuilder().exposeNamespace("minecraft")
                .pushAssetPath(PackType.CLIENT_RESOURCES, assets)
                .build(new PackLocationInfo("test", Component.literal("test"), PackSource.DEFAULT, Optional.empty()));
        try (var resources = new MultiPackResourceManager(PackType.CLIENT_RESOURCES, List.of(pack))) {
            assertEquals("石质压力板", RestockItemNames.displayName(resources, "minecraft:stone_pressure_plate#custom"));
            Files.delete(file);
            assertEquals("桶", RestockItemNames.displayName(resources, "minecraft:bucket"));
        }
        try (var resources = new MultiPackResourceManager(PackType.CLIENT_RESOURCES, List.of())) {
            assertEquals(Items.BUCKET.getDefaultInstance().getHoverName().getString(),
                    RestockItemNames.displayName(resources, "minecraft:bucket"));
            assertEquals("unknown_item", RestockItemNames.displayName(resources, "minecraft:unknown_item#custom"));
            assertEquals("mod:unknown_item", RestockItemNames.displayName(resources, "mod:unknown_item"));
        }
    }

    @Test void finishPreservesExactKeysForDeliveredAndSkippedItems() {
        String plate = "minecraft:stone_pressure_plate#custom";
        String missing = "minecraft:quartz";
        world.names = Map.of(plate, "石质压力板", missing, "下界石英");
        world.target(plate, TARGET, 1);
        world.target(missing, chest(12), 1);
        world.at(SOURCE).put(plate, 64);
        world.at(SOURCE).put(RAW, 1);
        world.book();
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(plate, 64), result.restockedItems());
        assertTrue(result.skippedTargets().stream().anyMatch(t -> missing.equals(t.itemId())));
        assertEquals(world.names, result.itemNames());
    }

    @Test void missingSupplyContainersStopBeforeInspectingOrTakingMaterials() {
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 16);
        world.supplies = List.of();
        var result = finish(round(1), TaskModuleState.FAILED);
        assertTrue(result.summary().contains("打包空盒来源没有可用容器"), result.summary());
        assertTrue(world.inspections.isEmpty());
        assertEquals(Map.of(RAW, 16), world.at(SOURCE));
    }

    @Test void directPassPrecedesEarlierCraftTargetAndReadsItsCacheOnlyAfterDelivery() {
        world.target(PRODUCT, TARGET, 1);
        var ready = chest(12);
        world.target("apple", ready, 1);
        world.at(SOURCE).put("apple", 64);
        world.at(SOURCE).put(RAW, 16);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var round = round(1);
        awaitAction(round, "正在送回apple · 64 件");
        assertFalse(world.cacheQueries.contains(TARGET));
        assertEquals(0, world.stationChecks);
        assertEquals(0, world.recipeReads);
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("apple", 64, PRODUCT, 16), result.restockedItems());
        assertTrue(world.events.indexOf("deposit") < world.events.indexOf("craft"));
        assertEquals(List.of(List.of(SOURCE), List.of(TARGET)), world.inspections);
    }

    @Test void stagedWholeBoxWaitsForOtherReadyGoodsBeforeCraftingOnlyTheShortfall() {
        var whole = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.MIXED, 0, false, null));
        world.target(PRODUCT, whole, 1);
        world.target("apple", chest(12), 1);
        world.at(SOURCE).put(PRODUCT, BOX_SIZE - 4);
        world.at(SOURCE).put(RAW, 10);
        world.at(SOURCE).put("apple", 64);
        world.at(SUPPLY).put(EMPTY, 1);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var result = finish(staged(2, false, 1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("apple", 64, PRODUCT, BOX_SIZE), result.restockedItems());
        assertEquals(Map.of(RAW, 6), world.at(SOURCE));
        assertEquals(List.of(Map.of(PRODUCT, BOX_SIZE)), world.boxesAt(whole));
        assertEquals(List.of("apple", PRODUCT), result.targetNotes().stream()
                .filter(n -> n.message().startsWith("实际交付")).map(CraftRestockResult.TargetNote::itemId).toList());
        assertEquals(List.of(List.of(SOURCE), List.of(whole), List.of(SUPPLY)), world.inspections);
    }

    @Test void unreadableDestinationCannotUseStaleSpaceToLaunchACraft() {
        world.target(PRODUCT, TARGET, 1);
        world.history.observe(TARGET, new RestockStock(1, List.of()));
        world.unreadable.add(TARGET);
        world.at(SOURCE).put(RAW, 16);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertTrue(result.skippedTargets().getFirst().reason().contains("库存未知"));
        assertEquals(List.of("inspect", "inspect"), world.events);
        assertEquals(0, world.crafts);
    }

    @Test void confirmedMissingLoanReturnsEarlierBoxesAndContinuesWithOtherGoods() {
        world.target(PRODUCT, TARGET, 1);
        world.target("apple", chest(12), 1);
        world.box(SOURCE, Map.of(PRODUCT, 8));
        world.box(SOURCE, Map.of(PRODUCT, 8));
        world.at(SOURCE).put("apple", 64);
        world.book();
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.failedLoan = 2;
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("apple", 64), result.restockedItems());
        assertTrue(result.skippedTargets().stream().anyMatch(n -> n.reason().contains("未取到指定潜影盒")));
        assertEquals(2, world.loanAttempts);
        assertEquals(1, world.boxesAt(SOURCE).size());
        assertTrue(world.bag.isEmpty());
        assertTrue(world.ground.isEmpty());
        assertEquals(List.of(List.of(SOURCE, OTHER_SOURCE), List.of(SOURCE)), world.inspections);
    }

    @Test void confirmedLooseShortfallReturnsPartialPickupAndRechecksOnlyItsChest() {
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(PRODUCT, 16);
        world.at(OTHER_SOURCE).put("other", 1);
        world.book();
        var round = round(1);
        awaitAction(round, "正在补充现货");
        world.at(SOURCE).put(PRODUCT, 5);
        world.allowShortTake = true;
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertTrue(result.restockedItems().isEmpty());
        assertEquals(5, world.at(SOURCE).get(PRODUCT));
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
        assertEquals(List.of(List.of(SOURCE, OTHER_SOURCE), List.of(SOURCE)), world.inspections);
    }

    @Test void uncertainMissingBoxStopsBeforeOtherTargets() {
        world.target(PRODUCT, BOX_TARGET, 1);
        world.target("apple", chest(12), 1);
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        world.at(SOURCE).put("apple", 64);
        world.failedLoan = 1;
        world.uncertainLoan = true;
        var result = finish(round(1), TaskModuleState.FAILED);
        assertTrue(result.restockedItems().isEmpty());
        assertEquals(64, world.at(SOURCE).get("apple"));
        assertEquals(List.of("inspect", "missing loan"), world.events);
    }

    @Test void cachedSpaceGoneReturnsTheUnopenedBoxAndContinues() {
        world.target(PRODUCT, BOX_TARGET, 1);
        world.book();
        world.target("apple", chest(12), 1);
        world.history.observe(BOX_TARGET, new RestockStock(1, List.of()));
        world.box(BOX_TARGET, Map.of(PRODUCT, BOX_SIZE));
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        world.at(SOURCE).put("apple", 64);
        var result = finish(round(2), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("apple", 64), result.restockedItems());
        assertEquals(List.of(Map.of(PRODUCT, BOX_SIZE)), world.boxesAt(SOURCE));
        assertFalse(world.events.contains("place"));
        assertTrue(world.bag.isEmpty());
        assertEquals(0, world.crafts);
    }

    @Test void staleCapacityCreditsOnlyConfirmedDeliveryAndReturnsTheRest() {
        world.target(PRODUCT, TARGET, 1);
        world.history.observe(TARGET, new RestockStock(1, List.of()));
        world.at(TARGET).put(PRODUCT, 12);
        world.capacity.put(TARGET, Map.of(PRODUCT, 16));
        world.at(SOURCE).put(PRODUCT, 16);
        world.at(SOURCE).put(RAW, 16);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var history = new ArrayList<String>();
        var result = dev.stowling.v2.runtime.TaskTrace.within(new dev.stowling.v2.runtime.TaskDiagnosticLog(),
                runId, "TASK", "1", "补货", history::add, () -> finish(round(1), TaskModuleState.SUCCEEDED));
        assertEquals(List.of("已入库product × 4"), history);
        assertEquals(Map.of(PRODUCT, 4), result.restockedItems());
        assertEquals(16, world.at(TARGET).get(PRODUCT));
        assertEquals(12, world.at(SOURCE).get(PRODUCT));
        assertEquals(0, world.crafts);
        assertTrue(world.bag.isEmpty());
    }

    @Test void incompleteStockWithoutStationsCannotFillAWholeBox() {
        world.target(PRODUCT, TARGET.withStandingArea(null,
                new StoragePolicy(StorageMode.MIXED, 0, false, null)), 1);
        world.book(recipe(RAW, PRODUCT, 1, null));
        world.stations = Set.of();
        world.at(SOURCE).put(PRODUCT, 10);
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertTrue(result.skippedTargets().getFirst().reason().contains("现货不足"), result.toString());
        assertEquals(10, world.at(SOURCE).get(PRODUCT));
        assertTrue(world.bag.isEmpty());
    }

    @Test void waitingTaskDoesNotInterruptScreeningOrSkippedReadyGoods() {
        world.target("full", chest(9), 1);
        world.at(chest(9)).put("full", 64);
        world.at(SOURCE).put("full", 16);
        world.target("missing", chest(10), 1);
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 16);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var round = round(1);
        round.start();
        round.requestYield(false);
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 16), result.restockedItems());
        assertEquals(List.of(List.of(SOURCE), List.of(TARGET)), world.inspections);
    }

    @Test void waitingQueueCannotRestartLargeScreeningAfterARejectedRecipe() {
        var barrels = new ArrayList<ContainerTarget>();
        barrels.add(SOURCE);
        for (int i = 1; i < 192; i++) barrels.add(chest(2000+i));
        world.sources = barrels;
        for (int i = 0; i < 955; i++) world.target("missing" + i, chest(100+i), 1);
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 16);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var round = staged(3, true, 9,18,27);
        for (int i = 0; i < 1000 && world.crafts == 0; i++) {
            round.requestYield(false);
            round.tick();
            assertFalse(round.yielded());
        }
        assertEquals(1, world.crafts);
        awaitPause(round);
        assertEquals(16, world.at(TARGET).get(PRODUCT));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
        assertEquals(List.of(barrels, List.of(TARGET)), world.inspections);
    }

    private void trust(ContainerTarget... bins) {
        for (var bin : bins) {
            world.observe(bin);
            world.trusted.add(bin);
        }
    }

    @Test void smartStartReadsOnlyExpiredAndUnknownSources() {
        world.sources = List.of(SOURCE, OTHER_SOURCE, chest(41));
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 8);
        world.at(OTHER_SOURCE).put(RAW, 30);
        world.book(recipe(RAW, PRODUCT, 1, null));
        trust(SOURCE, OTHER_SOURCE, TARGET);
        world.at(OTHER_SOURCE).put(RAW, 8);
        world.check.add(OTHER_SOURCE);
        assertEquals(Map.of(PRODUCT, 16), finish(round(1), TaskModuleState.SUCCEEDED).restockedItems());
        assertEquals(List.of(List.of(OTHER_SOURCE, chest(41))), world.inspections);
    }

    @Test void smartFreshBoxesAndStagedTargetsNeedNoInspection() {
        multilevel();
        trust(SOURCE, BOX_TARGET);
        assertEquals(Map.of(PRODUCT, 1), finish(staged(1, false, 9),
                TaskModuleState.SUCCEEDED).restockedBoxes());
        assertTrue(world.inspections.isEmpty(), world.inspections::toString);
    }

    @Test void smartPackingReusesKnownEmptyShellStock() {
        world.target(PRODUCT, BOX_TARGET, 1);
        world.at(SOURCE).put(RAW, BOX_SIZE);
        world.at(SUPPLY).put(EMPTY, 1);
        world.book(recipe(RAW, PRODUCT, 1, null));
        trust(SOURCE, BOX_TARGET, SUPPLY);
        assertEquals(Map.of(PRODUCT, 1), finish(round(1), TaskModuleState.SUCCEEDED).restockedBoxes());
        assertTrue(world.events.contains("supply"));
        assertTrue(world.inspections.isEmpty(), world.inspections::toString);
    }

    @Test void smartExpiredUnreadableSourceDoesNotContributeOldIngredients() {
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 16);
        trust(SOURCE);
        world.check.add(SOURCE);
        world.unreadable.add(SOURCE);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertTrue(result.restockedItems().isEmpty());
        assertEquals(0, world.crafts);
        assertTrue(world.inspections.stream().allMatch(bins -> bins.equals(List.of(SOURCE))));
    }

    @Test void smartShortageChecksOnlySourcesOfMissingIngredient() {
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 1);
        world.at(OTHER_SOURCE).put("other", 1);
        var slot = new Slot(Map.of(RAW, Optional.empty()));
        world.book(new Recipe(Layout.SHAPED, 2, 1, Map.of(0, slot, 1, slot), new Amount(PRODUCT, 1)));
        trust(SOURCE, OTHER_SOURCE, TARGET);
        world.at(SOURCE).put(RAW, 32);
        assertEquals(Map.of(PRODUCT, 16), finish(round(1), TaskModuleState.SUCCEEDED).restockedItems());
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
    }

    @Test void smartShortageDoesNotReopenFreshlyInspectedIngredientChest() {
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 1);
        world.at(OTHER_SOURCE).put("other", 1);
        var slot = new Slot(Map.of(RAW, Optional.empty()));
        world.book(new Recipe(Layout.SHAPED, 2, 1, Map.of(0, slot, 1, slot), new Amount(PRODUCT, 1)));
        trust(SOURCE, OTHER_SOURCE, TARGET);
        world.check.add(SOURCE);
        assertTrue(finish(round(1), TaskModuleState.SUCCEEDED).restockedItems().isEmpty());
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
    }

    @Test void smartResumeRechecksOnlyUnreliableSources() {
        multilevel();
        trust(SOURCE, BOX_TARGET);
        var round = round(2);
        awaitAction(round, "正在合成");
        round.requestFoodPause();
        awaitPause(round);
        world.check.add(SOURCE);
        world.at(SOURCE).clear();
        round.resumeAfterFood();
        finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
    }

    @Test void smartCraftVerifiesFastMovingItemEvenInOtherwiseReliableChest() {
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 16);
        world.at(TARGET).put(PRODUCT, 16);
        world.book(recipe(RAW, PRODUCT, 1, null));
        trust(SOURCE, TARGET);
        world.at(TARGET).clear();
        world.fastMoving.add(TARGET);
        assertEquals(Map.of(PRODUCT, 16), finish(round(1), TaskModuleState.SUCCEEDED).restockedItems());
        assertEquals(List.of(List.of(TARGET)), world.inspections);
    }

    @Test void smartRechecksChangedMaterialsBetweenDeliveryAndCrafting() {
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.target(PRODUCT, TARGET, 1);
        world.target("apple", chest(12), 1);
        world.at(SOURCE).put(RAW, 16);
        world.at(OTHER_SOURCE).put("apple", 64);
        world.book(recipe(RAW, PRODUCT, 1, null));
        trust(SOURCE, OTHER_SOURCE, TARGET, chest(12));
        var round = round(1);
        awaitAction(round, "正在补充现货");
        world.check.add(SOURCE);
        world.at(SOURCE).put(RAW, 5);
        assertEquals(Map.of("apple", 64, PRODUCT, 5), finish(round, TaskModuleState.SUCCEEDED).restockedItems());
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
    }

    @Test void smartShortTakeReplansFromActualCountOnce() {
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(PRODUCT, 16);
        world.book();
        trust(SOURCE, TARGET);
        world.at(SOURCE).put(PRODUCT, 5);
        world.allowShortTake = true;
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 5), result.restockedItems());
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void smartMissingLoanUsesRemainingBoxAfterReturningEarlierPickup() {
        world.target(PRODUCT, TARGET, 1);
        world.box(SOURCE, Map.of(PRODUCT, 8));
        world.box(SOURCE, Map.of(PRODUCT, 8));
        world.book();
        trust(SOURCE, TARGET);
        world.failedLoan = 2;
        assertEquals(Map.of(PRODUCT, 8), finish(round(1), TaskModuleState.SUCCEEDED).restockedItems());
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void smartFailedTargetCheckCannotAuthorizeCraftingFromOldGap() {
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(RAW, 16);
        world.book(recipe(RAW, PRODUCT, 1, null));
        trust(SOURCE, TARGET);
        world.check.add(TARGET);
        world.unreadable.add(TARGET);
        assertTrue(finish(round(1), TaskModuleState.SUCCEEDED).restockedItems().isEmpty());
        assertEquals(0, world.crafts);
        assertEquals(List.of(List.of(TARGET)), world.inspections);
    }

    @Test void adaptiveStartRetainsReliableSourcesAndQuota() {
        multilevel();
        trust(SOURCE, BOX_TARGET);
        var round = round(1);
        awaitAction(round, "正在合成");
        assertEquals(Map.of(PRODUCT,1), finish(round,TaskModuleState.SUCCEEDED).restockedBoxes());
        assertTrue(world.inspections.isEmpty(), world.inspections::toString);
    }

    @Test void refreshOnStartChecksAllSourcesOnceAndUsesTheActualStock() {
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.target(PRODUCT, TARGET, 1);
        world.book(recipe(RAW, PRODUCT, 1, null));
        trust(SOURCE, OTHER_SOURCE, TARGET);
        world.at(SOURCE).put(RAW, 8);
        world.at(OTHER_SOURCE).put(RAW, 8);
        var config = new CraftRestockConfig(List.of(),List.of(),null,null,null,null,null,null,
                1,false,null,null,List.of(),9,true);
        var round = new CraftRestockRound(runId, config, world, saved::add);
        assertEquals(Map.of(PRODUCT,16), finish(round,TaskModuleState.SUCCEEDED).restockedItems());
        assertEquals(List.of(List.of(SOURCE, OTHER_SOURCE)), world.inspections);
        assertEquals(0, Collections.frequency(world.events, "place"));
        assertEquals(0, Collections.frequency(world.events, "recover"));
        assertEquals(1, Collections.frequency(world.events, "deposit"));
    }

    @Test void refreshOnStartDoesNotRepeatOnResume() {
        multilevel();
        trust(SOURCE, BOX_TARGET);
        var config = new CraftRestockConfig(List.of(),List.of(),null,null,null,null,null,null,
                2,false,null,null,List.of(),9,true);
        var round = new CraftRestockRound(runId,config,world,saved::add);
        awaitAction(round, "正在合成");
        round.requestYield(false);
        awaitPause(round);
        assertEquals(1, world.boxesAt(BOX_TARGET).size());
        round.resumeTurn();
        assertEquals(Map.of(PRODUCT,2), finish(round,TaskModuleState.SUCCEEDED).restockedBoxes());
        assertEquals(1, Collections.frequency(world.inspections,List.of(SOURCE)));
        assertEquals(2, Collections.frequency(world.freightStops, BOX_TARGET));
        assertEquals(2, Collections.frequency(world.events, "place"), world.events::toString);
        assertEquals(2, Collections.frequency(world.events, "recover"));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void shortageRecheckFindsAddedMaterialsWithoutRestartingTheTask() {
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put("other", 1);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var round = round(1);
        awaitAction(round, "正在缺料复查原料区");
        world.at(SOURCE).put(RAW, 16);
        assertEquals(Map.of(PRODUCT,16), finish(round,TaskModuleState.SUCCEEDED).restockedItems());
        assertEquals(2, Collections.frequency(world.inspections, List.of(SOURCE)));
    }

    @Test void interruptedStocktakeOnlyVisitsUnconfirmedSourcesAfterEating() {
        multilevel();
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.unreadable.add(OTHER_SOURCE);
        var round = round(1);
        awaitAction(round, "正在盘点原料区");
        round.requestYield(true);
        awaitPause(round);
        world.unreadable.clear();
        round.resumeTurn();
        assertEquals(Map.of(PRODUCT,1), finish(round,TaskModuleState.SUCCEEDED).restockedBoxes());
        assertEquals(List.of(List.of(SOURCE, OTHER_SOURCE), List.of(OTHER_SOURCE), List.of(BOX_TARGET)),
                world.inspections);
    }

    @Test void ordinaryYieldUsesConfirmedSourceUpdatesWithoutOpeningAllChests() {
        multilevel();
        var round = round(2);
        awaitAction(round, "正在合成");
        round.requestYield(false);
        awaitPause(round);
        assertEquals(List.of(Map.of(PRODUCT, BOX_SIZE)), world.boxesAt(BOX_TARGET));
        assertTrue(world.bag.isEmpty());
        assertTrue(world.ground.isEmpty());
        int crafts = world.crafts;
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        world.observe(SOURCE);
        round.resumeTurn();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        // The newly available box is delivered without spending the remaining craft quota.
        assertEquals(Map.of(PRODUCT, 3), result.restockedBoxes());
        assertEquals(crafts * 2, world.crafts);
        assertEquals(1, Collections.frequency(world.inspections,List.of(SOURCE)));
    }

    @Test void deliversExistingLooseProductsBeforeCraftingTheGap() {
        world.target(PRODUCT, TARGET, 1);
        world.book(recipe(RAW, PRODUCT, 1, null));
        world.at(SOURCE).put(PRODUCT, 10);
        world.at(SOURCE).put(RAW, 20);
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 16), result.restockedItems());
        assertFalse(world.at(SOURCE).containsKey(RAW));
        assertEquals(Map.of(PRODUCT, 14), world.at(OVERFLOW));
        assertFalse(world.at(SOURCE).containsKey(PRODUCT));
        assertTrue(world.bag.isEmpty());
    }

    @Test void deliversExistingProductsFromBoxEvenWithoutARecipe() {
        world.target(PRODUCT, BOX_TARGET, 1);
        world.book(recipe("other", "unrelated", 1, null));
        world.stations = Set.of();
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, BOX_SIZE), result.restockedItems());
        assertEquals(0, world.crafts);
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
    }

    private void multilevel() { multilevel(world); }

    static void multilevel(World world) {
        world.target(PRODUCT,BOX_TARGET,3);
        world.book(recipe(RAW,"intermediate",9,null),recipe("intermediate",PRODUCT,3,null));
        world.box(SOURCE,Map.of(RAW,16));
        world.box(SOURCE,Map.of(RAW,16));
    }

    private CraftRestockRound waitForPlan() {
        world.target(PRODUCT, TARGET, 27);
        world.at(SOURCE).put(RAW, BOX_SIZE);
        world.at(SUPPLY).put(EMPTY, 1);
        world.book(recipe(RAW, PRODUCT, 1, "bucket"));
        var round = round(1);
        for (int i = 0; i < 500; i++) {
            if (round.tick().message().contains("的合成方案")) {
                assertEquals(BOX_SIZE, world.at(SOURCE).get(RAW));
                assertTrue(world.bag.isEmpty());
                assertEquals(0, world.crafts);
                return round;
            }
        }
        throw new AssertionError("未分次计算");
    }

    @Test void pendingPlanContinuesWithoutRepeatedWithdrawal() {
        var result = finish(waitForPlan(), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, BOX_SIZE), result.restockedItems());
        assertEquals(Map.of("bucket", BOX_SIZE), result.byproducts().overflow());
        assertTrue(world.bag.isEmpty());
    }

    @Test void pendingPlanCanStopBeforeWithdrawingAnything() {
        var round = waitForPlan();
        round.requestStop();
        finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(BOX_SIZE, world.at(SOURCE).get(RAW));
        assertTrue(world.bag.isEmpty());
        assertEquals(0, world.crafts);
    }

    @Test void realPlanReusesTheEmptiedSourceBoxAndSavesOnlyTheDeliveredBox() {
        multilevel();
        var round = round(1);
        assertEquals(TaskModuleState.RUNNING,round.start().state());
        var inspecting = round.tick();
        assertEquals(TaskModuleState.WAITING,inspecting.state());
        assertTrue(inspecting.message().contains("正在盘点原料区"));
        assertTrue(saved.isEmpty());
        var result = finish(round,TaskModuleState.SUCCEEDED);
        assertEquals(List.of(1),world.plannedGaps);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertTrue(result.usedMultiLevelCrafting());
        assertTrue(result.reachedBoxLimit());
        assertEquals(1,result.reusedSourceBoxes());
        assertEquals(List.of(Map.of(PRODUCT,BOX_SIZE)),world.boxesAt(BOX_TARGET));
        assertEquals(List.of(Map.of(RAW,16)),world.boxesAt(SOURCE));
        assertFalse(world.events.contains("supply"));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
    }

    @Test void emptySourcesEndBeforeCheckingAnyTarget() {
        multilevel();
        world.at(SOURCE).clear();
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertTrue(result.summary().contains("全部原料来源已确认无可用材料"));
        assertEquals(List.of(List.of(SOURCE),List.of(SOURCE)),world.inspections);
    }

    @Test void stonecutterEmptiesEachSourceBoxBeforePackingTheStairsIntoIt() {
        String stone = "minecraft:cobblestone", stairs = "minecraft:cobblestone_stairs";
        world.space = new RestockPacking.Space(27, 2, 27);
        world.stations = Set.of(WorkstationType.STONECUTTER);
        world.book(new Recipe(Layout.STONECUTTING, 1, 1, Map.of(0, new Slot(Map.of(stone, Optional.empty()))),
                new Amount(stairs, 1)));
        world.target(stairs, BOX_TARGET, 2);
        world.box(SOURCE, Map.of(stone, 1728));
        world.box(SOURCE, Map.of(stone, 1728));

        var round = round(2);
        for (int i = 0; i < 2; i++) {
            awaitAction(round, "正在合成" + world.displayName(stairs));
            assertEquals(Map.of(stone, 1728), world.bag);
            var original = world.ground.values().stream().filter(Map::isEmpty).findFirst().orElseThrow();
            awaitAction(round, "正在装盒 · " + world.displayName(stairs));
            assertEquals(Map.of(stairs, 1728), world.bag);
            round.tick();
            assertEquals(Map.of(stairs, 1728), original);
        }
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(stairs, 2), result.restockedBoxes());
        assertEquals(2, result.reusedSourceBoxes());
        assertEquals(List.of(Map.of(stairs, 1728), Map.of(stairs, 1728)), world.boxesAt(BOX_TARGET));
        assertFalse(world.inspections.contains(List.of(SUPPLY)));
        assertTrue(world.bag.isEmpty());
        assertTrue(world.ground.isEmpty());
    }

    @Test void doubleYieldUsesLastSlotToEmptyTheSourceBeforePacking() {
        String slabs = "slab";
        world.space = new RestockPacking.Space(27, 2, 27);
        world.target(slabs, BOX_TARGET, 1);
        world.book(recipe(RAW, slabs, 2, null));
        world.box(SOURCE, Map.of(RAW, 864));
        world.at(SUPPLY).put(EMPTY, 1);
        var round = round(1);
        awaitAction(round, "正在合成slab");
        assertEquals(Map.of(RAW, 832), world.bag);
        awaitAction(round, "正在装盒 · " + world.displayName(slabs));
        assertEquals(Map.of(slabs, 1664, RAW, 32), world.bag);
        assertFalse(world.events.contains("supply"));
        awaitAction(round, "正在合成slab");
        assertEquals(Map.of(RAW, 32), world.bag);
        assertTrue(world.ground.containsValue(Map.of(slabs, 1664)));
        assertEquals(Map.of(slabs, 1728), finish(round, TaskModuleState.SUCCEEDED).restockedItems());
        assertEquals(1, Collections.frequency(world.events, "recover"));
        assertEquals(Map.of(EMPTY, 1), world.at(SUPPLY));
    }

    private void twoStepBatch() {
        world.space = new RestockPacking.Space(27, 7, 27);
        world.target("finished", BOX_TARGET, 1);
        var slot = new Slot(Map.of("intermediate", Optional.empty()));
        world.book(recipe(RAW, "intermediate", 4, null),
                new Recipe(Layout.SHAPED, 2, 1, Map.of(0, slot, 1, slot), new Amount("finished", 1)));
        world.box(SOURCE, Map.of(RAW, 864));
    }

    @Test void fullIntermediateInventoryCanReuseTheSourceAfterCraftingWithoutAnySupply() {
        twoStepBatch();
        var round = round(1);
        awaitAction(round, "正在装盒 · finished");
        assertEquals(Map.of("finished", 864, RAW, 432), world.bag);
        assertEquals(1, world.ground.size());
        assertTrue(world.ground.containsValue(Map.of()));
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(2, world.crafts);
        assertEquals(1, result.reusedSourceBoxes());
        assertEquals(List.of(Map.of("finished", 1728)), world.boxesAt(BOX_TARGET));
        assertFalse(world.inspections.contains(List.of(SUPPLY)));
        assertEquals(2, Collections.frequency(world.events, "take"));
        assertEquals(1, Collections.frequency(world.events, "recover"));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void stoppingAfterTakingTheTailReturnsOnlyUnusedRawAndKeepsTheConfirmedProduct() {
        twoStepBatch();
        var round = round(1);
        awaitAction(round, "正在装盒 · finished");
        round.requestStop();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(1, world.crafts);
        assertEquals(Map.of(RAW, 432), world.at(SOURCE));
        assertEquals(Map.of("finished", 864), result.restockedItems());
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void emptyAndUnreadableSourcesExplainWhyTheSelectedTargetStops() {
        multilevel();
        world.at(SOURCE).clear();
        var blocked = chest(10);
        world.sources = List.of(SOURCE,blocked);
        world.unreadable.add(blocked);
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertTrue(result.summary().contains("已知原料来源无可用材料，部分来源无法打开核实"));
        assertEquals(List.of(List.of(SOURCE,blocked), List.of(SOURCE,blocked)),world.inspections);
    }

    @Test void partialOutputFitsTheTwentySixFreeBoxSlotsOfAMixedDoubleChest() {
        var mixed = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.MIXED, 50, true, null, false, 27, null));
        world.target(PRODUCT, mixed, 54);
        world.at(mixed).put(PRODUCT, BOX_SIZE);
        world.box(mixed, Map.of(PRODUCT, BOX_SIZE));
        world.box(SOURCE, Map.of(RAW, 40));
        world.book(recipe(RAW, PRODUCT, 1, null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 40), result.restockedItems());
        assertTrue(result.targetNotes().stream().anyMatch(n -> n.message().contains("可放盒 26 格")));
        assertEquals(List.of(40, BOX_SIZE), world.boxesAt(mixed).stream()
                .map(m -> m.get(PRODUCT)).sorted().toList());
    }

    @Test void stoneWallPlanningReadsEachIngredientStackLimitOnceAcrossBatches() {
        String stone = "stone", bricks = "bricks", wall = "wall";
        world.target(wall, BOX_TARGET, 1);
        world.book(recipe(stone, bricks, 1, null), recipe(bricks, wall, 1, null));
        world.box(SOURCE, Map.of(stone, 1728));
        world.at(SUPPLY).put(EMPTY, 1);
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(stone, 1, bricks, 1), world.stackQueries);
        assertEquals(Map.of(wall, 1728), result.restockedItems(), result.toString());
    }

    private static Recipe combined(String first, String second, String product) {
        return new Recipe(Layout.SHAPED, 2, 1, Map.of(0, new Slot(Map.of(first, Optional.empty())),
                1, new Slot(Map.of(second, Optional.empty()))), new Amount(product, 1));
    }

    @Test void inspectsOneMaterialGroupAtATimeAndSkipsUnrelatedChests() {
        world.target("dropper", chest(14), 1);
        world.target("stairs", chest(10), 1);
        world.target("lamp", chest(11), 1);
        world.target("wall", chest(12), 1);
        world.target("unavailable", chest(13), 1);
        world.at(SOURCE).put("stone", 5);
        world.at(SOURCE).put("block", 2);
        world.at(chest(10)).put("stairs", 64);
        world.at(chest(12)).put("wall", 64);
        world.at(chest(11)).put("lamp", 64);
        world.book(recipe("stone", "stairs", 1, null), recipe("stone", "wall", 1, null),
                recipe("block", "dust", 9, null), recipe("dust", "lamp", 1, null),
                combined("stone", "dust", "dropper"), recipe("sand", "unavailable", 1, null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(List.of(SOURCE), List.of(chest(10), chest(12)), List.of(chest(11)),
                List.of(chest(14))), world.inspections);
        assertEquals(Map.of("dropper", 5), result.restockedItems());
    }

    @Test void depletedMaterialEliminatesTheCombinedVisitBeforeLeavingForStorage() {
        world.target("dropper", chest(14), 1);
        // Give the two empty shelves priority over the combined recipe in staged mode.
        world.at(chest(14)).put("dropper", 1);
        world.target("wall", chest(10), 1);
        world.target("lamp", chest(11), 1);
        world.at(SOURCE).put("stone", 16);
        world.at(SOURCE).put("dust", 8);
        world.book(combined("stone","dust","dropper"), recipe("stone","wall",1,null),
                recipe("dust","lamp",1,null));
        var round = staged(1, true, 1);
        awaitAction(round, "正在合成wall");
        assertEquals(List.of(List.of(SOURCE), List.of(chest(10))), world.inspections);
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(List.of(SOURCE), List.of(chest(10)), List.of(chest(11)), List.of(SOURCE)), world.inspections);
        assertEquals(Map.of("wall",16,"lamp",8), result.restockedItems());
    }

    @Test void fullOnSiteDespiteCachedGapDoesNotConsumeMaterials() {
        world.target(PRODUCT, TARGET, 1);
        world.history.observe(TARGET, new RestockStock(1, List.of()));
        world.at(TARGET).put(PRODUCT, 16);
        world.at(SOURCE).put(RAW, 1024);
        world.book(recipe(RAW, PRODUCT, 1, null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(List.of(SOURCE), List.of(TARGET)), world.inspections);
        assertEquals(0, world.crafts);
        assertTrue(result.restockedItems().isEmpty());
        assertEquals(1024, world.at(SOURCE).get(RAW));
    }

    @Test void fiveStacksMissingMakesTwentySevenUsesAdjacentShelfThenOverflowAsIngredient() {
        world.targets.add(new RestockWork.Target(UUID.randomUUID(), "stone", 64, List.of(
                new RestockTargets.Candidate("stone",64,TARGET,false),
                new RestockTargets.Candidate("stone",64,chest(11),false))));
        world.slots.put(TARGET,5);
        world.slots.put(chest(11),2);
        world.target("wall",chest(12),27);
        world.at(SOURCE).put(RAW,27);
        world.overflow = List.of(SOURCE);
        world.at(SUPPLY).put(EMPTY,1);
        world.book(recipe(RAW,"stone",64,null),recipe("stone","wall",1,null));
        var result = finish(round(2), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("stone",5*64),world.at(TARGET));
        assertEquals(Map.of("stone",2*64),world.at(chest(11)));
        assertEquals(Map.of("stone",20*64),result.surplus().overflow());
        assertEquals(Map.of("wall",20*64),world.at(chest(12)));
        assertEquals(Map.of("wall",20*64, "stone",7*64), result.restockedItems());
        assertTrue(world.at(SOURCE).isEmpty());
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
        assertEquals(List.of(TARGET, chest(12)),world.mergeSites); // One unpack per product.
    }

    @Test void shelfTailGoesIntoAnAllowedPartialBoxBeforeOverflow() {
        var store = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.MIXED,0,true,null,false,5,null));
        world.target("glowstone",store,54);
        world.at(SOURCE).put(RAW,40);
        world.at(SUPPLY).put(EMPTY,1);
        world.book(recipe(RAW,"glowstone",64,null));
        var result = finish(staged(1,false,9),TaskModuleState.SUCCEEDED);
        assertEquals(5*64,world.at(store).get("glowstone"));
        assertEquals(List.of(Map.of("glowstone",22*64)),world.boxesAt(store));
        assertEquals(13,world.at(SOURCE).get(RAW));
        assertEquals(Map.of("glowstone",1728),result.restockedItems());
        assertTrue(world.at(OVERFLOW).isEmpty());
        assertEquals(List.of(store),world.mergeSites);
    }

    @Test void emptyBoxShortageStillAllowsAFullBackpackToServeFiveStacks() {
        var store = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.MIXED,0,true,null,false,5,null));
        world.target("glowstone",store,54);
        world.space = new RestockPacking.Space(27,2,27);
        world.at(SOURCE).put(RAW,27);
        world.book(recipe(RAW,"glowstone",64,null));
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertEquals(5*64,world.at(store).get("glowstone"));
        assertEquals(Map.of("glowstone",22*64),result.surplus().overflow());
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void stopForFoodDuringGroupInspectionRechecksBothPendingGroups() {
        world.target("wall", TARGET, 1);
        world.target("lamp", chest(12), 1);
        world.at(SOURCE).put("stone", 12);
        world.at(SOURCE).put("dust", 14);
        world.book(recipe("stone","wall",1,null),recipe("dust","lamp",1,null));
        var round = round(1);
        awaitAction(round, "正在确认wall的库存");
        round.requestFoodPause();
        assertEquals(List.of("inspect"), world.stops);
        awaitPause(round);
        assertEquals(0,world.crafts);
        world.at(TARGET).put("wall",64);
        round.resumeAfterFood();
        var result = finish(round,TaskModuleState.SUCCEEDED);
        assertEquals(List.of(List.of(SOURCE),List.of(TARGET),List.of(TARGET),
                List.of(chest(12))),world.inspections);
        assertEquals(Map.of("lamp",14),result.restockedItems());
    }

    @Test void wholeBoxOnlyKeepsLooseStockWhenAFullBatchCanBeMadeFromRawMaterials() {
        var store = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.MIXED,0,false,null));
        world.target(PRODUCT, store, 1);
        world.at(SOURCE).put(PRODUCT, BOX_SIZE-16);
        world.at(SOURCE).put(RAW, 27);
        world.at(SUPPLY).put(EMPTY, 1);
        world.book(recipe(RAW,PRODUCT,16,null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, BOX_SIZE), result.restockedItems());
        assertEquals(Map.of(PRODUCT, BOX_SIZE-16), world.at(SOURCE));
        assertEquals(List.of(Map.of(PRODUCT,BOX_SIZE)), world.boxesAt(store));
    }

    @Test void checksChestFloorBeforeReturningToWorkshopAndLogsFailure() {
        world.target(PRODUCT,TARGET,5);
        world.at(SOURCE).put(RAW,27);
        world.at(SUPPLY).put(EMPTY,1);
        world.storageBoxSlots = 0;
        world.book(recipe(RAW,PRODUCT,16,null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(TARGET,TARGET),world.mergeSites);
        assertEquals(5*16,world.at(TARGET).get(PRODUCT));
        assertEquals(Map.of(PRODUCT,22*16),result.surplus().overflow());
        assertTrue(result.targetNotes().stream().anyMatch(n -> n.message().contains("返回工作区拆盒")));
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void bothLooseShelvesAreReservedBeforeFillingPartialBoxesAtTheStageLimit() {
        var mixed = TARGET.withStandingArea(null,new StoragePolicy(StorageMode.MIXED,0,true,null,false,2,null));
        var second = chest(11);
        world.targets.add(new RestockWork.Target(UUID.randomUUID(),PRODUCT,16,List.of(
                new RestockTargets.Candidate(PRODUCT,16,mixed,false),
                new RestockTargets.Candidate(PRODUCT,16,second,false))));
        world.slots.put(mixed,4);
        world.slots.put(second,3);
        world.box(mixed,Map.of(PRODUCT,200));
        world.box(mixed,Map.of(PRODUCT,200));
        world.at(SOURCE).put(RAW,27);
        world.at(SUPPLY).put(EMPTY,1);
        world.book(recipe(RAW,PRODUCT,16,null));
        var result = finish(staged(1,true,1), TaskModuleState.SUCCEEDED);
        assertEquals(32,world.at(mixed).get(PRODUCT));
        assertEquals(48,world.at(second).get(PRODUCT));
        assertEquals(BOX_SIZE,world.boxesAt(mixed).stream().mapToInt(box -> box.get(PRODUCT)).sum());
        assertEquals(Map.of(PRODUCT,BOX_SIZE-112),result.surplus().sources());
    }

    @Test void finalStageDoesNotStoreSurplusBeyondItsBoxGoal() {
        world.target(PRODUCT,BOX_TARGET,3);
        world.box(BOX_TARGET,Map.of(PRODUCT,16));
        world.at(SOURCE).put(RAW,27);
        world.at(SUPPLY).put(EMPTY,1);
        world.book(recipe(RAW,PRODUCT,16,null));
        var result = finish(staged(1,true,1), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(PRODUCT,BOX_SIZE)),world.boxesAt(BOX_TARGET));
        assertEquals(Map.of(PRODUCT,16),result.surplus().sources());
        assertEquals(Map.of(PRODUCT,BOX_SIZE-16),result.restockedItems());
    }

    @Test void looseRecipesShareStockUntilTheFinalShortageRecheck() {
        world.target("button", chest(10), 1);
        world.target("slab", chest(11), 1);
        world.at(chest(10)).put("button", 24);
        world.at(SOURCE).put("stone", 60);
        world.book(recipe("stone", "button", 1, null), recipe("stone", "slab", 2, null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(List.of(SOURCE), List.of(chest(10), chest(11)), List.of(SOURCE)), world.inspections);
        assertEquals(Map.of("button", 40), result.restockedItems());
        assertEquals(Map.of("button", 20), result.surplus().overflow());
        assertTrue(world.bag.isEmpty());
        assertEquals(64, world.at(chest(10)).get("button"));
        assertTrue(world.at(chest(11)).isEmpty());
    }

    @Test void eachTargetRecordsItsOwnReasonBeforeAdvancing() {
        world.target("unknown",chest(11),27);
        world.unreadable.add(chest(11));
        world.target("full",chest(12),1);
        world.at(chest(12)).put("full",64);
        world.target("no_recipe",chest(13),27);
        world.target("short",chest(14),27);
        multilevel();
        world.book(recipe("absent","short",1,null),recipe(RAW,"intermediate",9,null),
                recipe("intermediate",PRODUCT,3,null),recipe("intermediate","unknown",12,null),
                recipe("intermediate","full",12,null));
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        var skips = result.skippedTargets();
        assertEquals(List.of("no_recipe","short","unknown","full"),skips.stream()
                .map(CraftRestockResult.SkippedTarget::itemId).toList());
        assertTrue(skips.get(0).reason().contains("配方"));
        assertTrue(skips.get(1).reason().contains("原料不足"));
        assertTrue(skips.get(2).reason().contains("库存未知"));
        assertTrue(skips.get(3).reason().contains("已满"));
        assertEquals(List.of(List.of(SOURCE), List.of(chest(11), chest(12), BOX_TARGET)),
                world.inspections);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
    }

    @Test void routesLoosePickupsWithoutChangingTheirAssignedDestinations() {
        world.reverseRoute = true;
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.target("oak", TARGET, 1);
        world.target("birch", chest(11), 1);
        world.at(SOURCE).put("oak", 64);
        world.at(OTHER_SOURCE).put("birch", 64);
        world.book();
        finish(staged(3, true, 9), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(OTHER_SOURCE, SOURCE), world.pickups);
        assertEquals(64, world.at(TARGET).get("oak"));
        assertEquals(64, world.at(chest(11)).get("birch"));
        assertTrue(world.bag.isEmpty());
    }

    @Test void smallSaplingDropsShareOneSourceUnpackAndOneDeliveryTrip() {
        world.target("oak", TARGET, 2);
        world.target("birch", chest(11), 3);
        world.target("spruce", chest(12), 1);
        world.box(SOURCE, Map.of("oak", 160, "birch", 192));
        world.at(SOURCE).put("spruce", 64);
        world.book();
        var result = finish(staged(3, true, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("oak", 128, "birch", 192, "spruce", 64), result.restockedItems());
        assertEquals(List.of(SOURCE), world.mergeSites);
        assertEquals(1, world.loanAttempts);
        assertEquals(3, Collections.frequency(world.events, "deposit"));
        assertTrue(world.events.lastIndexOf("take") < world.events.indexOf("deposit"));
        assertEquals(List.of(Map.of("oak", 32)), world.boxesAt(SOURCE));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void oversizedLoadCarriesTheBulkiestBoxAndOpensItOnlyOnceUpstairs() {
        world.space = new RestockPacking.Space(5, 1, 5);
        world.mergeCapacity = 128;
        world.target("oak", TARGET, 9);
        world.target("birch", chest(11), 2);
        world.box(SOURCE, Map.of("oak", 640));
        world.box(SOURCE, Map.of("birch", 256));
        world.book();
        var result = finish(staged(3, true, 9), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("oak", 576, "birch", 128), result.restockedItems());
        assertEquals(List.of(SOURCE, TARGET), world.mergeSites);
        assertTrue(world.events.lastIndexOf("borrow") < world.events.indexOf("deposit"));
        assertEquals(2, Collections.frequency(world.events, "place"));
        assertEquals(2, Collections.frequency(world.events, "recover"));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void missingSecondLoanDoesNotBlacklistTheFirstItem() {
        world.target(PRODUCT, BOX_TARGET, 1);
        var second = chest(12).withStandingArea(null, BOX_TARGET.storagePolicy());
        world.target("birch", second, 1);
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        world.box(SOURCE, Map.of("birch", 1728));
        world.failedLoan = 2;
        var result = finish(staged(3, true, 9), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, BOX_SIZE), result.restockedItems());
        assertEquals("birch", result.skippedTargets().getFirst().itemId());
        assertTrue(world.bag.isEmpty());
    }

    @Test void cancelledCombinedTripReturnsAllUnsentItems() {
        world.target("oak", TARGET, 3);
        world.target("birch", chest(11), 4);
        world.at(SOURCE).putAll(Map.of("oak", 192, "birch", 256));
        var round = staged(3, true, 9);
        awaitAction(round, "正在送回oak · 192 件");
        round.requestStop();
        assertTrue(world.stops.isEmpty());
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("oak", 192), result.restockedItems());
        assertEquals(Map.of("birch", 256), world.at(SOURCE));
        assertTrue(world.bag.isEmpty());
    }

    @Test void mixedShelfCombinesNineFullBoxesAndOneDonorOnTheSameTrip() {
        var store = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.MIXED, 50, false, null, false, 27, null));
        world.space = new RestockPacking.Space(27, 7, 26);
        world.target("redstone", chest(11), 1);
        world.target("stick", chest(12), 2);
        world.target("gravel", store, 54);
        world.at(chest(11)).put("redstone", 31);
        world.at(chest(12)).put("stick", 9);
        world.at(store).put("gravel", 77);
        world.sources = List.of(OTHER_SOURCE, chest(41), SOURCE);
        world.box(OTHER_SOURCE, Map.of("redstone", 1728));
        world.box(chest(41), Map.of("stick", 1728));
        var full = world.identity(Map.of("gravel", 1728));
        world.at(SOURCE).put(full, 25);
        world.book();
        var result = finish(staged(3, false, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("gravel", 1651 + 9 * 1728, "stick", 119, "redstone", 33), result.restockedItems());
        assertEquals(1728, world.at(store).get("gravel"));
        assertEquals(9, world.at(store).get(full));
        assertEquals(15, world.at(SOURCE).get(full));
        assertTrue(world.boxesAt(SOURCE).contains(Map.of("gravel", 77)));
        assertEquals(List.of(Map.of(full, 10)), world.boxPickups.get(SOURCE));
        assertEquals(List.of(Map.of(full, 9)), world.boxShipments);
        assertEquals(List.of(SOURCE, store, store, SOURCE), world.freightStops.stream()
                .filter(c -> c.equals(SOURCE) || c.equals(store)).toList());
        assertEquals(1, world.boxPickups.get(OTHER_SOURCE).size());
        assertEquals(1, world.boxPickups.get(chest(41)).size());
        assertEquals(1, Collections.frequency(world.mergeSites, store));
        assertEquals(3, Collections.frequency(world.events, "place"));
        assertEquals(3, Collections.frequency(world.events, "recover"));
        assertEquals(4, Collections.frequency(world.events, "deposit"));
        assertTrue(world.events.lastIndexOf("borrow") < world.events.indexOf("deposit"));
        assertTrue(world.events.lastIndexOf("place") > world.events.indexOf("deposit"));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    private ContainerTarget mixedFreight(int count) {
        var store = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.MIXED, 50, false, null, false, 27, null));
        world.target("gravel", store, 54);
        world.at(store).put("gravel", 77);
        world.at(SOURCE).put(world.identity(Map.of("gravel", 1728)), count);
        world.book();
        return store;
    }

    @Test void mixedShelfUsesTwoTripsWhenOnlyFiveBoxesFit() {
        var store = mixedFreight(10);
        world.space = new RestockPacking.Space(5, 0, 4);
        world.mergeCapacity = 4 * 64;
        var result = finish(staged(3, false, 9), TaskModuleState.SUCCEEDED);
        assertEquals(1651 + 9 * 1728, result.restockedItems().get("gravel"));
        assertEquals(List.of(5, 5), world.boxPickups.get(SOURCE).stream()
                .map(m -> m.values().stream().mapToInt(Integer::intValue).sum()).toList());
        assertEquals(List.of(4, 5), world.boxShipments.stream()
                .map(m -> m.values().stream().mapToInt(Integer::intValue).sum()).toList());
        assertEquals(1, Collections.frequency(world.events, "place"));
        assertEquals(1, Collections.frequency(world.events, "recover"));
        assertEquals(9, Collections.frequency(world.freightStops, store));
        assertEquals(3, Collections.frequency(world.freightStops, SOURCE));
        assertEquals(List.of(Map.of("gravel", 77)), world.boxesAt(SOURCE));
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void mixedShelfReturnsOnlyConfirmedLoansAfterAShortPickup() {
        var store = mixedFreight(3);
        world.failedLoan = 2;
        var result = finish(staged(3, false, 9), TaskModuleState.SUCCEEDED);
        assertTrue(result.restockedItems().isEmpty());
        assertEquals(1, world.boxPickups.get(SOURCE).size());
        assertEquals(2, world.boxesAt(SOURCE).size());
        assertEquals(1, Collections.frequency(world.events, "return"));
        assertEquals(List.of(SOURCE, SOURCE), world.freightStops);
        assertEquals(Map.of("gravel", 77), world.at(store));
        assertFalse(world.events.contains("place"));
        assertFalse(world.events.contains("recover"));
        assertFalse(world.events.contains("deposit"));
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void mixedShelfStopsOnUncertainBatchWithoutRetry() {
        var store = mixedFreight(3);
        world.failedLoan = 2;
        world.uncertainLoan = true;
        var result = finish(staged(3, false, 9), TaskModuleState.FAILED);
        assertTrue(result.restockedItems().isEmpty());
        assertEquals(1, world.boxPickups.get(SOURCE).size());
        assertEquals(List.of(SOURCE), world.freightStops);
        assertEquals(Map.of("gravel", 77), world.at(store));
        assertFalse(world.events.contains("place"));
        assertFalse(world.events.contains("recover"));
        assertTrue(world.ground.isEmpty());
    }

    @Test void mixedShelfDoesNotOpenTheDonorAfterDestinationFills() {
        var store = mixedFreight(10);
        var round = staged(3, false, 9);
        awaitAction(round, "正在送回gravel · 9 盒");
        world.at(store).put("other", 52 * 64);
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertTrue(result.restockedItems().isEmpty());
        assertEquals(1, world.boxPickups.get(SOURCE).size());
        assertEquals(1, world.boxShipments.size());
        assertEquals(10, world.boxesAt(SOURCE).size());
        assertEquals(List.of(SOURCE, store, SOURCE), world.freightStops);
        assertFalse(world.events.contains("place"));
        assertFalse(world.events.contains("recover"));
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void mixedShelfGroupsSourceDrawsEvenWhenTheRouteReverses() {
        world.reverseRoute = true;
        world.target("oak", TARGET, 1);
        world.target("birch", chest(11), 2);
        world.box(SOURCE, Map.of("oak", 128));
        world.box(SOURCE, Map.of("birch", 192));
        world.book();
        var result = finish(staged(3, false, 9), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("oak", 64, "birch", 128), result.restockedItems());
        assertEquals(1, world.boxPickups.get(SOURCE).size());
        assertEquals(2, Collections.frequency(world.events, "place"));
        assertEquals(2, Collections.frequency(world.events, "recover"));
        assertEquals(2, Collections.frequency(world.events, "deposit"));
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void mixedShelfDoesNotPromiseOnePhysicalBoxTwice() {
        var store = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.MIXED, 50, false, null, false, 27, null));
        world.target("gravel", store, 54);
        world.at(store).put("gravel", 77);
        var full = world.identity(Map.of("gravel", 1728));
        world.at(SOURCE).put(full, 2);
        world.book();
        var result = finish(staged(3, false, 9), TaskModuleState.SUCCEEDED);
        assertEquals(1651 + 1728, result.restockedItems().get("gravel"));
        assertEquals(List.of(Map.of(full, 2)), world.boxPickups.get(SOURCE));
        assertEquals(List.of(Map.of(full, 1)), world.boxShipments);
        assertEquals(1, Collections.frequency(world.events, "place"));
        assertEquals(1, Collections.frequency(world.events, "recover"));
        assertEquals(List.of(Map.of("gravel", 77)), world.boxesAt(SOURCE));
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void wholeBoxesAndLooseGoodsCanTravelTogether() {
        world.target(PRODUCT, BOX_TARGET, 3);
        world.target("apple", chest(11), 1);
        for (int i = 0; i < 3; i++) world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        world.at(SOURCE).put("apple", 64);
        var result = finish(staged(3, false, 9), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, BOX_SIZE * 3, "apple", 64), result.restockedItems());
        assertEquals(1, world.boxShipments.size());
        assertEquals(3, world.boxesAt(BOX_TARGET).size());
        assertFalse(world.events.contains("place"));
        assertTrue(world.bag.isEmpty());
    }

    @Test void globalRankingIncludesMultilevelCombinedRecipesBeforeStockedSimpleProducts() {
        var high = chest(11).withStandingArea(null, BOX_TARGET.storagePolicy());
        var torch = chest(12).withStandingArea(null, BOX_TARGET.storagePolicy());
        world.target("high", high, 9);
        world.box(high, Map.of("high", 1728));
        world.target("dust", BOX_TARGET, 9);
        world.target("torch", torch, 9);
        world.book(recipe("block", "dust", 9, null), new Recipe(Layout.SHAPED, 1, 2,
                Map.of(0, new Slot(Map.of("dust", Optional.empty())), 1, new Slot(Map.of("stick", Optional.empty()))),
                new Amount("torch", 1)), recipe("stone", "high", 64, null));
        world.box(SOURCE, Map.of("block", 1152));
        for (int i = 0; i < 3; i++) world.box(SOURCE, Map.of("stick", 1728));
        world.at(SOURCE).put("stone", 81);
        world.at(SUPPLY).put(EMPTY, 12);
        var result = finish(staged(3, false, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("torch", 3, "dust", 3, "high", 3), result.restockedBoxes());
        assertEquals(List.of(3, 3, 3), world.boxShipments.stream()
                .map(m -> m.values().stream().mapToInt(Integer::intValue).sum()).toList());
        assertEquals(List.of("dust", "torch", "high"),
                result.targetNotes().stream().filter(n -> n.message().startsWith("实际交付"))
                        .map(CraftRestockResult.TargetNote::itemId).toList());
        assertEquals(1, Collections.frequency(world.inspections, List.of(SOURCE)));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void globalLowestTotalWinsWithinStageAndDepletedRecipesNeverOpenTheirChest() {
        var torch = chest(12);
        world.target("composter", TARGET, 54);
        world.at(TARGET).put("composter", 64 * 18);
        world.target("torch", torch, 54);
        world.at(torch).put("torch", 64 * 2);
        world.book(recipe("log", "planks", 4, null), recipe("planks", "composter", 1, null),
                new Recipe(Layout.SHAPED, 1, 2, Map.of(0, new Slot(Map.of("planks", Optional.empty())),
                        1, new Slot(Map.of("dust", Optional.empty()))), new Amount("torch", 1)));
        world.at(SOURCE).put("log", 1);
        world.at(SOURCE).put("dust", 4);
        var result = finish(staged(3, false, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("torch", 4), result.restockedItems());
        assertEquals(List.of(List.of(SOURCE), List.of(torch), List.of(SOURCE)), world.inspections);
        assertTrue(world.cacheQueries.contains(TARGET));
    }

    @Test void globalStockIncludesBoxesAndReordersWhenCacheIsStale() {
        var low = chest(12);
        world.target("barrel", BOX_TARGET, 27);
        world.observe(BOX_TARGET);
        for (int i = 0; i < 5; i++) world.box(BOX_TARGET, Map.of("barrel", 1728));
        world.target("chest", low, 27);
        world.at(low).put("chest", 10 * 64);
        world.book(recipe(RAW, "barrel", 64, null), recipe(RAW, "chest", 64, null));
        world.at(SOURCE).put(RAW, 27);
        world.at(SUPPLY).put(EMPTY, 1);
        var result = finish(staged(1, false, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("chest", 17 * 64), result.restockedItems());
        assertEquals(List.of(SOURCE), world.inspections.getFirst());
        assertEquals(List.of(BOX_TARGET), world.inspections.get(1));
        assertEquals(List.of(low), world.inspections.get(2));
        assertEquals(5, world.boxesAt(BOX_TARGET).size());
    }

    @Test void stagedLooseReadyStockIsDeliveredFirstWithoutShrinkingTheCraftBatch() {
        world.target("chest", TARGET, 27);
        world.at(SOURCE).put("chest", 18 * 64);
        logToChest(6, 1);
        var result = finish(staged(3, false, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("chest", 1728), result.restockedItems());
        assertEquals(Map.of("chest", 5184 - 9 * 64), result.surplus().sources());
        assertTrue(world.events.indexOf("deposit") < world.events.indexOf("craft"));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void stagedNineStackGapMakesThreeBoxesAndReturnsTheRest() {
        world.target("chest", TARGET, 27);
        world.at(TARGET).put("chest", 18 * 64);
        logToChest(6, 1);
        var result = finish(staged(3, false, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(3), world.plannedGaps);
        assertEquals(Map.of("chest", 9 * 64), result.restockedItems());
        assertEquals(Map.of("chest", 5184 - 9 * 64), result.surplus().sources());
        assertEquals(2, world.boxesAt(SOURCE).size());
        assertEquals(18 * 64, world.at(SOURCE).get("chest"));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void stagedLastBoxReturnsTwoSealedBoxesForTheNextReadyPass() {
        world.target("chest", BOX_TARGET, 54);
        for (int i = 0; i < 26; i++) world.box(BOX_TARGET, Map.of("chest", 1728));
        logToChest(6, 1);
        var result = finish(staged(3, true, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(27, world.boxesAt(BOX_TARGET).size());
        assertEquals(Map.of("chest", 1728), result.restockedItems());
        assertEquals(Map.of("chest", 3456), result.surplus().sources());
        assertEquals(Collections.nCopies(2, Map.of("chest", 1728)), world.boxesAt(SOURCE));
        assertEquals(List.of(3), world.plannedGaps);
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    private void logToChest(int logBoxes, int emptyBoxes) {
        var cells = new HashMap<Integer, Slot>();
        for (int i = 0; i < 9; i++) if (i != 4) cells.put(i, new Slot(Map.of("planks", Optional.empty())));
        world.book(recipe("log", "planks", 4, null),
                new Recipe(Layout.SHAPED, 3, 3, cells, new Amount("chest", 1)));
        world.space = new RestockPacking.Space(27, 8, 27);
        for (int i = 0; i < logBoxes; i++) world.box(SOURCE, Map.of("log", 1728));
        if (emptyBoxes > 0) world.at(SUPPLY).put(EMPTY, emptyBoxes);
    }

    @Test void oneStarterBoxCombinesThreeBoxesOfCraftedChestsForLooseShelves() {
        var second = chest(11);
        world.targets.add(new RestockWork.Target(UUID.randomUUID(), "chest", 64, List.of(
                new RestockTargets.Candidate("chest",64,TARGET,false),
                new RestockTargets.Candidate("chest",64,second,false))));
        world.slots.put(TARGET,54);
        world.slots.put(second,27);
        logToChest(6,1);
        world.mergeCapacity = 640;
        var round = staged(3,true,9,18,27);
        awaitAction(round, "正在拆开供货盒 · chest");
        assertEquals(24,world.crafts);
        assertEquals(1,Collections.frequency(world.events,"supply"));
        assertTrue(world.events.indexOf("supply") < world.events.indexOf("borrow"));
        assertEquals(4, world.bag.get(EMPTY));
        assertEquals(3,world.bag.entrySet().stream().filter(e -> Map.of("chest",1728).equals(world.contents.get(e.getKey())))
                .mapToInt(Map.Entry::getValue).sum());
        assertTrue(world.ground.isEmpty());
        var result = finish(round,TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("chest",5184),result.restockedItems());
        assertEquals(2,result.reusedSourceBoxes());
        assertEquals(Map.of("chest",3456),world.at(TARGET));
        assertEquals(Map.of("chest",1728),world.at(second));
        assertEquals(Map.of(EMPTY,7),world.at(SUPPLY));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void mixedShelfTakesThreeCraftedBoxesWithOneStarterAndNoMixedContents() {
        var store = TARGET.withStandingArea(null,new StoragePolicy(StorageMode.MIXED,0,true,null,false,5,null));
        world.target("chest",store,54);
        logToChest(6,1);
        var result = finish(staged(3,false,9),TaskModuleState.SUCCEEDED);
        assertEquals(List.of(3),world.plannedGaps);
        assertEquals(Map.of("chest",5184),result.restockedItems());
        assertEquals(320,world.at(store).get("chest"));
        assertEquals(List.of(1408,1728,1728),world.boxesAt(store).stream()
                .map(items -> items.get("chest")).sorted().toList());
        assertEquals(Map.of(EMPTY,4),world.at(SUPPLY));
        assertEquals(List.of(4), world.emptyReturns);
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void oneStarterBoxKeepsShortLogSupplyTogetherUntilAllLogsAreUsed() {
        world.target("chest",TARGET,54);
        logToChest(1,1);
        world.at(TARGET).put("chest",302);
        var result = finish(staged(3,true,9),TaskModuleState.SUCCEEDED);
        assertEquals(4,world.crafts);
        assertEquals(Map.of("chest",864),result.restockedItems());
        assertEquals(1166,world.at(TARGET).get("chest"));
        assertEquals(List.of(TARGET),world.mergeSites);
        assertEquals(Map.of(EMPTY,2),world.at(SUPPLY));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void missingStarterBoxDoesNotDispatchOneIntermediateBatch() {
        world.target("chest",TARGET,54);
        logToChest(1,0);
        var result = finish(staged(3,true,9),TaskModuleState.SUCCEEDED);
        assertEquals(0,world.crafts);
        assertEquals(0,world.loanAttempts);
        assertEquals(List.of(Map.of("log",1728)),world.boxesAt(SOURCE));
        assertTrue(result.skippedTargets().stream().anyMatch(s -> s.reason().contains("周转空盒")));
    }

    @Test void shortageOfEmptyBoxesShrinksTheShipmentBeforeTakingMaterials() {
        world.target(PRODUCT, BOX_TARGET, 9);
        world.book(recipe(RAW, PRODUCT, 16, null));
        world.at(SOURCE).put(RAW, 81);
        world.at(SUPPLY).put(EMPTY, 2);
        var result = finish(staged(3, false, 9), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 2), result.restockedBoxes());
        assertEquals(27, world.at(SOURCE).get(RAW));
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void mixedShelfShortageDoesNotEndTheBatchAfterAFewStacks() {
        var policy = new StoragePolicy(StorageMode.MIXED, 0, false, null, false, 3, null);
        var mixed = TARGET.withStandingArea(null, policy);
        world.target("torch", mixed, 27);
        world.book(recipe(RAW, "torch", 64, null));
        world.at(SOURCE).put(RAW, 84);
        world.at(SUPPLY).put(EMPTY, 4);
        var result = finish(staged(3, false, 9), TaskModuleState.SUCCEEDED);
        assertEquals(192, world.at(mixed).get("torch"));
        assertEquals(2, world.boxesAt(mixed).size());
        assertEquals(1, world.boxShipments.size());
        assertEquals(3 * 64 + 2 * 1728, result.restockedItems().get("torch"));
        assertEquals(1728 - 192, result.surplus().sources().get("torch"));
        assertEquals(3, world.at(SOURCE).get(RAW));
    }

    private CraftRestockRound limited(int perItem, int total, boolean continuous, Integer... stages) {
        return new CraftRestockRound(runId,new CraftRestockConfig(List.of(),List.of(),null,null,null,null,null,null,
                perItem,continuous,null,null,List.of(stages),total),world,saved::add);
    }

    private void threeProducts() {
        world.target(PRODUCT, BOX_TARGET, 12);
        world.target("second", chest(11).withStandingArea(null, BOX_TARGET.storagePolicy()), 12);
        world.target("third", chest(12).withStandingArea(null, BOX_TARGET.storagePolicy()), 12);
        world.book(recipe(RAW, PRODUCT, 16, null), recipe(RAW, "second", 64, null), recipe(RAW, "third", 64, null));
        world.at(SOURCE).put(RAW, 12 * 27);
        world.at(SUPPLY).put(EMPTY, 12);
    }

    @Test void stagedLastBatchShrinksToTwoAndCountsOnlyProduction() {
        threeProducts();
        world.target("ready", chest(13), 27);
        world.at(SOURCE).put("ready", 1728);
        var result = finish(limited(3, 8, false, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("ready",1, PRODUCT,3,"second",3,"third",2), result.restockedBoxes());
        assertEquals(List.of(3,3,2), world.boxShipments.stream()
                .map(m -> m.values().stream().mapToInt(Integer::intValue).sum()).toList());
        assertTrue(result.summary().contains("合成总上限"));
        assertEquals(4 * 27, world.at(SOURCE).get(RAW));
    }

    @Test void orderedLimitsArePerProductAndPerRound() {
        threeProducts();
        var result = finish(limited(3, 8, false), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,3,"second",3,"third",2), result.restockedBoxes());
        assertEquals(4 * 27, world.at(SOURCE).get(RAW));
    }

    @Test void continuousReopensQuotaAndReranksAtTotalLimit() {
        threeProducts();
        var result = finish(limited(3, 4, true, 9), TaskModuleState.SUCCEEDED);
        assertEquals(12, result.restockedBoxes().values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(2, Collections.frequency(world.inspections, List.of(SOURCE)));
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void partialProductionUsesExactFractionAcrossStackSizes() {
        var quota = new RestockCraftQuota(3, 1);
        var small = new RestockWork.Target(runId, PRODUCT, 16, List.of());
        var large = new RestockWork.Target(runId, "second", 64, List.of());
        quota.produced(small, 216);
        assertEquals(864, quota.available(large));
        assertEquals("本轮合成 0.5 / 1 盒", quota.progress());
        quota.produced(large, 864);
        assertTrue(quota.full());
    }

    @Test void indivisibleRecipeStopsBeforeExceedingRemainingLimit() {
        mixedSource();
        var result = finish(limited(3,1,false), TaskModuleState.SUCCEEDED);
        int surplus = result.surplus().target().getOrDefault(PRODUCT, 0)
                + result.surplus().overflow().getOrDefault(PRODUCT, 0);
        assertEquals(430, result.restockedItems().get(PRODUCT) + surplus);
        assertEquals(43, result.byproducts().overflow().getOrDefault("bucket", 0)
                + result.byproducts().target().getOrDefault("bucket", 0));
    }

    @Test void sameProductInStockDoesNotSpendCraftAllowance() {
        world.target(PRODUCT, BOX_TARGET, 6);
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        world.book(recipe(RAW, PRODUCT, 16, null));
        world.at(SOURCE).put(RAW, 81);
        world.at(SUPPLY).put(EMPTY, 3);
        var result = finish(limited(1, 1, false, 9), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 2), result.restockedBoxes());
        assertEquals(54, world.at(SOURCE).get(RAW));
    }

    @Test void returnsToTheJustEmptiedSupplyBeforeAnotherFreeChestWhenOnTheWay() {
        var full = chest(7);
        var free = chest(8);
        world.target("chest", BOX_TARGET, 1);
        logToChest(2,1);
        world.supplies = List.of(SUPPLY, free, full);
        world.slots.put(full, 1);
        world.at(full).put("other", 64);
        world.reverseRoute = true;
        var round = staged(1,false,9);
        awaitAction(round, "正在送回chest · 1 盒");
        assertEquals(Map.of(EMPTY,2), world.at(SUPPLY));
        assertTrue(world.ground.isEmpty());
        finish(round, TaskModuleState.SUCCEEDED);
        assertTrue(world.at(free).isEmpty() && world.bag.isEmpty());
    }

    @Test void returnSkipsFullChestsAndPrefersRoomForTheEntireLoad() {
        var full = chest(7);
        var free = chest(8);
        world.target("chest", BOX_TARGET, 1);
        logToChest(2,1);
        world.supplies = List.of(full, SUPPLY, free);
        world.slots.put(full, 1);
        world.slots.put(SUPPLY, 1);
        world.at(full).put("other", 64);
        var round = staged(1,false,9);
        awaitAction(round, "正在送回chest · 1 盒");
        assertEquals(2, world.bag.get(EMPTY));
        assertTrue(world.ground.isEmpty());
        finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(EMPTY, 2), world.at(free));
        assertTrue(world.at(SUPPLY).isEmpty() && world.bag.isEmpty());
    }

    @Test void changedSpaceOnTheWayDoesNotBlockDeliveryOrDoubleCountTheEmptyBoxes() {
        var spare = chest(8);
        world.target("chest", BOX_TARGET, 1);
        logToChest(2,1);
        world.supplies = List.of(SUPPLY, spare);
        world.reverseRoute = true;
        world.capacity.put(SUPPLY, Map.of(EMPTY, 1));
        var result = finish(staged(1,false,9), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(2,1), world.emptyReturns);
        assertEquals(Map.of(EMPTY, 1), world.at(SUPPLY));
        assertEquals(Map.of(EMPTY, 1), world.at(spare));
        assertEquals(Map.of("chest", 1728), result.restockedItems());
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void partialEmptyReturnRetriesOnlyUnconfirmedRemainder() {
        world.target("chest", BOX_TARGET, 9);
        logToChest(6,1);
        world.capacity.put(SUPPLY, Map.of(EMPTY, 3));
        finish(staged(3,false,9), TaskModuleState.FAILED);
        assertEquals(List.of(4,1), world.emptyReturns);
        assertEquals(Map.of(EMPTY, 3), world.at(SUPPLY));
        assertEquals(Map.of(EMPTY, 1), world.bag);
        assertTrue(world.ground.isEmpty());
    }

    @Test void stopDuringReturnCollectsOnlyAsManyEmptiesAsFit() {
        world.target("chest", BOX_TARGET, 9);
        logToChest(6,1);
        var round = staged(3,false,9);
        world.returnSlots = 2;
        awaitAction(round, "正在送回chest · 3 盒 · 本轮 3/9 盒");
        assertEquals(2, world.bag.get(EMPTY));
        round.requestStop();
        finish(round,TaskModuleState.SUCCEEDED);
        assertEquals(List.of(2,2), world.emptyReturns);
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    @Test void continuousBatchesRerankWithoutSplittingAtIntermediateStages() {
        var second = chest(11).withStandingArea(null, BOX_TARGET.storagePolicy());
        world.target(PRODUCT, BOX_TARGET, 12);
        world.target("second", second, 12);
        world.book(recipe(RAW, PRODUCT, 16, null), recipe(RAW, "second", 64, null));
        world.at(SOURCE).put(RAW, 12 * 27);
        world.at(SUPPLY).put(EMPTY, 12);
        var result = finish(staged(3, true, 5, 6), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(3, 3, 3, 3), world.boxShipments.stream()
                .map(m -> m.values().stream().mapToInt(Integer::intValue).sum()).toList());
        assertEquals(List.of(PRODUCT, "second", PRODUCT, "second"),
                result.targetNotes().stream().filter(n -> n.message().startsWith("实际交付"))
                        .map(CraftRestockResult.TargetNote::itemId).toList());
        assertEquals(Map.of(PRODUCT, 6, "second", 6), result.restockedBoxes());
        assertEquals(2, Collections.frequency(world.inspections, List.of(SOURCE)));
    }

    @Test void stagedSharedMaterialsFillLooseThenReachEachGoalAcrossRounds() {
        var policy = new StoragePolicy(StorageMode.MIXED, 50, false, null, false, 27, null);
        var first = TARGET.withStandingArea(null, policy);
        var second = chest(11).withStandingArea(null, policy);
        world.target(PRODUCT, first, 54);
        world.target("second", second, 54);
        world.book(recipe(RAW, PRODUCT, 16, null), recipe(RAW, "second", 64, null));
        world.at(SOURCE).put(RAW, 27 * 8);
        world.at(SUPPLY).put(EMPTY, 10);
        world.space = new RestockPacking.Space(27, 2, 27);
        var result = finish(staged(1, true, 1, 2), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(PRODUCT, "second", PRODUCT, "second", PRODUCT, "second"),
                result.targetNotes().stream().filter(n -> n.message().startsWith("实际交付"))
                        .map(CraftRestockResult.TargetNote::itemId).toList());
        assertEquals(BOX_SIZE, world.at(first).get(PRODUCT));
        assertEquals(1728, world.at(second).get("second"));
        assertEquals(2, world.boxesAt(first).size());
        assertEquals(2, world.boxesAt(second).size());
        assertEquals(54, world.at(SOURCE).get(RAW));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
    }

    @Test void stagedCraftCrossesNineWithTheConfiguredBatch() {
        var second = chest(11).withStandingArea(null, BOX_TARGET.storagePolicy());
        world.target(PRODUCT, BOX_TARGET, 27);
        world.target("second", second, 27);
        for (int i = 0; i < 8; i++) {
            world.box(BOX_TARGET, Map.of(PRODUCT, BOX_SIZE));
            world.box(second, Map.of("second", 1728));
        }
        world.book(recipe(RAW, PRODUCT, 16, null), recipe(RAW, "second", 64, null));
        world.box(SOURCE, Map.of(RAW, 108));
        world.at(SUPPLY).put(EMPTY, 4);
        var result = finish(staged(2, false, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 2, "second", 2), result.restockedBoxes());
        assertTrue(result.reachedBoxLimit());
        assertEquals(10, world.boxesAt(BOX_TARGET).size());
        assertEquals(10, world.boxesAt(second).size());
        assertTrue(world.ground.isEmpty());
    }

    @Test void stagedTotalsIncludeOtherChestsAndPartialBoxesWithoutExceedingNine() {
        var other = chest(11).withStandingArea(null, BOX_TARGET.storagePolicy());
        world.targets.add(new RestockWork.Target(UUID.randomUUID(), PRODUCT, 16, List.of(
                new RestockTargets.Candidate(PRODUCT, 16, BOX_TARGET, false),
                new RestockTargets.Candidate(PRODUCT, 16, other, false))));
        for (int i = 0; i < 7; i++) world.box(i < 4 ? BOX_TARGET : other, Map.of(PRODUCT, BOX_SIZE));
        world.box(other, Map.of(PRODUCT, BOX_SIZE / 2));
        world.at(SOURCE).put(PRODUCT, BOX_SIZE * 2);
        world.at(SUPPLY).put(EMPTY, 2);
        world.book();
        var result = finish(staged(3, false, 9), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, BOX_SIZE + BOX_SIZE / 2), result.restockedItems());
        assertEquals(9, world.boxesAt(BOX_TARGET).size() + world.boxesAt(other).size());
        assertTrue(world.boxesAt(other).stream().allMatch(b -> b.get(PRODUCT) == BOX_SIZE));
        assertTrue(world.ground.isEmpty());
    }

    @Test void stagedSkipsMissingMaterialAndStopsAtPhysicalCapacity() {
        world.target("missing", TARGET, 54);
        world.target(PRODUCT, chest(10).withStandingArea(null, BOX_TARGET.storagePolicy()), 1);
        world.book(recipe("unavailable", "missing", 1, null));
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        var result = finish(staged(2, true, 9, 18, 27), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, BOX_SIZE), result.restockedItems());
        assertEquals(1, world.boxesAt(SOURCE).size());
        assertTrue(result.skippedTargets().stream().anyMatch(t -> t.itemId().equals("missing")));
    }

    @Test void stagedDoesNotTreatUnverifiedBoxesAsEmpty() {
        var other = chest(11).withStandingArea(null, BOX_TARGET.storagePolicy());
        world.targets.add(new RestockWork.Target(UUID.randomUUID(), PRODUCT, 16, List.of(
                new RestockTargets.Candidate(PRODUCT, 16, BOX_TARGET, false),
                new RestockTargets.Candidate(PRODUCT, 16, other, false))));
        world.unreadable.add(other);
        world.book();
        world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        var result = finish(staged(2, true, 1), TaskModuleState.SUCCEEDED);
        assertTrue(result.restockedItems().isEmpty());
        assertTrue(result.skippedTargets().getFirst().reason().contains("累计盒数"));
        assertEquals(1, world.boxesAt(SOURCE).size());
    }

    @Test void stagedResumesAtNewLooseShortageBeforeMakingMoreBoxes() {
        world.target(PRODUCT, BOX_TARGET, 27);
        var second = chest(11);
        world.target("second", second, 27);
        world.at(second).put("second", 1728);
        world.history.observe(second, new RestockStock(27, Collections.nCopies(27,
                new RestockStock.Stack("second", 64, 64, Map.of()))));
        world.book();
        world.at(SOURCE).put("second", 64);
        for (int i = 0; i < 3; i++) world.box(SOURCE, Map.of(PRODUCT, BOX_SIZE));
        var round = staged(2, false, 9, 18, 27);
        awaitAction(round, "正在送回product · 3 盒 · 本轮 0/9 盒");
        round.requestFoodPause();
        awaitPause(round);
        world.at(second).put("second", 1664);
        world.observe(second);
        round.resumeAfterFood();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(1728, world.at(second).get("second"));
        assertEquals("second", result.targetNotes().stream().filter(n -> n.message().startsWith("实际交付"))
                .map(CraftRestockResult.TargetNote::itemId).toList().get(1));
    }

    private void sharedMaterials() {
        world.target(PRODUCT,BOX_TARGET,1);
        world.target("second",chest(12),27);
        world.book(recipe(RAW,PRODUCT,16,null),recipe(RAW,"second",64,null));
        world.box(SOURCE,Map.of(RAW,27));
    }

    @Test void consumingAllSharedMaterialsTriggersOneFinalRecheck() {
        sharedMaterials();
        var result = finish(round(2),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertFalse(result.reachedBoxLimit());
        assertTrue(result.summary().contains("全部原料来源已确认无可用材料"));
        assertEquals(List.of(List.of(SOURCE), List.of(BOX_TARGET, chest(12)), List.of(SOURCE)),world.inspections);
    }

    @Test void remainingUnrelatedMaterialsDoNotQualifyTheSecondTarget() {
        sharedMaterials();
        world.at(SOURCE).put("unrelated",64);
        var result = finish(round(2),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertEquals("second",result.skippedTargets().getFirst().itemId());
        assertTrue(result.skippedTargets().getFirst().reason().contains("原料不足"));
        assertEquals(List.of(List.of(SOURCE), List.of(BOX_TARGET, chest(12)), List.of(SOURCE)),world.inspections);
    }

    @Test void noStationStillChecksSourcesForReadyProducts() {
        multilevel();
        world.stations = Set.of();
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertTrue(result.summary().contains("没有可用工作台或切石机"));
        assertTrue(result.skippedTargets().isEmpty());
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
    }

    @Test void recipesForMissingStationsNeverVisitATarget() {
        multilevel();
        world.stations = Set.of(WorkstationType.STONECUTTER);
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertTrue(result.skippedTargets().getFirst().reason().contains("没有可用工位配方"));
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
    }

    @Test void activeShelfIsVerifiedBeforeShippingReadyStock() {
        world.target(PRODUCT, TARGET, 1);
        world.at(SOURCE).put(PRODUCT, 16);
        world.history.observe(TARGET, new RestockStock(1, List.of(new RestockStock.Stack(PRODUCT, 16, 16, Map.of()))));
        world.check.add(TARGET);
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 16), result.restockedItems());
        assertEquals(List.of(TARGET), world.inspections.get(1));
    }

    @Test void cachedFullTargetIsRecheckedAndFilledWhenActuallyEmpty() {
        var history = world.history;
        history.observe(TARGET,new RestockStock(1,List.of(new RestockStock.Stack(PRODUCT,16,16,Map.of()))));
        var layout = CategoryZoneResult.success(Map.of(PRODUCT,List.of(TARGET)));
        for (var c : RestockTargets.shortlist(List.of(layout),history,CraftRestockRoundTest::limit,ref -> List.of()))
            world.target(c.item(),c.target(),1);
        world.book(recipe(RAW,PRODUCT,1,null));
        world.at(SOURCE).put(RAW,16);
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,16), result.restockedItems());
        assertEquals(List.of(List.of(SOURCE), List.of(TARGET)), world.inspections);
    }

    @Test void onlyVerifiedSpaceIsUsedForAffordableProducts() {
        world.target("stone_button", chest(10), 1);
        var candidates = List.of(chest(11), chest(12), chest(13), chest(14)).stream()
                .map(t -> new RestockTargets.Candidate("redstone_torch", 64, t, false)).toList();
        world.targets.add(new RestockWork.Target(UUID.randomUUID(), "redstone_torch", 64, candidates));
        world.unreadable.add(chest(11));
        world.slots.put(chest(12), 1);
        world.at(chest(12)).put("redstone_torch", 64);
        world.history.observe(chest(12), new RestockStock(1,
                List.of(new RestockStock.Stack("redstone_torch", 64, 64, Map.of()))));
        for (var t : List.of(chest(13), chest(14))) world.history.observe(t, new RestockStock(1, List.of()));
        world.slots.put(chest(13), 1);
        world.at(chest(13)).put("redstone_torch", 61);
        world.observe(chest(13));
        world.at(SOURCE).put("redstone", 5);
        world.at(SOURCE).put("stick", 64);
        world.book(recipe("stone", "stone_button", 1, null), new Recipe(Layout.SHAPED, 1, 2,
                Map.of(0, new Slot(Map.of("redstone", Optional.empty())), 1, new Slot(Map.of("stick", Optional.empty()))),
                new Amount("redstone_torch", 1)));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("redstone_torch", 5), result.restockedItems());
        assertEquals(List.of(List.of(SOURCE), List.of(chest(11), chest(12), chest(13), chest(14)), List.of(SOURCE)), world.inspections);
        assertEquals(64, world.at(chest(13)).get("redstone_torch"));
        assertEquals(2, world.at(chest(14)).get("redstone_torch"));
    }

    @Test void checksExternalPartialBoxDestinationsWithTheGroup() {
        var store = TARGET.withStandingArea(null, new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null,
                false, null, "region:" + UUID.randomUUID()));
        var destinations = List.of(chest(20), chest(21), chest(22));
        world.targets.add(new RestockWork.Target(UUID.randomUUID(), PRODUCT, limit(PRODUCT), List.of(
                new RestockTargets.Candidate(PRODUCT, limit(PRODUCT), store, false, destinations))));
        world.history.observe(store, new RestockStock(1, List.of()));
        for (var t : destinations) {
            world.history.observe(t, new RestockStock(1, List.of()));
            world.slots.put(t, 1);
        }
        world.at(chest(20)).put("other", 64);
        world.observe(chest(20));
        world.box(SOURCE, Map.of(RAW, 5));
        world.book(recipe(RAW, PRODUCT, 1, null));
        var result = finish(round(1), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 5), result.restockedItems());
        assertEquals(List.of(Map.of(PRODUCT, 5)), world.boxesAt(chest(21)));
        assertEquals(List.of(List.of(SOURCE), List.of(store, chest(20), chest(21), chest(22))), world.inspections);
    }

    @Test void partialTopUpPreservesBothTargetsOriginalStock() {
        multilevel();
        world.slots.put(BOX_TARGET,2);
        world.box(BOX_TARGET,Map.of(PRODUCT,32));
        world.box(BOX_TARGET,Map.of(PRODUCT,232));
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertEquals(List.of(264,432),world.boxesAt(BOX_TARGET).stream()
                .map(box -> box.get(PRODUCT)).sorted().toList());
        assertTrue(world.ground.isEmpty());
        assertEquals(Map.of(EMPTY,1),world.at(SUPPLY));
    }

    private void redstoneMerge() {
        world.sharedIdentities = true;
        world.storageBoxSlots = 3; // One additional raw material box stays at the workstation.
        world.target("redstone", BOX_TARGET, 7);
        world.box(BOX_TARGET, Map.of("redstone", 311));
        world.box(SOURCE, Map.of("redstone_block", 1728));
        world.at(SUPPLY).put(EMPTY, 7);
        world.book(recipe("redstone_block", "redstone", 9, null));
        world.space = new RestockPacking.Space(27, 2, 27);
    }

    private void verifyRedstoneMerge() {
        var result = finish(round(7), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of("redstone", 6 * 1728 + 1417), result.restockedItems());
        assertEquals(Collections.nCopies(7, Map.of("redstone", 1728)), world.boxesAt(BOX_TARGET));
        assertEquals(6, world.boxShipments.size());
        assertTrue(world.boxShipments.stream().allMatch(shipment -> List.copyOf(shipment.values()).equals(List.of(1))));
        assertEquals(Map.of("redstone", 311), result.surplus().overflow());
        assertEquals(311, world.at(OVERFLOW).get("redstone"));
        assertEquals(List.of(Map.of("redstone_block", 384)), world.boxesAt(SOURCE));
        assertEquals(Map.of(EMPTY, 1), world.at(SUPPLY));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
    }

    @Test void mergesRedstoneAtStorageThenDeliversOneBoxAtATime() {
        redstoneMerge();
        verifyRedstoneMerge();
        assertEquals(Collections.nCopies(13, BOX_TARGET), world.mergeSites);
        assertEquals(Collections.nCopies(6, 1417), world.mergeDraws);
    }

    @Test void movesBothBoxesToWorkshopWhenOnlyOneFitsAndKeepsThemDownAcrossTrips() {
        redstoneMerge();
        world.storageBoxSlots = 2; // Includes the raw material box at the workstation.
        world.mergeCapacity = 320;
        verifyRedstoneMerge();
        assertEquals(12, Collections.frequency(world.mergeSites, null));
        assertEquals(13, Collections.frequency(world.mergeSites, BOX_TARGET));
        assertEquals(6 * 1417, world.mergeDraws.stream().mapToInt(Integer::intValue).sum());
        assertTrue(world.mergeDraws.stream().allMatch(n -> n <= 320));
    }

    @Test void creditsOnlyConfirmedBoxesWhenABatchReceiptIsUncertain() {
        redstoneMerge();
        world.uncertainDelivery = true;
        world.boxesBeforeUncertainty = 0;
        var round = round(7);
        var result = finish(round, TaskModuleState.FAILED);
        assertEquals(Map.of("redstone", 1417), result.restockedItems());
        assertEquals(List.of(1), List.copyOf(round.tick().unconfirmed().values()));
        assertEquals(1, world.boxShipments.size());
        assertEquals(List.of(BOX_TARGET, BOX_TARGET), world.mergeSites);
    }

    @Test void nineComparatorBoxesReuseThePlacedBlockBoxForThreeDeliveries() {
        String torch = "torch", product = "comparator";
        world.target(product, BOX_TARGET, 9);
        var ingredients = List.of(torch, torch, torch, "quartz", "stone", "stone", "stone");
        var cells = new HashMap<Integer, Slot>();
        for (var key : ingredients) cells.put(cells.size(), new Slot(Map.of(key, Optional.empty())));
        world.book(recipe("block", "dust", 9, null), new Recipe(Layout.SHAPED,1,2,
                Map.of(0,new Slot(Map.of("dust",Optional.empty())),1,new Slot(Map.of("stick",Optional.empty()))),
                new Amount(torch,1)), new Recipe(Layout.SHAPED,3,3,cells,new Amount(product,1)));
        for (var entry : Map.of("stone",27,"stick",27,"quartz",9,"block",3).entrySet()) {
            for (int i=0; i<entry.getValue(); i++) world.box(entry.getKey().equals("stone") ? OTHER_SOURCE : SOURCE, Map.of(entry.getKey(),1728));
        }
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        world.at(SUPPLY).put(EMPTY, 1);
        world.space = new RestockPacking.Space(27, 8, 27);
        var result = finish(round(9),TaskModuleState.SUCCEEDED);
        assertEquals(Collections.nCopies(9, Map.of(product,1728)),world.boxesAt(BOX_TARGET));
        assertEquals(List.of(0,3,6), world.blockLoansAfterShipments);
        assertEquals(Map.of(product,15552), result.restockedItems());
        assertTrue(world.bag.isEmpty());
        assertTrue(world.ground.isEmpty());
    }

    @Test void singleWorkshopSiteRotatesLoansAndClaimsPackingBoxOnTheSupplyVisit() {
        world.workshopSites = 1;
        world.target(PRODUCT, BOX_TARGET, 1);
        var cells = Map.of(0, new Slot(Map.of(RAW,Optional.empty())), 1, new Slot(Map.of("second",Optional.empty())));
        world.book(new Recipe(Layout.SHAPED,2,1,cells,new Amount(PRODUCT,1)));
        world.box(SOURCE,Map.of(RAW,1000));
        world.box(SOURCE,Map.of("second",1000));
        world.at(SUPPLY).put(EMPTY,1);
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertTrue(world.events.indexOf("supply") < world.events.indexOf("borrow"));
        assertTrue(world.events.contains("no workshop site"));
        assertEquals(Map.of(PRODUCT,BOX_SIZE),result.restockedItems());
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
    }

    private void mixedSource() {
        world.target(PRODUCT,TARGET,54);
        world.book(recipe(RAW,PRODUCT,10,"bucket"));
        world.box(SOURCE,Map.of(RAW,44,"other",1));
        world.at(SOURCE).put(RAW,1);
        world.at(SUPPLY).put(EMPTY,1);
    }

    @Test void oneAvailablePackingBoxCanShuttleTwoLooseDeliveries() {
        world.target(PRODUCT,TARGET,54);
        world.book(recipe(RAW,PRODUCT,16,null));
        world.at(SOURCE).put(RAW,54);
        world.at(SUPPLY).put(EMPTY,1);
        var result = finish(round(2),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,2),result.restockedBoxes());
        assertTrue(result.reachedBoxLimit());
        assertEquals(List.of(1,1),world.plannedGaps);
        assertEquals(Map.of(PRODUCT,2*BOX_SIZE),world.at(TARGET));
        assertEquals(Map.of(EMPTY,1),world.at(SUPPLY));
        assertTrue(world.bag.isEmpty());
    }

    @Test void surplusAndByproductsUseStorageBeforeOverflowAndInventory() {
        mixedSource();
        world.names = Map.of(PRODUCT, "成品", "bucket", "桶");
        // Exactly 44 crafts for a 432-item box, including the last recipe's eight extra items.
        world.at(SOURCE).remove(RAW);
        world.capacity.put(SOURCE, Map.of(PRODUCT, 1));
        world.capacity.put(TARGET, Map.of(PRODUCT, BOX_SIZE + 2, "bucket", 2));
        world.capacity.put(OVERFLOW, Map.of(PRODUCT, 2, "bucket", 2));
        var result = finish(round(2),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertEquals(new CraftRestockResult.Destinations(Map.of(PRODUCT,2), Map.of(), Map.of(PRODUCT,2),
                Map.of(PRODUCT,4), Map.of()), result.surplus());
        assertEquals(new CraftRestockResult.Destinations(Map.of("bucket",2), Map.of(),
                Map.of("bucket",2), Map.of("bucket",40)), result.byproducts());
        assertEquals(world.names, result.itemNames());
        assertEquals(Map.of(PRODUCT,4,"bucket",40),world.bag);
        assertEquals(Map.of(PRODUCT,BOX_SIZE + 2,"bucket",2),world.at(TARGET));
        assertFalse(world.at(SOURCE).containsKey(PRODUCT));
        assertEquals(Map.of(PRODUCT,2,"bucket",2),world.at(OVERFLOW));
        assertEquals(List.of(Map.of("other",1)),world.boxesAt(SOURCE));
        assertEquals(Map.of(EMPTY,1),world.at(SUPPLY));
        assertTrue(world.ground.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"point", "disabled", "mixed", "pure", "saved", "conflict", "missing", "partial",
            "uncertain", "source", "unloaded", "carried"})
    void rangeDelivery(String scenario, @TempDir Path directory) throws Throwable {
        MinecraftTestBootstrap.initialize();
        var suite = new MaterialCollectionWorld.GameFixture().loadClass(getClass().getName());
        var constructor = suite.getDeclaredConstructor();
        constructor.setAccessible(true);
        var method = suite.getDeclaredMethod("exerciseRange", String.class, Path.class);
        method.setAccessible(true);
        try {
            method.invoke(constructor.newInstance(), scenario, directory);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private void exerciseRange(String scenario, Path directory) throws ReflectiveOperationException {
        var slots = new WarehouseRangeDeliveryTest.Scenario(directory);
        var game = slots.game;
        var supply = IndependentClassificationWorld.EMPTY;
        String glass = "minecraft:glass", stone = "minecraft:stone";
        boolean savedWarehouse = scenario.equals("saved");
        boolean toSource = scenario.equals("source");
        boolean carried = scenario.equals("carried");
        boolean twoKinds = !savedWarehouse && !toSource && !scenario.equals("partial") && !scenario.equals("uncertain");
        var destination = switch (scenario) {
            case "point" -> ResourceReference.parse(slots.world.point(BIN));
            case "disabled" -> slots.region(BIN, false, BOX_PURE);
            case "pure" -> slots.region(BIN, true, BOX_PURE);
            case "uncertain" -> {
                game.fault = new MaterialCollectionWorld.Fault(BIN, false, 2, 3, false);
                yield slots.region(BIN, true, NORMAL);
            }
            case "conflict" -> slots.warehouse(slots.region(BIN, true, BOX_MIXED), slots.region(BIN, true, BOX_PURE));
            case "saved", "partial" -> {
                game.chest(BIN, new ItemStack(Items.GLASS, scenario.equals("partial") ? 62 : 63));
                slots.fillSlots(BIN, 26);
                game.chest(NEXT);
                if (scenario.equals("partial"))
                    yield slots.warehouse(slots.region(BIN, true, NORMAL), slots.region(NEXT, true, BOX_PURE));
                var contents = new ItemStack[27];
                Arrays.setAll(contents, i -> new ItemStack(Items.GLASS, i == 26 ? 62 : 64));
                game.chest(NEXT, slots.box(contents));
                slots.fillSlots(NEXT, 26);
                game.chest(PARTIAL, slots.box(new ItemStack(Items.STONE, 4)));
                yield slots.warehouse(slots.region(IndependentClassificationWorld.LEFT, false, NORMAL),
                        slots.region(IndependentClassificationWorld.SECOND, false, NORMAL), slots.region(supply, false, NORMAL),
                        slots.region(BIN, true, NORMAL), slots.region(NEXT, true, BOX_PURE), slots.region(PARTIAL, true, BOX_MIXED));
            }
            default -> slots.region(BIN, true, BOX_MIXED);
        };
        int shells = switch (scenario) {
            case "pure" -> 2;
            case "missing", "partial", "carried" -> 0;
            default -> 1;
        };
        game.chest(supply, Collections.nCopies(shells, slots.box()).toArray(ItemStack[]::new));
        var work = RestockSourcesTest.rangeWork(slots, destination, toSource, scenario.equals("unloaded"));
        world.target(glass, TARGET, 1);
        if (carried) world.box(SOURCE, Map.of(RAW, 2));
        else world.at(SOURCE).put(RAW, 2);
        world.book(recipe(RAW, glass, 36, twoKinds ? stone : null));
        var expected = twoKinds ? Map.of(glass, 8, stone, 2) : Map.of(glass, 8);
        // Pass the real craft round's exact manifest to the physical warehouse fixture.
        world.rangeWork = (range, items) -> {
            assertEquals(toSource ? RestockWork.Range.SOURCES : RestockWork.Range.OVERFLOW, range);
            assertEquals(expected, items);
            var cargo = new LinkedHashMap<>(items);
            if (carried) cargo.put(EMPTY, 1);
            assertEquals(cargo, world.bag);
            var stacks = new ArrayList<ItemStack>();
            items.forEach((key, n) -> stacks.add(new ItemStack(key.equals(glass) ? Items.GLASS : Items.STONE, n)));
            if (carried) stacks.add(slots.box());
            slots.carry(stacks.toArray(ItemStack[]::new));
            world.bag.clear();
            var context = slots.world.context;
            context.inventory().recordWithdrawn(context.workspace().inventoryAccount(), MaterialCollectionWorld.counts(game.backpack));
            world.rangeInventory = work::managedItems;
            return work.depositRange(range, items);
        };
        boolean failed = Set.of("conflict", "unloaded", "missing", "partial", "uncertain").contains(scenario);
        var round = toSource ? staged(1, false, 1) : round(1);
        var result = finish(round, failed ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(glass, 64), result.restockedItems());
        assertEquals(1, world.crafts);
        assertEquals(toSource ? List.of() : List.of(expected), world.overflowBatches);
        assertEquals(carried ? 1 : 0, Collections.frequency(world.events, "place"));
        assertEquals(carried ? 1 : 0, Collections.frequency(world.events, "recover"));
        if (scenario.equals("uncertain")) {
            assertEquals(Map.of(glass, 2), result.surplus().overflow());
            assertEquals(Map.of(glass, 3), result.surplus().inventory());
            assertEquals(Map.of(glass, 3), round.tick().unconfirmed());
            assertTrue(result.summary().contains("溢出区送存待核对"), result::summary);
            slots.actions(0, 1, BIN);
            return;
        }
        if (failed) {
            boolean partial = scenario.equals("partial");
            String reason = switch (scenario) {
                case "unloaded" -> "区块未完整加载";
                case "conflict" -> "储存方式冲突";
                default -> "空盒";
            };
            assertTrue(result.summary().contains(reason), result::summary);
            assertTrue(result.summary().contains("溢出区"), result::summary);
            assertEquals(partial ? Map.of(glass, 2) : Map.of(), result.surplus().overflow());
            assertEquals(Map.of(glass, partial ? 6 : 8), result.surplus().inventory());
            assertEquals(twoKinds ? Map.of(stone, 2) : Map.of(), result.byproducts().inventory());
            assertTrue(result.byproducts().overflow().isEmpty());
            assertEquals(slots.world.context.workspace().managedItems(), MaterialCollectionWorld.counts(game.backpack));
            if (partial) {
                assertEquals(Map.of(glass, 6), MaterialCollectionWorld.counts(game.backpack));
                assertEquals(64, slots.stock(BIN).get(glass));
                assertTrue(slots.stock(NEXT).isEmpty());
                slots.actions(0, 3, BIN, NEXT, supply);
            } else {
                assertEquals(expected, MaterialCollectionWorld.counts(game.backpack));
                assertTrue(game.containers.get(BIN).isEmpty());
                if (scenario.equals("conflict") || scenario.equals("unloaded")) slots.actions(0, 0);
                else slots.actions(0, 2, BIN, supply);
            }
            return;
        }
        assertEquals(Map.of(glass, 8), toSource ? result.surplus().sources() : result.surplus().overflow());
        assertEquals(twoKinds ? Map.of(stone, 2) : Map.of(), result.byproducts().overflow());
        assertTrue(result.surplus().inventory().isEmpty() && result.byproducts().inventory().isEmpty());
        assertTrue(game.backpack.isEmpty() && slots.world.context.workspace().managedItems().isEmpty());
        switch (scenario) {
            case "point", "disabled" -> {
                assertEquals(expected, slots.stock(BIN));
                slots.actions(0, 1, BIN);
            }
            case "mixed", "source" -> {
                assertEquals(List.of(expected), slots.boxes(BIN));
                slots.actions(1, 5, BIN, supply, SITE, BIN);
            }
            case "carried" -> {
                assertTrue(world.emptyReturns.isEmpty());
                assertEquals(List.of(expected), slots.boxes(BIN));
                slots.actions(1, 3, BIN, SITE, BIN);
            }
            case "pure" -> {
                assertEquals(Set.of(Map.of(glass, 8), Map.of(stone, 2)), Set.copyOf(slots.boxes(BIN)));
                slots.actions(2, 7, BIN, supply, SITE, BIN, SITE, BIN);
            }
            case "saved" -> {
                assertEquals(64, slots.stock(BIN).get(glass));
                assertEquals(List.of(Map.of(glass, 1728)), slots.boxes(NEXT));
                assertEquals(List.of(Map.of(glass, 5, stone, 4)), slots.boxes(PARTIAL));
                slots.actions(2, 9, BIN, NEXT, SITE, NEXT, PARTIAL, SITE, PARTIAL);
            }
        }
    }

    @Test void missingOverflowLeavesUndeliverableItemsInInventory() {
        mixedSource();
        world.overflow = List.of();
        world.slots.put(TARGET, 27);
        world.capacity.put(SOURCE, Map.of(PRODUCT, 0));
        var result = finish(round(2), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 8, "bucket", 44), world.bag);
        assertEquals(Map.of(PRODUCT, 8), result.surplus().inventory());
        assertEquals(Map.of("bucket", 44), result.byproducts().inventory());
    }

    @Test void earlyByproductsCannotUseTheLastSlotsReservedForTheProduct() {
        mixedSource();
        world.slots.put(TARGET,27);
        var result = finish(round(2),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertEquals(Map.of(PRODUCT,BOX_SIZE),world.at(TARGET));
        assertEquals(Map.of("bucket",44),result.byproducts().overflow());
        assertEquals(Map.of(PRODUCT,8),result.surplus().overflow());
    }

    @Test void cancellationRecoversEveryPlacedBoxBeforeReturningLooseMaterialsAndLoans() {
        mixedSource();
        var round = round(1);
        for (int i=0; i<100 && world.bag.getOrDefault(RAW,0)==0; i++) round.tick();
        assertTrue(world.bag.getOrDefault(RAW,0)>0);
        assertEquals(2,world.ground.size());
        int looseAtSourceAfterReturn = world.at(SOURCE).getOrDefault(RAW,0) + world.bag.get(RAW);
        var remainingLoan = world.ground.values().stream().filter(box -> box.containsKey("other"))
                .findFirst().map(Map::copyOf).orElseThrow();
        int before = world.events.size();
        round.requestStop();
        assertFalse(round.safeToStop());
        var result = finish(round,TaskModuleState.SUCCEEDED);
        assertEquals(List.of("recover","recover"),world.events.subList(before,before+2));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
        assertEquals(looseAtSourceAfterReturn,world.at(SOURCE).get(RAW));
        assertEquals(List.of(remainingLoan),world.boxesAt(SOURCE));
        assertEquals(45,looseAtSourceAfterReturn + remainingLoan.get(RAW));
        assertEquals(Map.of(EMPTY,1),world.at(SUPPLY));
        assertTrue(result.restockedBoxes().isEmpty());
        assertEquals(0,world.crafts);
    }

    @Test void failedLoanReturnRetriesOnlyHeldBoxesWithoutStartingAnotherCraft() {
        mixedSource();
        var round = round(1);
        for (int i = 0; i < 100 && world.bag.getOrDefault(RAW, 0) == 0; i++) round.tick();
        assertTrue(world.bag.getOrDefault(RAW, 0) > 0);
        world.failOneReturn = true;
        round.requestStop();
        var result = finish(round, TaskModuleState.FAILED);
        assertTrue(result.summary().contains("原箱暂时不可达"));
        assertEquals(1, Collections.frequency(world.events, "return"));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
        assertEquals(0, world.crafts);
    }

    @Test void uncertainCraftStopsWithGroundLocationAndNeverRepeatsTheBatch() {
        multilevel();
        world.uncertain = true;
        world.residue = true;
        var round = round(1);
        var result = finish(round,TaskModuleState.FAILED);
        assertEquals(1,world.crafts);
        assertEquals("craft",world.events.getLast());
        assertEquals(result.summary(), round.tick().message());
        assertTrue(result.summary().startsWith("工作站未收到服务端回执；制作次数未确认 1；工位残留（格 1） raw × 1；光标残留 raw × 2"));
        var position = world.ground.keySet().iterator().next().position();
        assertTrue(result.summary().contains("待回收盒 [" + position));
        assertTrue(result.restockedBoxes().isEmpty());
    }

    private List<String> progress(CraftRestockRound round) {
        var messages = new ArrayList<String>();
        for (int i = 0; i < 2000; i++) {
            var result = round.tick();
            if (!ClassificationTransfers.pending(result)) {
                assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
                return messages;
            }
            String message = result.message();
            assertFalse(message.contains("minecraft:") || message.contains("BlockPosition[") || message.contains("{"), message);
            messages.add(message);
        }
        throw new AssertionError("补货未结束");
    }

    @Test void progressFollowsTheCurrentRecipeStepAndOnlyCountsConfirmedProducts() {
        multilevel();
        world.detailedProgress = true;
        world.names = Map.of(RAW, "铁块", "intermediate", "铁锭", PRODUCT, "铁栏杆");
        world.sources = List.of(SOURCE, OTHER_SOURCE);
        var messages = progress(limited(1, 4, false));
        assertEquals("正在筛选补货目标", messages.getFirst());
        assertTrue(messages.contains("正在盘点原料区 · 0/2 箱"));
        assertTrue(messages.contains("正在筛选可合成物品 · 剩余 1 项 · 本轮 0/4 盒"));
        assertTrue(messages.contains("正在确认铁栏杆的库存 · 0/1 箱 · 本轮 0/4 盒"));
        assertTrue(messages.contains("正在取用原料盒 · 铁块 · 本轮 0/4 盒"));
        assertTrue(messages.stream().anyMatch(s -> s.startsWith("正在取出铁块 × ") && s.endsWith(" · 本轮 0/4 盒")));
        int intermediate = messages.indexOf("正在合成铁锭（用于制作铁栏杆） · 第 1/2 步 · 本轮 0/4 盒");
        int product = messages.indexOf("正在合成铁栏杆 · 第 2/2 步 · 本轮 0/4 盒");
        assertTrue(intermediate >= 0 && product > intermediate, messages::toString);
        assertTrue(messages.contains("正在装盒 · 铁栏杆 · 本轮 1/4 盒"));
        assertTrue(messages.contains("正在送回铁栏杆 · 1 盒 · 本轮 1/4 盒"));
        assertTrue(saved.getFirst().summary().contains("本轮合成 1 / 4 盒"));
    }

    @Test void readyGoodsChangeNamesOnBothPickupAndDeliveryWithoutSpendingQuota() {
        world.target("oak", TARGET, 3);
        world.target("birch", chest(11), 4);
        world.at(SOURCE).putAll(Map.of("oak", 192, "birch", 256));
        world.names = Map.of("oak", "橡木", "birch", "白桦木");
        var messages = progress(staged(3, false, 9));
        assertTrue(messages.contains("正在盘点原料区"));
        assertTrue(messages.contains("正在集中补充现货 · 橡木（本趟 2 种） · 本轮 0/9 盒"));
        assertTrue(messages.contains("正在集中补充现货 · 白桦木（本趟 2 种） · 本轮 0/9 盒"));
        assertTrue(messages.contains("正在送回橡木 · 192 件（本趟 2 种） · 本轮 0/9 盒"));
        assertTrue(messages.contains("正在送回白桦木 · 256 件（本趟 2 种） · 本轮 0/9 盒"));
    }

    @Test void suppliesSurplusAndReturnsUseChineseNamesAndWholeBoxes() {
        mixedSource();
        world.names = Map.of(PRODUCT, "蛋糕", RAW, "奶桶", "bucket", "桶", "other", "小麦");
        world.at(SOURCE).remove(RAW);
        world.capacity.put(TARGET, Map.of(PRODUCT, BOX_SIZE + 2, "bucket", 2));
        var messages = progress(round(2));
        assertTrue(messages.contains("正在领取打包空盒 · 本轮 0/9 盒"));
        assertTrue(messages.contains("正在合成蛋糕 · 本轮 0/9 盒"));
        assertTrue(messages.contains("正在归还剩余原料 · 小麦 · 本轮 1/9 盒"));
        assertTrue(messages.contains("正在放置超产成品 · 蛋糕 · 本轮 1/9 盒"));
        assertTrue(messages.stream().anyMatch(s -> s.startsWith("正在归还副产物 · 桶 · 本轮 ")));
        assertTrue(messages.contains("正在归还多余空盒 · 本轮 1/9 盒"));
        assertTrue(messages.stream().noneMatch(s -> s.contains("本轮合成")));
    }

    @Test void continuousReadyGoodsHaveNoRoundCounter() {
        world.target("minecraft:apple", TARGET, 1);
        world.at(SOURCE).put("minecraft:apple", 64);
        world.names = Map.of("minecraft:apple", "苹果");
        var messages = progress(round(1, true));
        assertTrue(messages.contains("正在补充现货 · 苹果"));
        assertTrue(messages.contains("正在送回苹果 · 64 件"));
        assertTrue(messages.stream().noneMatch(s -> s.contains("本轮")));
    }

    @Test void manualCancelForwardsStopToActiveInspectionBeforeAnyWithdrawal() {
        multilevel();
        var round = round(1);
        awaitAction(round, "正在盘点原料区");
        round.cancel();
        assertEquals(List.of("inspect"), world.stops);
        assertFalse(round.safeToStop());
        finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(List.of("inspect"), world.events);
    }

    @Test void foodInterruptsSupplyInspectionBeforeBorrowingOrTakingMaterials() {
        mixedSource();
        var round = round(2);
        awaitAction(round, "正在确认打包空盒的库存");
        round.requestFoodPause();
        assertEquals(List.of("inspect"), world.stops);
        awaitPause(round);
        assertEquals(0, world.loanAttempts);
        assertTrue(world.bag.isEmpty() && world.ground.isEmpty());
    }

    @Test void manualStopDuringIntermediateCraftForwardsStopAndSettlesTheReceiptOnce() {
        multilevel();
        world.detailedProgress = true;
        world.names = Map.of("intermediate", "铁锭", PRODUCT, "铁栏杆");
        var round = round(2);
        awaitAction(round, "正在合成铁锭（用于制作铁栏杆）");
        round.requestStop();
        assertEquals(List.of("craft"), world.stops);
        assertFalse(round.safeToStop());
        finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(1, world.crafts);
        assertFalse(round.pausedForFood());
        assertTrue(world.ground.isEmpty() && world.bag.isEmpty());
    }

    private void awaitAction(CraftRestockRound round, String label) {
        for (int tick = 0; tick < 1000; tick++) {
            var result = round.tick();
            assertTrue(ClassificationTransfers.pending(result), result.message());
            if (result.state() == TaskModuleState.WAITING && result.message().startsWith(label)) return;
        }
        fail("未进入 " + label);
    }

    private void awaitPause(CraftRestockRound round) {
        for (int tick = 0; tick < 1000 && !round.pausedForFood(); tick++) {
            var result = round.tick();
            assertTrue(ClassificationTransfers.pending(result), result.message());
        }
        assertTrue(round.pausedForFood());
        assertEquals(TaskModuleState.WAITING, round.tick().state());
        assertTrue(saved.isEmpty());
    }

    @Test void foodDuringSourceInspectionWaitsForReceiptAndRefreshesTheRemainingCandidates() {
        multilevel();
        var other = chest(13);
        world.target("other", other, 27);
        world.book(recipe(RAW, PRODUCT, 16, null), recipe("missing", "other", 64, null));
        var round = round(1);
        awaitAction(round, "正在盘点原料区");
        round.requestFoodPause();
        assertEquals(List.of("inspect"), world.stops);
        assertFalse(round.pausedForFood());
        awaitPause(round);
        assertEquals(List.of(List.of(SOURCE)), world.inspections);
        world.book(recipe(RAW, PRODUCT, 27, null), recipe("missing", "other", 64, null));
        round.resumeAfterFood();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(List.of(SOURCE), List.of(BOX_TARGET)), world.inspections);
        assertEquals(Map.of(PRODUCT, 1), result.restockedBoxes());
        assertTrue(result.skippedTargets().stream().anyMatch(n -> n.itemId().equals("other")));
        assertFalse(result.targetNotes().stream().anyMatch(n -> n.itemId().equals("other")));
        assertEquals(1, world.stationChecks);
    }

    @Test void foodBeforeFirstWithdrawalRestoresTheTargetBeforeTheFinalShortageCheck() {
        sharedMaterials();
        var round = round(1);
        while (world.stationChecks == 0) assertTrue(ClassificationTransfers.pending(round.tick()));
        round.requestFoodPause();
        assertTrue(world.stops.isEmpty());
        awaitPause(round);
        round.resumeAfterFood();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(List.of(SOURCE), List.of(BOX_TARGET, chest(12)), List.of(SOURCE)), world.inspections);
        assertEquals(List.of(1), world.plannedGaps);
        assertEquals(Map.of(PRODUCT, 1), result.restockedBoxes());
        assertTrue(result.reachedBoxLimit());
    }

    @Test void foodDuringCraftSettlesOneBoxReturnsLoansAndResumesWithOnlyOneBoxLeft() {
        world.target("no_recipe", chest(17), 27);
        world.target(PRODUCT, BOX_TARGET, 3);
        world.book(recipe(RAW, PRODUCT, 16, "bucket"));
        world.box(SOURCE, Map.of(RAW, 27));
        world.box(SOURCE, Map.of(RAW, 27, "other", 1));
        world.at(SUPPLY).put(EMPTY, 1);
        var round = round(2);
        // Pause with the final craft receipt for the first box still in flight.
        do {
            awaitAction(round, "正在合成");
            if (world.currentCraft.produced() + world.ground.values().stream()
                    .mapToInt(items -> items.getOrDefault(PRODUCT, 0)).sum() == BOX_SIZE) break;
            round.tick();
        } while (world.crafts < 30);
        round.requestFoodPause();
        assertTrue(world.stops.isEmpty(), "等待当前小批制作确认，不取消工位操作");
        awaitPause(round);
        assertEquals(List.of(Map.of(PRODUCT, BOX_SIZE)), world.boxesAt(BOX_TARGET));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
        assertEquals(List.of(Map.of(RAW, 27, "other", 1)), world.boxesAt(SOURCE));
        assertEquals(Map.of(EMPTY, 1), world.at(SUPPLY));
        assertEquals(27, world.at(OVERFLOW).get("bucket"));
        world.box(SOURCE, Map.of(RAW, 27));
        world.observe(SOURCE);
        round.resumeAfterFood();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(1, 1), world.plannedGaps);
        assertEquals(Map.of(PRODUCT, 2), result.restockedBoxes());
        assertEquals(2, world.boxesAt(BOX_TARGET).size());
        assertEquals(2, result.reusedSourceBoxes());
        assertEquals(Map.of("bucket", 54), result.byproducts().overflow());
        assertEquals(1, result.skippedTargets().stream().filter(t -> t.itemId().equals("no_recipe")).count());
    }

    @Test void partialLooseDeliveryPreservesTheExactRemainingBudgetAfterEating() {
        world.target(PRODUCT, TARGET, 81);
        world.book(recipe(RAW, PRODUCT, 16, null));
        world.at(SOURCE).put(RAW, 81);
        world.at(SUPPLY).put(EMPTY, 2);
        var round = round(2);
        awaitAction(round, "正在合成");
        round.requestFoodPause();
        awaitPause(round);
        int partial = world.at(TARGET).get(PRODUCT);
        assertTrue(partial > 0 && partial < BOX_SIZE);
        round.resumeAfterFood();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(1, 1, 1), world.plannedGaps);
        assertEquals(2 * BOX_SIZE, world.at(TARGET).get(PRODUCT));
        assertEquals(Map.of(PRODUCT, 2), result.restockedBoxes());
    }

    @Test void unconfirmedDeliveryWhileSettlingForFoodEndsTheRound() {
        multilevel();
        world.uncertainDelivery = true;
        var round = round(2);
        awaitAction(round, "正在送回product · 1 盒");
        round.requestFoodPause();
        var result = finish(round, TaskModuleState.FAILED);
        assertFalse(round.pausedForFood());
        assertFalse(round.tick().unconfirmed().isEmpty());
        assertTrue(result.restockedBoxes().isEmpty());
    }

    @Test void missingRecoveryReceiptLeavesTheGroundLocationAndNeverPauses() {
        multilevel();
        var round = round(2);
        awaitAction(round, "正在取出raw × ");
        world.missingRecovery = true;
        round.requestFoodPause();
        var result = finish(round, TaskModuleState.FAILED);
        assertFalse(round.pausedForFood());
        var position = world.ground.keySet().iterator().next().position();
        assertTrue(result.summary().contains(position.toString()));
        assertTrue(result.restockedBoxes().isEmpty());
    }

    @Test void manualStopDuringFoodSettlementFinishesReturningTheLoansWithoutPausing() {
        mixedSource();
        var round = round(2);
        awaitAction(round, "正在取出raw × ");
        round.requestFoodPause();
        awaitAction(round, "正在回收工作区临时盒");
        round.requestStop();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertFalse(round.pausedForFood());
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
        assertEquals(1, world.boxesAt(SOURCE).size());
        assertEquals(45, world.boxesAt(SOURCE).getFirst().getOrDefault(RAW, 0) + world.at(SOURCE).getOrDefault(RAW, 0));
        assertEquals(Map.of(EMPTY, 1), world.at(SUPPLY));
        assertTrue(result.restockedBoxes().isEmpty());
    }

    @Test void foodDuringLastDeliveryFinishesWhenLimitIsReached() {
        multilevel();
        var round = round(1);
        awaitAction(round, "正在送回product · 1 盒");
        round.requestFoodPause();
        assertTrue(finish(round, TaskModuleState.SUCCEEDED).reachedBoxLimit());
        assertFalse(round.pausedForFood());
    }

    @Test void continuousRestockPausesAtBoxLimitThenUsesRemainingMaterial() {
        multilevel();
        var round = round(1, true);
        awaitAction(round, "正在送回product · 1 盒");
        round.requestFoodPause();
        awaitPause(round);
        round.resumeAfterFood();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(1, 1), world.plannedGaps);
        assertEquals(Map.of(PRODUCT, 2), result.restockedBoxes());
        assertFalse(result.reachedBoxLimit());
        assertTrue(world.ground.isEmpty());
    }

    @Test void continuousRestockStopsWithMaterialLeftWhenTargetIsFull() {
        multilevel();
        world.slots.put(BOX_TARGET, 1);
        var result = finish(round(3, true), TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 1), result.restockedBoxes());
        assertEquals(List.of(Map.of(RAW, 16)), world.boxesAt(SOURCE));
        assertTrue(result.summary().contains("已检查全部补货目标"));
    }

    @Test void foodDuringLastDeliveryFinishesWhenNoTargetRemains() {
        multilevel();
        world.slots.put(BOX_TARGET, 1);
        var round = round(2);
        awaitAction(round, "正在送回product · 1 盒");
        round.requestFoodPause();
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertFalse(round.pausedForFood());
        assertFalse(result.reachedBoxLimit());
        assertEquals(Map.of(PRODUCT, 1), result.restockedBoxes());
    }

    @Test void unconfirmedDeliveryIsNeitherCountedNorRetried() {
        multilevel();
        world.uncertainDelivery = true;
        var round = round(1);
        var result = finish(round,TaskModuleState.FAILED);
        assertEquals("unconfirmed delivery",world.events.getLast());
        assertEquals(List.of(1),round.tick().unconfirmed().values().stream().toList());
        assertTrue(result.restockedBoxes().isEmpty());
        assertFalse(result.reachedBoxLimit());
    }

    @Test void workstationResidueAlsoStopsWithoutIssuingAnotherAction() {
        multilevel();
        world.residue = true;
        var result = finish(round(1),TaskModuleState.FAILED);
        assertEquals(1,world.crafts);
        assertEquals("craft",world.events.getLast());
        assertTrue(result.summary().contains("工位残留"));
    }

    @Test void unrelatedUnlockDuringCraftFinishesTheSameBoxOnce() {
        multilevel();
        var round = round(1);
        awaitAction(round, "正在合成");
        var recipes = new ArrayList<>(world.book.recipes());
        recipes.add(recipe("other", "new", 2, null));
        world.refreshed = new CraftingRecipeSnapshot(2, recipes, List.of(), world.book.session());
        var result = finish(round, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT, 1), result.restockedBoxes());
        assertEquals(List.of(Map.of(PRODUCT, BOX_SIZE)), world.boxesAt(BOX_TARGET));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
    }

    @Test void changedYieldBlocksNextPhysicalActionInSameWorld() {
        multilevel();
        var round = round(1);
        for (int i=0; i<100 && world.ground.isEmpty(); i++) round.tick();
        assertFalse(world.ground.isEmpty());
        int before = world.events.size();
        world.book = new CraftingRecipeSnapshot(2, List.of(recipe(RAW, "intermediate", 8, null),
                recipe("intermediate", PRODUCT, 3, null)), List.of(), world.book.session());
        assertTrue(finish(round,TaskModuleState.FAILED).summary().contains("快照已失效"));
        assertEquals(before,world.events.size());
    }

    @Test void expiredSnapshotBlocksNextPhysicalAction() {
        multilevel();
        var round = round(1);
        for (int i=0; i<100 && world.ground.isEmpty(); i++) round.tick();
        assertFalse(world.ground.isEmpty());
        int before = world.events.size();
        world.book(recipe(RAW,PRODUCT,1,null));
        assertTrue(finish(round,TaskModuleState.FAILED).summary().contains("快照已失效"));
        assertEquals(before,world.events.size());
    }

    @Test void standardFactoryForwardsParametersAndPersistsUnderTheTaskId() {
        multilevel();
        var regs = TaskModuleRuntimeRegistry.unavailablePorts(NAV);
        var workspace = new TaskRunWorkspace();
        UUID taskId = UUID.randomUUID();
        workspace.configureAnomalies(null,taskId,"补货",runId,"",null);
        var port = new StorageAutomationPort() {
            public TaskModuleExecutor deposit(TaskExecutionContext c, ContainerTarget t, Map<String,Integer> items) {
                throw new AssertionError();
            }
            public TaskModuleExecutor cleanup(TaskExecutionContext c) { throw new AssertionError(); }
            public TaskModuleExecutor craftRestock(TaskExecutionContext c, CraftRestockConfig config,
                    Consumer<CraftRestockResult> save) {
                assertEquals(1,config.maxBoxes());
                return new CraftRestockRound(c.workspace().runId(),config,world,save);
            }
        };
        var context = new TaskExecutionContext(NAV,regs.droppedItems(),regs.containerRegions(),regs.containerTransfers(),
                regs.containerWithdrawals(),regs.containerInspections(),regs.categoryMarkerCache(),regs.foodConsumption(),
                regs.categoryZones(),Map.of(),Map.of(),Map.of(),workspace,regs.inventory(),port);
        var factory = StandardTaskModuleFactories.create((id,result) -> {
            assertEquals(taskId,id);
            saved.add(result);
        }).stream().filter(f -> f.moduleId().equals(TaskDefinition.AUTO_CRAFT_RESTOCK)).findFirst().orElseThrow();
        var step = TaskStep.action(UUID.randomUUID(),factory.moduleId(),Map.of("maxBoxes","1",
                "targetRefs","[\"category-zone:" + UUID.randomUUID() + "\"]",
                "sources","[{\"kind\":\"REGION\",\"ref\":\"region:" + UUID.randomUUID() + "\"}]","workAreaRef","region:" + UUID.randomUUID()));
        var executor = factory.create(step,context);
        executor.start();
        assertEquals(Map.of(PRODUCT,1),finish(executor,TaskModuleState.SUCCEEDED).restockedBoxes());
    }

    /** Each game action changes physical stock on its final tick, independently of the round's ownership ledger. */
    static final class World implements RestockWork {
        boolean detailedProgress, allowShortTake;
        boolean reverseRoute;
        final List<ContainerTarget> pickups = new ArrayList<>();
        final List<ContainerTarget> freightStops = new ArrayList<>();
        public <T> List<T> route(List<T> visits, java.util.function.Function<T, ContainerTarget> target) {
            return reverseRoute ? visits.reversed() : visits;
        }
        Map<String,String> names = Map.of();
        public String displayName(String itemId) { return names.getOrDefault(itemId, RestockWork.super.displayName(itemId)); }

        final WarehouseStock history = new WarehouseStock();
        public java.util.function.Function<ContainerTarget, Optional<ContainerStockSnapshot>> observationsFromNow() {
            return history.observationsFromNow();
        }
        final List<Target> targets = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        final List<String> stops = new ArrayList<>();
        final List<ContainerTarget> mergeSites = new ArrayList<>();
        final List<Integer> mergeDraws = new ArrayList<>();
        final List<Map<String,Integer>> boxShipments = new ArrayList<>();
        final Map<ContainerTarget,List<Map<String,Integer>>> boxPickups = new HashMap<>();
        int storageBoxSlots = 2, mergeCapacity = 1728, boxesBeforeUncertainty;
        int workshopSites = Integer.MAX_VALUE;
        boolean sharedIdentities;
        final Map<String,Integer> stackQueries = new HashMap<>();
        final List<Integer> blockLoansAfterShipments = new ArrayList<>();
        final List<Integer> emptyReturns = new ArrayList<>();
        int returnSlots = 36;
        final List<Integer> plannedGaps = new ArrayList<>();
        final List<List<ContainerTarget>> inspections = new ArrayList<>();
        List<ContainerTarget> sources = List.of(SOURCE);
        List<ContainerTarget> overflow = List.of(OVERFLOW);
        Set<WorkstationType> stations = Set.of(WorkstationType.CRAFTING_TABLE);
        final Map<ContainerTarget,Map<String,Integer>> chests = new HashMap<>(), ground = new LinkedHashMap<>(),
                capacity = new HashMap<>();
        final Map<ContainerTarget,Integer> slots = new HashMap<>();
        final Map<String,Map<String,Integer>> contents = new HashMap<>();
        final Map<String,Integer> bag = new LinkedHashMap<>();
        final Set<ContainerTarget> unreadable = new HashSet<>();
        RestockPacking.Space space = new RestockPacking.Space(27,2,18);
        CraftingRecipeSnapshot book, refreshed;
        int recipeReads, loanAttempts, failedLoan;
        boolean uncertainLoan;
        final List<ContainerTarget> cacheQueries = new ArrayList<>();
        final CraftingModule crafting = new CraftingModule(() -> { recipeReads++; return refreshed == null ? book : refreshed; },NAV,new PlayerInventoryManager(Optional::empty),
                req -> { throw new AssertionError(); },CraftRestockRoundTest::limit);
        int nextBox, crafts, stationChecks;
        boolean uncertain, residue, uncertainDelivery, missingRecovery;

        Map<String,Integer> at(ContainerTarget t) { return chests.computeIfAbsent(t,k -> new LinkedHashMap<>()); }
        void target(String key, ContainerTarget t, int size) {
            targets.add(new Target(UUID.randomUUID(),key,limit(key),List.of(new RestockTargets.Candidate(key,limit(key),t,false))));
            slots.put(t,size);
        }
        void book(Recipe... recipes) { book = new CraftingRecipeSnapshot(book==null ? 1 : book.generation()+1,List.of(recipes),List.of()); }
        String identity(Map<String,Integer> items) {
            if (items.isEmpty()) return EMPTY;
            if (sharedIdentities) {
                for (var e : contents.entrySet()) if (e.getValue().equals(items)) return e.getKey();
            }
            String key = EMPTY + "#s" + (++nextBox) + "@" + ItemIdentity.boxContentsCategory(items.keySet());
            contents.put(key,Map.copyOf(items));
            return key;
        }
        void box(ContainerTarget t, Map<String,Integer> items) { at(t).put(identity(items),1); }
        List<Map<String,Integer>> boxesAt(ContainerTarget t) {
            return at(t).entrySet().stream().filter(e -> ItemIdentity.isBox(e.getKey()))
                    .flatMap(e -> Collections.nCopies(e.getValue(), contents.get(e.getKey())).stream()).toList();
        }
        final Set<ContainerTarget> check = new HashSet<>();
        final Set<ContainerTarget> trusted = new HashSet<>();
        public Optional<RestockStock> reusable(ContainerTarget t) {
            return trusted.contains(t) && !check.contains(t) ? recorded(t) : Optional.empty();
        }
        final Set<ContainerTarget> fastMoving = new HashSet<>();
        public boolean needsCheck(ContainerTarget target, String item) {
            return check.contains(target) || PRODUCT.equals(item) && fastMoving.contains(target);
        }
        public Optional<RestockStock> recorded(ContainerTarget target) {
            cacheQueries.add(target);
            return RestockStock.recorded(history, target);
        }
        public List<Target> targets() {
            for (var target : targets) for (var c : target.candidates()) {
                if (!unreadable.contains(c.target()) && history.lastSlotRead(c.target()).isEmpty()) observe(c.target());
            }
            return targets;
        }
        public int stackLimit(String key) { return limit(key); }
        public Set<WorkstationType> stations() { stationChecks++; return stations; }
        List<ContainerTarget> supplies = List.of(SUPPLY);
        public List<ContainerTarget> sources(List<ContainerTarget> excluded) { return sources; }
        public List<ContainerTarget> sources() { return sources; }
        public List<ContainerTarget> supplies() { return supplies; }
        public List<ContainerTarget> fixedSources() { return sources; }
        java.util.function.Supplier<Map<String,Integer>> rangeInventory;
        public Map<String,Integer> managedItems() { return rangeInventory == null ? Map.copyOf(bag) : rangeInventory.get(); }
        final List<Map<String,Integer>> overflowBatches = new ArrayList<>();
        java.util.function.BiFunction<Range,Map<String,Integer>,Optional<WarehouseModule.RangeTransfer>> rangeWork;
        public Optional<WarehouseModule.RangeTransfer> depositRange(Range destination, Map<String,Integer> items) {
            if (destination == Range.OVERFLOW) overflowBatches.add(Map.copyOf(items));
            if (rangeWork != null) return rangeWork.apply(destination, items);
            if (destination == Range.SOURCES || overflow.isEmpty()) return Optional.empty();
            return Optional.of(new WarehouseModule.RangeTransfer() {
                final Map<String,Integer> remaining = new LinkedHashMap<>(items), confirmed = new LinkedHashMap<>();
                public WarehouseModule.Quantities quantities() {
                    return new WarehouseModule.Quantities(confirmed, remaining, Map.of());
                }
                public Optional<String> failureReason() { return Optional.empty(); }
                public TaskModuleResult start() { return TaskModuleResult.waiting("准备送存"); }
                public TaskModuleResult tick() {
                    events.add("deposit");
                    for (var t : overflow) {
                        if (remaining.isEmpty()) break;
                        freightStops.add(t);
                        for (var key : List.copyOf(remaining.keySet())) {
                            int max = capacity.getOrDefault(t, Map.of()).getOrDefault(key, Integer.MAX_VALUE);
                            int moved = Math.min(remaining.get(key), max - at(t).getOrDefault(key, 0));
                            if (moved <= 0) continue;
                            change(at(t), key, moved);
                            change(bag, key, -moved);
                            change(remaining, key, -moved);
                            change(confirmed, key, moved);
                        }
                        observe(t);
                    }
                    return TaskModuleResult.succeeded("已送存");
                }
                public void cancel() {}
            });
        }
        public CraftingModule crafting() { return crafting; }

        TaskModuleExecutor action(String name, Runnable commit) {
            return new TaskModuleExecutor() {
                boolean committed;
                int completed;
                public TaskModuleResult start() {
                    if (detailedProgress && name.equals("inspect"))
                        return TaskModuleResult.waiting("0/" + inspections.getLast().size() + " 箱 · BlockPosition[x=1]");
                    if (detailedProgress && name.equals("craft")) return step();
                    return TaskModuleResult.waiting(name + " BlockPosition[x=1] {minecraft:stone=1}");
                }
                private TaskModuleResult step() {
                    return TaskModuleResult.waiting(MinecraftRestockWork.craftProgress(currentCraft, completed++, World.this::displayName));
                }
                public TaskModuleResult tick() {
                    if (detailedProgress && name.equals("craft") && completed < currentCraft.steps().size()) return step();
                    assertFalse(committed,"重复执行 " + name);
                    committed = true;
                    events.add(name);
                    commit.run();
                    return TaskModuleResult.succeeded(name);
                }
                public void cancel() { stops.add(name); }
            };
        }

        RestockStock observe(ContainerTarget t) {
            var stacks = new ArrayList<RestockStock.Stack>();
            at(t).forEach((key,n) -> {
                for (int left=n; left>0; left-=limit(key)) stacks.add(new RestockStock.Stack(key,
                        Math.min(limit(key),left),limit(key),contents.getOrDefault(key,Map.of())));
            });
            var snapshot = new RestockStock(slots.getOrDefault(t,54),stacks);
            history.observe(t, snapshot);
            return snapshot;
        }

        public TaskModuleExecutor inspect(List<ContainerTarget> targets, Consumer<Map<BlockPosition,RestockStock>> done) {
            inspections.add(List.copyOf(targets));
            return action("inspect",() -> {
                var reads = new HashMap<BlockPosition,RestockStock>();
                for (var t : targets) if (!unreadable.contains(t)) {
                    check.remove(t);
                    fastMoving.remove(t);
                    reads.put(t.physicalPosition(),observe(t));
                }
                done.accept(reads);
            });
        }
        public RestockPacking.Plan plan(RestockTargets.Gap gap, RestockSources.Ledger stock, CraftingRecipeSnapshot book) {
            var plan = RestockPacking.plan(crafting,book,stations,gap,stock,
                    space,key -> {
                        stackQueries.merge(key, 1, Integer::sum);
                        return limit(key);
                    });
            // A time-sliced recipe search can yield and resume before a plan exists.
            plannedGaps.add(Math.ceilDiv(gap.wantedItems(), 27 * gap.stackLimit()));
            return plan;
        }
        static void change(Map<String,Integer> items, String key, int delta) {
            int n = items.getOrDefault(key,0)+delta;
            assertTrue(n>=0,() -> "超出实存 " + key + " " + items);
            if (n==0) items.remove(key); else items.put(key,n);
        }
        public TaskModuleExecutor borrow(ContainerTarget from, String key) {
            boxPickups.computeIfAbsent(from, k -> new ArrayList<>()).add(Map.of(key, 1));
            if (++loanAttempts == failedLoan) {
                return MinecraftRestockWork.settled(action("missing loan", () -> {
                    if (!uncertainLoan) { change(at(from),key,-1); observe(from); }
                }), r -> uncertainLoan ? TaskModuleResult.unconfirmed("指定的潜影盒未完成搬运", Map.of(key,1))
                        : TaskModuleResult.failed("指定的潜影盒未完成搬运"));
            }
            if (contents.getOrDefault(key,Map.of()).containsKey("block")) blockLoansAfterShipments.add(boxShipments.size());
            return action("borrow",() -> { freightStops.add(from); change(at(from),key,-1); change(bag,key,1); observe(from); });
        }
        public TaskModuleExecutor borrowBoxes(ContainerTarget from, Map<String,Integer> counts,
                Consumer<Map<String,Integer>> done) {
            boxPickups.computeIfAbsent(from, k -> new ArrayList<>()).add(Map.copyOf(counts));
            var unknown = new HashMap<String,Integer>();
            return MinecraftRestockWork.settled(action("borrow", () -> {
                freightStops.add(from);
                var moved = new LinkedHashMap<String,Integer>();
                counts.forEach((key,n) -> {
                    for (int i = 0; i < n; i++) {
                        if (++loanAttempts == failedLoan) {
                            if (uncertainLoan) unknown.put(key, 1);
                            else change(at(from), key, -1);
                            continue;
                        }
                        change(at(from), key, -1);
                        change(bag, key, 1);
                        moved.merge(key, 1, Integer::sum);
                    }
                });
                observe(from);
                done.accept(moved);
            }), r -> unknown.isEmpty() ? r : TaskModuleResult.unconfirmed("取盒待核对", unknown));
        }
        boolean failOneReturn;
        public TaskModuleExecutor giveBack(ContainerTarget to, String key) {
            if (failOneReturn) {
                failOneReturn = false;
                return MinecraftRestockWork.settled(action("blocked", () -> {}),
                        r -> TaskModuleResult.failed("原箱暂时不可达"));
            }
            return action("return",() -> { freightStops.add(to); change(bag,key,-1); change(at(to),key,1); observe(to); });
        }
        public TaskModuleExecutor supply(List<ContainerTarget> from, int n, Consumer<Map<String,Integer>> done) {
            return action("supply",() -> {
                change(at(from.getFirst()),EMPTY,-n);
                observe(from.getFirst());
                change(bag,EMPTY,n);
                done.accept(Map.of(EMPTY,n));
            });
        }
        public TaskModuleExecutor place(String key, Consumer<PlacedBox> done) {
            return action("place",() -> {
                change(bag,key,-1);
                var t = chest(1000+(++nextBox));
                ground.put(t,new LinkedHashMap<>(contents.getOrDefault(key,Map.of())));
                done.accept(new PlacedBox(key,t,"world",null));
            });
        }
        public TaskModuleExecutor place(String key, Consumer<PlacedBox> done, Runnable noSite) {
            if (ground.size() >= workshopSites) return action("no workshop site", noSite);
            return place(key, done);
        }
        public TaskModuleExecutor placeForMerge(String key, ContainerTarget storage, Consumer<PlacedBox> done, Runnable noSite) {
            mergeSites.add(storage);
            if (storage != null && ground.size() >= storageBoxSlots) return action("no storage site", noSite);
            return place(key, done);
        }
        public TaskModuleExecutor placeNearChest(String key, ContainerTarget chest, Consumer<PlacedBox> done, Runnable noSite) {
            return placeForMerge(key, chest, done, noSite);
        }
        public TaskModuleExecutor unpackNear(String key, ContainerTarget chest, Consumer<PlacedBox> done, Runnable noSite) {
            return placeForMerge(key, chest, done, noSite);
        }
        public RestockPacking.Space haulSpace() { return space; }
        public int freeBoxSlots() {
            return Math.min(returnSlots - bag.getOrDefault(EMPTY, 0),
                    space.mainFree() + space.hotbarFree() - RestockCraftBatches.slots(bag, CraftRestockRoundTest::limit));
        }
        public int pickupRoom(String key, int limit, int reserveBoxSlots) { return mergeCapacity; }
        public TaskModuleExecutor recover(PlacedBox box, Consumer<RecoveredBox> done) {
            return action("recover",() -> {
                if (missingRecovery) return;
                var items = ground.remove(box.target());
                assertNotNull(items);
                var key = identity(items);
                change(bag,key,1);
                done.accept(new RecoveredBox(box.handle(),key,items));
            });
        }
        public TaskModuleExecutor take(ContainerTarget from, String key, int n, IntConsumer done) {
            return action("take",() -> {
                pickups.add(from);
                if (!ground.containsKey(from)) freightStops.add(from);
                if (!mergeSites.isEmpty() && ground.containsKey(from) && key.equals("redstone")) mergeDraws.add(n);
                var source = ground.getOrDefault(from,at(from));
                int moved = allowShortTake ? Math.min(n, source.getOrDefault(key,0)) : n;
                change(source,key,-moved);
                if (!ground.containsKey(from)) observe(from);
                change(bag,key,moved);
                done.accept(moved);
            });
        }
        public TaskModuleExecutor depositInOrder(List<ContainerTarget> targets, String key, int n, IntConsumer done) {
            if (targets.contains(SUPPLY) && key.equals(EMPTY)) emptyReturns.add(n);
            if (uncertainDelivery && targets.contains(BOX_TARGET)) {
                return MinecraftRestockWork.settled(action("unconfirmed delivery",() -> done.accept(0)),
                        r -> TaskModuleResult.unconfirmed("箱内数量待核对",Map.of(key,n)));
            }
            return action("deposit",() -> {
                int left = n;
                for (var t : targets) {
                    if (!ground.containsKey(t)) freightStops.add(t);
                    var stock = ground.getOrDefault(t,at(t));
                    int max = capacity.getOrDefault(t,Map.of()).getOrDefault(key,Integer.MAX_VALUE);
                    int moved = Math.min(left,max-stock.getOrDefault(key,0));
                    change(stock,key,moved);
                    change(bag,key,-moved);
                    left-=moved;
                    if (!ground.containsKey(t) && !t.equals(SUPPLY)) observe(t);
                }
                done.accept(n-left);
            });
        }
        public TaskModuleExecutor depositBoxes(ContainerTarget target, Map<String,Integer> counts, Consumer<Map<String,Integer>> done) {
            boolean returning = sources.contains(target);
            if (!returning) boxShipments.add(Map.copyOf(counts));
            if (uncertainDelivery) {
                var key = counts.keySet().iterator().next();
                return MinecraftRestockWork.settled(action("unconfirmed delivery", () -> {
                    change(bag, key, -boxesBeforeUncertainty);
                    change(at(target), key, boxesBeforeUncertainty);
                    done.accept(Map.of(key, boxesBeforeUncertainty));
                }), r -> TaskModuleResult.unconfirmed("箱内数量待核对", Map.of(key, counts.get(key) - boxesBeforeUncertainty)));
            }
            return action(returning ? "return" : "deposit", () -> {
                freightStops.add(target);
                if (observe(target).occupiedSlots() == slots.getOrDefault(target,54)) {
                    done.accept(Map.of());
                    return;
                }
                counts.forEach((key,n) -> {
                    change(bag,key,-n);
                    change(at(target),key,n);
                });
                observe(target);
                done.accept(counts);
            });
        }
        CraftingPlan currentCraft;
        public TaskModuleExecutor craft(CraftingRecipeSnapshot snapshot, CraftingPlan plan, Consumer<CraftingExecutionResult> done) {
            assertSame(book,snapshot);
            currentCraft = plan;
            return action("craft",() -> {
                crafts++;
                if (uncertain || residue) {
                    var residues = residue ? List.of(new WorkstationInteractionResult.Residue(0,RAW,1),
                            new WorkstationInteractionResult.Residue(WorkstationInteractionResult.Residue.CURSOR,RAW,2))
                            : List.<WorkstationInteractionResult.Residue>of();
                    done.accept(new CraftingExecutionResult(CraftingExecutionResult.State.FAILED,"工作站未收到服务端回执",0,0,
                            uncertain ? 1 : 0,Map.of(),Map.of(),Map.of(),residues));
                    return;
                }
                var inputs = new HashMap<String,Long>();
                var outputs = new HashMap<String,Long>();
                long count = 0;
                for (var step : plan.steps()) {
                    count+=step.crafts();
                    step.inputs().values().forEach(k -> {
                        change(bag,k,-step.crafts());
                        inputs.merge(k,(long)step.crafts(),Long::sum);
                    });
                    var key = step.resultPerCraft().itemKey();
                    change(bag,key,Math.toIntExact(step.produced()));
                    outputs.merge(key,step.produced(),Long::sum);
                    step.returned().forEach((k,v) -> change(bag,k,Math.toIntExact(v)));
                }
                done.accept(new CraftingExecutionResult(CraftingExecutionResult.State.SUCCEEDED,"完成",
                        plan.steps().size(),count,0,inputs,outputs,plan.returned(),List.of()));
            });
        }
    }
}
