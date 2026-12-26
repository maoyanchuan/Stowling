package dev.stowling.client.automation;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.item.ItemStack;

public final class AutoEatFoodCatalog {
    private AutoEatFoodCatalog() {}

    public record Entry(String id, String name) {}

    public static boolean edible(ItemStack stack) {
        return stack.has(DataComponents.FOOD) && stack.has(DataComponents.CONSUMABLE);
    }

    public static List<Entry> entries() {
        return entries(Minecraft.getInstance().getResourceManager());
    }

    static List<Entry> entries(ResourceManager resources) {
        var chinese = ClientLanguage.loadFrom(resources, List.of("zh_cn"), false);
        var entries = new ArrayList<Entry>();
        for (var item : BuiltInRegistries.ITEM) {
            var stack = item.getDefaultInstance();
            if (!edible(stack)) continue;
            String name = chinese.getOrDefault(item.getDescriptionId(), stack.getHoverName().getString());
            entries.add(new Entry(BuiltInRegistries.ITEM.getKey(item).toString(), name));
        }
        return entries;
    }
}
