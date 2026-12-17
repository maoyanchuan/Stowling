package dev.stowling.client.menu;

import dev.stowling.v2.api.WebPanel;
import dev.stowling.v2.api.WebPanel.Phase;
import dev.stowling.v2.api.WebPanelSettings;
import java.util.Locale;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.network.chat.Component;

final class WebSettingsScreen extends MenuScreen {
    private static final int PORT_Y = CONTENT_Y + 2 * ROW + 6;
    private final MenuContext context;
    private final WebPanel panel;
    private WebPanel.Status status;
    private String portText;
    private boolean invalidPort;

    WebSettingsScreen(MenuContext context) {
        super(null, label("settings"));
        this.context = context;
        this.panel = context.panel();
        portText = panel == null ? "" : Integer.toString(panel.status().settings().port());
    }

    @Override
    public void tick() {
        if (panel != null && panel.status() != status) {
            rebuildWidgets();
        }
    }

    @Override
    public void onClose() {
        if (panel != null && status != null) {
            var settings = status.settings();
            if (settings.enabled() && status.phase() != Phase.CHANGING
                    && !portText.strip().equals(Integer.toString(settings.port()))) {
                apply(true, settings.authentication());
            }
        }
        super.onClose();
    }

    @Override
    protected void init() {
        addNavBar(context, ConsoleSection.SETTINGS);
        int left = panelLeft();
        int totalWidth = panelWidth();
        int size = Math.min(160, (totalWidth - 8) / 2);
        int right = left + size + 8;

        addButton(Component.translatable("menu.returnToGame"), left, footerY(), 84, this::onClose);
        addButton(Component.translatable("controls.keybinds"), left + 88, footerY(), 100,
                () -> minecraft.gui.setScreen(new KeyBindsScreen(this, minecraft.options)));
        if (context.available()) {
            addButton(label("global_storage_settings"), left + 192, footerY(), 116,
                    () -> minecraft.gui.setScreen(new StorageSettingsScreen(this, context)));
        }

        if (panel == null) {
            return;
        }
        status = panel.status();
        var settings = status.settings();
        boolean ready = status.phase() != Phase.CHANGING;
        addToggle(label("web"), left, CONTENT_Y, size, settings.enabled(),
                enabled -> apply(enabled, settings.authentication())).active = ready;
        addToggle(label("auth"), left, CONTENT_Y + ROW, size, settings.authentication(),
                auth -> apply(settings.enabled(), auth)).active = ready;

        if (settings.enabled()) {
            int start = left + 50;
            var port = addInput(label("port"), start, PORT_Y, size - 50, portText, text -> {
                portText = text;
                invalidPort = false;
            });
            port.setEditable(ready);
            addButton(label("apply_port"), right, PORT_Y, size,
                    () -> apply(true, settings.authentication())).active = ready;
        }
        if (status.running()) {
            addRenderableWidget(Button.builder(label("copy_address"), button -> {
                String address = "http://127.0.0.1:" + settings.port() + "/";
                minecraft.keyboardHandler.setClipboard(address);
                button.setMessage(label("copied"));
            }).bounds(right, CONTENT_Y, size, HEIGHT).build());
        } else if (ready && (settings.enabled() || status.phase() == Phase.SAVE_ERROR)) {
            addButton(label("retry"), right, CONTENT_Y, size,
                    () -> apply(settings.enabled(), settings.authentication()));
        }
    }

    private void apply(boolean enabled, boolean auth) {
        if (panel == null || status != panel.status()) {
            return;
        }
        var settings = status.settings();
        int port = settings.port();
        if (enabled) {
            try {
                port = Integer.parseInt(portText.strip());
                invalidPort = port < 1 || port > 65535;
            } catch (NumberFormatException error) {
                invalidPort = true;
            }
            if (invalidPort) {
                rebuildWidgets();
                return;
            }
        }
        invalidPort = false;
        portText = Integer.toString(port);
        var next = new WebPanelSettings(enabled, auth, port);
        if (!status.running() || !next.equals(settings)) {
            panel.apply(next);
        }
    }

    static String messageKey(Phase phase) {
        return "menu.stowling.web." + phase.name().toLowerCase(Locale.ROOT);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        int left = panelLeft();
        int totalWidth = panelWidth();
        if (panel == null || status == null) {
            graphics.textWithWordWrap(font, label("unavailable"), left, CONTENT_Y, totalWidth,
                    0xFFFF8888, true);
            return;
        }
        boolean enabled = status.settings().enabled();
        if (enabled) {
            graphics.text(font, label("port"), left, PORT_Y + 6, 0xFFFFFFFF);
        }
        Component message = invalidPort ? label("invalid_port")
                : Component.translatable(messageKey(status.phase()), status.settings().port());
        boolean error = invalidPort || status.phase() != Phase.OFF
                && status.phase() != Phase.CHANGING && !status.running();
        graphics.textWithWordWrap(font, message, left, enabled ? PORT_Y + ROW + 6 : PORT_Y,
                totalWidth, error ? 0xFFFF8888 : 0xFFDDDDDD, true);
    }
}
