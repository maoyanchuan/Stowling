package dev.stowling.client.automation;

import dev.stowling.automation.CraftingRecipePort;
import dev.stowling.automation.CraftingRecipeSnapshot;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.crafting.RecipeAccess;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

public final class ClientCraftingRecipes implements CraftingRecipePort {
    private final Minecraft client;
    private ClientLevel world;
    private LocalPlayer player;
    private RecipeAccess syncedRecipes;
    private List<RecipeCollection> unlocked;
    private CraftingRecipeSnapshot current;

    public ClientCraftingRecipes(Minecraft client) {
        this.client = client;
    }

    @Override
    public CraftingRecipeSnapshot snapshot() {
        ClientLevel level = client.player == null ? null : client.level;
        RecipeAccess recipes = level == null ? null : level.recipeAccess();
        List<RecipeCollection> book = level == null ? List.of() : client.player.getRecipeBook().getCollections();
        var reader = new CraftingRecipeReader();
        if (level != null) {
            reader.read(book, recipes, SlotDisplayContext.fromLevel(level));
        }
        // A book rebuild or a new recipe packet can reuse all the same numeric IDs and contents.
        // Tags may also be rebound in place, so compare the newly resolved alternatives.
        boolean newSession = current == null || world != level || player != client.player;
        if (newSession || syncedRecipes != recipes || unlocked != book
                || !current.recipes().equals(reader.recipes) || !current.skipped().equals(reader.skipped)) {
            current = new CraftingRecipeSnapshot(current == null ? 1 : current.generation() + 1,
                    reader.recipes, reader.skipped, newSession ? UUID.randomUUID() : current.session());
            world = level;
            player = client.player;
            syncedRecipes = recipes;
            unlocked = book;
        }
        return current;
    }
}
