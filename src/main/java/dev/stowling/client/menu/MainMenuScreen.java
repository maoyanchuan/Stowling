package dev.stowling.client.menu;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;

final class MainMenuScreen extends MenuScreen {
    private static final int GAP = 6;
    private static final int FILTER_Y = TOP + ROW + 8;
    private static final int LIST_Y = FILTER_Y + ROW;
    private final int port;
    private boolean expanded = true;
    private String query = "";
    private int columnWidth;
    private EditBox filter;
    private ScrollableLayout links;

    MainMenuScreen(int port) {
        super(null, Component.translatable("menu.stowling.title"));
        this.port = port;
    }

    @Override
    protected void init() {
        links = null;
        columnWidth = Math.min(116, (width - 2 * LEFT - GAP - 12) / 2);
        int right = LEFT + columnWidth + GAP;
        addButton(Component.translatable("menu.stowling.open_web"), LEFT, TOP,
                columnWidth, () -> open(ConsolePage.OVERVIEW)).active = port > 0;
        addButton(Component.translatable("controls.keybinds"), right, TOP,
                columnWidth, () -> minecraft.gui.setScreen(
                        new KeyBindsScreen(this, minecraft.options)));
        addButton(Component.translatable("menu.returnToGame"), LEFT, height - 30,
                columnWidth, this::onClose);
        if (port > 0) {
            addToggle(Component.translatable("menu.stowling.shortcuts"), LEFT, FILTER_Y,
                    columnWidth, expanded, value -> {
                        expanded = value;
                        updateLinks();
                    });
            filter = addInput(Component.translatable("menu.stowling.search"), right,
                    FILTER_Y, columnWidth, query, text -> {
                        query = text;
                        updateLinks();
                    });
            updateLinks();
        }
    }

    private void updateLinks() {
        if (links != null) {
            links.visitWidgets(this::removeWidget);
            links = null;
        }
        filter.visible = expanded;
        if (!expanded) {
            return;
        }
        var grid = new GridLayout().rowSpacing(ROW - HEIGHT).columnSpacing(GAP);
        int index = 0;
        for (var page : ConsolePage.values()) {
            var label = Component.translatable(page.translationKey());
            if (page.matches(label.getString(), query)) {
                grid.addChild(button(label, columnWidth, () -> open(page)), index / 2, index % 2);
                index++;
            }
        }
        if (index > 0) {
            links = addList(grid, LEFT, LIST_Y, height - LIST_Y - 36);
        }
    }

    private void open(ConsolePage page) {
        onClose();
        Util.getPlatform().openUri(page.address(port));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        if (port == 0 || expanded && links == null) {
            String key = port == 0 ? "menu.stowling.unavailable" : "menu.stowling.empty";
            graphics.text(font, Component.translatable(key), LEFT, LIST_Y + 6, 0xFFDDDDDD);
        }
    }
}
