package dev.stowling.client.menu;

import dev.stowling.client.menu.TaskMenuData.Page;
import dev.stowling.v2.api.WebPanel;
import dev.stowling.v2.control.V2ControlService;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.network.chat.Component;

final class MainMenuScreen extends MenuScreen {
    private final V2ControlService controls;
    private final WebPanel panel;

    MainMenuScreen(V2ControlService controls, WebPanel panel) {
        super(null, Component.translatable("menu.stowling.title"));
        this.controls = controls;
        this.panel = panel;
    }

    @Override
    protected void init() {
        int size = Math.min(116, (width - 2 * LEFT - 6) / 2);
        int right = LEFT + size + 6;
        if (controls != null) {
            int i = 0;
            for (var page : Page.values()) {
                addButton(Component.translatable("menu.stowling." + page.key()),
                        i % 2 == 0 ? LEFT : right, TOP + i / 2 * ROW, size,
                        () -> minecraft.gui.setScreen(new TaskScreen(this, controls, page)));
                i++;
            }
        }
        int y = TOP + 3 * ROW + 6;
        addButton(Component.translatable("menu.stowling.settings"), LEFT, y, size,
                () -> minecraft.gui.setScreen(new WebSettingsScreen(this, panel)))
                .active = panel != null;
        addButton(Component.translatable("controls.keybinds"), right, y, size,
                () -> minecraft.gui.setScreen(new KeyBindsScreen(this, minecraft.options)));
        addButton(Component.translatable("menu.returnToGame"), LEFT, height - 30,
                size, this::onClose);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        if (controls == null) {
            graphics.textWithWordWrap(font, Component.translatable("menu.stowling.unavailable"),
                    LEFT, TOP, width - 2 * LEFT, 0xFFFFAAAA, true);
        }
    }
}
