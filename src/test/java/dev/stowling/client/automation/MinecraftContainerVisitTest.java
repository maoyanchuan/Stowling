package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class MinecraftContainerVisitTest {
    private static final BlockPosition POINT = new BlockPosition(3, 64, 2);

    @BeforeAll
    static void initialize() {
        MinecraftTestBootstrap.initialize();
    }

    static Stream<ItemStack> mainHands() {
        return Stream.of(new ItemStack(Items.STONE), new ItemStack(Items.WATER_BUCKET),
                new ItemStack(Items.IRON_AXE), new ItemStack(Items.IRON_PICKAXE), ItemStack.EMPTY);
    }

    @ParameterizedTest
    @MethodSource("mainHands")
    void firstTickUsesCurrentMainHand(ItemStack held) {
        var inventory = new Inventory(null, new EntityEquipment());
        inventory.setSelectedSlot(4);
        inventory.setItem(4, held);
        var pickaxe = new ItemStack(Items.DIAMOND_PICKAXE);
        inventory.setItem(20, pickaxe);
        var visit = visit("minecraft:chest");
        var uses = new ArrayList<InteractionHand>();
        var result = visit.openAt(POINT, Blocks.CHEST.defaultBlockState(), null, false, hand -> {
            uses.add(hand);
            assertEquals(4, inventory.getSelectedSlot());
            assertSame(held, inventory.getItem(inventory.getSelectedSlot()));
        });
        assertEquals(TaskModuleState.WAITING, result.state());
        assertTrue(visit.requestedOpen());
        assertEquals(List.of(InteractionHand.MAIN_HAND), uses);
        assertSame(pickaxe, inventory.getItem(20));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacedBlockFailsEvenWhenSneaking(boolean sneaking) {
        var visit = visit("minecraft:chest");
        var log = new dev.stowling.v2.runtime.TaskDiagnosticLog();
        var result = dev.stowling.v2.runtime.TaskTrace.within(log, java.util.UUID.randomUUID(), "TASK", "1", "OPEN",
                () -> visit.openAt(POINT, Blocks.BARREL.defaultBlockState(), null, sneaking,
                        hand -> fail("unexpected interaction")));
        var reason = log.read(0, 10).events().getLast();
        assertEquals("CAUSE", reason.kind());
        assertTrue(reason.details().contains("minecraft:barrel"));
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().contains("minecraft:chest"));
        assertTrue(result.message().contains("minecraft:barrel"));
        assertFalse(visit.requestedOpen());
    }

    @Test
    void sneakReleaseOpensOnlyThePreviouslyObservedContainer() {
        var chest = Blocks.CHEST.defaultBlockState();
        var barrel = Blocks.BARREL.defaultBlockState();
        var pos = new BlockPos(POINT.x(), POINT.y(), POINT.z());
        var entity = new ChestBlockEntity(pos, chest);
        var visit = visit("container");
        for (int tick = 0; tick < 3; tick++) {
            assertEquals(TaskModuleState.WAITING, visit.openAt(POINT, chest, entity, true,
                    hand -> fail("interaction while sneaking")).state());
            assertFalse(visit.requestedOpen());
        }
        var uses = new ArrayList<InteractionHand>();
        visit.openAt(POINT, chest, entity, false, uses::add);
        assertEquals(List.of(InteractionHand.MAIN_HAND), uses);
        var reopen = visit.reopen();
        assertEquals(TaskModuleState.FAILED, reopen.openAt(POINT, barrel, new BarrelBlockEntity(pos, barrel),
                false, hand -> fail("reopened a replacement")).state());
    }

    @Test
    void emptyBoxExchangeUsesTheOpenedSupplyMenuWithAFullInventory() {
        var inventory = new Inventory(null, new EntityEquipment());
        for (int slot = 0; slot < 36; slot++) inventory.setItem(slot, new ItemStack(Items.STONE, 64));
        var menu = ChestMenu.threeRows(1, inventory);
        menu.setCarried(new ItemStack(Items.STONE));
        MinecraftContainerInteractions.contentsInitialized(menu,
                menu.slots.stream().map(slot -> slot.getItem()).toList(), menu.getCarried());

        var visit = visit("minecraft:chest");
        var exchange = new MinecraftEmptyBoxExchange(null, null, visit, receipt -> fail("premature settlement"));
        visit.openAt(POINT, Blocks.CHEST.defaultBlockState(), null, false, hand -> {
            assertEquals(InteractionHand.MAIN_HAND, hand);
            visit.adoptDisplayedMenu(new MinecraftVisitMenu(() -> menu), "minecraft:chest");
        });
        var result = exchange.start();
        assertEquals(TaskModuleState.WAITING, result.state());
        assertTrue(result.message().contains("鼠标"));
        assertTrue(exchange.box().isEmpty());
        assertEquals(64, inventory.getItem(inventory.getSelectedSlot()).getCount());
    }

    @Test
    void narrowSnapshotReadsServerSlotsAndClosesItsVisitWithoutAWarehouseSession() {
        var target = new ContainerTarget(POINT, "minecraft:shulker_box");
        for (int count : List.of(0, 3)) {
            var menu = ChestMenu.threeRows(1, new Inventory(null, new EntityEquipment()));
            var received = new ArrayList<>(menu.slots.stream().map(slot -> slot.getItem()).toList());
            if (count > 0) received.set(0, new ItemStack(Items.STONE, count));
            MinecraftContainerInteractions.contentsInitialized(menu, received, ItemStack.EMPTY);
            var visit = visit(target.type());
            visit.openAt(POINT, Blocks.SHULKER_BOX.defaultBlockState(), null, false,
                    hand -> visit.adoptDisplayedMenu(new MinecraftVisitMenu(() -> menu), target.type()));
            var closed = new ArrayList<>();
            var session = new MinecraftStorageSession(new MinecraftStorageSession.Access() {
                public Object menu() { return menu; }
                public boolean valid(ContainerTarget owner, Object current) {
                    return target.equals(owner) && current == menu;
                }
                public void close(Object current) { closed.add(current); }
            });
            var read = new MinecraftContainerSnapshot(visit, session, target, () -> true);
            var result = read.tick(false);
            assertEquals(MinecraftContainerSnapshot.Status.READ, result.status());
            assertEquals(27, result.contents().size());
            assertEquals(count, result.contents().getFirst().getCount());
            assertTrue(menu.getSlot(0).getItem().isEmpty());
            assertSame(result, read.tick(false));
            assertEquals(List.of(menu), closed);
        }
    }

    @Test
    void outOfReachFailsWithoutOpeningAndEitherHalfIsEnough() {
        var partner = new BlockPosition(4, 64, 2);
        var target = new ContainerTarget(POINT, "minecraft:chest", null, null, partner);
        var visit = new MinecraftContainerVisit(null, target);
        var failed = visit.openReachable(point -> false, point -> fail("out of reach"));
        assertEquals(TaskModuleState.FAILED, failed.state());
        assertEquals(POINT, failed.unreachableTarget());
        assertFalse(visit.requestedOpen());
        var result = visit.openReachable(partner::equals, point -> {
            assertEquals(partner, point);
            return dev.stowling.v2.runtime.modules.TaskModuleResult.succeeded("opened");
        });
        assertEquals(TaskModuleState.SUCCEEDED, result.state());
    }

    @Test
    void coordinateOnlyRequestRejectsANonContainer() {
        var visit = visit("container");
        assertEquals(TaskModuleState.FAILED, visit.openAt(POINT, Blocks.STONE.defaultBlockState(), null,
                false, hand -> fail("opened stone")).state());
        var pot = Blocks.DECORATED_POT.defaultBlockState();
        assertEquals(TaskModuleState.FAILED, visit.openAt(POINT, pot, new DecoratedPotBlockEntity(BlockPos.ZERO, pot),
                false, hand -> fail("used a held item on a pot")).state());
        assertFalse(visit.requestedOpen());
    }

    @Test
    void replacedBoxFailsOnSneakRelease() {
        var resource = new MinecraftShulkerAction.Resource(POINT, new ItemStack(Items.DYED_SHULKER_BOX.red()));
        var visit = visit(resource.containerTarget().type());
        assertEquals(TaskModuleState.WAITING, visit.openAt(POINT, Blocks.DYED_SHULKER_BOX.red().defaultBlockState(),
                null, true, hand -> fail("interaction while sneaking")).state());
        assertEquals(TaskModuleState.FAILED, visit.openAt(POINT, Blocks.SHULKER_BOX.defaultBlockState(),
                null, false, hand -> fail("opened different box")).state());
        assertFalse(visit.requestedOpen());
    }

    private static MinecraftContainerVisit visit(String type) {
        return new MinecraftContainerVisit(null, new ContainerTarget(POINT, type));
    }
}
