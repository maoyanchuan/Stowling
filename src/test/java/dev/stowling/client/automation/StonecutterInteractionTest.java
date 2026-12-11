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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientRecipeContainer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeAccess;
import net.minecraft.world.item.crafting.RecipeHolder;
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
    private static final ContextMap DISPLAY = new ContextMap.Builder().create(SlotDisplayContext.CONTEXT);
    private final Set<Integer> locks = new HashSet<>();
    private record Click(int slot, int button, ContainerInput input) {}
    private final ArrayDeque<Click> pending = new ArrayDeque<>();
    private final List<Integer> selections = new ArrayList<>();
    private long tick;
    private int sent;
    private Inventory bag;
    private StonecutterMenu menu;
    private StonecutterInteraction work;

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
    }

    private static class RecipeLevel extends ClientLevel {
        RecipeAccess recipes;
        private RecipeLevel() { super(null, null, Level.OVERWORLD, null, 0, 0, null, false, 0L, 0); }
        @Override public RecipeAccess recipeAccess() { return recipes; }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.DEFAULT_FLAGS; }
    }

    private static class MenuPlayer extends LocalPlayer {
        private MenuPlayer() { super(null, null, null, null, null, null, false, null); }
        @Override public void updateTutorialInventoryAction(ItemStack carried, ItemStack stack, ClickAction action) {}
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
        var player = (MenuPlayer) allocator.allocateInstance(MenuPlayer.class);
        var world = Entity.class.getDeclaredField("level");
        world.setAccessible(true);
        world.set(player, level);
        bag = new Inventory(player, new EntityEquipment());
        menu = new StonecutterMenu(3, bag) {{
            for (int i = 36; i <= 40; i++) addSlot(new Slot(bag, i, 0, 0));
        }};
    }

    private static SingleInputEntry<StonecutterRecipe> entry(Item input, Item output, int amount) {
        var template = new ItemStackTemplate(output, amount);
        var ingredient = Ingredient.of(input);
        var recipe = new StonecutterRecipe(new Recipe.CommonInfo(true), ingredient, template);
        var key = ResourceKey.create(Registries.RECIPE, BuiltInRegistries.ITEM.getKey(output).withSuffix("_" + amount));
        var option = new SelectableRecipe<>(new ItemStackSlotDisplay(template), Optional.of(new RecipeHolder<>(key, recipe)));
        return new SingleInputEntry<>(ingredient, option);
    }

    private void start(int yield, int crafts) {
        publish();
        var request = new WorkstationInteractionRequest("minecraft:overworld", new BlockPosition(0, 0, 0),
                WorkstationType.STONECUTTER, Map.of(0, STONE), SLAB, yield, crafts);
        work = new StonecutterInteraction(request, menu, bag, () -> locks, DISPLAY, () -> tick, (slot, button, input) -> {
            assertTrue(pending.size() < 64);
            pending.add(new Click(slot, button, input));
            sent++;
        }, selections::add);
    }

    private void publish() {
        WorkstationSyncObserver.contents(menu, menu.slots.stream().map(Slot::getItem).toList(), menu.getCarried());
    }

    private void answerClick() {
        var action = pending.remove();
        menu.clicked(action.slot(), action.button(), action.input(), bag.player);
        publish();
    }

    private void drain() {
        while (!pending.isEmpty()) answerClick();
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

    private void loadAndSelect(int amount, int yield) {
        assertEquals(State.PENDING, next().state());
        drain();
        assertEquals(amount, menu.getSlot(INPUT_SLOT).getItem().getCount());
        assertEquals(State.PENDING, next().state());
        assertEquals(List.of(yield - 1), selections);
        assertTrue(menu.clickMenuButton(bag.player, selections.getLast()));
        WorkstationSyncObserver.slot(menu, RESULT_SLOT, menu.getSlot(RESULT_SLOT).getItem());
    }

    private void assertReceipt(int crafts, int yield) {
        var r = next();
        assertEquals(State.SUCCEEDED, r.state(), r.reason());
        assertEquals(crafts, r.confirmedCrafts());
        assertEquals(Map.of(STONE, crafts), r.consumed());
        assertEquals(Map.of(SLAB, crafts * yield), r.products());
        assertTrue(r.residues().isEmpty());
        assertTrue(r.byproducts().isEmpty());
        assertEquals(1, selections.size());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void oneLoadOneSelectionAndTwoBoundedCursorWaves(int yield) {
        bag.setItem(0, new ItemStack(Items.STONE, 64));
        start(yield, 64);
        loadAndSelect(64, yield);
        assertEquals(2, sent);
        assertTrue(pending.isEmpty());
        assertEquals(0, poll().unconfirmedCrafts());
        int first = yield == 1 ? 63 : 32;
        for (int takes : List.of(first, 64 - first)) {
            assertEquals(takes, next().unconfirmedCrafts());
            assertEquals(takes + 1, pending.size());
            for (int i = 1; i <= takes; i++) {
                assertEquals(new Click(RESULT_SLOT, 0, ContainerInput.PICKUP), pending.element());
                answerClick();
                assertEquals(i * yield, menu.getCarried().getCount());
            }
            int before = sent;
            assertEquals(State.PENDING, poll().state());
            assertEquals(before, sent);
            answerClick();
            assertTrue(menu.getCarried().isEmpty());
        }
        assertReceipt(64, yield);
        assertEquals(68, sent);
        assertEquals(64, bag.getItem(9).getCount());
        assertEquals(64 * (yield - 1), bag.getItem(10).getCount());
    }

    @Test
    void queuesTwoCuttingBatchesAndAcceptsOneFinalInventoryReply() {
        bag.setItem(9, new ItemStack(Items.STONE, 64));
        bag.setItem(10, new ItemStack(Items.STONE, 64));
        start(2, 128);
        var steps = new ArrayList<Runnable>();
        work.production(new WorkstationBurst.Sender() {
            public void click(int slot, int button, ContainerInput input, boolean finalClick) {
                steps.add(() -> menu.clicked(slot, button, input, bag.player));
            }
            public void select(int option) {
                steps.add(() -> assertTrue(menu.clickMenuButton(bag.player, option)));
            }
        });
        loadAndSelect(64, 2);
        assertEquals(128, next().unconfirmedCrafts());
        assertEquals(State.PENDING, poll().state());
        steps.forEach(Runnable::run);
        publish();
        var result = poll();
        assertEquals(State.SUCCEEDED, result.state(), result.reason());
        assertEquals(Map.of(SLAB, 256), result.products());
        assertTrue(result.residues().isEmpty());
        for (int i = 0; i < 9; i++) assertTrue(bag.getItem(i).isEmpty());
    }

    private void fillHotbar() {
        for (int i = 0; i < 9; i++) bag.setItem(i, new ItemStack(Items.DIRT, 64));
    }

    @Test
    void quickMoveUsesOneActualVanillaClickAcrossStacks() {
        fillHotbar();
        bag.setItem(9, new ItemStack(Items.STONE, 64));
        bag.setItem(12, new ItemStack(Items.STONE_SLAB, 61));
        bag.setItem(34, new ItemStack(Items.STONE_SLAB, 60));
        start(2, 64);
        loadAndSelect(64, 2);
        assertEquals(64, next().unconfirmedCrafts());
        assertEquals(List.of(new Click(RESULT_SLOT, 0, ContainerInput.QUICK_MOVE)), List.copyOf(pending));
        answerClick();
        assertReceipt(64, 2);
        assertEquals(3, sent);
        assertEquals(64, bag.getItem(12).getCount());
        assertEquals(64, bag.getItem(34).getCount());
        assertEquals(64, bag.getItem(35).getCount());
        assertEquals(57, bag.getItem(33).getCount());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void unsafeVanillaDestinationForcesExplicitUnlockedPlacements(int hazard) {
        fillHotbar();
        locks.add(10);
        bag.setItem(9, new ItemStack(Items.STONE, 11));
        bag.setItem(11, new ItemStack(Items.STONE_SLAB, 62));
        if (hazard == 0) bag.setItem(8, ItemStack.EMPTY);
        if (hazard == 1) bag.setItem(10, new ItemStack(Items.STONE_SLAB, 60));
        if (hazard == 2) bag.setItem(8, new ItemStack(Items.STONE_SLAB, 60));
        if (hazard == 3) locks.add(35);
        var protectedSlots = List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 35);
        var before = protectedSlots.stream().map(i -> bag.getItem(i).copy()).toList();
        start(2, 6);
        loadAndSelect(6, 2);
        assertEquals(2, sent); // right-click picks the larger half of eleven
        assertEquals(5, bag.getItem(9).getCount());
        next();
        assertEquals(8, pending.size());
        assertTrue(pending.stream().allMatch(c -> c.input() == ContainerInput.PICKUP));
        drain();
        assertReceipt(6, 2);
        assertEquals(64, bag.getItem(11).getCount());
        assertEquals(10, bag.getItem(12).getCount());
        assertTrue(ItemStack.listMatches(before, protectedSlots.stream().map(bag::getItem).toList()));
    }

    @Test
    void availableCargoBoundsMultiSourceLoadBeforeSelecting() {
        for (int i = 9; i < 35; i++) bag.setItem(i, new ItemStack(Items.DIRT, 64));
        bag.setItem(35, new ItemStack(Items.STONE_SLAB, 55));
        bag.setItem(0, new ItemStack(Items.STONE, 2));
        bag.setItem(1, new ItemStack(Items.STONE, 3));
        bag.setItem(2, new ItemStack(Items.STONE, 12));
        locks.add(2);
        start(2, 16);
        loadAndSelect(4, 2);
        assertEquals(1, bag.getItem(1).getCount());
        assertEquals(12, bag.getItem(2).getCount());
        next();
        drain();
        var r = next();
        assertEquals(State.FAILED, r.state());
        assertEquals(4, r.confirmedCrafts());
        assertEquals(12, r.remainingCrafts());
        assertTrue(r.residues().isEmpty());
        assertEquals(63, bag.getItem(35).getCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelledOrTimedOutWaveKeepsOnlyProvedCutsAndBothResidues(boolean cancel) {
        bag.setItem(0, new ItemStack(Items.STONE, 64));
        start(2, 70);
        loadAndSelect(64, 2);
        next();
        drain();
        next();
        for (int i = 0; i < 5; i++) answerClick();
        int before = sent;
        tick += WorkbenchInteraction.TIMEOUT_TICKS;
        var r = cancel ? work.cancel() : poll();
        assertEquals(cancel ? State.CANCELLED : State.FAILED, r.state());
        assertEquals(37, r.confirmedCrafts());
        assertEquals(27, r.unconfirmedCrafts());
        assertEquals(6, r.remainingCrafts());
        assertEquals(Map.of(STONE, 37), r.consumed());
        assertEquals(Map.of(SLAB, 64), r.products());
        assertEquals(List.of(new Residue(0, STONE, 27), new Residue(Residue.CURSOR, SLAB, 10)), r.residues());
        drain();
        assertSame(r, next());
        assertEquals(before, sent);
    }

    @Test
    void closeAfterPartialDepositCountsOnlyProductsAlreadyInBag() {
        bag.setItem(0, new ItemStack(Items.STONE, 3));
        bag.setItem(35, new ItemStack(Items.STONE_SLAB, 63));
        start(2, 5);
        loadAndSelect(3, 2);
        next();
        for (int i = 0; i < 4; i++) answerClick();
        var r = work.stop(State.FAILED, "切石机界面已关闭");
        assertEquals(3, r.confirmedCrafts());
        assertEquals(2, r.remainingCrafts());
        assertEquals(0, r.unconfirmedCrafts());
        assertEquals(Map.of(SLAB, 1), r.products());
        assertEquals(List.of(new Residue(Residue.CURSOR, SLAB, 5)), r.residues());
    }

    @Test
    void cursorWithoutConsumptionIsNeverCounted() {
        bag.setItem(0, new ItemStack(Items.STONE, 3));
        start(2, 5);
        loadAndSelect(3, 2);
        next();
        menu.setCarried(new ItemStack(Items.STONE_SLAB, 2));
        publish();
        var r = next();
        assertEquals(State.FAILED, r.state());
        assertEquals(3, r.unconfirmedCrafts());
        assertEquals(2, r.remainingCrafts());
        assertTrue(r.consumed().isEmpty());
        assertTrue(r.products().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void wrongServerItemOrYieldStopsBeforeTaking(boolean wrongItem) {
        bag.setItem(0, new ItemStack(Items.STONE));
        start(2, 1);
        next();
        drain();
        next();
        var result = new ItemStack(wrongItem ? Items.GRANITE_SLAB : Items.STONE_SLAB, wrongItem ? 2 : 1);
        menu.getSlot(RESULT_SLOT).set(result);
        WorkstationSyncObserver.slot(menu, RESULT_SLOT, result);
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertTrue(r.reason().contains("期望格1=" + SLAB + " ×2"), r.reason());
        assertTrue(r.reason().contains("、格1=" + (wrongItem ? "minecraft:granite_slab ×2" : SLAB + " ×1")), r.reason());
        assertEquals(List.of(new Residue(0, STONE, 1)), r.residues());
        assertEquals(1, r.remainingCrafts());
        assertEquals(2, sent);
    }

    @Test
    void emptySlotAndFullReplyAfterSelectionStillAllowTheWholeBatch() {
        fillHotbar();
        bag.setItem(9, new ItemStack(Items.STONE, 64));
        start(2, 64);
        next();
        // Apply the two server snapshots to the client menu without predicting a local click.
        var slots = new ArrayList<>(menu.slots.stream().map(s -> s.getItem().copy()).toList());
        int source = pending.remove().slot();
        var stone = slots.set(source, ItemStack.EMPTY);
        menu.initializeContents(1, slots, stone);
        publish();
        assertEquals(INPUT_SLOT, pending.remove().slot());
        slots.set(INPUT_SLOT, stone);
        menu.initializeContents(2, slots, ItemStack.EMPTY);
        publish();
        assertTrue(poll().reason().contains("放料确认"));
        var selected = next();
        assertEquals(List.of(1), selections);
        assertTrue(selected.reason().contains("按钮号=1，可见选项数=2"));
        WorkstationSyncObserver.slot(menu, RESULT_SLOT, ItemStack.EMPTY);
        assertEquals(State.PENDING, next().state());
        publish();
        assertEquals(State.PENDING, next().state());
        assertEquals(2, sent);
        assertTrue(menu.clickMenuButton(bag.player, 1));
        WorkstationSyncObserver.slot(menu, RESULT_SLOT, menu.getSlot(RESULT_SLOT).getItem());
        assertEquals(64, next().unconfirmedCrafts());
        drain();
        assertReceipt(64, 2);
    }

    @Test
    void repeatedEmptyRepliesTimeOutAtOriginalDeadlineWithAllInputs() {
        bag.setItem(0, new ItemStack(Items.STONE, 64));
        start(2, 64);
        next();
        drain();
        next();
        tick += WorkbenchInteraction.TIMEOUT_TICKS - 1;
        WorkstationSyncObserver.slot(menu, RESULT_SLOT, ItemStack.EMPTY);
        publish();
        assertEquals(State.PENDING, poll().state());
        tick++;
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertTrue(r.reason().contains("超时"), r.reason());
        assertTrue(r.reason().contains("实际格0=" + STONE + " ×64、格1=空、光标=空"), r.reason());
        assertEquals(List.of(new Residue(0, STONE, 64)), r.residues());
        assertEquals(0, r.unconfirmedCrafts());
        assertEquals(2, sent);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void inputOrCursorDeltaDuringSelectionFailsImmediately(boolean cursor) {
        bag.setItem(0, new ItemStack(Items.STONE, 64));
        start(2, 64);
        next();
        drain();
        next();
        if (cursor) WorkstationSyncObserver.cursor(menu, new ItemStack(Items.DIRT));
        else WorkstationSyncObserver.slot(menu, INPUT_SLOT, new ItemStack(Items.STONE, 63));
        var r = poll();
        assertEquals(State.FAILED, r.state());
        assertTrue(r.reason().contains("期望格0=" + STONE + " ×64、光标=空"), r.reason());
        assertTrue(r.reason().contains(cursor ? "光标=minecraft:dirt ×1" : "实际格0=" + STONE + " ×63"), r.reason());
        assertEquals(2, sent);
    }

    @Test
    void localPreviewAndUnrelatedSlotDoNotAnswerRecipeButton() {
        bag.setItem(0, new ItemStack(Items.STONE));
        start(2, 1);
        next();
        drain();
        next();
        menu.clickMenuButton(bag.player, selections.getLast());
        WorkstationSyncObserver.slot(menu, INPUT_SLOT, menu.getSlot(INPUT_SLOT).getItem());
        assertEquals(State.PENDING, next().state());
        assertEquals(2, sent);
        tick += WorkbenchInteraction.TIMEOUT_TICKS;
        WorkstationSyncObserver.slot(menu, RESULT_SLOT, menu.getSlot(RESULT_SLOT).getItem());
        assertEquals(State.FAILED, poll().state());
        assertEquals(2, sent);
    }

    @Test
    void unavailableYieldStopsBeforeLoading() {
        bag.setItem(0, new ItemStack(Items.STONE));
        start(3, 1);
        assertEquals(State.FAILED, next().state());
        assertEquals(0, sent);
        assertTrue(selections.isEmpty());
    }

    @Test
    void lockedEquipmentAndOffhandCannotSupplyStone() {
        locks.add(0);
        for (int i : List.of(0, 36, 40)) bag.setItem(i, new ItemStack(Items.STONE));
        start(2, 1);
        assertEquals(State.FAILED, next().state());
        assertEquals(0, sent);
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
        assertEquals(0, sent);
    }
}
