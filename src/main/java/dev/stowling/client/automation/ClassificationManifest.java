package dev.stowling.client.automation;

import dev.stowling.v2.model.StoragePackingPlanner;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.world.item.ItemStack;

/** Each entry is one observed surface stack. Contents and limits are per individual box. */
record ClassificationManifest(List<Entry> stacks) {
    enum Kind { LOOSE, FULL_BOX, PARTIAL_BOX, MIXED_BOX, EMPTY_BOX }

    record Entry(String key, int count, int stackLimit, Kind kind,
            Map<String, Integer> contents, Map<String, Integer> contentLimits) {}

    static ClassificationManifest from(CacheSnapshot snapshot) {
        return new ClassificationManifest(snapshot.stacks().stream()
                .filter(stack -> !stack.isEmpty()).map(ClassificationManifest::entry).toList());
    }

    private static Entry entry(ItemStack stack) {
        String key = MinecraftItemIdentity.key(stack);
        if (!MinecraftItemIdentity.isBox(stack)) {
            return new Entry(key, stack.getCount(), stack.getMaxStackSize(), Kind.LOOSE, Map.of(), Map.of());
        }
        var items = MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().toList();
        var counts = new LinkedHashMap<String, Integer>();
        var limits = new LinkedHashMap<String, Integer>();
        for (var item : items) {
            var exact = MinecraftItemIdentity.key(item);
            counts.merge(exact, item.getCount(), Math::addExact);
            limits.put(exact, item.getMaxStackSize());
        }
        Kind kind;
        if (items.isEmpty()) kind = Kind.EMPTY_BOX;
        else if (counts.size() > 1) kind = Kind.MIXED_BOX;
        else if (items.size() == StoragePackingPlanner.BOX_SLOTS && MinecraftItemIdentity.full(stack)) {
            kind = Kind.FULL_BOX;
        } else kind = Kind.PARTIAL_BOX;
        return new Entry(key, stack.getCount(), stack.getMaxStackSize(), kind, Map.copyOf(counts), Map.copyOf(limits));
    }
}
