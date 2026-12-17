package dev.stowling.client.menu;

import dev.stowling.client.menu.TaskMenuData.Page;
import dev.stowling.client.menu.TaskMenuData.Row;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.network.chat.Component;

final class TaskScreen extends MenuScreen {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final int LIST_Y = CONTENT_Y + ROW + 4;
    private final MenuContext context;
    private List<Row> rows = List.of();
    private String query = "";
    private AbstractScrollArea list;
    private Component notice;
    private Component feedback;
    private boolean feedbackError;
    private CompletableFuture<List<Row>> loading;
    private long configVersion;
    private long runtimeVersion;
    private int ticks;

    TaskScreen(MenuContext context) {
        super(null, label("tasks"));
        this.context = context;
    }

    @Override
    protected void init() {
        addNavBar(context, ConsoleSection.TASKS);
        int left = panelLeft();
        int totalWidth = panelWidth();
        addButton(Component.translatable("menu.returnToGame"), left, footerY(), 84, this::onClose);
        if (!context.available()) {
            notice = label("unavailable");
            return;
        }
        addInput(label("search"), left, CONTENT_Y, totalWidth - 68, query, value -> {
            query = value;
            showRows(false);
        });
        addButton(label("refresh"), left + totalWidth - 64, CONTENT_Y, 64, this::refresh);
        list = null;
        if (rows.isEmpty()) {
            notice = label("loading");
        } else {
            showRows(false);
        }
        refresh();
    }

    private void refresh() {
        var controls = context.controls();
        if (controls == null || loading != null) {
            return;
        }
        var versions = controls.syncVersions();
        configVersion = versions.version(Domain.CONFIG);
        runtimeVersion = versions.version(Domain.RUNTIME);
        loading = CompletableFuture.supplyAsync(() -> TaskMenuData.read(controls, Page.TASKS));
    }

    @Override
    public void tick() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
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
        if (++ticks % 15 == 0) {
            var versions = controls.syncVersions();
            if (versions.version(Domain.RUNTIME) != runtimeVersion
                    || versions.version(Domain.CONFIG) != configVersion) {
                refresh();
            }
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
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(4);
        int count = 0;
        for (var row : rows) {
            if (!row.matches(query)) {
                continue;
            }
            count++;
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            int buttonsWidth = 0;
            if (row.command() != null) {
                var command = button(label(row.command().label()), 56, () -> act(row));
                command.setTooltip(Tooltip.create(Component.literal(row.name())));
                line.addChild(command);
                buttonsWidth += 60;
            }
            if (row.runId() != null) {
                line.addChild(button(label("details"), 44,
                        () -> minecraft.gui.setScreen(
                                new RunDetailScreen(this, context, row.runId()))));
                buttonsWidth += 48;
            }
            int textWidth = Math.max(80, rowWidth - buttonsWidth);
            var text = Component.empty();
            if (row.time() != null) {
                text.append(TIME.format(row.time()) + "  ");
            }
            text.append(stateLabel(row.state())).append("  ").append(row.name());
            if (!row.message().isBlank()) {
                text.append("\n").append(row.message());
            }
            line.addChild(new MultiLineTextWidget(text, font).setMaxWidth(textWidth));
        }
        if (count == 0) {
            notice = query.isBlank() ? label("empty.tasks") : label("empty");
        } else {
            notice = null;
            var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
            layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
            list.setScrollAmount(scroll);
        }
    }

    private void act(Row row) {
        var command = row.command();
        var controls = context.controls();
        if (command == null || controls == null) {
            return;
        }
        var player = minecraft.player;
        if (command.closesMenu()) {
            if (player == null || minecraft.gui.screen() != this) {
                return;
            }
            minecraft.gui.setScreen(null);
            CompletableFuture.runAsync(() -> command.execute(controls))
                    .whenComplete((ok, failure) -> minecraft.execute(() -> {
                        if (minecraft.player == player) {
                            var result = failure == null
                                    ? Component.translatable("menu.stowling.accepted",
                                            label(command.label()))
                                    : label("action_failed");
                            player.sendSystemMessage(
                                    Component.literal(row.name() + "  ").append(result));
                        }
                    }));
            return;
        }
        feedback = Component.translatable("menu.stowling.submitting", label(command.label()));
        feedbackError = false;
        CompletableFuture.runAsync(() -> command.execute(controls))
                .whenComplete((ok, failure) -> minecraft.execute(() -> {
                    feedback = failure == null
                            ? Component.translatable("menu.stowling.accepted",
                                    label(command.label()))
                            : label("action_failed");
                    feedbackError = failure != null;
                    refresh();
                }));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, panelLeft(), LIST_Y, panelWidth(),
                    0xFFDDDDDD, true);
        }
        if (feedback != null) {
            graphics.text(font, feedback, panelLeft() + 92, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
