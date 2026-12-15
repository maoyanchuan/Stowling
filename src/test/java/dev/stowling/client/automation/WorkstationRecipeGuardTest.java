package dev.stowling.client.automation;

import static net.minecraft.world.item.Items.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationType;
import dev.stowling.domain.BlockPosition;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import net.minecraft.client.ClientRecipeBook;
import net.minecraft.client.multiplayer.ClientRecipeContainer;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.item.crafting.display.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class WorkstationRecipeGuardTest {
    private static final BlockPosition POS = new BlockPosition(0, 0, 0);
    private static final ContextMap DISPLAY = new ContextMap.Builder().create(SlotDisplayContext.CONTEXT);

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
    }

    private static RecipeDisplayEntry meal(int id, int yield, Item input) {
        var display = new ShapelessCraftingRecipeDisplay(List.of(new SlotDisplay.ItemSlotDisplay(input)),
                new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(BONE_MEAL, yield)),
                new SlotDisplay.ItemSlotDisplay(CRAFTING_TABLE));
        return new RecipeDisplayEntry(new RecipeDisplayId(id), display, OptionalInt.empty(),
                RecipeBookCategories.CRAFTING_MISC, Optional.of(List.of(Ingredient.of(input))));
    }

    private static ClientRecipeBook book(RecipeDisplayEntry... entries) {
        var book = new ClientRecipeBook();
        for (var entry : entries) book.add(entry);
        book.rebuildCollections();
        return book;
    }

    @Test
    void unrelatedUnlockAndIdenticalResyncKeepBoneMealBatchButChangedOrMissingRecipeStops() {
        var request = new WorkstationInteractionRequest("world", POS, WorkstationType.CRAFTING_TABLE,
                Map.of(0, "minecraft:bone_block"), "minecraft:bone_meal", 9, 192, 7, false);
        var guard = new WorkstationRecipeGuard(request, book(meal(7, 9, BONE_BLOCK)).getCollections(),
                cuts(STONE_SLAB), DISPLAY);
        var fresh = book(meal(8, 3, BONE), meal(7, 9, BONE_BLOCK)).getCollections();
        assertTrue(guard.valid(fresh, cuts(STONE_STAIRS)));
        assertTrue(guard.valid(book(meal(7, 9, BONE_BLOCK)).getCollections(), cuts()));
        assertFalse(guard.valid(book(meal(7, 8, BONE_BLOCK)).getCollections(), cuts()));
        assertFalse(guard.valid(book(meal(7, 9, BONE)).getCollections(), cuts()));
        assertFalse(guard.valid(book(meal(8, 9, BONE_BLOCK)).getCollections(), cuts()));
    }

    private static ClientRecipeContainer cuts(Item... products) {
        var options = java.util.Arrays.stream(products).map(product ->
                new SelectableRecipe.SingleInputEntry<StonecutterRecipe>(Ingredient.of(STONE),
                        new SelectableRecipe<>(new SlotDisplay.ItemSlotDisplay(product), Optional.empty()))).toList();
        return new ClientRecipeContainer(Map.of(), new SelectableRecipe.SingleInputSet<>(options));
    }

    @Test
    void cutterIgnoresBookRefreshButKeepsButtonAndOutputPinned() {
        var request = new WorkstationInteractionRequest("world", POS, WorkstationType.STONECUTTER,
                Map.of(0, "minecraft:stone"), "minecraft:stone_stairs", 1, 32);
        var sync = cuts(STONE_STAIRS);
        var guard = new WorkstationRecipeGuard(request, List.of(), sync, DISPLAY);
        assertTrue(guard.valid(book(meal(7, 9, BONE_BLOCK)).getCollections(), sync));
        assertTrue(guard.valid(List.of(), cuts(STONE_STAIRS, STONE_SLAB)));
        assertFalse(guard.valid(List.of(), cuts(STONE_SLAB, STONE_STAIRS)));
        assertFalse(guard.valid(List.of(), cuts(STONE_SLAB)));
    }
}
