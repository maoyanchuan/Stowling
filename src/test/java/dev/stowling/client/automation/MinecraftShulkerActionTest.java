package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.v2.runtime.TaskAnomalyLog;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.GlowItemFrame;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MinecraftShulkerActionTest {
    @BeforeAll
    static void initializeRegistries() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void refreshOnlyBindsTheRequestedContainerAndNeverAnAdjacentOrPlacedBox() {
        var anchor = new BlockPosition(63426, 206, 63567);
        var site = new BlockPosition(63430, 201, 63569);
        var chest = new net.minecraft.world.level.block.entity.ChestBlockEntity(
                new BlockPos(anchor.x(), anchor.y(), anchor.z()), Blocks.CHEST.defaultBlockState());
        var target = MinecraftShulkerAction.refreshTarget(anchor, site, chest);
        assertEquals(List.of(anchor), target.entrances());
        assertEquals("minecraft:chest", target.type());
        assertNull(MinecraftShulkerAction.refreshTarget(anchor.offset(1, 0, 0), site, chest));
        assertNull(MinecraftShulkerAction.refreshTarget(anchor, anchor, chest));
        assertNull(MinecraftShulkerAction.refreshTarget(anchor, site, null));
    }

    @Test
    void missingDropLeavesTheBoxRegisteredForAnotherRecoveryAttempt() {
        var workspace = new TaskRunWorkspace();
        var anomalies = new TaskAnomalyLog();
        workspace.configureAnomalies(anomalies, UUID.randomUUID(), "Pickup", UUID.randomUUID(), "",
                java.time.Clock.systemUTC());
        var navigation = new NavigationPort() {
            public NavigationStatus start(BlockPosition pos) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition pos) { throw new AssertionError(); }
            public void cancel() {}
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        var context = new TaskExecutionContext(navigation, ports.droppedItems(), ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(),
                Map.of(), Map.of(), Map.of(), workspace);
        var box = new MinecraftShulkerAction.Resource(new BlockPosition(3, 64, 2),
                new ItemStack(Items.SHULKER_BOX));
        var action = new MinecraftShulkerAction(null, new MinecraftShulkerAction.Access(
                context.navigation(), context.droppedItems(), context.inventory(), workspace), box, false,
                new MinecraftShulkerAction.Constraints(false, false, true, false), sitePos -> true);
        box.receipt.begin(Map.of(), Set.of(), Set.of());
        box.broken = true;
        for (int i = 0; i < 79; i++) {
            assertEquals(TaskModuleState.WAITING, action.waitForMissingDrop().state());
        }
        var control = new MinecraftShulkerOperations.Control(null);
        var handle = control.register(workspace.inventoryAccount().ownerId(), MinecraftStorageAutomation.constraints(
                workspace.shulkerPolicy(), "world", box.containerTarget(), null, null, Set.of(), Set.of()), box);
        var reason = dev.stowling.automation.ShulkerOperationsPort.RecoveryFailureReason.DROP_NOT_CONFIRMED;
        assertFalse(control.retireSkipped(handle, reason));
        assertEquals(TaskModuleState.FAILED, action.waitForMissingDrop().state());
        assertEquals(TaskModuleState.FAILED, action.tick().state());
        assertFalse(control.retireSkipped(handle, reason));
        assertEquals(List.of(handle), control.handles(workspace.inventoryAccount().ownerId()));
        assertTrue(anomalies.list().isEmpty());
    }

    @Test
    void preexistingBoxOfTheSameTypeRequiresTheNewDropsPickupReceipt() {
        var stack = new ItemStack(Items.SHULKER_BOX);
        var box = new MinecraftShulkerAction.Resource(new BlockPosition(3, 64, 2), stack);
        var oldDrop = UUID.randomUUID();
        var newDrop = UUID.randomUUID();
        box.needsPickupIdentity = true;
        new MinecraftShulkerAction.RecoveryInventory(List.of(), ItemStack.EMPTY).begin(box, Set.of(oldDrop));
        var inventory = new MinecraftShulkerAction.RecoveryInventory(List.of(stack), ItemStack.EMPTY);
        assertNull(inventory.acquiredKey(box));
        assertFalse(MinecraftShulkerAction.isRecoveryDrop(box, oldDrop, () -> true, () -> oldDrop));
        assertTrue(MinecraftShulkerAction.isRecoveryDrop(box, newDrop, () -> true, () -> newDrop));
        box.recoveryWorkspace = new TaskRunWorkspace();
        String key = MinecraftItemIdentity.key(stack);
        assertTrue(MinecraftShulkerAction.recordRecoveryPickup(box,
                new dev.stowling.automation.PickupReceipt(newDrop, key, 1, "world", 3, 64, 2)));
        assertEquals(key, inventory.acquiredKey(box));
    }

    @Test
    void lockedSlotPolicyGovernsBothCapacityAndTheObservedPickup() {
        var box = new ItemStack(Items.SHULKER_BOX);
        var stone = new ItemStack(Items.STONE, 64);
        var resource = new MinecraftShulkerAction.Resource(new BlockPosition(2, 64, 2), box);
        var main = List.of(stone, ItemStack.EMPTY);
        new MinecraftShulkerAction.RecoveryInventory(main, ItemStack.EMPTY).begin(resource, Set.of());
        String key = MinecraftItemIdentity.key(box);
        var lockedPickup = new MinecraftShulkerAction.RecoveryInventory(List.of(stone, box), ItemStack.EMPTY);
        var offhandPickup = new MinecraftShulkerAction.RecoveryInventory(main, box);
        var unlockedPickup = new MinecraftShulkerAction.RecoveryInventory(List.of(box, stone), ItemStack.EMPTY);
        for (boolean strict : List.of(true, false)) {
            assertEquals(!strict, MinecraftShulkerAction.hasCapacity(main, box, strict, i -> i == 1));
            assertEquals(key, lockedPickup.acquiredKey(resource));
            assertEquals(!strict, lockedPickup.usablePickup(resource, key, strict, i -> i == 1));
            assertTrue(unlockedPickup.usablePickup(resource, key, strict, i -> i == 1));
            assertFalse(offhandPickup.usablePickup(resource, key, strict, i -> i == 1));
        }
    }

    @Test
    void queryingDropsDoesNotBindAnEntityAndOnlyOneLocalReceiptCanClaimIt() {
        var resource = new MinecraftShulkerAction.Resource(new BlockPosition(2, 64, 2), new ItemStack(Items.SHULKER_BOX));
        var old = UUID.randomUUID();
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        resource.receipt.begin(Map.of(), Set.of(), Set.of(old));
        assertFalse(MinecraftShulkerAction.isRecoveryDrop(resource, old, () -> true, () -> old));
        assertFalse(MinecraftShulkerAction.isRecoveryDrop(resource, first, () -> false, () -> first));
        resource.broken = true;
        for (var id : List.of(first, second, first)) {
            assertTrue(MinecraftShulkerAction.isRecoveryDrop(resource, id, () -> false, () -> id));
            assertFalse(resource.receipt.tracksDrop(id));
        }
        resource.recoveryWorkspace = new TaskRunWorkspace();
        var pickup = new dev.stowling.automation.PickupReceipt(second, "minecraft:shulker_box", 1, "world", 2, 64, 2);
        assertTrue(MinecraftShulkerAction.recordRecoveryPickup(resource, pickup));
        assertFalse(MinecraftShulkerAction.recordRecoveryPickup(resource, pickup));
        assertFalse(MinecraftShulkerAction.isRecoveryDrop(resource, first, () -> false, () -> first));
        assertTrue(MinecraftShulkerAction.isRecoveryDrop(resource, second, () -> false, () -> null));
    }

    @Test
    void offhandReceiptDistinguishesAPickupFromMovingAPreexistingBox() {
        var box = new ItemStack(Items.SHULKER_BOX);
        var resource = new MinecraftShulkerAction.Resource(new BlockPosition(2, 64, 2), box);
        var before = new MinecraftShulkerAction.RecoveryInventory(List.of(box.copy()), ItemStack.EMPTY);
        before.begin(resource, Set.of());
        var moved = new MinecraftShulkerAction.RecoveryInventory(List.of(), box);
        assertNull(moved.acquiredKey(resource));
        var pickedUp = new MinecraftShulkerAction.RecoveryInventory(List.of(box.copy()), box);
        String key = MinecraftItemIdentity.key(box);
        assertEquals(key, pickedUp.acquiredKey(resource));
        assertTrue(pickedUp.onlyOffhandIncreased(resource, key));
        var mainPickup = new MinecraftShulkerAction.RecoveryInventory(List.of(box, box.copy()), ItemStack.EMPTY);
        assertEquals(key, mainPickup.acquiredKey(resource));
        assertFalse(mainPickup.onlyOffhandIncreased(resource, key));
    }

    @Test
    void changedContentsRequireBothLocalEntityEvidenceAndAnExactInventoryIncrease() {
        var expected = new ItemStack(Items.SHULKER_BOX);
        var edited = expected.copy();
        edited.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(Items.STONE))));
        var resource = new MinecraftShulkerAction.Resource(new BlockPosition(2, 64, 2), expected);
        var before = new MinecraftShulkerAction.RecoveryInventory(List.of(edited), ItemStack.EMPTY);
        before.begin(resource, Set.of());
        var pickedUp = new MinecraftShulkerAction.RecoveryInventory(List.of(edited, edited.copy()), ItemStack.EMPTY);
        assertTrue(MinecraftItemIdentity.sameBoxShell(expected, edited));
        assertNull(pickedUp.acquiredKey(resource));
        resource.localPickupKey = MinecraftItemIdentity.key(edited);
        assertNull(before.acquiredKey(resource));
        assertEquals(resource.localPickupKey, pickedUp.acquiredKey(resource));
    }

    @Test
    void strippedPickupWaitsForTheFullBoxAndPrefersItOverThePacketKey() {
        var expected = boxWithContents(Collections.nCopies(27, new ItemStack(Items.REDSTONE, 64)));
        var stripped = expected.copy();
        stripped.remove(DataComponents.CONTAINER);
        var resource = new MinecraftShulkerAction.Resource(new BlockPosition(2, 64, 2), expected);
        var before = new MinecraftShulkerAction.RecoveryInventory(List.of(), ItemStack.EMPTY);
        before.begin(resource, Set.of());
        resource.localPickupKey = MinecraftItemIdentity.key(stripped);
        assertEquals("minecraft:shulker_box", resource.localPickupKey);
        assertNull(before.acquiredKey(resource));

        String fullKey = MinecraftItemIdentity.key(expected);
        var synced = new MinecraftShulkerAction.RecoveryInventory(List.of(expected), ItemStack.EMPTY);
        assertEquals(fullKey, synced.acquiredKey(resource));
        var both = new MinecraftShulkerAction.RecoveryInventory(List.of(stripped, expected), ItemStack.EMPTY);
        assertEquals(fullKey, both.acquiredKey(resource));
    }

    @Test
    void strippedPickupOfAnEditedBoxRequiresOneUnambiguousSameShellGain() {
        var expected = boxWithContents(List.of(new ItemStack(Items.REDSTONE, 64)));
        var edited = boxWithContents(List.of(new ItemStack(Items.REDSTONE, 63)));
        var other = boxWithContents(List.of(new ItemStack(Items.STONE)));
        var resource = new MinecraftShulkerAction.Resource(new BlockPosition(2, 64, 2), expected);
        var before = new MinecraftShulkerAction.RecoveryInventory(List.of(edited), ItemStack.EMPTY);
        before.begin(resource, Set.of());
        var pickedUp = new MinecraftShulkerAction.RecoveryInventory(List.of(edited), edited.copy());
        assertNull(pickedUp.acquiredKey(resource));

        resource.localPickupKey = "minecraft:shulker_box";
        var moved = new MinecraftShulkerAction.RecoveryInventory(List.of(), edited);
        assertNull(moved.acquiredKey(resource));
        assertEquals(MinecraftItemIdentity.key(edited), pickedUp.acquiredKey(resource));
        var ambiguous = new MinecraftShulkerAction.RecoveryInventory(List.of(edited, other), edited.copy());
        assertNull(ambiguous.acquiredKey(resource));

        resource.localPickupKey = MinecraftItemIdentity.key(other);
        assertEquals(resource.localPickupKey, ambiguous.acquiredKey(resource));
    }

    @Test
    void aDropWithStrippedContentsMatchesTheShellOnlyAtTheMiningSite() {
        var expected = boxWithContents(List.of(new ItemStack(Items.REDSTONE, 64)));
        var resource = new MinecraftShulkerAction.Resource(new BlockPosition(2, 64, 2), expected);
        var stripped = expected.copy();
        stripped.remove(DataComponents.CONTAINER);
        var site = new BlockPos(2, 64, 2);

        assertFalse(MinecraftItemIdentity.sameRecoveredBox(expected, stripped));
        assertTrue(MinecraftShulkerAction.sameShellAtSite(resource, site, stripped));
        assertFalse(MinecraftShulkerAction.sameShellAtSite(resource, site.above(), stripped));
        assertFalse(MinecraftShulkerAction.sameShellAtSite(resource, site, new ItemStack(Items.DYED_SHULKER_BOX.red())));
    }

    private static ItemStack boxWithContents(List<ItemStack> contents) {
        var box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(contents));
        return box;
    }

    @Test
    void protectsDecorationsAndLivingEntitiesDuringPlacement() {
        for (var type : java.util.List.of(ItemFrame.class, GlowItemFrame.class, Painting.class,
                ArmorStand.class, Cow.class, Villager.class, Player.class)) {
            assertTrue(MinecraftShulkerAction.isPlacementObstacleType(type), type.getSimpleName());
        }
        assertFalse(MinecraftShulkerAction.isPlacementObstacleType(ItemEntity.class));
    }

    @Test
    void checksTheBoxAndLidWithoutBlockingAdjacentFrames() {
        var site = new BlockPos(212, -26, -20);
        var bounds = MinecraftShulkerAction.openBoxBounds(site);
        var wallFrame = new AABB(0, 0.1, 0.1, 0.0625, 0.9, 0.9).move(site);
        assertTrue(bounds.intersects(wallFrame));
        assertTrue(bounds.intersects(wallFrame.move(0, 1, 0)));
        assertFalse(bounds.intersects(wallFrame.move(-0.0625, 0, 0)));
        assertFalse(bounds.intersects(wallFrame.move(0, 1.5, 0)));
    }

    @Test
    void aSturdyClosedWoodenTrapdoorCannotSupportPlacement() {
        BlockState trapdoor = Blocks.OAK_TRAPDOOR.defaultBlockState()
                .setValue(TrapDoorBlock.HALF, Half.TOP);
        EmptyBlockGetter level = EmptyBlockGetter.INSTANCE;
        assertTrue(trapdoor.isFaceSturdy(level, BlockPos.ZERO, Direction.UP));
        assertFalse(MinecraftShulkerAction.isPlacementSupport(trapdoor, level, BlockPos.ZERO));
    }

    @Test
    void placementAcceptsStoneAndSkipsBlocksWithItemInteraction() {
        EmptyBlockGetter level = EmptyBlockGetter.INSTANCE;
        assertTrue(MinecraftShulkerAction.isPlacementSupport(
                Blocks.STONE.defaultBlockState(), level, BlockPos.ZERO));
        assertFalse(MinecraftShulkerAction.isPlacementSupport(
                Blocks.TNT.defaultBlockState(), level, BlockPos.ZERO));
    }

    @Test
    void placingABoxUsesSideStancesWithoutStandingInItsColumn() {
        BlockPosition box = new BlockPosition(5, -43, 32);
        var stances = dev.stowling.automation.CoordinateStandRoute.placementStances(box);

        assertTrue(stances.contains(box.offset(1, 0, 0)));
        assertTrue(stances.contains(box.offset(0, -1, -1)));
        assertFalse(stances.stream().anyMatch(feet -> feet.x() == box.x() && feet.z() == box.z()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true", "true,false", "false,false"})
    void recoveryAcceptsChestTopForApproachAndMiningOnlyInIndependentClassification(
            boolean classification, boolean verified) {
        var site = new BlockPosition(219, -24, -21);
        var workspace = new TaskRunWorkspace();
        workspace.configureClassificationTask(classification, verified);
        var side = PackingStandSearch.bounds(site.offset(1, 0, 0), 0, 0);
        var navigation = new NavigationPort() {
            public NavigationStatus start(BlockPosition pos) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition pos) { throw new AssertionError(); }
            public void cancel() {}

            @Override
            public NavigationStatus startInteraction(BlockPosition target, AreaBounds area,
                    boolean avoidPickups, boolean standingRange) {
                return isWithinInteractionRange(target, area, avoidPickups, standingRange)
                        ? NavigationStatus.ARRIVED : NavigationStatus.NAVIGATING;
            }

            @Override
            public boolean isWithinInteractionRange(BlockPosition target, AreaBounds area,
                    boolean avoidPickups, boolean standingRange) {
                assertEquals(site, target);
                assertEquals(verified ? side : new AreaBounds(218, -24, -22, 220, -24, -20), area);
                assertTrue(avoidPickups);
                return standingRange
                        ? dev.stowling.automation.StandingRange.settled(area, 220.5, -24.125, verified ? -20.5 : -19.5,
                                true, 0, 0)
                        : area.contains(new BlockPosition(220, -25, -20));
            }
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        var context = new TaskExecutionContext(navigation, ports.droppedItems(), ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(),
                Map.of(), Map.of(), Map.of(), workspace);
        var resource = new MinecraftShulkerAction.Resource(site, new ItemStack(Items.SHULKER_BOX));
        if (verified) resource.verifiedStand = side;
        var recovery = new MinecraftShulkerAction(null, new MinecraftShulkerAction.Access(
                context.navigation(), context.droppedItems(), context.inventory(), workspace), resource, false,
                new MinecraftShulkerAction.Constraints(classification, classification, true, false), sitePos -> true);
        assertEquals(classification ? NavigationStatus.ARRIVED : NavigationStatus.NAVIGATING,
                recovery.startRecoveryApproach());
        assertEquals(classification, recovery.withinMiningRange());
    }

    @Test
    void miningRequiresAStanceNextToTheBoxOnItsLevel() {
        BlockPosition box = new BlockPosition(5, -43, 32);
        AreaBounds area = MinecraftShulkerAction.miningArea(box);

        assertTrue(area.contains(box.offset(1, 0, 0)));
        assertTrue(area.contains(box.offset(0, 0, -1)));
        assertFalse(area.contains(box.offset(2, 0, 0)));
        assertFalse(area.contains(box.offset(1, 1, 0)));
    }

    @Test
    void lockedPickaxeBeatsAnEarlierUnlockedPickaxeAndEmptyHand() {
        var hotbar = new java.util.ArrayList<>(Collections.nCopies(9, ItemStack.EMPTY));
        hotbar.set(0, new ItemStack(Items.DIAMOND_PICKAXE));
        hotbar.set(8, new ItemStack(Items.NETHERITE_PICKAXE));

        assertEquals(8, MinecraftShulkerAction.miningHotbarSlot(hotbar, i -> i == 8,
                stack -> stack.is(Items.DIAMOND_PICKAXE) || stack.is(Items.NETHERITE_PICKAXE)));
    }

    @Test
    void unlockedPickaxeBeatsEmptyHandWhenOnlyFoodIsLocked() {
        var hotbar = new java.util.ArrayList<>(Collections.nCopies(9, ItemStack.EMPTY));
        hotbar.set(0, new ItemStack(Items.GOLDEN_CARROT));
        hotbar.set(8, new ItemStack(Items.WOODEN_PICKAXE));

        assertEquals(8, MinecraftShulkerAction.miningHotbarSlot(hotbar, i -> i == 0,
                stack -> stack.is(Items.WOODEN_PICKAXE)));
    }

    @Test
    void noPickaxePrefersAnUnlockedEmptyHand() {
        var hotbar = new java.util.ArrayList<>(Collections.nCopies(9, ItemStack.EMPTY));
        hotbar.set(1, new ItemStack(Items.STONE));
        assertEquals(2, MinecraftShulkerAction.miningHotbarSlot(hotbar, i -> i == 0,
                stack -> stack.is(Items.DIAMOND_PICKAXE)));
    }

    @Test
    void protectedMiningUsesUnlockedOccupiedSlotWhenNoEmptySlotOrPickaxeIsAvailable() {
        var inventory = new java.util.ArrayList<>(Collections.nCopies(9, new ItemStack(Items.STONE)));
        inventory.add(new ItemStack(Items.DIAMOND_PICKAXE));
        assertEquals(6, MinecraftShulkerAction.miningHotbarSlot(inventory, i -> i != 6 && i != 9,
                stack -> stack.is(Items.DIAMOND_PICKAXE)));
    }

    @Test
    void fullyLockedHotbarAllowsOnlyAPickaxeAndStillReservesLockedSpace() {
        var hotbar = new java.util.ArrayList<>(Collections.nCopies(9, ItemStack.EMPTY));
        hotbar.set(0, new ItemStack(Items.GOLDEN_CARROT));
        assertEquals(-1, MinecraftShulkerAction.miningHotbarSlot(hotbar, i -> true,
                stack -> stack.is(Items.NETHERITE_PICKAXE)));
        hotbar.set(1, new ItemStack(Items.NETHERITE_PICKAXE));
        assertEquals(1, MinecraftShulkerAction.miningHotbarSlot(hotbar, i -> true,
                stack -> stack.is(Items.NETHERITE_PICKAXE)));
        assertFalse(MinecraftShulkerAction.hasCapacity(hotbar, new ItemStack(Items.SHULKER_BOX),
                true, i -> true));
    }

    @Test
    void unprotectedMiningPrefersTheLockedPickaxeEvenWhenAnotherVariantComesFirst() {
        var pickaxes = new LinkedHashMap<Integer, String>();
        pickaxes.put(9, "minecraft:diamond_pickaxe#stest-1");
        pickaxes.put(36, "minecraft:diamond_pickaxe#stest-2");

        assertEquals(36, MinecraftShulkerAction.selectMiningToolSlot(
                pickaxes, Set.of("minecraft:diamond_pickaxe#stest-2")));
    }

    @Test
    void miningFallsBackToInventoryOrderWhenNoLockedPickaxeIsPresent() {
        var pickaxes = new LinkedHashMap<Integer, String>();
        pickaxes.put(9, "minecraft:diamond_pickaxe");
        pickaxes.put(36, "minecraft:iron_pickaxe");

        assertEquals(9, MinecraftShulkerAction.selectMiningToolSlot(pickaxes, Set.of()));
    }

    @Test
    void miningLeavesTheCurrentHandAloneWhenNoPickaxeIsPresent() {
        assertEquals(-1, MinecraftShulkerAction.selectMiningToolSlot(
                new LinkedHashMap<>(), Set.of("minecraft:diamond_pickaxe")));
    }
}
