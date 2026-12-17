package dev.stowling.client.menu;

import dev.stowling.v2.api.WebPanel;
import dev.stowling.v2.control.V2ControlService;
import java.nio.file.Path;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

record MenuContext(V2ControlService controls, WebPanel panel, List<String> startupIssues) {
    MenuContext {
        startupIssues = startupIssues == null ? List.of() : List.copyOf(startupIssues);
    }

    boolean available() {
        return controls != null;
    }

    void open(Minecraft minecraft, ConsoleSection section) {
        var screen = switch (section) {
            case OVERVIEW -> new OverviewScreen(this, TaskMenuData.Page.INDEX);
            case TASKS -> new TaskScreen(this);
            case SETTINGS -> new WebSettingsScreen(this);
            case LOCATIONS, BACKPACK, STORAGE -> new PlaceholderSectionScreen(this, section);
        };
        minecraft.gui.setScreen(screen);
    }

    Path exportDirectory() {
        return FabricLoader.getInstance().getGameDir().resolve("logs").resolve("stowling");
    }
}
