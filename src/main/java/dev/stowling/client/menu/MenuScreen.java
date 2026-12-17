package dev.stowling.client.menu;

import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.layouts.Layout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Shared native controls and navigation for Stowling pages. */
abstract class MenuScreen extends Screen {
    static final int LEFT = 10;
    static final int TOP = 26;
    static final int ROW = 22;
    static final int HEIGHT = 20;
    private final Screen parent;

    MenuScreen(Screen parent, Component title) {
        super(title);
        this.parent = parent;
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        graphics.fill(0, 0, width, height, 0x80000000);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        graphics.text(font, title, LEFT, 8, 0xFFFFFFFF);
        super.extractRenderState(graphics, x, y, delta);
    }

    static Button button(Component label, int width, Runnable action) {
        return Button.builder(label, ignored -> action.run()).size(width, HEIGHT).build();
    }

    Button addButton(Component label, int x, int y, int width, Runnable action) {
        var button = button(label, width, action);
        button.setPosition(x, y);
        return addRenderableWidget(button);
    }

    EditBox addInput(Component hint, int x, int y, int width, String value,
            Consumer<String> changed) {
        var input = new EditBox(font, x, y, width, HEIGHT, hint);
        input.setHint(hint);
        input.setValue(value);
        input.setResponder(changed);
        return addRenderableWidget(input);
    }

    CycleButton<Boolean> addToggle(Component label, int x, int y, int width, boolean value,
            Consumer<Boolean> changed) {
        var on = Component.translatable("options.on").withStyle(ChatFormatting.GREEN);
        var off = Component.translatable("options.off").withStyle(ChatFormatting.RED);
        return addRenderableWidget(CycleButton.booleanBuilder(on, off, value)
                .create(x, y, width, HEIGHT, label, (widget, enabled) -> changed.accept(enabled)));
    }

    ScrollableLayout addList(Layout rows, int x, int y, int maxHeight) {
        int height = Math.max(HEIGHT, maxHeight);
        var list = new ScrollableLayout(minecraft, rows, height,
                ScrollableLayout.ReserveStrategy.RIGHT);
        list.arrangeElements();
        list.setMaxHeight(height);
        list.setPosition(x, y);
        list.visitWidgets(this::addRenderableWidget);
        return list;
    }
}
