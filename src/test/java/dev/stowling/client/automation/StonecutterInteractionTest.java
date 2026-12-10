package dev.stowling.client.automation;

import static net.minecraft.world.inventory.StonecutterMenu.INPUT_SLOT;
import static net.minecraft.world.inventory.StonecutterMenu.RESULT_SLOT;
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
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientRecipeContainer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeAccess;
import net.minecraft.world.item.crafting.SelectableRecipe;
import net.minecraft.world.item.crafting.SelectableRecipe.SingleInputEntry;
import net.minecraft.world.item.crafting.SelectableRecipe.SingleInputSet;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.display.SlotDisplay.ItemStackSlotDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import sun.misc.Unsafe;

class StonecutterInteractionTest {
    private static final String STONE = "minecraft:stone";
    private static final String SLAB = "minecraft:stone_slab";
    private static final Residue INPUT_STONE = new Residue(0, STONE, 1);
    private static final ContextMap DISPLAY = new ContextMap.Builder().create(SlotDisplayContext.CONTEXT);
    private final Set<Integer> locks = new HashSet<>();
    private final List<Integer> selections = new ArrayList<>();
    private final List<Integer> pickups = new ArrayList<>();
    private long tick;
    private long lastClick = -4;
    private int mouseButton;
    private Inventory bag;
    private StonecutterMenu menu;
    private StonecutterInteraction work;

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
    }

    // Supply the vanilla menu with the recipe set a client receives, without launching a world.
    private static class RecipeLevel extends ClientLevel {
        RecipeAccess recipes;
        private RecipeLevel() { super(null, null, Level.OVERWORLD, null, 0, 0, null, false, 0L, 0); }
        @Override public RecipeAccess recipeAccess() { return recipes; }
    }

    @BeforeEach
    void setup() throws ReflectiveOperationException {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var allocator = (Unsafe) field.get(null);
        var level = (RecipeLevel) allocator.allocateInstance(RecipeLevel.class);
        level.recipes = new ClientRecipeContainer(Map.of(), new SingleInputSet<>(List.of(
                entry(Items.GRANITE, Items.GRANITE_SLAB, 2),
                entry(Items.STONE, Items.STONE_SLAB, 1),
                entry(Items.STONE, Items.STONE_SLAB, 2))));
        var player = (LocalPlayer) allocator.allocateInstance(LocalPlayer.class);
        var world = Entity.class.getDeclaredField("level");
        world.setAccessible(true);
        world.set(player, level);
        bag = new Inventory(player, new EntityEquipment());
        menu = new StonecutterMenu(3, bag) {{
            for (int i = 36; i <= 40; i++) addSlot(new Slot(bag, i, 0, 0));
        }};
    }

    private static SingleInputEntry<StonecutterRecipe> entry(Item input, Item output, int amount) {
        var display = new ItemStackSlotDisplay(new ItemStackTemplate(output, amount));
        return new SingleInputEntry<>(Ingredient.of(input), new SelectableRecipe<>(display, Optional.empty()));
    }

    private void start(int perCraft, int crafts) {
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.STONECUTTER, Map.of(0, STONE), SLAB, perCraft, crafts);
        publish();
        work = new StonecutterInteraction(request, menu, bag, () -> locks, DISPLAY, () -> tick, (slot, button) -> {
            recordTime();
            pickups.add(slot);
            mouseButton = button;
        }, index -> {
            recordTime();
            selections.add(index);
        });
    }

    private void recordTime() {
        assertTrue(tick >= lastClick + 4);
        lastClick = tick;
    }

    private void publish() {
        WorkstationSyncObserver.contents(menu, menu.slots.stream().map(Slot::getItem).toList(), menu.getCarried());
    }

    private WorkstationInteractionResult poll() {
        var r = work.poll();
        assertEquals(r.requestedCrafts(), r.confirmedCrafts() + r.remainingCrafts() + r.unconfirmedCrafts());
        return r;
    }

    private WorkstationInteractionResult next() {
        tick += 4;
        return poll();
    }

    private void answerPickup() {
        var target = menu.getSlot(pickups.getLast());
        if (menu.getCarried().isEmpty()) {
            assertEquals(0, mouseButton);
            menu.setCarried(target.remove(target.getItem().getCount()));
            if (target.index == RESULT_SLOT) {
                assertEquals(1, menu.getSlot(INPUT_SLOT).getItem().getCount());
                menu.getSlot(INPUT_SLOT).set(ItemStack.EMPTY);
            }
        } else {
            var carried = menu.getCarried();
            menu.setCarried(target.safeInsert(carried, mouseButton == 1 ? 1 : carried.getCount()));
        }
        publish();
    }

    private void answerButton(ItemStack actual) {
        menu.getSlot(RESULT_SLOT).set(actual);
        WorkstationSyncObserver.slot(menu, RESULT_SLOT, actual);
    }

    private void placeOne() {
        int sent = pickups.size();
        assertEquals(State.PENDING, next().state());
        answerPickup();
        next();
        assertEquals(INPUT_SLOT, pickups.getLast());
        answerPickup();
        assertEquals(sent + 2, pickups.size());
    }

    private void selectWithOneStone(int crafts) {
        bag.setItem(0, new ItemStack(Items.STONE));
        start(2, crafts);
        placeOne();
        next();
        assertEquals(List.of(1), selections);
    }

    private void takeWithOneStone(int crafts) {
        selectWithOneStone(crafts);
        answerButton(new ItemStack(Items.STONE_SLAB, 2));
        assertEquals(1, next().unconfirmedCrafts());
        assertEquals(RESULT_SLOT, pickups.getLast());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void usesVisibleButtonForExactYieldAndDepositsOnlyInUnlockedCargo(int yield) {
        locks.addAll(Set.of(9, 10));
        bag.setItem(9, new ItemStack(Items.STONE, 5));
        bag.setItem(10, new ItemStack(Items.STONE_SLAB, 63));
        bag.setItem(0, new ItemStack(Items.STONE, 2));
        bag.setItem(1, new ItemStack(Items.STONE_SLAB, 60));
        bag.setItem(35, new ItemStack(Items.STONE_SLAB, 63));
        start(yield, 2);
        for (int i = 0; i < 32; i++) {
            int clicks = pickups.size();
            int buttons = selections.size();
            var r = next();
            if (r.state() != State.PENDING) {
                assertEquals(State.SUCCEEDED, r.state(), r.reason());
                assertEquals(2, r.confirmedCrafts());
                assertEquals(Map.of(STONE, 2), r.consumed());
                assertEquals(Map.of(SLAB, yield * 2), r.products());
                assertTrue(r.residues().isEmpty());
                assertTrue(r.byproducts().isEmpty());
                assertEquals(List.of(yield - 1, yield - 1), selections);
                assertEquals(64, bag.getItem(35).getCount());
                assertEquals(yield * 2 - 1, bag.getItem(11).getCount());
                assertEquals(60, bag.getItem(1).getCount());
                assertEquals(63, bag.getItem(10).getCount());
                assertEquals(5, bag.getItem(9).getCount());
                return;
            }
            if (pickups.size() > clicks) answerPickup();
            else if (selections.size() > buttons) {
                // Granite precedes both stone candidates globally and is absent from the live menu.
                var chosen = menu.getVisibleRecipes().entries().get(selections.getLast());
                answerButton(chosen.recipe().optionDisplay().resolveForFirstStack(DISPLAY));
            }
        }
        fail("切石批次没有完成");
    }

    @Test
    void missingVisibleYieldStopsWithInputAndNoSelection() {
        bag.setItem(0, new ItemStack(Items.STONE));
        start(3, 1);
        placeOne();
        var r = next();
        assertEquals(State.FAILED, r.state());
        assertTrue(r.reason().contains("选项"));
        assertEquals(List.of(INPUT_STONE), r.residues());
        assertTrue(selections.isEmpty());
        assertFalse(pickups.contains(RESULT_SLOT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void wrongServerItemOrYieldStopsBeforePickup(boolean wrongItem) {
        selectWithOneStone(2);
        answerButton(wrongItem ? new ItemStack(Items.GRANITE_SLAB, 2) : new ItemStack(Items.STONE_SLAB));
        var r = next();
        assertEquals(State.FAILED, r.state());
        assertTrue(r.reason().contains("结果格"));
        assertEquals(List.of(INPUT_STONE), r.residues());
        assertEquals(2, r.remainingCrafts());
        assertTrue(r.consumed().isEmpty());
        assertFalse(pickups.contains(RESULT_SLOT));
    }

    @Test
    void lockedEquipmentAndOffhandCannotSupplyStone() {
        locks.add(0);
        for (int i : List.of(0, 36, 40)) bag.setItem(i, new ItemStack(Items.STONE));
        start(2, 1);
        assertEquals(State.FAILED, next().state());
        assertTrue(pickups.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void occupiedCursorOrInputStopsBeforeFirstClick(boolean cursor) {
        var stone = new ItemStack(Items.STONE);
        if (cursor) menu.setCarried(stone);
        else menu.getSlot(INPUT_SLOT).set(stone);
        start(2, 2);
        var r = next();
        assertEquals(State.FAILED, r.state());
        assertEquals(List.of(new Residue(cursor ? Residue.CURSOR : 0, STONE, 1)), r.residues());
        assertTrue(pickups.isEmpty());
    }

    @Test
    void otherSlotPacketsAndLocalPreviewCannotAnswerButton() {
        selectWithOneStone(1);
        var preview = new ItemStack(Items.STONE_SLAB, 2);
        menu.getSlot(RESULT_SLOT).set(preview);
        WorkstationSyncObserver.slot(menu, INPUT_SLOT, menu.getSlot(INPUT_SLOT).getItem());
        assertEquals(State.PENDING, next().state());
        assertEquals(2, pickups.size());
        assertEquals(1, selections.size());
        publish();
        next();
        assertEquals(RESULT_SLOT, pickups.getLast());
    }

    @Test
    void acknowledgedButtonStillWaitsFourTicksBeforeTaking() {
        selectWithOneStone(1);
        answerButton(new ItemStack(Items.STONE_SLAB, 2));
        for (int i = 0; i < 4; i++, tick++) {
            assertEquals(State.PENDING, poll().state());
            assertEquals(2, pickups.size());
        }
        assertEquals(1, poll().unconfirmedCrafts());
        assertEquals(RESULT_SLOT, pickups.getLast());
    }

    @Test
    void insufficientUnlockedCargoLeavesWholeYieldInPreview() {
        for (int i = 9; i < 35; i++) bag.setItem(i, new ItemStack(Items.DIRT, 64));
        bag.setItem(35, new ItemStack(Items.STONE_SLAB, 63));
        selectWithOneStone(1);
        answerButton(new ItemStack(Items.STONE_SLAB, 2));
        var r = next();
        assertEquals(State.FAILED, r.state());
        assertEquals(1, r.remainingCrafts());
        assertTrue(r.products().isEmpty());
        assertEquals(List.of(INPUT_STONE), r.residues());
        assertFalse(pickups.contains(RESULT_SLOT));
    }

    @Test
    void resultSlotReplyArrivingAtDeadlineBeforePollCannotAuthorizePickup() {
        selectWithOneStone(1);
        tick += WorkbenchInteraction.TIMEOUT_TICKS;
        answerButton(new ItemStack(Items.STONE_SLAB, 2));
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(1, r.remainingCrafts());
        assertEquals(List.of(INPUT_STONE), r.residues());
        assertFalse(pickups.contains(RESULT_SLOT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void latePickupReplyAfterTimeoutOrCancelCannotRestart(boolean cancel) {
        takeWithOneStone(3);
        int sent = pickups.size();
        assertEquals(State.PENDING, next().state());
        assertEquals(sent, pickups.size());
        tick += WorkbenchInteraction.TIMEOUT_TICKS;
        var r = cancel ? work.cancel() : poll();
        assertEquals(cancel ? State.CANCELLED : State.FAILED, r.state());
        assertEquals(1, r.unconfirmedCrafts());
        assertEquals(2, r.remainingCrafts());
        assertEquals(0, r.confirmedCrafts());
        assertEquals(List.of(INPUT_STONE), r.residues());
        answerPickup();
        assertSame(r, next());
        assertEquals(sent, pickups.size());
    }

    @Test
    void receiptAfterCloseSeparatesConfirmedCutPartialDepositAndCursor() {
        bag.setItem(35, new ItemStack(Items.STONE_SLAB, 63));
        takeWithOneStone(3);
        answerPickup();
        next();
        answerPickup();
        var r = work.stop(State.FAILED, "切石机已关闭或被替换");
        assertEquals(1, r.confirmedCrafts());
        assertEquals(0, r.unconfirmedCrafts());
        assertEquals(2, r.remainingCrafts());
        assertEquals(Map.of(STONE, 1), r.consumed());
        assertEquals(Map.of(SLAB, 1), r.products());
        assertEquals(List.of(new Residue(Residue.CURSOR, SLAB, 1)), r.residues());
        assertSame(r, next());
    }

    @Test
    void matchingResultOnCursorWithoutInputConsumptionIsUnconfirmed() {
        takeWithOneStone(2);
        menu.setCarried(menu.getSlot(RESULT_SLOT).remove(2));
        publish();
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(1, r.unconfirmedCrafts());
        assertEquals(1, r.remainingCrafts());
        assertTrue(r.products().isEmpty());
        assertTrue(r.consumed().isEmpty());
    }
}
