package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ClassificationBatchPolicy;
import dev.stowling.automation.ClassificationRemainderPlan;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.EmptyBoxSupplyPlan;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.ShulkerTransferPlanner;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import dev.stowling.client.automation.MinecraftStorageAutomation.MaterialCollection;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.v2.runtime.modules.TaskProgress;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import red.jackf.chesttracker.api.memory.Memory;

class MinecraftNamedItemClassificationTest {
    @BeforeAll
    static void initializeRegistries() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void reportedTeamThreeBoxSeparatesOrdinaryStoneFromNamedContents() {
        ItemStack named = named(new ItemStack(Items.STONE), "Team 3");
        ItemStack box = box(List.of(new ItemStack(Items.STONE, 64),
                new ItemStack(Items.STONE, 32), named));

        assertEquals(ItemIdentity.MIXED_BOX_CATEGORY, MinecraftItemIdentity.boxCategory(box));
        assertTrue(ItemIdentity.isMixedBox(MinecraftItemIdentity.key(box)));
        assertEquals(ItemIdentity.NAMED_ITEM_CATEGORY, MinecraftItemIdentity.category(named));
        assertFalse(ItemIdentity.matches(MinecraftItemIdentity.key(named),
                Set.of("minecraft:stone")));
        assertEquals(ItemIdentity.NAMED_ITEM_CATEGORY,
                MinecraftItemIdentity.boxCategory(box(List.of(named))));
        var registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        assertEquals("minecraft:stone",
                ItemIdentity.category(MinecraftItemIdentity.persistentKey(box, registries)));
    }

    @Test
    void namedStoneUsesTheUnclassifiableRouteInBothPackingModes() {
        String stone = MinecraftItemIdentity.key(new ItemStack(Items.STONE));
        String named = MinecraftItemIdentity.key(named(new ItemStack(Items.STONE), "Team 3"));
        ContainerTarget cache = new ContainerTarget(new BlockPosition(0, 64, 0), "minecraft:chest");
        for (StorageMode mode : List.of(StorageMode.MIXED, StorageMode.BOX_ONLY)) {
            var policy = new StoragePolicy(mode, 50, true, null);
            var target = new ContainerTarget(new BlockPosition(1, 64, 0), "minecraft:chest",
                    null, policy);
            var workspace = new TaskRunWorkspace();
            workspace.setResolvedCategories(List.of(target), Map.of(target, Set.of(stone)),
                    List.of(cache));
            workspace.selectNextContainer().orElseThrow();

            assertEquals(Set.of(stone),
                    workspace.mixedBoxWithdrawalItems(cache, Set.of(stone, named)));
            assertEquals(Set.of(named), ClassificationRemainderPlan.select(
                    Map.of(stone, workspace.resolvedStorageTargets(stone),
                            named, workspace.resolvedStorageTargets(named)),
                    true, (destination, key) -> false));
            assertTrue(ClassificationRemainderPlan.select(
                    Map.of(named, workspace.resolvedStorageTargets(named)),
                    false, (destination, key) -> true).isEmpty());
        }
    }

    @Test
    void removingTheCustomNameRestoresOrdinaryClassification() {
        ItemStack stack = named(new ItemStack(Items.STONE), "Stone");
        assertEquals(ItemIdentity.NAMED_ITEM_CATEGORY,
                ItemIdentity.category(MinecraftItemIdentity.key(stack)));

        stack.remove(DataComponents.CUSTOM_NAME);
        assertEquals("minecraft:stone", MinecraftItemIdentity.key(stack));
        assertEquals("minecraft:stone", MinecraftItemIdentity.boxCategory(box(List.of(stack))));

        ItemStack tool = new ItemStack(Items.DIAMOND_PICKAXE);
        tool.set(DataComponents.DAMAGE, 1);
        assertTrue(ItemIdentity.matches(MinecraftItemIdentity.key(tool),
                Set.of("minecraft:diamond_pickaxe")));
    }

    @Test
    void renamedEmptyBoxesKeepTheirColorAndExactIdentity() {
        ItemStack box = named(box(List.of()), "Team 3");
        String key = MinecraftItemIdentity.key(box);

        assertEquals("minecraft:black_shulker_box", ItemIdentity.category(key));
        assertEquals("", MinecraftItemIdentity.boxCategory(box));
        assertTrue(ItemIdentity.isEmptyBox(key));
        assertFalse(key.equals(MinecraftItemIdentity.key(box(List.of()))));
        assertFalse(ItemIdentity.matches(key, Set.of("minecraft:stone")));
    }

    @Test
    void allWorkspacesRouteNamedPickaxesAndBoxesWithoutLosingTheirKeys() {
        String pickaxe = MinecraftItemIdentity.key(named(new ItemStack(Items.DIAMOND_PICKAXE),
                "Excavation"));
        String loadedBox = MinecraftItemIdentity.key(named(box(List.of(new ItemStack(Items.STONE))),
                "Box One"));
        String emptyBox = MinecraftItemIdentity.key(named(box(List.of()), "Box Two"));
        String namedStone = MinecraftItemIdentity.key(named(new ItemStack(Items.STONE), "Sample"));
        var cache = new ContainerTarget(new BlockPosition(0, 64, 0), "minecraft:chest");
        var target = new ContainerTarget(new BlockPosition(1, 64, 0), "minecraft:chest");
        Set<String> categories = Set.of("minecraft:diamond_pickaxe", "minecraft:stone",
                "minecraft:black_shulker_box");
        Set<String> stock = Set.of(pickaxe, loadedBox, emptyBox, namedStone);
        assertTrue(stock.stream().noneMatch(key -> key.contains("~")));
        for (boolean independent : List.of(false, true)) {
            var workspace = new TaskRunWorkspace();
            workspace.configureClassificationTask(independent);
            workspace.setResolvedCategories(List.of(target), Map.of(target, categories),
                    List.of(cache));
            workspace.recordCacheContents(cache, Map.of(pickaxe, 1, loadedBox, 1, emptyBox, 1,
                    namedStone, 1));
            workspace.setClassificationDemand(workspace.classificationDemand(List.of(cache),
                    categories));
            assertEquals(Set.of(pickaxe, loadedBox, emptyBox),
                    workspace.mixedBoxWithdrawalItems(cache, stock));
            assertEquals(List.of(target),
                    workspace.resolvedStorageTargets(loadedBox));
            var withdrawal = new ClassificationBatchPolicy(Set.of(), List.copyOf(categories),
                    27);
            assertTrue(withdrawal.matches(pickaxe, categories));
            assertTrue(withdrawal.matches(loadedBox, categories));
            assertFalse(withdrawal.matches(namedStone, categories));
            assertTrue(workspace.resolvedStorageTargets(namedStone).isEmpty());
            assertTrue(workspace.matchesClassificationItem(pickaxe,
                    Set.of(ItemIdentity.exact(pickaxe))));
        }
        assertTrue(ItemIdentity.isEmptyBox(emptyBox));
    }

    @Test
    void unstackableZoneIncludesNamedToolsButNotBoxesOrNamedStackableItems() {
        ItemStack pickaxe = named(new ItemStack(Items.DIAMOND_PICKAXE), "Excavation");
        ItemStack helmet = named(new ItemStack(Items.IRON_HELMET), "Helmet");
        ItemStack namedStone = named(new ItemStack(Items.STONE), "Sample");
        ItemStack loadedBox = named(box(List.of(helmet, namedStone)), "Box One");
        ItemStack emptyBox = named(box(List.of()), "Box Two");
        assertEquals(Set.of(MinecraftItemIdentity.key(pickaxe), MinecraftItemIdentity.key(helmet)),
                MinecraftStorageAutomation.unstackableKeys(
                        Stream.of(pickaxe, loadedBox, emptyBox, namedStone)));
    }

    @Test
    void namedLoadedBoxesRouteByTheirContents() {
        var coalBox = named(box(List.of(new ItemStack(Items.COAL_ORE, 8))), "煤矿石");
        assertEquals("minecraft:coal_ore", MinecraftItemIdentity.category(coalBox));
        assertEquals("minecraft:coal_ore", MinecraftItemIdentity.boxCategory(coalBox));
        assertEquals("minecraft:coal_ore", ItemIdentity.category(MinecraftItemIdentity.key(coalBox)));
        var sample = named(new ItemStack(Items.COAL_ORE), "Sample");
        var protectedBox = named(box(List.of(sample)), "Protected");
        assertEquals(ItemIdentity.NAMED_ITEM_CATEGORY, MinecraftItemIdentity.boxCategory(protectedBox));
        var mixed = named(box(List.of(sample, new ItemStack(Items.COAL_ORE))), "Mixed");
        assertTrue(ItemIdentity.isMixedBox(MinecraftItemIdentity.key(mixed)));
    }

    @Test
    void namedWaterBucketAndPickaxeUseTheirOrdinaryCategoriesWhileEmptyBucketsStayProtected() {
        var water = new ItemStack(Items.WATER_BUCKET);
        var pickaxe = new ItemStack(Items.DIAMOND_PICKAXE);
        var emptyBucket = named(new ItemStack(Items.BUCKET), "Reserved");
        var workspace = new TaskRunWorkspace();
        workspace.configureClassificationTask(true);
        for (ItemStack stack : List.of(water, pickaxe)) {
            String ordinary = MinecraftItemIdentity.key(stack);
            ItemStack renamed = named(stack.copy(), "Personal");
            String key = MinecraftItemIdentity.key(renamed);
            assertTrue(workspace.matchesClassificationItem(key, Set.of(ordinary)));
            assertEquals(Set.of(ordinary, key), MinecraftStorageAutomation.unstackableKeys(
                    Stream.of(stack, renamed, emptyBucket)));
        }
        assertTrue(ItemIdentity.isNamedLooseSelector(MinecraftItemIdentity.key(emptyBucket)));
        assertFalse(workspace.matchesClassificationItem(MinecraftItemIdentity.key(emptyBucket),
                Set.of("minecraft:bucket")));
    }

    @Test
    void namedEmptyBoxesJoinSupplyAndSettlementInAllWorkspaces() {
        var plain = box(List.of());
        var yellow = named(new ItemStack(Items.DYED_SHULKER_BOX.yellow()), "黄盒");
        var lime = named(new ItemStack(Items.DYED_SHULKER_BOX.lime()), "绿盒");
        var loaded = named(box(List.of(named(new ItemStack(Items.STONE), "Reserved"))), "货盒");
        String yellowKey = MinecraftItemIdentity.key(yellow);
        String limeKey = MinecraftItemIdentity.key(lime);
        String loadedKey = MinecraftItemIdentity.key(loaded);
        var namedStock = Map.of(yellowKey, 1, limeKey, 1);
        var stock = Map.of(yellowKey, 1, limeKey, 1, loadedKey, 1);
        for (boolean independent : List.of(false, true)) {
            var workspace = new TaskRunWorkspace();
            workspace.configureClassificationTask(independent);
            assertTrue(workspace.isEmptyBox(MinecraftItemIdentity.key(plain)));
            assertFalse(workspace.isEmptyBox(loadedKey));
            for (ItemStack empty : List.of(yellow, lime)) {
                assertTrue(workspace.isEmptyBox(MinecraftItemIdentity.key(empty)));
            }
            assertEquals(2, EmptyBoxSupplyPlan.emptyCount(stock));
            assertEquals(namedStock, EmptyBoxSupplyPlan.surplus(stock, 0, 2));
            assertEquals(1, EmptyBoxSupplyPlan.surplus(stock, 1, 2).size());
            assertEquals(26, ShulkerTransferPlanner.remainingBatchSlots(stock, Map.of(), 27));
        }
        var before = new ContainerItemCounts(1, 0, 0);
        var receipt = new StorageTransferBatchConfirmation(Map.of(yellowKey, before, limeKey, before),
                namedStock, false, false, true);
        assertEquals(namedStock, receipt.acceptedServerPlayerSnapshot(key -> 0, key -> 0, true, true)
                .orElseThrow());
    }

    @Test
    void onlyNamedStackableLooseStockLosesItsClassificationEvenWithAnExactMarker() {
        String namedStone = MinecraftItemIdentity.key(named(new ItemStack(Items.STONE), "样品"));
        String tool = MinecraftItemIdentity.key(named(new ItemStack(Items.DIAMOND_PICKAXE), "工具"));
        String loaded = MinecraftItemIdentity.key(named(box(List.of(new ItemStack(Items.STONE))), "箱"));
        assertTrue(ItemIdentity.isNamedLooseSelector(namedStone));
        assertTrue(ItemIdentity.isNamedLooseSelector(ItemIdentity.exact(namedStone)));
        assertFalse(ItemIdentity.isNamedLooseSelector(ItemIdentity.exact(tool)));
        assertFalse(ItemIdentity.isNamedLooseSelector(ItemIdentity.exact(loaded)));
        assertFalse(ItemIdentity.isNamedLooseSelector("minecraft:stone"));
    }

    @Test
    void emptyPackingLimitsSelectOnlyOrdinaryStoneFromMixedBox() {
        var ordinary = new ItemStack(Items.STONE, 5);
        var reserved = named(new ItemStack(Items.STONE, 64), "Reserved");
        var mixed = named(box(List.of(reserved, ordinary)), "Storage");
        var contents = MinecraftItemIdentity.contents(mixed).nonEmptyItemCopyStream().toList();
        assertEquals(Map.of("minecraft:stone", 5), MinecraftStorageAutomation.CacheBoxBatch.packingRequest(
                "minecraft:stone", contents, Map.of(), List.of(), 1, 64));
    }

    @Test
    void materialCollectionCreditsAndWithdrawsOnlyUsableLooseAndBoxedStock() {
        var stone = new ItemStack(Items.STONE, 4);
        var sample = named(new ItemStack(Items.STONE, 32), "Sample");
        var bucket = named(new ItemStack(Items.BUCKET), "Sample");
        var pick = named(new ItemStack(Items.DIAMOND_PICKAXE), "Pick");
        var water = named(new ItemStack(Items.WATER_BUCKET), "Water");
        var empty = named(box(List.of()), "Packaging");
        empty.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        var loaded = named(box(List.of(stone, sample, bucket)), "Supplies");
        var requested = Map.of("minecraft:stone", 8, "minecraft:bucket", 1,
                "minecraft:water_bucket", 1, "minecraft:diamond_pickaxe", 1,
                "minecraft:black_shulker_box", 1);
        var demand = new MaterialDeliveryDemand(requested, new TaskProgress());
        var contents = List.of(sample, bucket, pick, water, empty, loaded);
        MaterialCollection.creditDestination(contents, demand);
        assertEquals(Map.of("minecraft:stone", 4, "minecraft:bucket", 1), demand.remaining());

        var remaining = new LinkedHashMap<>(requested);
        var byKey = new LinkedHashMap<String, String>();
        assertEquals(Map.of(MinecraftItemIdentity.key(pick), 1, MinecraftItemIdentity.key(water), 1,
                MinecraftItemIdentity.key(empty), 1), MaterialCollection.matching(contents, remaining, byKey));
        assertEquals(1, EmptyBoxSupplyPlan.emptyCount(Map.of(MinecraftItemIdentity.key(empty), 1)));
        var materials = MaterialCollection.materialsInBox(loaded);
        assertFalse(MaterialRequirements.canDeliverBox("minecraft:stone", remaining, materials, false, false));
        assertEquals(0, MaterialRequirements.reserveBoxes(remaining, materials, 1));
        assertEquals(Map.of("minecraft:stone", 4), MaterialCollection.matching(
                MinecraftItemIdentity.contents(loaded).nonEmptyItemCopyStream().toList(), remaining, byKey));
        var pure = named(box(List.of(stone)), "Stone");
        assertEquals(1, MaterialRequirements.reserveBoxes(remaining, MaterialCollection.materialsInBox(pure), 1));
    }

    @Test
    void historyMatchesLiveBoxCategoriesAndExcludesProtectedMaterialsFromSources() {
        var sample = named(new ItemStack(Items.STONE), "Sample");
        var bucket = named(new ItemStack(Items.BUCKET), "Sample");
        var pick = named(new ItemStack(Items.DIAMOND_PICKAXE), "Pick");
        var empty = named(box(List.of()), "Empty");
        var ordinary = named(box(List.of(new ItemStack(Items.STONE))), "Stone");
        var protectedBox = named(box(List.of(sample, bucket)), "Reserved");
        var history = history(List.of(sample, bucket, protectedBox, empty, pick));
        assertEquals(ItemIdentity.category(MinecraftItemIdentity.key(protectedBox)),
                history.boxes().getFirst().category());
        assertEquals(1, history.emptyBoxes());
        var source = MinecraftWarehouseManagement.MaterialSource.from(history);
        assertFalse(source.has("minecraft:stone"));
        assertFalse(source.has("minecraft:bucket"));
        assertTrue(source.has("minecraft:diamond_pickaxe"));
        assertTrue(source.has("minecraft:black_shulker_box"));

        var ordinaryStock = history(List.of(ordinary));
        assertEquals("minecraft:stone", ordinaryStock.boxes().getFirst().category());
        assertTrue(MinecraftWarehouseManagement.MaterialSource.from(ordinaryStock).has("minecraft:stone"));
    }

    private static dev.stowling.inventory.WarehouseInventory.Container history(List<ItemStack> stacks) {
        var memory = new Memory(stacks, null, List.of(), Optional.empty(), 0, 0, Instant.EPOCH, null, null);
        return ChestTrackerInventorySource.container("minecraft:overworld",
                List.of(new BlockPosition(0, 64, 0)), memory, "minecraft:chest");
    }

    private static ItemStack named(ItemStack stack, String name) {
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    private static ItemStack box(List<ItemStack> contents) {
        ItemStack stack = new ItemStack(Items.DYED_SHULKER_BOX.black());
        stack.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(contents));
        return stack;
    }
}
