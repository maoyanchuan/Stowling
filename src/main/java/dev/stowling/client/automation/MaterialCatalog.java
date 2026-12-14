package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.registries.BuiltInRegistries;

/** Search also includes materials that have never appeared in recorded chests. */
public final class MaterialCatalog {
    private MaterialCatalog() {}

    public record Entry(String id, String name, int stackSize) {}

    public static String currentScope(net.minecraft.client.Minecraft client) {
        return MinecraftWorldScope.identify(client);
    }

    public static List<Entry> entries() {
        var entries = new ArrayList<Entry>();
        for (var item : BuiltInRegistries.ITEM) {
            String id = BuiltInRegistries.ITEM.getKey(item).toString();
            if (id.equals("minecraft:air") || ItemIdentity.isBox(id)) continue;
            var stack = item.getDefaultInstance();
            entries.add(new Entry(id, stack.getHoverName().getString(), stack.getMaxStackSize()));
        }
        return entries;
    }
}
