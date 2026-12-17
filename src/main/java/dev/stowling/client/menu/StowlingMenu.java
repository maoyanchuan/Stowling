package dev.stowling.client.menu;

import dev.stowling.Stowling;
import dev.stowling.v2.api.WebPanel;
import dev.stowling.v2.control.V2ControlService;
import java.util.List;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

public final class StowlingMenu {
    private StowlingMenu() {}

    public static void register(Supplier<V2ControlService> controls, Supplier<WebPanel> panel) {
        register(controls, panel, List::of);
    }

    public static void register(Supplier<V2ControlService> controls, Supplier<WebPanel> panel,
            Supplier<List<String>> startupIssues) {
        register(controls, panel, startupIssues,
                () -> MenuLitematicaSnapshot.unavailable(""));
    }

    public static void register(Supplier<V2ControlService> controls, Supplier<WebPanel> panel,
            Supplier<List<String>> startupIssues,
            Supplier<MenuLitematicaSnapshot> litematicaReader) {
        var category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(Stowling.MOD_ID, "menu"));
        var open = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.stowling.open_menu", GLFW.GLFW_KEY_RIGHT_SHIFT, category));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (open.consumeClick()) {
                var player = client.player;
                if (client.level != null && player != null && player.isAlive()
                        && client.gui.screen() == null && client.gui.overlay() == null
                        && player.containerMenu == player.inventoryMenu) {
                    var context = new MenuContext(
                            controls.get(), panel.get(), startupIssues.get(), litematicaReader);
                    context.open(client, ConsoleSection.OVERVIEW);
                }
            }
        });
    }
}
