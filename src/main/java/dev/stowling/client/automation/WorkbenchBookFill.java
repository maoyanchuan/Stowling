package dev.stowling.client.automation;

import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.client.automation.WorkstationSyncObserver.Snapshot;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundPlaceRecipePacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;

/** Vanilla chooses the source stacks and the grid alignment. Verify both before taking anything. */
final class WorkbenchBookFill {
    private final Inventory bag;
    private final Runnable placeRecipe;
    private final CraftingMenu menu;
    private final WorkstationInteractionRequest request;
    private final RecipeDisplayEntry entry;
    private Snapshot before;
    private Map<String, Integer> demand;
    private Set<Integer> locks;
    private int count;

    static WorkbenchBookFill forPlayer(LocalPlayer player, CraftingMenu menu, WorkstationInteractionRequest request) {
        if (request.displayId() == null) return null;
        var entry = player.getRecipeBook().getCollections().stream()
                .flatMap(collection -> collection.getRecipes().stream())
                .filter(recipe -> recipe.id().index() == request.displayId()).findFirst().orElse(null);
        if (entry == null) return null;
        return new WorkbenchBookFill(player.getInventory(), menu, request, entry, () ->
                player.connection.send(new ServerboundPlaceRecipePacket(menu.containerId, entry.id(), true)));
    }

    WorkbenchBookFill(Inventory bag, CraftingMenu menu, WorkstationInteractionRequest request,
            RecipeDisplayEntry entry, Runnable placeRecipe) {
        this.bag = bag;
        this.menu = menu;
        this.request = request;
        this.entry = entry;
        this.placeRecipe = placeRecipe;
    }

    boolean start(Snapshot start, Set<Integer> locked, int target) {
        if (request.hasReturns() || entry.craftingRequirements().isEmpty()) return false;
        var expected = new HashMap<String, Integer>();
        request.inputs().values().forEach(key -> expected.merge(key, 1, Integer::sum));
        var chosen = new HashMap<String, Integer>();
        for (var ingredient : entry.craftingRequirements().get()) {
            var candidates = new HashSet<String>();
            for (int i = 0; i < bag.getContainerSize(); i++) {
                var stack = bag.getItem(i);
                if (stack.isEmpty() || !ingredient.test(stack)) continue;
                if (i >= 36 || locked.contains(i) || stack.getItem().getCraftingRemainder() != null) return false;
                candidates.add(MinecraftItemIdentity.key(stack));
            }
            if (candidates.size() != 1) return false;
            chosen.merge(candidates.iterator().next(), 1, Integer::sum);
        }
        if (!chosen.equals(expected)) return false;
        var stock = new HashMap<String, Integer>();
        int maximum = Integer.MAX_VALUE;
        for (Slot slot : menu.slots) {
            if (!WorkstationCargo.available(slot, bag, locked, 0)) continue;
            var item = start.slots().get(slot.index);
            if (item.isEmpty()) continue;
            var key = MinecraftItemIdentity.key(item);
            if (expected.containsKey(key)) {
                stock.merge(key, item.getCount(), Integer::sum);
                maximum = Math.min(maximum, item.getMaxStackSize());
            }
        }
        for (var need : expected.entrySet())
            maximum = Math.min(maximum, stock.getOrDefault(need.getKey(), 0) / need.getValue());
        if (maximum != target || maximum < 1) return false;
        before = start;
        count = target;
        demand = expected;
        locks = Set.copyOf(locked);
        placeRecipe.run();
        return true;
    }

    Map<Integer, String> confirmed(Snapshot after) {
        if (!after.cursor().isEmpty()) return null;
        Map<Integer, String> layout = new LinkedHashMap<>();
        var placed = new HashMap<String, Integer>();
        var grid = menu.getInputGridSlots();
        for (int i = 0; i < grid.size(); i++) {
            var stack = after.slots().get(grid.get(i).index);
            if (stack.isEmpty()) continue;
            if (stack.getCount() != count) return null;
            String key = MinecraftItemIdentity.key(stack);
            layout.put(i, key);
            placed.merge(key, 1, Integer::sum);
        }
        if (!placed.equals(demand)) return null;
        var removed = new HashMap<String, Integer>();
        for (Slot slot : menu.slots) {
            if (slot.container != bag) continue;
            ItemStack old = before.slots().get(slot.index);
            ItemStack now = after.slots().get(slot.index);
            if (ItemStack.matches(old, now)) continue;
            if (!WorkstationCargo.available(slot, bag, locks, 0) || old.isEmpty()
                    || !now.isEmpty() && !ItemStack.isSameItemSameComponents(old, now)
                    || old.getCount() <= now.getCount()) return null;
            removed.merge(MinecraftItemIdentity.key(old), old.getCount() - now.getCount(), Integer::sum);
        }
        placed.replaceAll((key, n) -> n * count);
        var output = after.slots().get(menu.getResultSlot().index);
        return removed.equals(placed) && !output.isEmpty() && output.getCount() == request.resultPerCraft()
                && MinecraftItemIdentity.key(output).equals(request.resultKey()) ? layout : null;
    }
}
