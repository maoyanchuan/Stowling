package dev.stowling.client.menu;

import dev.stowling.client.menu.StorageMenuData.AggregatedItem;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

final class StorageItemDetailScreen extends MenuScreen {
    private static final int LIST_Y = SUB_CONTENT_Y + 26;
    private final AggregatedItem item;
    private final ItemStack iconStack;
    private Component feedback;

    StorageItemDetailScreen(Screen parent, AggregatedItem item) {
        super(parent, Component.literal(item.name()));
        this.item = item;
        this.iconStack = MenuItems.stackForId(item.itemId());
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int rowWidth = panelWidth() - 12;
        addButton(Component.translatable("gui.back"), left, footerY(), 84, this::onClose);

        var contents = LinearLayout.vertical().spacing(4);
        for (var loc : item.locations()) {
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            String coords = StorageMenuData.formatPositions(loc.container());
            line.addChild(button(label("copy_coords"), 60, () -> {
                minecraft.keyboardHandler.setClipboard(coords);
                feedback = Component.literal("已复制坐标: " + coords);
            }));
            String dim = LocationMenuData.shortDimension(loc.container().dimension());
            String containerName = loc.container().name() == null
                    ? "" : loc.container().name();
            String text = loc.partition() + " · " + containerName
                    + " (" + coords + ")" + (dim.isEmpty() ? "" : " [" + dim + "]")
                    + "  散装: " + loc.loose() + " / 盒内: " + loc.boxed()
                    + " · " + loc.boxCount() + "盒";
            line.addChild(new MultiLineTextWidget(Component.literal(text), font)
                    .setMaxWidth(Math.max(80, rowWidth - 68)));
        }
        addList(contents, left, LIST_Y, footerY() - LIST_Y - 8);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        int left = panelLeft();
        int textX = left;
        if (!iconStack.isEmpty()) {
            graphics.item(iconStack, left, SUB_CONTENT_Y);
            textX = left + 22;
        }
        String summary = item.itemId() + "   总计: " + item.total()
                + "  (散装 " + item.loose() + " / 盒内 " + item.boxed()
                + " · " + item.boxCount() + "盒)";
        graphics.text(font, Component.literal(summary), textX, SUB_CONTENT_Y + 4, 0xFFDDDDDD);
        if (feedback != null) {
            graphics.text(font, feedback, left + 92, footerY() + 6, 0xFFAAFFAA);
        }
    }
}
