package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationInteractionResult;
import dev.stowling.automation.WorkstationInteractionResult.Residue;
import dev.stowling.automation.WorkstationInteractionResult.State;
import dev.stowling.automation.WorkstationType;
import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.BlockItemStateProperties;
import net.minecraft.world.item.component.CustomData;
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
    private static class TestMenu extends CraftingMenu {
        TestMenu(Inventory bag) {
            super(1, bag);
            for (int i = 36; i <= 40; i++) addSlot(new Slot(bag, i, 0, 0));
        }

        void shiftResult(ItemStack stack) {
            assertTrue(moveItemStackTo(stack, 10, 46, true));
            assertTrue(stack.isEmpty());
        }
    }

    private final TestMenu menu = new TestMenu(bag);
    private final Set<Integer> locks = new HashSet<>();
    private final List<Integer> clicks = new ArrayList<>();
    private final List<Integer> buttons = new ArrayList<>();
    private final List<ContainerInput> actions = new ArrayList<>();
    private final List<Long> clickTicks = new ArrayList<>();
    private final ItemStack honey = new ItemStack(Items.HONEY_BOTTLE, 2);
    private int slot;
    private long tick;
    private WorkbenchInteraction work;
    private int answeredClicks;
    private Map<Integer, String> recipe;
    private ItemStack output;

    private String key() {
        return MinecraftItemIdentity.key(honey);
    }

    private void start(int count) {
        start(count, Map.of(INPUT, key()), new ItemStack(Items.SUGAR, 3));
    }

    private void start(int count, Map<Integer, String> inputs, ItemStack product) {
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, inputs, MinecraftItemIdentity.key(product), count);
        start(request, product);
    }

    private void start(WorkstationInteractionRequest request, ItemStack product) {
        recipe = request.inputs();
        output = product;
        publish();
        work = new WorkbenchInteraction(request, menu, bag, () -> locks, () -> tick, (s, b, action) -> {
            slot = s;
            clicks.add(s);
            buttons.add(b);
            actions.add(action);
            clickTicks.add(tick);
        });
    }

    private Slot input() {
        return menu.getInputGridSlots().get(INPUT);
    }

    private void publish() {
        WorkstationSyncObserver.contents(menu, menu.slots.stream().map(Slot::getItem).toList(), menu.getCarried());
    }

    // Apply one recorded click and deliver its snapshot. Several clicks may already be in flight.
    private void answer() {
        Slot target = menu.getSlot(clicks.get(answeredClicks));
        var action = actions.get(answeredClicks);
        int button = buttons.get(answeredClicks++);
        var carried = menu.getCarried();
        if (target == menu.getResultSlot()) {
            assertEquals(0, button);
            do {
                var result = target.remove(output.getCount());
                assertTrue(ItemStack.matches(output, result));
                if (action == ContainerInput.QUICK_MOVE) {
                    assertTrue(carried.isEmpty());
                    menu.shiftResult(result);
                } else {
                    assertTrue(carried.isEmpty() || ItemStack.isSameItemSameComponents(carried, result));
                    assertTrue(carried.getCount() + result.getCount() <= result.getMaxStackSize());
                    menu.setCarried(result.copyWithCount(carried.getCount() + result.getCount()));
                }
                for (int i : recipe.keySet()) {
                    Slot cell = menu.getInputGridSlots().get(i);
                    if (cell.getItem().is(Items.HONEY_BOTTLE)) {
                        assertEquals(1, cell.getItem().getCount());
                        cell.set(new ItemStack(Items.GLASS_BOTTLE));
                    } else {
                        assertEquals(1, cell.remove(1).getCount());
                    }
                }
                refreshResult();
            } while (action == ContainerInput.QUICK_MOVE && !target.getItem().isEmpty());
        } else if (carried.isEmpty()) {
            int count = target.getItem().getCount();
            menu.setCarried(target.remove(button == 0 ? count : (count + 1) / 2));
        } else {
            menu.setCarried(target.safeInsert(carried, button == 1 ? 1 : carried.getCount()));
        }
        refreshResult();
        publish();
    }

    private void refreshResult() {
        boolean ready = recipe.entrySet().stream().allMatch(entry -> {
            var ingredient = menu.getInputGridSlots().get(entry.getKey()).getItem();
            return !ingredient.isEmpty() && MinecraftItemIdentity.key(ingredient).equals(entry.getValue());
        });
        menu.getResultSlot().set(ready ? output.copy() : ItemStack.EMPTY);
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

    private void answerWave() {
        while (answeredClicks < clicks.size()) answer();
    }

    private WorkstationInteractionResult finish() {
        for (int i = 0; i < 200; i++) {
            tick += 4;
            var result = poll();
            if (result.state() != State.PENDING) return result;
            answerWave();
        }
        throw new AssertionError("工作台未结束");
    }

    private String mismatch(ItemStack actual, ItemStack preview) {
        bag.setItem(9, new ItemStack(Items.SUGAR_CANE, 64));
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(INPUT, "minecraft:sugar_cane"), SUGAR, 1, 64);
        start(request, actual);
        poll();
        if (preview != null) {
            WorkstationSyncObserver.slot(menu, menu.getResultSlot().index, preview);
        }
        answerWave();
        var failed = finish();
        assertEquals(State.FAILED, failed.state());
        assertEquals(0, failed.confirmedCrafts());
        assertEquals(64, failed.remainingCrafts());
        assertEquals(64, input().getItem().getCount());
        assertFalse(clicks.contains(menu.getResultSlot().index));
        assertTrue(failed.reason().contains("预期=minecraft:sugar × 1"), failed.reason());
        return failed.reason();
    }

    @Test
    void mismatchLogsEmptyResultAndEarlierPreview() {
        String reason = mismatch(ItemStack.EMPTY, new ItemStack(Items.SUGAR));
        assertTrue(reason.contains("成品格为空"));
        assertTrue(reason.contains("判定时=空"));
        assertTrue(reason.contains("单独同步=minecraft:sugar × 1"));
        assertFalse(reason.contains("单次产量不同"));
    }

    @Test
    void mismatchLogsComponentNamesWithoutPrivateValues() {
        var named = new ItemStack(Items.SUGAR);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("private label"));
        String reason = mismatch(named, null);
        assertTrue(reason.contains("物品附加属性不同"));
        assertTrue(reason.contains("+minecraft:custom_name"));
        assertFalse(reason.contains("private label"));
    }

    @Test
    void mismatchLogsWrongItemAndMissingPreviewPacket() {
        String reason = mismatch(new ItemStack(Items.PAPER), null);
        assertTrue(reason.contains("物品种类不同"));
        assertTrue(reason.contains("判定时=minecraft:paper × 1"));
        assertTrue(reason.contains("单独同步=未收到"));
    }

    @Test
    void mismatchLogsActualYield() {
        String reason = mismatch(new ItemStack(Items.SUGAR, 2), null);
        assertTrue(reason.contains("单次产量不同"));
        assertTrue(reason.contains("判定时=minecraft:sugar × 2"));
        assertFalse(reason.contains("物品附加属性不同"));
    }

    @Test
    void serverMetadataDoesNotChangeTheProductOrAllowIncompatibleMerges() {
        var output = new ItemStack(Items.NOTE_BLOCK);
        output.set(DataComponents.BLOCK_STATE, new BlockItemStateProperties(Map.of("note", "0")));
        output.set(DataComponents.CUSTOM_DATA, CustomData.EMPTY);
        bag.setItem(9, new ItemStack(Items.NOTE_BLOCK, 4));
        var grid = new HashMap<Integer, String>();
        for (int i = 0; i < 9; i++) {
            var stack = new ItemStack(i == 4 ? Items.REDSTONE : Items.BIRCH_PLANKS, 2);
            grid.put(i, MinecraftItemIdentity.base(stack));
            stack.set(DataComponents.CUSTOM_DATA, CustomData.EMPTY);
            bag.setItem(10 + i, stack);
        }
        start(new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, grid, "minecraft:note_block", 1, 2), output);
        assertEquals(Map.of("minecraft:note_block", 2), finish().products());
        assertEquals(4, bag.getItem(9).getCount());
        assertTrue(ItemStack.matches(output.copyWithCount(2), bag.getItem(10)));
    }

    @Test
    void ordinaryMaterialsWithDifferentServerDataDoNotShareACell() {
        var cane = new ItemStack(Items.SUGAR_CANE, 2);
        cane.set(DataComponents.CUSTOM_DATA, CustomData.EMPTY);
        bag.setItem(9, cane);
        bag.setItem(10, new ItemStack(Items.SUGAR_CANE, 2));
        start(4, Map.of(INPUT, "minecraft:sugar_cane"), new ItemStack(Items.SUGAR));
        work.production(burstSender(new ArrayList<>()), null);
        assertEquals(Map.of(SUGAR, 4), finish().products());
    }

    @Test
    void singleCellLoadsOnceThenDepositsTheCombinedResult() {
        bag.setItem(0, new ItemStack(Items.SUGAR_CANE, 12));
        start(12, Map.of(INPUT, "minecraft:sugar_cane"), new ItemStack(Items.SUGAR));
        poll();
        assertEquals(2, clicks.size());
        answer();
        tick += 4;
        poll();
        assertEquals(2, clicks.size());
        answer();
        assertEquals(12, input().getItem().getCount());
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(12, r.confirmedCrafts());
        assertEquals(Map.of("minecraft:sugar_cane", 12), r.consumed());
        assertEquals(Map.of(SUGAR, 12), r.products());
        assertEquals(2 + 12 + 1, clicks.size());
        assertTrue(r.byproducts().isEmpty());
        assertTrue(r.residues().isEmpty());
    }

    private static final String PLANKS = "minecraft:oak_planks";
    private static final Map<Integer, String> TABLE = Map.of(0, PLANKS, 1, PLANKS, 3, PLANKS, 4, PLANKS);
    private static final String LOG = "minecraft:oak_log";

    @Test
    void delayedPreviewDoesNotStopTwoFullButtonStacksQueuedTogether() {
        bag.setItem(9, new ItemStack(Items.STONE, 64));
        bag.setItem(10, new ItemStack(Items.STONE, 64));
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(0, "minecraft:stone"), "minecraft:stone_button", 1, 128);
        start(request, new ItemStack(Items.STONE_BUTTON));
        var fences = new ArrayList<Boolean>();
        work.production(burstSender(fences), null);
        poll();
        answerWave();
        assertEquals(128, poll().unconfirmedCrafts());
        assertEquals(8, fences.size()); // seed, deposit, quick move; refill and repeat.
        assertEquals(1, fences.stream().filter(Boolean::booleanValue).count());
        answer();
        menu.getResultSlot().set(ItemStack.EMPTY);
        publish();
        assertEquals(State.PENDING, poll().state());
        refreshResult();
        answerWave();
        var done = poll();
        assertEquals(State.SUCCEEDED, done.state(), done.reason());
        assertEquals(128, done.confirmedCrafts());
        assertEquals(Map.of("minecraft:stone_button", 128), done.products());
        assertTrue(done.residues().isEmpty());
    }

    @Test
    void fullMainInventoryCraftsAllButtonStacksInOneVisit() {
        for (int i = 9; i < 36; i++) bag.setItem(i, new ItemStack(Items.STONE, 64));
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(0, "minecraft:stone"), "minecraft:stone_button", 1, 1728);
        start(request, new ItemStack(Items.STONE_BUTTON));
        work.production(burstSender(new ArrayList<>()), null);
        var done = finish();
        assertEquals(State.SUCCEEDED, done.state(), done.reason());
        assertEquals(1728, done.confirmedCrafts());
        for (int i = 0; i < 9; i++) assertTrue(bag.getItem(i).isEmpty());
    }

    private WorkstationBurst.Sender burstSender(List<Boolean> fences) {
        return new WorkstationBurst.Sender() {
            public void click(int index, int button, ContainerInput action, boolean finalClick) {
                clicks.add(index);
                buttons.add(button);
                actions.add(action);
                fences.add(finalClick);
            }
            public void select(int option) { fail("工作台不应选切石配方"); }
        };
    }

    @Test
    void configuredRoundPipelinesSixteenStacksAndWaitsFourTicksBeforeStartingTheNext() {
        var previous = WorkstationSpeed.current;
        try {
            WorkstationSpeed.current = new WorkstationSpeed(4, 16);
            for (int i = 9; i < 26; i++) bag.setItem(i, new ItemStack(Items.STONE, 64));
            var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                    WorkstationType.CRAFTING_TABLE, Map.of(0, "minecraft:stone"), "minecraft:stone_button", 1, 17 * 64);
            start(request, new ItemStack(Items.STONE_BUTTON));
            var fences = new ArrayList<Boolean>();
            work.production(burstSender(fences), null);
            poll();
            answerWave();
            assertEquals(16 * 64, poll().unconfirmedCrafts());
            assertEquals(1, fences.stream().filter(Boolean::booleanValue).count());
            answerWave();
            int sent = clicks.size();
            assertEquals(16 * 64, poll().confirmedCrafts());
            tick += 3;
            poll();
            assertEquals(sent, clicks.size());
            tick++;
            poll();
            answerWave();
            poll();
            answerWave();
            var r = poll();
            assertEquals(State.SUCCEEDED, r.state(), r.reason());
            assertEquals(17 * 64, r.products().get("minecraft:stone_button"));
        } finally {
            WorkstationSpeed.current = previous;
        }
    }

    @Test
    void recipeBookRespectsLocksAndPartialRequestsAndAcceptsServerAlignedGrid() {
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(0, "minecraft:stone"), "minecraft:stone_button", 1, 64, 12, false);
        var display = new net.minecraft.world.item.crafting.display.SlotDisplay.ItemSlotDisplay(Items.STONE_BUTTON);
        var entry = new net.minecraft.world.item.crafting.display.RecipeDisplayEntry(
                new net.minecraft.world.item.crafting.display.RecipeDisplayId(12),
                new net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay(List.of(
                        new net.minecraft.world.item.crafting.display.SlotDisplay.ItemSlotDisplay(Items.STONE)), display,
                        new net.minecraft.world.item.crafting.display.SlotDisplay.ItemSlotDisplay(Items.CRAFTING_TABLE)),
                java.util.OptionalInt.empty(), net.minecraft.world.item.crafting.RecipeBookCategories.CRAFTING_MISC,
                java.util.Optional.of(List.of(net.minecraft.world.item.crafting.Ingredient.of(Items.STONE))));
        var sent = new java.util.concurrent.atomic.AtomicInteger();
        var fill = new WorkbenchBookFill(bag, menu, request, entry, sent::incrementAndGet);
        bag.setItem(9, new ItemStack(Items.STONE, 64));
        publish();
        var initial = WorkstationSyncObserver.forMenu(menu).latest;
        assertFalse(fill.start(initial, Set.of(9), 64));
        assertFalse(fill.start(initial, Set.of(), 12));
        assertTrue(fill.start(initial, Set.of(), 64));
        assertEquals(1, sent.get());
        bag.setItem(9, ItemStack.EMPTY);
        menu.getInputGridSlots().get(4).set(new ItemStack(Items.STONE, 64));
        publish();
        assertNull(fill.confirmed(WorkstationSyncObserver.forMenu(menu).latest));
        menu.getResultSlot().set(new ItemStack(Items.STONE_BUTTON));
        publish();
        assertEquals(Map.of(4, "minecraft:stone"), fill.confirmed(WorkstationSyncObserver.forMenu(menu).latest));
    }

    private void startLogs(int count) {
        bag.setItem(9, new ItemStack(Items.OAK_LOG, count));
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(INPUT, LOG), PLANKS, 4, count);
        start(request, new ItemStack(Items.OAK_PLANKS, 4));
        poll();
        assertEquals(2, clicks.size());
        answerWave();
        tick += 4;
        poll();
    }

    private void fillHotbar() {
        for (int i = 0; i < 9; i++) bag.setItem(i, new ItemStack(Items.DIRT, 64));
    }

    @Test
    void sixteenLogsUseOneLoadAndOneCursorWaveWithoutTouchingTheHotbar() {
        startLogs(16);
        assertEquals(16, clicks.subList(2, 18).stream().filter(s -> s == menu.getResultSlot().index).count());
        assertEquals(19, clicks.size());
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(2, clickTicks.stream().distinct().count());
        assertTrue(actions.stream().allMatch(action -> action == ContainerInput.PICKUP));
        assertEquals(16, r.confirmedCrafts());
        assertEquals(Map.of(LOG, 16), r.consumed());
        assertEquals(Map.of(PLANKS, 64), r.products());
        assertEquals(64, bag.getItem(9).getCount());
        for (int i = 0; i < 9; i++) assertTrue(bag.getItem(i).isEmpty());
    }

    @Test
    void oneQuickMoveMergesInReverseThenFillsEmptyCargoAcrossStacks() {
        fillHotbar();
        bag.setItem(33, new ItemStack(Items.OAK_PLANKS, 62));
        bag.setItem(34, new ItemStack(Items.OAK_PLANKS, 63));
        startLogs(32);
        assertEquals(List.of(ContainerInput.PICKUP, ContainerInput.PICKUP, ContainerInput.QUICK_MOVE), actions);
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(3, clicks.size());
        assertEquals(32, r.confirmedCrafts());
        assertEquals(Map.of(LOG, 32), r.consumed());
        assertEquals(Map.of(PLANKS, 128), r.products());
        assertEquals(64, bag.getItem(34).getCount());
        assertEquals(64, bag.getItem(33).getCount());
        assertEquals(64, bag.getItem(35).getCount());
        assertEquals(61, bag.getItem(32).getCount());
        for (int i = 0; i < 9; i++) assertTrue(ItemStack.matches(new ItemStack(Items.DIRT, 64), bag.getItem(i)));
    }

    private void checkLockedPartial(int locked) {
        fillHotbar();
        locks.add(locked);
        bag.setItem(locked, new ItemStack(Items.OAK_PLANKS, 63));
        startLogs(16);
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertTrue(actions.stream().allMatch(action -> action == ContainerInput.PICKUP));
        assertEquals(63, bag.getItem(locked).getCount());
        assertEquals(64, bag.getItem(9).getCount());
        assertEquals(Map.of(PLANKS, 64), r.products());
    }

    @Test
    void lockedHotbarPartialForcesCursorWave() {
        checkLockedPartial(8);
    }

    @Test
    void lockedMainPartialForcesCursorWave() {
        checkLockedPartial(35);
    }

    @Test
    void lockedEmptySlotRulesOutQuickMoveUntilTheRemainingGridFits() {
        fillHotbar();
        locks.add(34);
        startLogs(32);
        assertFalse(actions.contains(ContainerInput.QUICK_MOVE));
        assertEquals(2 + 17, clicks.size());
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertTrue(bag.getItem(34).isEmpty());
        assertEquals(ContainerInput.QUICK_MOVE, actions.getLast());
        assertEquals(3, clickTicks.stream().distinct().count());
        assertEquals(2 + 17 + 1, clicks.size());
        assertEquals(Map.of(LOG, 32), r.consumed());
        assertEquals(Map.of(PLANKS, 128), r.products());
    }

    @Test
    void thirtyTwoLogsSplitIntoTwoFullCursorStacks() {
        startLogs(32);
        assertEquals(2 + 17, clicks.size());
        answerWave();
        assertEquals(16, input().getItem().getCount());
        assertEquals(64, bag.getItem(9).getCount());
        assertTrue(menu.getCarried().isEmpty());
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(2 + 2 * 17, clicks.size());
        assertEquals(3, clickTicks.stream().distinct().count());
        assertFalse(actions.contains(ContainerInput.QUICK_MOVE));
        assertEquals(Map.of(LOG, 32), r.consumed());
        assertEquals(Map.of(PLANKS, 128), r.products());
    }

    @Test
    void unchangedFirstTakeReplyStopsTheWaveImmediately() {
        startLogs(16);
        publish();
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(16, r.unconfirmedCrafts());
        assertTrue(r.consumed().isEmpty());
        assertTrue(r.products().isEmpty());
        assertEquals(List.of(new Residue(INPUT, LOG, 16)), r.residues());
    }

    @Test
    void singleYieldSplitsAtTheClickBudgetIncludingBothPlacements() {
        bag.setItem(9, new ItemStack(Items.SUGAR_CANE, 64));
        bag.setItem(10, new ItemStack(Items.SUGAR, 63));
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(INPUT, "minecraft:sugar_cane"), SUGAR, 1, 64);
        start(request, new ItemStack(Items.SUGAR));
        poll();
        answerWave();
        tick += 4;
        poll();
        assertEquals(2 + 64, clicks.size());
        answerWave();
        assertEquals(2, input().getItem().getCount());
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(Map.of(SUGAR, 64), r.products());
        assertEquals(3, clickTicks.stream().distinct().count());
    }

    @Test
    void closingDuringDepositSeparatesPackedPlanksCursorAndUnusedLogs() {
        bag.setItem(10, new ItemStack(Items.OAK_PLANKS, 61));
        startLogs(32);
        for (int i = 0; i < 17; i++) answer(); // Sixteen takes, then three planks into the partial stack.
        var r = work.stop(State.FAILED, "工作台已关闭");
        assertConserved(r);
        assertEquals(16, r.confirmedCrafts());
        assertEquals(16, r.remainingCrafts());
        assertEquals(0, r.unconfirmedCrafts());
        assertEquals(Map.of(LOG, 16), r.consumed());
        assertEquals(Map.of(PLANKS, 3), r.products());
        assertEquals(List.of(new Residue(INPUT, LOG, 16), new Residue(Residue.CURSOR, PLANKS, 61)), r.residues());
        int sent = clicks.size();
        answerWave();
        tick += 4;
        assertSame(r, poll());
        assertEquals(sent, clicks.size());
    }

    @Test
    void unansweredQuickMoveLeavesTheEntireGridInFlight() {
        fillHotbar();
        startLogs(16);
        assertEquals(ContainerInput.QUICK_MOVE, actions.getLast());
        var r = work.cancel();
        assertConserved(r);
        assertEquals(0, r.confirmedCrafts());
        assertEquals(16, r.unconfirmedCrafts());
        assertEquals(0, r.remainingCrafts());
        assertTrue(r.products().isEmpty());
        assertTrue(r.consumed().isEmpty());
        assertEquals(List.of(new Residue(INPUT, LOG, 16)), r.residues());
        answerWave();
        assertSame(r, poll());
    }

    @Test
    void unequalCellConsumptionCannotConfirmAnotherCraft() {
        bag.setItem(9, new ItemStack(Items.OAK_PLANKS, 16));
        start(4, TABLE, new ItemStack(Items.CRAFTING_TABLE));
        poll();
        answerWave();
        tick += 4;
        poll();
        answer();
        input().remove(1);
        menu.setCarried(output.copyWithCount(2));
        publish();
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(1, r.confirmedCrafts());
        assertEquals(3, r.unconfirmedCrafts());
        assertEquals(Map.of(PLANKS, 4), r.consumed());
        assertTrue(r.products().isEmpty());
    }

    @Test
    void nineCellsSplitLongLoadAtTransferBoundariesBeforeTakingAnyResult() {
        var cells = new HashMap<Integer, String>();
        for (int i = 0; i < 9; i++) cells.put(i, "minecraft:iron_ingot");
        for (int i = 0; i < 32; i++) bag.setItem(i, new ItemStack(Items.IRON_INGOT, 2));
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, cells, "minecraft:iron_block", 1, 7);
        start(request, new ItemStack(Items.IRON_BLOCK));
        poll();
        int first = clicks.size();
        assertTrue(first > 0 && first <= 64);
        answerWave();
        assertTrue(menu.getCarried().isEmpty());
        tick += 4;
        poll();
        int second = clicks.size() - first;
        assertTrue(second > 0 && second <= 64);
        assertFalse(clicks.contains(menu.getResultSlot().index));
        answerWave();
        for (var cell : menu.getInputGridSlots()) assertEquals(7, cell.getItem().getCount());
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(7, r.confirmedCrafts());
        assertEquals(Map.of("minecraft:iron_ingot", 63), r.consumed());
        assertEquals(Map.of("minecraft:iron_block", 7), r.products());
    }

    @Test
    void knownFourPlankYieldLimitsTheLoadToUnlockedCargoRoom() {
        locks.add(10);
        for (int i = 11; i < 36; i++) bag.setItem(i, new ItemStack(Items.DIRT, 64));
        bag.setItem(9, new ItemStack(Items.OAK_PLANKS, 55));
        bag.setItem(0, new ItemStack(Items.OAK_LOG, 8));
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(INPUT, "minecraft:oak_log"), PLANKS, 4, 8);
        start(request, new ItemStack(Items.OAK_PLANKS, 4));
        poll();
        answerWave();
        assertEquals(2, input().getItem().getCount());
        var r = finish();
        assertEquals(State.FAILED, r.state());
        assertEquals(2, r.confirmedCrafts());
        assertEquals(6, r.remainingCrafts());
        assertEquals(Map.of(PLANKS, 8), r.products());
        assertTrue(r.residues().isEmpty());
    }

    @Test
    void unexpectedResultSizeStopsBeforePickupWithTheWholeBatchInTheGrid() {
        bag.setItem(0, new ItemStack(Items.OAK_LOG, 3));
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.CRAFTING_TABLE, Map.of(INPUT, "minecraft:oak_log"), PLANKS, 4, 3);
        start(request, new ItemStack(Items.OAK_PLANKS, 2));
        var r = finish();
        assertEquals(State.FAILED, r.state());
        assertEquals(3, r.remainingCrafts());
        assertTrue(r.consumed().isEmpty());
        assertFalse(clicks.contains(menu.getResultSlot().index));
        assertEquals(List.of(new Residue(INPUT, "minecraft:oak_log", 3)), r.residues());
    }

    @Test
    void anotherBatchUsesTheObservedFourPlankYieldAfterFirstGridEmpties() {
        bag.setItem(0, new ItemStack(Items.OAK_LOG, 64));
        bag.setItem(1, new ItemStack(Items.OAK_LOG, 3));
        start(67, Map.of(INPUT, "minecraft:oak_log"), new ItemStack(Items.OAK_PLANKS, 4));
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(67, r.confirmedCrafts());
        assertEquals(Map.of("minecraft:oak_log", 67), r.consumed());
        assertEquals(Map.of(PLANKS, 268), r.products());
        assertTrue(r.residues().isEmpty());
    }

    @Test
    void aBottleInAMixedRecipeKeepsEveryCellOnTheSingleCraftPath() {
        bag.setItem(0, honey.copy());
        bag.setItem(1, new ItemStack(Items.SUGAR_CANE, 2));
        start(2, Map.of(0, "minecraft:sugar_cane", INPUT, key()), new ItemStack(Items.SUGAR, 3));
        untilResultClick();
        assertEquals(1, menu.getInputGridSlots().getFirst().getItem().getCount());
        assertEquals(1, input().getItem().getCount());
        answer();
        var r = finish();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(Map.of(key(), 2, "minecraft:sugar_cane", 2), r.consumed());
        assertEquals(Map.of(BOTTLE, 2), r.byproducts());
        assertEquals(Map.of(SUGAR, 6), r.products());
        assertTrue(r.residues().isEmpty());
    }

    @Test
    void fourCellsShareUnlockedStacksAndConfirmTheWholeLayoutInOneWave() {
        locks.add(9);
        for (int i : List.of(9, 36, 40)) bag.setItem(i, new ItemStack(Items.OAK_PLANKS, 64));
        bag.setItem(10, new ItemStack(Items.OAK_PLANKS, 3));
        bag.setItem(11, new ItemStack(Items.OAK_PLANKS, 18));
        start(6, TABLE, new ItemStack(Items.CRAFTING_TABLE));
        poll();
        int loadClicks = clicks.size();
        assertTrue(loadClicks >= 8 && loadClicks <= 64);
        answerWave();
        for (int i : TABLE.keySet()) assertEquals(5, menu.getInputGridSlots().get(i).getItem().getCount());
        var r = finish();
        assertEquals(State.FAILED, r.state()); // Only 21 of the requested 24 planks were available.
        assertEquals(5, r.confirmedCrafts());
        assertEquals(1, r.remainingCrafts());
        assertEquals(Map.of(PLANKS, 20), r.consumed());
        assertEquals(Map.of("minecraft:crafting_table", 5), r.products());
        assertTrue(r.residues().isEmpty());
        assertTrue(r.byproducts().isEmpty());
        assertEquals(loadClicks + 5 + 1, clicks.size());
        assertTrue(clicks.stream().map(menu::getSlot).filter(s -> s.container == bag)
                .noneMatch(s -> s.getContainerSlot() >= 36 || locks.contains(s.getContainerSlot())));
    }

    @Test
    void cancelAfterFirstBatchedPickupReportsTheThreeUnusedSetsAndCarriedResult() {
        bag.setItem(0, new ItemStack(Items.OAK_PLANKS, 16));
        start(4, TABLE, new ItemStack(Items.CRAFTING_TABLE));
        poll();
        answerWave();
        tick += 4;
        poll();
        answer();
        var r = work.cancel();
        assertConserved(r);
        assertEquals(State.CANCELLED, r.state());
        assertEquals(1, r.confirmedCrafts());
        assertEquals(0, r.remainingCrafts());
        assertEquals(3, r.unconfirmedCrafts());
        assertEquals(Map.of(PLANKS, 4), r.consumed());
        assertTrue(r.products().isEmpty());
        assertEquals(List.of(new Residue(0, PLANKS, 3), new Residue(1, PLANKS, 3),
                new Residue(3, PLANKS, 3), new Residue(4, PLANKS, 3),
                new Residue(Residue.CURSOR, "minecraft:crafting_table", 1)), r.residues());
        assertSame(r, poll());
    }

    @Test
    void timeoutDuringPickupKeepsGridAndOnlyTheUnansweredTakesUnconfirmed() {
        bag.setItem(0, new ItemStack(Items.SUGAR_CANE, 5));
        start(5, Map.of(INPUT, "minecraft:sugar_cane"), new ItemStack(Items.SUGAR));
        poll();
        answerWave();
        tick += 4;
        poll();
        answer();
        int sent = clicks.size();
        tick += WorkbenchInteraction.TIMEOUT_TICKS;
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertEquals(1, r.confirmedCrafts());
        assertEquals(4, r.unconfirmedCrafts());
        assertEquals(0, r.remainingCrafts());
        assertEquals(Map.of("minecraft:sugar_cane", 1), r.consumed());
        assertTrue(r.products().isEmpty());
        assertEquals(List.of(new Residue(INPUT, "minecraft:sugar_cane", 4), new Residue(Residue.CURSOR, SUGAR, 1)), r.residues());
        answer();
        assertSame(r, poll());
        assertEquals(sent, clicks.size());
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
