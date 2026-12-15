package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationType;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeAccess;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;

/** Pin only the recipe used by this open menu. Never restart an in-flight click sequence. */
final class WorkstationRecipeGuard {
    private record Table(RecipeDisplay display, List<Set<Item>> ingredients) {}
    private record Cut(int button, SlotDisplay output, Set<Item> ingredients) {}

    private final WorkstationInteractionRequest request;
    private final ContextMap context;
    private final Table table;
    private final Cut cut;
    private List<RecipeCollection> book;
    private RecipeAccess synced;

    WorkstationRecipeGuard(WorkstationInteractionRequest request, List<RecipeCollection> book,
            RecipeAccess synced, ContextMap context) {
        this.request = request;
        this.context = context;
        this.book = book;
        this.synced = synced;
        boolean cutting = request.type() == WorkstationType.STONECUTTER;
        table = cutting ? null : table(book);
        cut = cutting ? cut(synced) : null;
    }

    boolean valid(List<RecipeCollection> currentBook, RecipeAccess currentSync) {
        if (request.type() == WorkstationType.STONECUTTER) {
            if (synced == currentSync) return true;
            if (cut == null || !cut.equals(cut(currentSync))) return false;
        } else {
            if (book == currentBook && synced == currentSync) return true;
            if (table == null || !table.equals(table(currentBook))) return false;
        }
        book = currentBook;
        synced = currentSync;
        return true;
    }

    private Table table(List<RecipeCollection> collections) {
        if (request.displayId() == null) return null;
        for (var collection : collections) {
            for (var entry : collection.getRecipes()) {
                if (entry.id().index() == request.displayId() && entry.craftingRequirements().isPresent()) {
                    return new Table(entry.display(), entry.craftingRequirements().get().stream()
                            .map(WorkstationRecipeGuard::choices).toList());
                }
            }
        }
        return null;
    }

    private Cut cut(RecipeAccess recipes) {
        var id = Identifier.tryParse(ItemIdentity.base(request.inputs().get(0)));
        var input = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        if (input == null) return null;
        var options = recipes.stonecutterRecipes().selectByInput(input.getDefaultInstance()).entries();
        for (int i = 0; i < options.size(); i++) {
            var entry = options.get(i);
            var display = entry.recipe().optionDisplay();
            var result = display.resolveForFirstStack(context);
            if (result.getCount() == request.resultPerCraft()
                    && MinecraftItemIdentity.key(result).equals(request.resultKey())) {
                // A queued button click must still select this exact option.
                return new Cut(i, display, choices(entry.input()));
            }
        }
        return null;
    }

    private static Set<Item> choices(Ingredient ingredient) {
        return ingredient.items().map(holder -> holder.value()).collect(Collectors.toUnmodifiableSet());
    }
}
