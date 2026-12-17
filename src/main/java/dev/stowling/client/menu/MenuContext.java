package dev.stowling.client.menu;

import dev.stowling.v2.api.WebPanel;
import dev.stowling.v2.control.V2ControlService;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

record MenuContext(V2ControlService controls, WebPanel panel, List<String> startupIssues,
        Supplier<MenuLitematicaSnapshot> litematicaReader) {
    MenuContext {
        startupIssues = startupIssues == null ? List.of() : List.copyOf(startupIssues);
        litematicaReader = litematicaReader == null
                ? () -> MenuLitematicaSnapshot.unavailable("")
                : litematicaReader;
    }

    MenuContext(V2ControlService controls, WebPanel panel, List<String> startupIssues) {
        this(controls, panel, startupIssues, () -> MenuLitematicaSnapshot.unavailable(""));
    }

    boolean available() {
        return controls != null;
    }

    void open(Minecraft minecraft, ConsoleSection section) {
        var screen = switch (section) {
            case OVERVIEW -> new OverviewScreen(this, TaskMenuData.Page.INDEX);
            case LOCATIONS -> new LocationScreen(this);
            case TASKS -> new TaskScreen(this);
            case BACKPACK -> new BackpackScreen(this);
            case STORAGE -> new StorageScreen(this);
            case SETTINGS -> new WebSettingsScreen(this);
        };
        minecraft.gui.setScreen(screen);
    }

    Path exportDirectory() {
        return FabricLoader.getInstance().getGameDir().resolve("logs").resolve("stowling");
    }
}
