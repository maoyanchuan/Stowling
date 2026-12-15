package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import java.util.List;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.locale.Language;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;

final class RestockItemNames {
    private static ResourceManager cachedResources;
    private static Language cachedLanguage;
    private static ClientLanguage chinese;

    private RestockItemNames() {}

    static String displayName(ResourceManager resources, String itemId) {
        var id = Identifier.tryParse(ItemIdentity.base(itemId));
        var item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        if (item == null) return fallback(itemId);
        String name = chinese(resources).getOrDefault(item.getDescriptionId(), "");
        if (name.isBlank()) name = item.getDefaultInstance().getHoverName().getString();
        return name.isBlank() ? fallback(itemId) : name;
    }

    static String fallback(String itemId) {
        String base = ItemIdentity.base(itemId);
        return base.startsWith("minecraft:") ? base.substring("minecraft:".length()) : base;
    }

    private static synchronized ClientLanguage chinese(ResourceManager resources) {
        // A resource reload can replace the active language without replacing the resource manager.
        var language = Language.getInstance();
        if (resources != cachedResources || language != cachedLanguage) {
            chinese = ClientLanguage.loadFrom(resources, List.of("zh_cn"), false);
            cachedResources = resources;
            cachedLanguage = language;
        }
        return chinese;
    }
}
