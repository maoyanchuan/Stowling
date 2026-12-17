package dev.stowling.client.menu;

import dev.stowling.client.automation.AutoEatFoodCatalog;
import dev.stowling.client.automation.MaterialCatalog;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class ItemPickerScreen extends MenuScreen {
    private static final int LIST_Y = SUB_CONTENT_Y + ROW + 6;
    private static final int MAX_VISIBLE = 80;
    private final List<ItemChoice> choices;
    private final Consumer<ItemChoice> onPick;
    private String query = "";
    private AbstractScrollArea list;
    private Component notice;

    record ItemChoice(String id, String name) {
        boolean matches(String q) {
            if (q == null || q.isBlank()) {
                return true;
            }
            String lower = q.strip().toLowerCase(Locale.ROOT);
            return (name + " " + id).toLowerCase(Locale.ROOT).contains(lower);
        }
    }

    static ItemPickerScreen foods(Screen parent, Component title, Consumer<ItemChoice> onPick) {
        var entries = AutoEatFoodCatalog.entries().stream()
                .map(e -> new ItemChoice(e.id(), e.name())).toList();
        return new ItemPickerScreen(parent, title, entries, onPick);
    }

    static ItemPickerScreen materials(Screen parent, Component title, Consumer<ItemChoice> onPick) {
        var entries = MaterialCatalog.entries().stream()
                .map(e -> new ItemChoice(e.id(), e.name())).toList();
        return new ItemPickerScreen(parent, title, entries, onPick);
    }

    private ItemPickerScreen(Screen parent, Component title, List<ItemChoice> choices,
            Consumer<ItemChoice> onPick) {
        super(parent, title);
        this.choices = choices;
        this.onPick = onPick;
    }

    @Override
    protected void init() {
        int left = panelLeft();
        addInput(label("storage_search"), left, SUB_CONTENT_Y, panelWidth(), query, v -> {
            query = v;
            showItems();
        });
        addButton(Component.translatable("gui.cancel"), left, footerY(), 80, this::onClose);
        showItems();
    }

    private void showItems() {
        if (list != null) {
            removeWidget(list);
            list = null;
        }
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(3);
        int count = 0;
        for (var choice : choices) {
            if (!choice.matches(query)) {
                continue;
            }
            count++;
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            line.addChild(button(label("select"), 48, () -> {
                onPick.accept(choice);
                onClose();
            }));
            String text = choice.name() + "  (" + choice.id() + ")";
            line.addChild(new MultiLineTextWidget(Component.literal(text), font)
                    .setMaxWidth(Math.max(80, rowWidth - 56)));
            if (count >= MAX_VISIBLE) {
                contents.addChild(new MultiLineTextWidget(
                        Component.literal("仅显示前 " + MAX_VISIBLE + " 条，请输入关键词缩小范围…"),
                        font).setMaxWidth(rowWidth));
                break;
            }
        }
        if (count == 0) {
            notice = label("empty");
        } else {
            notice = null;
            var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
            layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, panelLeft(), LIST_Y, panelWidth(),
                    0xFFDDDDDD, true);
        }
    }
}
