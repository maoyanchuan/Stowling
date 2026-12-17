package dev.stowling.client.menu;

import dev.stowling.v2.api.WebPanel;
import dev.stowling.v2.api.WebPanel.Phase;
import dev.stowling.v2.api.WebPanelSettings;
import java.util.Locale;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

final class WebSettingsScreen extends MenuScreen {
    private static final int PORT_Y = TOP + 2 * ROW + 6;
    private final WebPanel panel;
    private WebPanel.Status status;
    private String portText;
    private boolean invalidPort;

    WebSettingsScreen(MainMenuScreen menu, WebPanel panel) {
        super(menu, Component.translatable("menu.stowling.settings"));
        this.panel = panel;
        portText = Integer.toString(panel.status().settings().port());
    }

    @Override
    public void tick() {
        if (panel.status() != status) {
            rebuildWidgets();
        }
    }

    @Override
    public void onClose() {
        var settings = status.settings();
        if (settings.enabled() && status.phase() != Phase.CHANGING
                && !portText.strip().equals(Integer.toString(settings.port()))) {
            apply(true, settings.authentication());
        }
        super.onClose();
    }

    @Override
    protected void init() {
        status = panel.status();
        var settings = status.settings();
        boolean ready = status.phase() != Phase.CHANGING;
        int size = Math.min(132, (width - 2 * LEFT - 6) / 2);
        int right = LEFT + size + 6;
        addToggle(label("web"), LEFT, TOP, size, settings.enabled(),
                enabled -> apply(enabled, settings.authentication())).active = ready;
        addToggle(label("auth"), LEFT, TOP + ROW, size, settings.authentication(),
                auth -> apply(settings.enabled(), auth)).active = ready;

        if (settings.enabled()) {
            int start = LEFT + 50;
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
            }).bounds(right, TOP, size, HEIGHT).build());
        } else if (ready && (settings.enabled() || status.phase() == Phase.SAVE_ERROR)) {
            addButton(label("retry"), right, TOP, size,
                    () -> apply(settings.enabled(), settings.authentication()));
        }
        addButton(Component.translatable("gui.back"), LEFT, height - 30, size, this::onClose);
    }

    private void apply(boolean enabled, boolean auth) {
        if (status != panel.status()) {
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

    private static Component label(String name) {
        return Component.translatable("menu.stowling." + name);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        boolean enabled = status.settings().enabled();
        if (enabled) {
            graphics.text(font, label("port"), LEFT, PORT_Y + 6, 0xFFFFFFFF);
        }
        Component message = invalidPort ? label("invalid_port")
                : Component.translatable(messageKey(status.phase()), status.settings().port());
        boolean error = invalidPort || status.phase() != Phase.OFF
                && status.phase() != Phase.CHANGING && !status.running();
        graphics.textWithWordWrap(font, message, LEFT, enabled ? PORT_Y + ROW + 6 : PORT_Y,
                width - 2 * LEFT, error ? 0xFFFF8888 : 0xFFDDDDDD, true);
    }
}
