package dev.stowling.client.menu;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

final class PlaceholderSectionScreen extends MenuScreen {
    private final MenuContext context;
    private final ConsoleSection section;

    PlaceholderSectionScreen(MenuContext context, ConsoleSection section) {
        super(null, label(section.key()));
        this.context = context;
        this.section = section;
    }

    @Override
    protected void init() {
        addNavBar(context, section);
        addButton(Component.translatable("menu.returnToGame"), panelLeft(), footerY(),
                84, this::onClose);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        graphics.textWithWordWrap(font, label("section_pending." + section.id()),
                panelLeft(), CONTENT_Y + 6, panelWidth(), 0xFFDDDDDD, true);
    }
}
