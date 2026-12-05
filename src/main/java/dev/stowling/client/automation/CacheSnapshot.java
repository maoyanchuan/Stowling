package dev.stowling.client.automation;

import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.ItemIdentity;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.item.ItemStack;

record CacheSnapshot(int slots, Map<String, Integer> counts, List<ItemStack> stacks,
        Map<String, Integer> stackSizes, Set<String> fullBoxKeys) implements ContainerStockSnapshot {
    static final CacheSnapshot EMPTY = new CacheSnapshot(
            0, Map.of(), List.of(), Map.of(), Set.of());
    @Override
    public int occupiedSlots() {
        return stacks.size();
    }

    static CacheSnapshot from(List<ItemStack> contents) {
        return from(contents.size(), contents.stream().filter(stack -> !stack.isEmpty()).toList());
    }

    static CacheSnapshot from(int slots, List<ItemStack> occupied) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> stackSizes = new LinkedHashMap<>();
        Set<String> fullBoxKeys = new LinkedHashSet<>();
        for (ItemStack stack : occupied) {
            String key = MinecraftItemIdentity.key(stack);
            counts.merge(key, stack.getCount(), Math::addExact);
            if (stackSizes.put(key, stack.getMaxStackSize()) == null
                    && ItemIdentity.isBox(key) && MinecraftItemIdentity.full(stack)) {
                fullBoxKeys.add(key);
            }
        }
        return new CacheSnapshot(slots, Map.copyOf(counts), occupied,
                Map.copyOf(stackSizes), Set.copyOf(fullBoxKeys));
    }
}
