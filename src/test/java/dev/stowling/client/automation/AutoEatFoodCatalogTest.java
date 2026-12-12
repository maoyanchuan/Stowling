package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.VanillaPackResourcesBuilder;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AutoEatFoodCatalogTest {
    @Test
    void readsChineseNamesAndOnlyOffersConsumableFoods(@TempDir Path assets) throws Exception {
        MinecraftTestBootstrap.initialize();
        var language = Files.createDirectories(assets.resolve("minecraft/lang"));
        Files.writeString(language.resolve("zh_cn.json"), """
                {"item.minecraft.bread":"面包","item.minecraft.golden_carrot":"金胡萝卜"}
                """);
        var pack = new VanillaPackResourcesBuilder().exposeNamespace("minecraft")
                .pushAssetPath(PackType.CLIENT_RESOURCES, assets)
                .build(new PackLocationInfo("test", Component.literal("test"), PackSource.DEFAULT, Optional.empty()));
        try (var resources = new MultiPackResourceManager(PackType.CLIENT_RESOURCES, List.of(pack))) {
            var foods = AutoEatFoodCatalog.entries(resources);
            assertTrue(foods.contains(new AutoEatFoodCatalog.Entry("minecraft:bread", "面包")));
            assertTrue(foods.contains(new AutoEatFoodCatalog.Entry("minecraft:golden_carrot", "金胡萝卜")));
            assertFalse(foods.stream().anyMatch(entry -> entry.id().equals("minecraft:stone")
                    || entry.id().equals("minecraft:potion")));
        }
    }
}
