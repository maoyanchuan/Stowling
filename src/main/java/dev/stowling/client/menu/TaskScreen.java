package dev.stowling.client.menu;

import dev.stowling.client.menu.TaskMenuData.Action;
import dev.stowling.client.menu.TaskMenuData.Page;
import dev.stowling.client.menu.TaskMenuData.Row;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import dev.stowling.v2.control.V2ControlService;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;

final class TaskScreen extends MenuScreen {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final int START = TOP + ROW + 4;
    private final V2ControlService controls;
    private final Page page;
    private List<Row> rows = List.of();
    private String query = "";
    private AbstractScrollArea list;
    private Component notice;
    private CompletableFuture<List<Row>> loading;
    private long configVersion;
    private long runtimeVersion;
    private int ticks;

    TaskScreen(MainMenuScreen parent, V2ControlService controls, Page page) {
        super(parent, label(page.key()));
        this.controls = controls;
        this.page = page;
    }

    private static Component label(String key) {
        return Component.translatable("menu.stowling." + key);
    }

    @Override
    protected void init() {
        int size = Math.min(390, width - 2 * LEFT);
        addInput(label("search"), LEFT, TOP, size - 68, query, value -> {
            query = value;
            showRows(false);
        });
        addButton(label("refresh"), LEFT + size - 64, TOP, 64, this::refresh);
        addButton(Component.translatable("gui.back"), LEFT, height - 30, 84, this::onClose);
        if (page == Page.ANOMALIES || page == Page.LOG) {
            addButton(label("clear"), LEFT + 90, height - 30, 104, this::confirmClear);
        }
        list = null;
        if (rows.isEmpty()) {
            notice = label("loading");
        } else {
            showRows(false);
        }
        refresh();
    }

    private long version() {
        return controls.syncVersions().version(
                page == Page.ANOMALIES ? Domain.ANOMALIES : Domain.RUNTIME);
    }

    private void refresh() {
        if (loading == null) {
            configVersion = controls.syncVersions().version(Domain.CONFIG);
            runtimeVersion = version();
            loading = CompletableFuture.supplyAsync(() -> TaskMenuData.read(controls, page));
        }
    }

    @Override
    public void tick() {
        if (loading != null && loading.isDone()) {
            try {
                var next = loading.join();
                if (list == null || !rows.equals(next)) {
                    rows = next;
                    showRows(true);
                }
            } catch (CompletionException error) {
                rows = List.of();
                showRows(false);
                notice = label("load_failed");
            } finally {
                loading = null;
            }
        }
        if (++ticks % 15 == 0 && (version() != runtimeVersion
                || controls.syncVersions().version(Domain.CONFIG) != configVersion)) {
            refresh();
        }
    }

    private void showRows(boolean preserveScroll) {
        double scroll = 0;
        if (list != null) {
            if (preserveScroll) {
                scroll = list.scrollAmount();
            }
            removeWidget(list);
            list = null;
        }
        int size = Math.min(380, width - 2 * LEFT - 12);
        var contents = LinearLayout.vertical().spacing(4);
        int count = 0;
        for (var row : rows) {
            if (!row.matches(query)) {
                continue;
            }
            count++;
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            int textWidth = row.command() == null ? size : size - 72;
            var text = Component.empty();
            if (row.time() != null) {
                text.append(TIME.format(row.time()) + "  ");
            }
            var state = label("state." + row.state().toLowerCase(Locale.ROOT)).copy();
            switch (row.state()) {
                case "DANGER", "FAILED", "INTERRUPTION_FAILED", "ERROR" ->
                        state.withStyle(ChatFormatting.RED);
                case "RUNNING", "LISTENING", "SCHEDULED", "SUCCEEDED" ->
                        state.withStyle(ChatFormatting.GREEN);
                case "QUEUED", "WARNING", "WAITING" -> state.withStyle(ChatFormatting.YELLOW);
                default -> state.withStyle(ChatFormatting.GRAY);
            }
            text.append(state)
                    .append("  ").append(row.name());
            if (!row.message().isBlank()) {
                text.append("\n").append(row.message());
            }
            if (row.command() != null) {
                var command = button(label(row.command().label()), 68, () -> act(row));
                command.setTooltip(Tooltip.create(Component.literal(row.name())));
                line.addChild(command);
            }
            line.addChild(new MultiLineTextWidget(text, font).setMaxWidth(textWidth));
        }
        if (count == 0) {
            notice = query.isBlank() ? label("empty." + page.key()) : label("empty");
        } else {
            notice = null;
            var layout = addList(contents, LEFT, START, height - START - 36);
            layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
            list.setScrollAmount(scroll);
        }
    }

    private void act(Row row) {
        var command = row.command();
        if (command.action() == Action.DISMISS) {
            controls.clearTaskAnomaly(command.id());
            refresh();
            return;
        }
        // Release the game screen before the task can open a container or consume an item.
        var player = minecraft.player;
        if (player == null || minecraft.gui.screen() != this) {
            return;
        }
        minecraft.gui.setScreen(null);
        CompletableFuture.runAsync(() -> command.execute(controls)).whenComplete((ok, failure) ->
                minecraft.execute(() -> {
                    if (minecraft.player == player) {
                        var result = failure == null
                                ? Component.translatable("menu.stowling.accepted",
                                        label(command.label()))
                                : label("action_failed");
                        var prefix = Component.literal(row.name() + "  ");
                        player.sendSystemMessage(prefix.append(result));
                    }
                }));
    }

    private void confirmClear() {
        boolean log = page == Page.LOG;
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed) {
                if (log) {
                    controls.clearTaskRunHistory();
                } else {
                    controls.clearAllTaskAnomalies();
                }
                rows = List.of();
                loading = null;
            }
            minecraft.gui.setScreen(this);
        }, label("clear"), label(log ? "clear_history" : "clear_anomalies")));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, LEFT, START, width - 2 * LEFT,
                    0xFFDDDDDD, true);
        }
    }
}
