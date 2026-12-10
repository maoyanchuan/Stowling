package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationInteractionResult;
import dev.stowling.automation.WorkstationInteractionResult.Residue;
import dev.stowling.automation.WorkstationInteractionResult.State;
import dev.stowling.automation.WorkstationType;
import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class WorkbenchInteractionTest {
    private static final String SUGAR = "minecraft:sugar";
    private static final String BOTTLE = "minecraft:glass_bottle";
    private static final int INPUT = 4;

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
    }

    private final Inventory bag = new Inventory(null, new EntityEquipment());
    private final CraftingMenu menu = new CraftingMenu(1, bag) {{
        for (int i = 36; i <= 40; i++) addSlot(new Slot(bag, i, 0, 0));
    }};
    private final Set<Integer> locks = new HashSet<>();
    private final List<Integer> clicks = new ArrayList<>();
    private final List<Long> clickTicks = new ArrayList<>();
    private final ItemStack honey = new ItemStack(Items.HONEY_BOTTLE, 2);
    private int slot;
    private int button;
    private long tick;
    private WorkbenchInteraction work;

    private String key() {
        return MinecraftItemIdentity.key(honey);
    }

    private void start(int count) {
        publish();
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(INPUT, key()), SUGAR, count);
        work = new WorkbenchInteraction(request, menu, bag, () -> locks, () -> tick, (s, b) -> {
            slot = s;
            button = b;
            clicks.add(s);
            clickTicks.add(tick);
        });
    }

    private Slot input() {
        return menu.getInputGridSlots().get(INPUT);
    }

    private void publish() {
        WorkstationSyncObserver.contents(menu, menu.slots.stream().map(Slot::getItem).toList(), menu.getCarried());
    }

    // Server-side effects for the vanilla honey bottle -> 3 sugar + glass bottle recipe.
    // The click transport above records intent only. Tests choose when/if to deliver it.
    private void answer() {
        Slot target = menu.getSlot(slot);
        var carried = menu.getCarried();
        if (target == menu.getResultSlot()) {
            assertTrue(carried.isEmpty());
            assertEquals(0, button);
            assertEquals(1, input().getItem().getCount());
            menu.setCarried(target.remove(3));
            input().set(new ItemStack(Items.GLASS_BOTTLE));
        } else if (carried.isEmpty()) {
            assertEquals(0, button);
            menu.setCarried(target.remove(target.getItem().getCount()));
        } else {
            menu.setCarried(target.safeInsert(carried, button == 1 ? 1 : carried.getCount()));
        }
        menu.getResultSlot().set(input().getItem().is(Items.HONEY_BOTTLE)
                ? new ItemStack(Items.SUGAR, 3) : ItemStack.EMPTY);
        publish();
    }

    private WorkstationInteractionResult poll() {
        var result = work.poll();
        assertConserved(result);
        return result;
    }

    private static void assertConserved(WorkstationInteractionResult r) {
        assertEquals(r.requestedCrafts(), r.confirmedCrafts() + r.remainingCrafts() + r.unconfirmedCrafts());
    }

    private void nextClick() {
        int previous = clicks.size();
        tick += 4;
        assertEquals(State.PENDING, poll().state());
        assertEquals(previous + 1, clicks.size());
    }

    private void untilResultClick() {
        do {
            nextClick();
            if (slot != menu.getResultSlot().index) answer();
        } while (slot != menu.getResultSlot().index);
    }

    @Test
    void twoCraftsReturnBottlesAndFillUnlockedPartialsBeforeEmptyCargo() {
        honey.set(DataComponents.CUSTOM_NAME, Component.literal("用于合成"));
        locks.addAll(Set.of(9, 10, 11, 12));
        bag.setItem(0, honey.copy());
        bag.setItem(1, new ItemStack(Items.SUGAR, 60));
        bag.setItem(9, honey.copy());
        bag.setItem(10, new ItemStack(Items.SUGAR, 63));
        bag.setItem(11, new ItemStack(Items.GLASS_BOTTLE, 63));
        bag.setItem(33, new ItemStack(Items.SUGAR, 63));
        bag.setItem(35, new ItemStack(Items.GLASS_BOTTLE, 63));
        start(2);
        WorkstationInteractionResult r;
        do {
            int previous = clicks.size();
            tick += 4;
            r = poll();
            if (clicks.size() > previous) answer();
            assertTrue(clicks.size() < 40);
        } while (r.state() == State.PENDING && tick < 200);
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(2, r.confirmedCrafts());
        assertEquals(Map.of(key(), 2), r.consumed());
        assertEquals(Map.of(SUGAR, 6), r.products());
        assertEquals(Map.of(BOTTLE, 2), r.byproducts());
        assertTrue(r.residues().isEmpty());
        assertEquals(64, bag.getItem(33).getCount());
        assertEquals(64, bag.getItem(35).getCount());
        assertEquals(5, bag.getItem(13).getCount());
        assertTrue(bag.getItem(13).is(Items.SUGAR));
        assertTrue(bag.getItem(14).is(Items.GLASS_BOTTLE));
        assertEquals(60, bag.getItem(1).getCount());
        assertTrue(clicks.stream().map(menu::getSlot).filter(s -> s.container == bag)
                .noneMatch(s -> locks.contains(s.getContainerSlot())));
    }

    @Test
    void lockedSourcesEquipmentOffhandAndOtherVariantsCannotSupplyIngredients() {
        honey.set(DataComponents.CUSTOM_NAME, Component.literal("指定原料"));
        locks.add(9);
        bag.setItem(9, honey.copy());
        bag.setItem(36, honey.copy());
        bag.setItem(40, honey.copy());
        bag.setItem(10, new ItemStack(Items.HONEY_BOTTLE));
        start(1);
        assertEquals(State.FAILED, poll().state());
        assertTrue(clicks.isEmpty());
    }

    @Test
    void occupiedGridOrCursorStopsBeforeAnyClick() {
        input().set(honey.copy());
        start(1);
        assertEquals(List.of(new Residue(INPUT, key(), 2)), poll().residues());
        assertEquals(State.FAILED, poll().state());
        input().set(ItemStack.EMPTY);
        menu.setCarried(honey.copy());
        start(1);
        assertEquals(List.of(new Residue(Residue.CURSOR, key(), 2)), poll().residues());
        assertEquals(State.FAILED, poll().state());
        assertTrue(clicks.isEmpty());
    }

    @Test
    void repeatedPollsAndDifferentMenuWithSameIdCannotAcknowledgeOrRepeatClick() {
        bag.setItem(0, honey.copy());
        start(1);
        nextClick();
        var other = new CraftingMenu(menu.containerId, bag);
        WorkstationSyncObserver.contents(other, other.slots.stream().map(Slot::getItem).toList(), honey);
        WorkstationSyncObserver.slot(menu, slot, ItemStack.EMPTY);
        for (int i = 0; i < 8; i++) assertEquals(State.PENDING, poll().state());
        assertEquals(1, clicks.size());
        answer();
        poll();
        tick += 3;
        poll();
        assertEquals(1, clicks.size());
        tick++;
        poll();
        assertEquals(List.of(4L, 8L), clickTicks);
    }

    @Test
    void unansweredSecondResultTimesOutAndLateReplyCannotResumeBatch() {
        bag.setItem(0, honey.copy());
        start(3);
        untilResultClick();
        answer();
        untilResultClick();
        int sent = clicks.size();
        tick += WorkbenchInteraction.TIMEOUT_TICKS;
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(1, r.confirmedCrafts());
        assertEquals(1, r.unconfirmedCrafts());
        assertEquals(1, r.remainingCrafts());
        assertEquals(Map.of(SUGAR, 3), r.products());
        assertEquals(Map.of(BOTTLE, 1), r.byproducts());
        assertEquals(List.of(new Residue(INPUT, key(), 1)), r.residues());
        answer();
        assertSame(r, poll());
        assertEquals(sent, clicks.size());
    }

    @Test
    void cancelDuringResultPickupKeepsInFlightCountAndNeverSendsAnotherClick() {
        bag.setItem(0, honey.copy());
        start(2);
        untilResultClick();
        int sent = clicks.size();
        var r = work.cancel();
        assertConserved(r);
        assertEquals(State.CANCELLED, r.state());
        assertEquals(1, r.unconfirmedCrafts());
        assertEquals(1, r.remainingCrafts());
        assertEquals(List.of(new Residue(INPUT, key(), 1)), r.residues());
        answer();
        tick += 4;
        assertSame(r, poll());
        assertEquals(sent, clicks.size());
    }

    @Test
    void cancelAfterConfirmedPickupReportsExactCursorAndGridWithoutClaimingDeposits() {
        bag.setItem(0, honey.copy());
        start(2);
        untilResultClick();
        answer();
        var r = work.cancel();
        assertConserved(r);
        assertEquals(1, r.confirmedCrafts());
        assertEquals(0, r.unconfirmedCrafts());
        assertEquals(Map.of(key(), 1), r.consumed());
        assertTrue(r.products().isEmpty());
        assertTrue(r.byproducts().isEmpty());
        assertEquals(List.of(new Residue(INPUT, BOTTLE, 1), new Residue(Residue.CURSOR, SUGAR, 3)), r.residues());
        assertSame(r, poll());
    }

    @Test
    void aNewLockOnTheSourceLeavesCarriedIngredientsInPlace() {
        bag.setItem(0, honey.copy());
        start(1);
        nextClick();
        answer();
        nextClick();
        answer();
        locks.add(0);
        tick += 4;
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(1, r.remainingCrafts());
        assertEquals(List.of(new Residue(INPUT, key(), 1), new Residue(Residue.CURSOR, key(), 1)), r.residues());
        assertEquals(2, clicks.size());
    }

    @Test
    void noRoomInCargoLeavesThePreviewUntouchedEvenWithAnEmptyHotbar() {
        bag.setItem(0, honey.copyWithCount(1));
        for (int i = 9; i < 36; i++) bag.setItem(i, new ItemStack(Items.DIRT, 64));
        start(1);
        nextClick();
        answer();
        nextClick();
        answer();
        tick += 4;
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(1, r.remainingCrafts());
        assertEquals(List.of(new Residue(INPUT, key(), 1)), r.residues());
        assertEquals(2, clicks.size());
    }

    @Test
    void matchingCursorWithUnconsumedGridCannotConfirmACraft() {
        bag.setItem(0, honey.copyWithCount(1));
        start(1);
        untilResultClick();
        menu.setCarried(new ItemStack(Items.SUGAR, 3));
        publish();
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(0, r.confirmedCrafts());
        assertEquals(1, r.unconfirmedCrafts());
        assertTrue(r.consumed().isEmpty());
        assertEquals(List.of(new Residue(INPUT, key(), 1), new Residue(Residue.CURSOR, SUGAR, 3)), r.residues());
    }
}
