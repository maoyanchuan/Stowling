package dev.stowling.client;

import dev.stowling.Stowling;
import dev.stowling.client.automation.ItemIconService;
import dev.stowling.client.menu.MenuLitematicaSnapshot;
import dev.stowling.client.menu.StowlingMenu;
import java.io.IOException;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.fabric.api.resource.v1.reloader.ResourceReloaderKeys;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;

public final class StowlingClient implements ClientModInitializer {
    private StowlingRuntime runtime;

    @Override
    public void onInitializeClient() {
        var resources = ResourceLoader.get(PackType.CLIENT_RESOURCES);
        var iconListener = Identifier.fromNamespaceAndPath(Stowling.MOD_ID, "item_icons");
        ResourceManagerReloadListener reloadIcons =
                manager -> ItemIconService.SHARED.invalidateForReload();
        resources.registerReloadListener(iconListener, reloadIcons);
        resources.addListenerOrdering(ResourceReloaderKeys.Client.MODELS, iconListener);
        StowlingMenu.register(() -> runtime == null ? null : runtime.controls(),
                () -> runtime == null ? null : runtime.webPanel(),
                () -> runtime == null ? List.of() : runtime.startupIssues(),
                () -> runtime == null
                ? MenuLitematicaSnapshot.unavailable("服务未就绪")
                : runtime.readLitematicaSelection());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            ItemIconService.SHARED.closeRenderQueue();
            if (runtime != null) {
                runtime.close();
                runtime = null;
            }
            BaritoneShutdown.shutdownIfLoaded();
        });
        try {
            runtime = StowlingRuntime.start(Minecraft.getInstance());
        } catch (IOException | RuntimeException exception) {
            Stowling.LOGGER.error("Stowling client runtime could not start", exception);
            return;
        }
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (runtime != null) {
                runtime.tick();
            }
        });
    }
}
