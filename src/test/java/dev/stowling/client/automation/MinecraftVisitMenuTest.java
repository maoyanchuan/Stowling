package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerSyncTracker;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.domain.BlockPosition;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MinecraftVisitMenuTest {
    private static final String STONE = "minecraft:stone";
    private static final ContainerTarget CHEST =
            new ContainerTarget(new BlockPosition(1, 64, 3), "minecraft:chest");

    @BeforeAll
    static void initialize() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void retainedChestStartsSecondBatchAtFirstServerTotalAndBooksOnlyFortyOfSixtyFour() {
        var chest = new Menu();
        var visit = new MinecraftVisitMenu(() -> chest);
        assertFalse(visit.ready());
        chest.receive(12);
        assertTrue(visit.ready());
        var deposit = MinecraftContainerTransferPort.ActiveDeposit.ordinary(
                CHEST, Map.of(STONE, 64), false, false);
        var first = deposit.beginBatch();
        first.record(STONE, 32, key -> before(chest, key));
        var reply = new ContainerSyncTracker.Batch(chest, MinecraftContainerInteractions.generation(chest));
        reply.expect(1);
        chest.getSlot(0).set(stone(44));
        assertEquals(12, before(chest, STONE).container(), "a predicted click is not a receipt");
        assertFalse(reply.answered(chest, MinecraftContainerInteractions.generation(chest)));
        chest.receive(44);
        assertTrue(reply.answered(chest, MinecraftContainerInteractions.generation(chest)));
        first.observeDestination(key -> before(chest, key).container());
        deposit.applyConfirmed();

        assertSame(chest, visit.current());
        var second = deposit.beginBatch();
        second.record(STONE, 32, key -> before(visit.current(), key));
        chest.receive(52);
        second.observeDestination(key -> before(chest, key).container());
        deposit.applyConfirmed();
        visit.end();
        deposit.applyConfirmed(); // Closing a settled visit must not book the last wave again.
        var result = deposit.result(ContainerTransferState.FAILED, "interrupted");
        assertEquals(Map.of(STONE, 40), result.transferred());
        assertEquals(Map.of(STONE, 24), result.remaining());
    }

    @Test
    void disappearingOrReplacedWindowCannotBeReboundEvenWhenItsNumberIsReused() {
        for (boolean closed : List.of(false, true)) {
            var old = new Menu();
            var displayed = new AtomicReference<AbstractContainerMenu>(old);
            var visit = new MinecraftVisitMenu(displayed::get);
            old.receive(5);
            assertTrue(visit.ready());
            var reply = new ContainerSyncTracker.Batch(old, MinecraftContainerInteractions.generation(old));
            reply.expect(1);
            var replacement = new Menu();
            replacement.receive(63);
            replacement.receive(64);
            displayed.set(closed ? null : replacement);
            assertNull(visit.current());
            displayed.set(replacement);
            assertFalse(visit.ready());
            assertFalse(reply.answered(replacement, MinecraftContainerInteractions.generation(replacement)));
            var reopened = new MinecraftVisitMenu(displayed::get);
            assertTrue(reopened.ready());
            assertEquals(64, before(reopened.current(), STONE).container());
        }
    }

    @Test
    void readIdsCollapseSlotsButExactCountsCapacityAndCursorStayDistinct() {
        var menu = new Menu();
        var named = stone(3);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("reserved"));
        menu.getSlot(0).set(stone(15));
        menu.getSlot(1).set(stone(7));
        menu.getSlot(2).set(named);
        menu.getSlot(4).set(stone(10));
        menu.setCarried(stone(1));
        menu.snapshot();
        var slots = MinecraftContainerInteractions.slots(menu, false);
        assertEquals(List.of(0, 1, 2, 3), slots);
        assertEquals(List.of(4), MinecraftContainerInteractions.slots(menu, true));
        assertEquals(Set.of(STONE), MinecraftContainerInteractions.itemIds(menu));
        assertEquals(Map.of(STONE, 22, MinecraftItemIdentity.key(named), 3),
                MinecraftContainerInteractions.serverCounts(menu, slots));
        assertFalse(MinecraftContainerInteractions.serverCursorEmpty(menu));
        assertEquals(0, MinecraftContainerInteractions.capacity(menu.getSlot(2), stone(1)));
        assertEquals(49, MinecraftContainerInteractions.capacity(menu.getSlot(0), stone(1)));
        assertEquals(64, MinecraftContainerInteractions.capacity(menu.getSlot(3), stone(1)));
        var contents = MinecraftContainerInteractions.contents(menu);
        MinecraftContainerInteractions.slotUpdated(menu, 0, stone(4));
        assertEquals(11, before(menu, STONE).container());
        assertEquals(15, contents.getFirst().getCount());
    }

    private static DepositBatchConfirmation.Counts before(AbstractContainerMenu menu, String key) {
        int count = MinecraftContainerInteractions.serverCount(menu,
                MinecraftContainerInteractions.slots(menu, false), key);
        return new DepositBatchConfirmation.Counts(0, count, 0);
    }

    private static ItemStack stone(int count) {
        return new ItemStack(Items.STONE, count);
    }

    private static final class Menu extends AbstractContainerMenu {
        Menu() {
            super(null, 1);
            var chest = new SimpleContainer(4);
            for (int i = 0; i < 4; i++) addSlot(new Slot(chest, i, 0, 0));
            addSlot(new Slot(new Inventory(null, new EntityEquipment()), 0, 0, 0));
        }

        void receive(int stoneCount) {
            getSlot(0).set(stone(stoneCount));
            snapshot();
        }

        void snapshot() {
            MinecraftContainerInteractions.contentsInitialized(this,
                    slots.stream().map(Slot::getItem).toList(), getCarried());
        }

        @Override
        public ItemStack quickMoveStack(Player player, int slot) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean stillValid(Player player) {
            return true;
        }
    }
}
