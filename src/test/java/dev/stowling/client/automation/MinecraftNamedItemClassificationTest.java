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
import java.util.List;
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
    void legacyRoutingTreatsRenamedBoxesAsUnclassifiableAndKeepsThemOutOfSupplies() {
        ItemStack box = named(box(List.of()), "Team 3");
        String key = MinecraftItemIdentity.key(box);

        assertEquals(ItemIdentity.NAMED_ITEM_CATEGORY, ItemIdentity.category(key));
        assertEquals(ItemIdentity.NAMED_ITEM_CATEGORY, MinecraftItemIdentity.boxCategory(box));
        assertFalse(ItemIdentity.isEmptyBox(key));
        assertFalse(ItemIdentity.matches(key, Set.of("minecraft:stone")));
    }

    @Test
    void independentClassificationRoutesNamedPickaxesAndBoxesWithoutLosingTheirKeys() {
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
        for (boolean independent : List.of(false, true)) {
            var workspace = new TaskRunWorkspace();
            workspace.configureClassificationTask(independent);
            workspace.setResolvedCategories(List.of(target), Map.of(target, categories),
                    List.of(cache));
            workspace.recordCacheContents(cache, Map.of(pickaxe, 1, loadedBox, 1, emptyBox, 1,
                    namedStone, 1));
            workspace.setClassificationDemand(workspace.classificationDemand(List.of(cache),
                    categories));
            assertEquals(independent ? Set.of(pickaxe, loadedBox, emptyBox) : Set.of(),
                    workspace.mixedBoxWithdrawalItems(cache, stock));
            assertEquals(independent ? List.of(target) : List.of(),
                    workspace.resolvedStorageTargets(loadedBox));
            var withdrawal = new ClassificationBatchPolicy(Set.of(), List.copyOf(categories),
                    27, workspace.classificationTask());
            assertEquals(independent, withdrawal.matches(pickaxe, categories));
            assertEquals(independent, withdrawal.matches(loadedBox, categories));
            assertTrue(workspace.resolvedStorageTargets(namedStone).isEmpty());
            assertTrue(workspace.matchesClassificationItem(pickaxe,
                    Set.of(ItemIdentity.exact(pickaxe))));
        }
        assertFalse(ItemIdentity.isEmptyBox(emptyBox));
    }

    @Test
    void unstackableZoneIncludesNamedToolsButNotBoxesOrNamedStackableItems() {
        ItemStack pickaxe = named(new ItemStack(Items.DIAMOND_PICKAXE), "Excavation");
        ItemStack helmet = named(new ItemStack(Items.IRON_HELMET), "Helmet");
        ItemStack namedStone = named(new ItemStack(Items.STONE), "Sample");
        ItemStack loadedBox = named(box(List.of(helmet, namedStone)), "Box One");
        ItemStack emptyBox = named(box(List.of()), "Box Two");
        assertEquals(Set.of(), MinecraftStorageAutomation.unstackableKeys(
                Stream.of(pickaxe, loadedBox, emptyBox, namedStone), false));
        assertEquals(Set.of(MinecraftItemIdentity.key(pickaxe), MinecraftItemIdentity.key(helmet)),
                MinecraftStorageAutomation.unstackableKeys(
                        Stream.of(pickaxe, loadedBox, emptyBox, namedStone), true));
    }

    @Test
    void namedLoadedBoxesSupplyLooseStockOnlyWhenIndependentClassificationOptsIn() {
        var coalBox = named(box(List.of(new ItemStack(Items.COAL_ORE, 8))), "煤矿石");
        var empty = named(box(List.of()), "盒子");
        for (boolean independent : List.of(false, true)) {
            for (boolean enabled : List.of(false, true)) {
                var workspace = new TaskRunWorkspace();
                workspace.configureClassificationTask(independent, enabled);
                boolean active = workspace.protectOnlyNamedLooseItems();
                assertEquals(independent && enabled, active);
                assertEquals(active ? "minecraft:coal_ore" : ItemIdentity.NAMED_ITEM_CATEGORY,
                        MinecraftStorageAutomation.reusableBoxCategory(coalBox, independent, active));
                assertEquals(active ? "" : ItemIdentity.NAMED_ITEM_CATEGORY,
                        MinecraftStorageAutomation.reusableBoxCategory(empty, independent, active));
            }
        }
    }

    @Test
    void namedWaterBucketAndPickaxeUseTheirOrdinaryCategoriesWhileEmptyBucketsStayProtected() {
        var water = new ItemStack(Items.WATER_BUCKET);
        var pickaxe = new ItemStack(Items.DIAMOND_PICKAXE);
        var emptyBucket = named(new ItemStack(Items.BUCKET), "Reserved");
        var workspace = new TaskRunWorkspace();
        workspace.configureClassificationTask(true, true);
        for (ItemStack stack : List.of(water, pickaxe)) {
            String ordinary = MinecraftItemIdentity.key(stack);
            ItemStack renamed = named(stack.copy(), "Personal");
            String key = MinecraftItemIdentity.key(renamed);
            assertTrue(workspace.matchesClassificationItem(key, Set.of(ordinary)));
            assertEquals(Set.of(ordinary, key), MinecraftStorageAutomation.unstackableKeys(
                    Stream.of(stack, renamed, emptyBucket), true));
        }
        assertTrue(ItemIdentity.isNamedLooseSelector(MinecraftItemIdentity.key(emptyBucket)));
        assertFalse(workspace.matchesClassificationItem(MinecraftItemIdentity.key(emptyBucket),
                Set.of("minecraft:bucket")));
    }

    @Test
    void namedEmptyBoxesJoinSupplyAndSettlementInsteadOfOverflowOnlyForTheEnabledTask() {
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
            for (boolean enabled : List.of(false, true)) {
                var workspace = new TaskRunWorkspace();
                workspace.configureClassificationTask(independent, enabled);
                boolean active = workspace.protectOnlyNamedLooseItems();
                assertTrue(workspace.isEmptyBox(MinecraftItemIdentity.key(plain)));
                assertFalse(workspace.isEmptyBox(loadedKey));
                for (ItemStack empty : List.of(yellow, lime)) {
                    assertEquals(active, workspace.isEmptyBox(MinecraftItemIdentity.key(empty)));
                    assertEquals(!active, MinecraftStorageAutomation.routesAsNamedBox(empty, independent, active));
                }
                assertEquals(active ? 2 : 0, EmptyBoxSupplyPlan.emptyCount(stock, active));
                assertEquals(active ? namedStock : Map.of(), EmptyBoxSupplyPlan.surplus(stock, 0, 2, active));
                assertEquals(active ? 1 : 0, EmptyBoxSupplyPlan.surplus(stock, 1, 2, active).size());
                assertEquals(active ? 26 : 24, ShulkerTransferPlanner.remainingBatchSlots(stock, Map.of(), 27, active));
            }
        }
        var before = new StorageTransferBatchConfirmation.Before(1, 0, 0);
        var receipt = new StorageTransferBatchConfirmation(Map.of(yellowKey, before, limeKey, before),
                namedStock, false, false, true, true);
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
