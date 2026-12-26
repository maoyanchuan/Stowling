package dev.stowling.client.menu;

import java.util.Locale;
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

/** Shared vanilla controls, centered frame, and top navigation for Stowling screens. */
abstract class MenuScreen extends Screen {
    static final int MARGIN = 10;
    static final int NAV_Y = 22;
    static final int CONTENT_Y = 48;
    static final int SUB_CONTENT_Y = 26;
    static final int ROW = 22;
    static final int HEIGHT = 20;
    private final Screen parent;

    MenuScreen(Screen parent, Component title) {
        super(title);
        this.parent = parent;
    }

    int panelWidth() {
        return Math.max(240, width - 2 * MARGIN);
    }

    int panelLeft() {
        return MARGIN;
    }

    int footerY() {
        return height - 28;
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
        graphics.text(font, title, panelLeft(), 8, 0xFFFFFFFF);
        super.extractRenderState(graphics, x, y, delta);
    }

    void addNavBar(MenuContext context, ConsoleSection active) {
        var sections = ConsoleSection.values();
        int count = sections.length;
        int gap = 2;
        int totalWidth = panelWidth();
        int maxButton = 84;
        int baseWidth = Math.min(maxButton, (totalWidth - gap * (count - 1)) / count);
        int x = panelLeft();
        for (int i = 0; i < count; i++) {
            var section = sections[i];
            var button = addButton(label(section.key()), x, NAV_Y, baseWidth,
                    () -> context.open(minecraft, section));
            button.active = section != active;
            x += baseWidth + gap;
        }
    }

    static Component label(String key) {
        return Component.translatable("menu.stowling." + key);
    }

    static Component stateLabel(String state) {
        String normalized = state == null ? "" : state.toUpperCase(Locale.ROOT);
        var text = label("state." + normalized.toLowerCase(Locale.ROOT)).copy();
        return switch (normalized) {
            case "DANGER", "FAILED", "INTERRUPTION_FAILED", "ERROR", "CONFIG_INVALID" ->
                    text.withStyle(ChatFormatting.RED);
            case "RUNNING", "LISTENING", "SCHEDULED", "SUCCEEDED" ->
                    text.withStyle(ChatFormatting.GREEN);
            case "QUEUED", "WARNING", "WAITING", "COOLDOWN", "INTERRUPTING" ->
                    text.withStyle(ChatFormatting.YELLOW);
            default -> text.withStyle(ChatFormatting.GRAY);
        };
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

    EditBox addCoordinateInput(Component hint, int x, int y, int width, String value,
            Consumer<String> changed, Consumer<int[]> onTriplePasted) {
        var input = new EditBox(font, x, y, width, HEIGHT, hint);
        input.setMaxLength(256);
        input.setHint(hint);
        input.setValue(value);
        input.setResponder(text -> {
            int[] parsed = parsePastedCoordinate(text);
            if (parsed != null && onTriplePasted != null) {
                onTriplePasted.accept(parsed);
                return;
            }
            changed.accept(text);
        });
        return addRenderableWidget(input);
    }

    private static int[] parsePastedCoordinate(String text) {
        if (text == null) {
            return null;
        }
        int slash = text.toLowerCase(Locale.ROOT).indexOf("/setblock");
        if (slash >= 0) {
            return MenuItems.parseCoordinateTriple(text.substring(slash));
        }
        return MenuItems.parseCoordinateTriple(text);
    }

    CycleButton<Boolean> addToggle(Component label, int x, int y, int width, boolean value,
            Consumer<Boolean> changed) {
        var on = Component.translatable("options.on").withStyle(ChatFormatting.GREEN);
        var off = Component.translatable("options.off").withStyle(ChatFormatting.RED);
        return addRenderableWidget(CycleButton.booleanBuilder(on, off, value)
                .create(x, y, width, HEIGHT, label, (widget, enabled) -> changed.accept(enabled)));
    }

    ScrollableLayout addList(Layout rows, int x, int y, int maxHeight) {
        int listHeight = Math.max(HEIGHT, maxHeight);
        var list = new ScrollableLayout(minecraft, rows, listHeight,
                ScrollableLayout.ReserveStrategy.RIGHT);
        list.arrangeElements();
        list.setMaxHeight(listHeight);
        list.setPosition(x, y);
        list.visitWidgets(this::addRenderableWidget);
        return list;
    }
}
