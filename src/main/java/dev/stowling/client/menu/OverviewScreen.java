package dev.stowling.client.menu;

import dev.stowling.client.menu.TaskMenuData.OverviewSummary;
import dev.stowling.client.menu.TaskMenuData.Page;
import dev.stowling.client.menu.TaskMenuData.Row;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import java.io.IOException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;

final class OverviewScreen extends MenuScreen {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final List<Page> SUB_PAGES = List.of(
            Page.INDEX, Page.ANOMALIES, Page.TRIGGERS, Page.HISTORY, Page.LOG);
    private static final int SUMMARY_Y = CONTENT_Y;
    private static final int SUBTAB_Y = SUMMARY_Y + 30;
    private static final int TOOLBAR_Y = SUBTAB_Y + ROW + 2;
    private static final int LIST_Y = TOOLBAR_Y + ROW + 4;
    private final MenuContext context;
    private Page subPage;
    private OverviewSummary summary;
    private List<Row> rows = List.of();
    private String query = "";
    private AbstractScrollArea list;
    private Component notice;
    private Component statusFeedback;
    private boolean statusError;
    private Button activeDetailButton;
    private Button exportRunButton;
    private Button exportArchiveButton;
    private CompletableFuture<Loaded> loading;
    private long configVersion;
    private long runtimeVersion;
    private long anomalyVersion;
    private int ticks;

    private record Loaded(OverviewSummary summary, List<Row> rows) {}

    OverviewScreen(MenuContext context, Page subPage) {
        super(null, label("title"));
        this.context = context;
        this.subPage = subPage == Page.TASKS ? Page.INDEX : subPage;
    }

    @Override
    protected void init() {
        addNavBar(context, ConsoleSection.OVERVIEW);
        if (!context.available()) {
            initStartupIssuesView();
            return;
        }
        int left = panelLeft();
        int totalWidth = panelWidth();
        activeDetailButton = addButton(label("details"), left + totalWidth - 56, SUMMARY_Y + 6, 56,
                this::openActiveDetail);
        activeDetailButton.visible = summary != null && summary.activeRun() != null;

        int gap = 2;
        int count = SUB_PAGES.size();
        int baseWidth = Math.min(96, (totalWidth - gap * (count - 1)) / count);
        int x = left;
        for (int i = 0; i < count; i++) {
            var page = SUB_PAGES.get(i);
            var button = addButton(subTabLabel(page), x, SUBTAB_Y, baseWidth, () -> {
                subPage = page;
                rows = List.of();
                loading = null;
                rebuildWidgets();
            });
            button.active = page != subPage;
            x += baseWidth + gap;
        }

        addInput(label("search"), left, TOOLBAR_Y, totalWidth - 68, query, value -> {
            query = value;
            showRows(false);
        });
        addButton(label("refresh"), left + totalWidth - 64, TOOLBAR_Y, 64, this::refresh);

        int footer = footerY();
        int footerX = left;
        addButton(Component.translatable("menu.returnToGame"), footerX, footer, 84, this::onClose);
        footerX += 88;
        if (subPage == Page.ANOMALIES || subPage == Page.HISTORY || subPage == Page.LOG) {
            addButton(label("clear"), footerX, footer, 76, this::confirmClear);
            footerX += 80;
        }
        exportRunButton = null;
        exportArchiveButton = null;
        if (subPage == Page.LOG) {
            exportRunButton = addButton(label("export_run"), footerX, footer, 92,
                    this::exportLatestRun);
            exportRunButton.active = summary != null && summary.latestRunId() != null;
            footerX += 96;
            exportArchiveButton = addButton(label("export_archive"), footerX, footer, 92,
                    this::exportArchive);
        }

        list = null;
        if (rows.isEmpty()) {
            notice = label("loading");
        } else {
            showRows(false);
        }
        refresh();
    }

    private void initStartupIssuesView() {
        int left = panelLeft();
        int totalWidth = panelWidth();
        var contents = LinearLayout.vertical().spacing(4);
        var issues = context.startupIssues();
        if (issues.isEmpty()) {
            contents.addChild(new MultiLineTextWidget(
                    label("unavailable").copy().withStyle(ChatFormatting.RED), font)
                    .setMaxWidth(totalWidth - 16));
        } else {
            contents.addChild(new MultiLineTextWidget(
                    label("startup_issues_heading").copy().withStyle(ChatFormatting.RED), font)
                    .setMaxWidth(totalWidth - 16));
            for (int i = 0; i < issues.size(); i++) {
                var line = Component.literal((i + 1) + ". " + issues.get(i));
                contents.addChild(new MultiLineTextWidget(line, font).setMaxWidth(totalWidth - 16));
            }
        }
        addList(contents, left, CONTENT_Y, footerY() - CONTENT_Y - 8);
        addButton(Component.translatable("menu.returnToGame"), left, footerY(), 84, this::onClose);
        addButton(label("settings"), left + 88, footerY(), 92,
                () -> context.open(minecraft, ConsoleSection.SETTINGS));
    }

    private Component subTabLabel(Page page) {
        if (summary == null) {
            return label(page.key());
        }
        int count = switch (page) {
            case INDEX -> summary.activeCount();
            case ANOMALIES -> summary.anomalyCount();
            case TRIGGERS -> summary.triggerCount();
            case HISTORY -> summary.historyCount();
            case LOG -> summary.logCount();
            case TASKS -> 0;
        };
        return count > 0
                ? label(page.key()).copy().append(" (" + count + ")")
                : label(page.key());
    }

    private void refresh() {
        var controls = context.controls();
        if (controls == null || loading != null) {
            return;
        }
        var versions = controls.syncVersions();
        configVersion = versions.version(Domain.CONFIG);
        runtimeVersion = versions.version(Domain.RUNTIME);
        anomalyVersion = versions.version(Domain.ANOMALIES);
        var currentSubPage = subPage;
        loading = CompletableFuture.supplyAsync(() -> new Loaded(
                TaskMenuData.summarize(controls),
                TaskMenuData.read(controls, currentSubPage)));
    }

    @Override
    public void tick() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        if (loading != null && loading.isDone()) {
            try {
                var loaded = loading.join();
                boolean summaryChanged = !loaded.summary().equals(summary);
                boolean rowsChanged = list == null || !rows.equals(loaded.rows());
                summary = loaded.summary();
                if (activeDetailButton != null) {
                    activeDetailButton.visible = summary.activeRun() != null;
                }
                if (exportRunButton != null) {
                    exportRunButton.active = summary.latestRunId() != null;
                }
                if (rowsChanged) {
                    rows = loaded.rows();
                    showRows(true);
                } else if (summaryChanged) {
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
        ticks++;
        if (ticks % 100 == 0) {
            CompletableFuture.runAsync(controls::checkExternalConfig);
        }
        if (ticks % 15 == 0) {
            var versions = controls.syncVersions();
            if (versions.version(Domain.RUNTIME) != runtimeVersion
                    || versions.version(Domain.ANOMALIES) != anomalyVersion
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
                var cmd = button(label(row.command().label()), 56, () -> act(row));
                cmd.setTooltip(Tooltip.create(Component.literal(row.name())));
                line.addChild(cmd);
                buttonsWidth += 60;
            }
            if (row.runId() != null && subPage != Page.ANOMALIES) {
                var details = button(label("details"), 44, () -> openDetail(row.runId()));
                line.addChild(details);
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
            notice = query.isBlank() ? label("empty." + subPage.key()) : label("empty");
        } else {
            notice = null;
            var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
            layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
            list.setScrollAmount(scroll);
        }
    }

    private void openActiveDetail() {
        if (summary != null && summary.activeRun() != null) {
            openDetail(summary.activeRun().runId());
        }
    }

    private void openDetail(UUID runId) {
        if (runId != null && context.available()) {
            minecraft.gui.setScreen(new RunDetailScreen(this, context, runId));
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
        setFeedback(Component.translatable("menu.stowling.submitting",
                label(command.label())), false);
        CompletableFuture.runAsync(() -> command.execute(controls))
                .whenComplete((ok, failure) -> minecraft.execute(() -> {
                    if (failure == null) {
                        setFeedback(Component.translatable("menu.stowling.accepted",
                                label(command.label())), false);
                    } else {
                        setFeedback(label("action_failed"), true);
                    }
                    refresh();
                }));
    }

    private void confirmClear() {
        boolean anomalies = subPage == Page.ANOMALIES;
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed) {
                CompletableFuture.runAsync(() -> {
                    if (anomalies) {
                        controls.clearAllTaskAnomalies();
                    } else {
                        controls.clearTaskRunHistory();
                    }
                }).whenComplete((ok, failure) -> minecraft.execute(() -> {
                    rows = List.of();
                    loading = null;
                    setFeedback(failure == null ? label("cleared") : label("action_failed"),
                            failure != null);
                    if (minecraft.gui.screen() == this) {
                        refresh();
                    }
                }));
            }
            minecraft.gui.setScreen(this);
        }, label("clear"), label(anomalies ? "clear_anomalies" : "clear_history")));
    }

    private void exportLatestRun() {
        var controls = context.controls();
        if (controls == null || summary == null || summary.latestRunId() == null) {
            return;
        }
        var runId = summary.latestRunId();
        var dir = context.exportDirectory();
        setFeedback(label("exporting"), false);
        CompletableFuture.supplyAsync(() -> {
            try {
                return TaskMenuData.exportRunLog(controls, runId, dir);
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        }).whenComplete((path, failure) -> minecraft.execute(() -> onExportDone(path, failure)));
    }

    private void exportArchive() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        var dir = context.exportDirectory();
        setFeedback(label("exporting"), false);
        CompletableFuture.supplyAsync(() -> {
            try {
                return TaskMenuData.exportDiagnosticArchive(controls, dir);
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        }).whenComplete((path, failure) -> minecraft.execute(() -> onExportDone(path, failure)));
    }

    private void onExportDone(Path path, Throwable failure) {
        if (failure == null && path != null) {
            minecraft.keyboardHandler.setClipboard(path.toAbsolutePath().toString());
            setFeedback(Component.translatable("menu.stowling.exported",
                    path.getFileName().toString()), false);
        } else {
            setFeedback(label("export_failed"), true);
        }
    }

    private void setFeedback(Component message, boolean error) {
        statusFeedback = message;
        statusError = error;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        if (!context.available()) {
            return;
        }
        int left = panelLeft();
        int totalWidth = panelWidth();
        if (summary != null) {
            var line1 = Component.empty()
                    .append(label("summary_state")).append(": ")
                    .append(stateLabel(summary.state()))
                    .append("   ")
                    .append(label("summary_queue")).append(": ")
                    .append(String.valueOf(summary.queuedCount()))
                    .append("   ")
                    .append(label("summary_anomalies")).append(": ")
                    .append(String.valueOf(summary.anomalyCount()))
                    .append("   ")
                    .append(label("summary_triggers")).append(": ")
                    .append(String.valueOf(summary.triggerCount()));
            graphics.text(font, line1, left, SUMMARY_Y + 2, 0xFFDDDDDD);

            Component line2;
            var active = summary.activeRun();
            if (active != null) {
                String steps = active.totalSteps() > 0
                        ? " (" + active.completedSteps() + "/" + active.totalSteps() + ")" : "";
                String msg = active.message() == null || active.message().isBlank()
                        ? "" : " - " + active.message();
                line2 = Component.empty()
                        .append(label("summary_active")).append(": ")
                        .append(active.taskName()).append(" [")
                        .append(stateLabel(active.state().name())).append("]")
                        .append(steps).append(msg);
            } else if (summary.configNotice() != null && !summary.configNotice().isBlank()) {
                line2 = Component.literal(summary.configNotice())
                        .withStyle(ChatFormatting.YELLOW);
            } else {
                line2 = label("empty.index").copy().withStyle(ChatFormatting.GRAY);
            }
            int line2Width = active != null ? totalWidth - 62 : totalWidth;
            graphics.text(font,
                    Component.literal(font.substrByWidth(line2, line2Width).getString()),
                    left, SUMMARY_Y + 14, 0xFFFFFFFF);
        }
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, left, LIST_Y, totalWidth, 0xFFDDDDDD, true);
        }
        if (statusFeedback != null) {
            int feedbackX = left + totalWidth - Math.min(200, font.width(statusFeedback));
            graphics.text(font, statusFeedback, Math.max(left + 170, feedbackX),
                    footerY() + 6, statusError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
