package dev.stowling.client.menu;

import dev.stowling.client.menu.TaskMenuData.RunDetail;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import dev.stowling.v2.runtime.TaskRunState;
import java.io.IOException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class RunDetailScreen extends MenuScreen {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final int ACTION_Y = SUB_CONTENT_Y + 34;
    private static final int LIST_Y = ACTION_Y + ROW + 4;
    private final MenuContext context;
    private final UUID runId;
    private RunDetail detail;
    private AbstractScrollArea list;
    private Component notice;
    private Component feedback;
    private boolean feedbackError;
    private CompletableFuture<RunDetail> loading;
    private long runtimeVersion;
    private long diagnosticVersion;
    private int ticks;

    RunDetailScreen(Screen parent, MenuContext context, UUID runId) {
        super(parent, label("run_detail"));
        this.context = context;
        this.runId = runId;
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int x = left;
        var run = detail == null ? null : detail.run();
        if (run != null) {
            var state = run.state();
            if (state == TaskRunState.RUNNING || state == TaskRunState.QUEUED
                    || state == TaskRunState.WAITING) {
                addButton(label("cancel"), x, ACTION_Y, 64, this::cancelRun);
                x += 68;
            }
            if (state == TaskRunState.RUNNING || state == TaskRunState.WAITING
                    || state == TaskRunState.INTERRUPTING) {
                addButton(label("force_stop"), x, ACTION_Y, 76, this::confirmForceStop);
                x += 80;
            }
            if (state == TaskRunState.INTERRUPTION_FAILED) {
                if (run.storageToVerify().isEmpty()) {
                    addButton(label("retry"), x, ACTION_Y, 72, () -> retryInterruption(false));
                    x += 76;
                    addButton(label("skip_interruption"), x, ACTION_Y, 76, this::confirmSkip);
                    x += 80;
                } else {
                    addButton(label("verify_retry"), x, ACTION_Y, 108, this::confirmVerifyRetry);
                    x += 112;
                }
            }
        }
        addButton(label("export_run"), x, ACTION_Y, 88, this::exportRun);

        addButton(Component.translatable("gui.back"), left, footerY(), 84, this::onClose);
        addButton(label("refresh"), left + 88, footerY(), 64, this::refresh);

        list = null;
        if (detail == null) {
            notice = label("loading");
        } else {
            showDetail(false);
        }
        refresh();
    }

    private void refresh() {
        var controls = context.controls();
        if (controls == null || loading != null) {
            return;
        }
        var versions = controls.syncVersions();
        runtimeVersion = versions.version(Domain.RUNTIME);
        diagnosticVersion = versions.version(Domain.DIAGNOSTICS);
        loading = CompletableFuture.supplyAsync(() ->
                TaskMenuData.readRunDetail(controls, runId));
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
                boolean stateChanged = (detail == null) != (next == null)
                        || detail != null && next != null && (detail.run() == null
                        ? next.run() != null : !detail.run().equals(next.run()));
                detail = next;
                if (stateChanged) {
                    rebuildWidgets();
                } else {
                    showDetail(true);
                }
            } catch (CompletionException error) {
                notice = label("load_failed");
            } finally {
                loading = null;
            }
        }
        if (++ticks % 15 == 0) {
            var versions = controls.syncVersions();
            if (versions.version(Domain.RUNTIME) != runtimeVersion
                    || versions.version(Domain.DIAGNOSTICS) != diagnosticVersion) {
                refresh();
            }
        }
    }

    private void showDetail(boolean preserveScroll) {
        double scroll = 0;
        if (list != null) {
            if (preserveScroll) {
                scroll = list.scrollAmount();
            }
            removeWidget(list);
            list = null;
        }
        int contentWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(4);
        var run = detail == null ? null : detail.run();
        if (run != null && !run.storageToVerify().isEmpty()) {
            contents.addChild(new MultiLineTextWidget(
                    label("verify_storage_heading").copy().withStyle(ChatFormatting.YELLOW), font)
                    .setMaxWidth(contentWidth));
            for (var entry : run.storageToVerify().entrySet()) {
                var text = Component.literal("• " + entry.getKey() + " ×" + entry.getValue())
                        .withStyle(ChatFormatting.GOLD);
                contents.addChild(new MultiLineTextWidget(text, font).setMaxWidth(contentWidth));
            }
        }
        var batch = detail == null ? null : detail.diagnostics();
        var events = batch == null ? java.util.List.<dev.stowling.v2.runtime.TaskDiagnosticLog
                .Event>of() : batch.events();
        if (events.isEmpty()) {
            contents.addChild(new MultiLineTextWidget(
                    label("empty.diagnostics").copy().withStyle(ChatFormatting.GRAY), font)
                    .setMaxWidth(contentWidth));
        } else {
            contents.addChild(new MultiLineTextWidget(
                    Component.translatable("menu.stowling.diagnostics_count", events.size()), font)
                    .setMaxWidth(contentWidth));
            for (var event : events) {
                var line = Component.literal(TaskMenuData.formatDiagnosticEvent(event));
                contents.addChild(new MultiLineTextWidget(line, font).setMaxWidth(contentWidth));
            }
        }
        notice = null;
        var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
        layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
        list.setScrollAmount(scroll);
    }

    private void cancelRun() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        runBackground(() -> controls.cancelRun(runId), label("cancel"));
    }

    private void confirmForceStop() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.gui.setScreen(this);
            if (confirmed) {
                runBackground(() -> controls.forceStopRun(runId), label("force_stop"));
            }
        }, label("force_stop"), label("confirm_force_stop")));
    }

    private void confirmSkip() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.gui.setScreen(this);
            if (confirmed) {
                runBackground(() -> controls.skipInterruption(runId), label("skip_interruption"));
            }
        }, label("skip_interruption"), label("confirm_skip_interruption")));
    }

    private void confirmVerifyRetry() {
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed) {
                retryInterruption(true);
            } else {
                minecraft.gui.setScreen(this);
            }
        }, label("verify_retry"), label("confirm_verify_retry")));
    }

    private void retryInterruption(boolean verified) {
        var controls = context.controls();
        var run = detail == null ? null : detail.run();
        var player = minecraft.player;
        if (controls == null || run == null || player == null) {
            return;
        }
        var storage = run.storageToVerify();
        minecraft.gui.setScreen(null);
        CompletableFuture.runAsync(() -> {
            if (verified) {
                controls.retryInterruption(runId, storage);
            } else {
                controls.retryInterruption(runId);
            }
        }).whenComplete((ok, failure) -> minecraft.execute(() -> {
            if (minecraft.player == player) {
                var result = failure == null
                        ? Component.translatable("menu.stowling.accepted", label("retry"))
                        : label("action_failed");
                player.sendSystemMessage(Component.literal(run.taskName() + "  ").append(result));
            }
        }));
    }

    private void exportRun() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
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

    private void onExportDone(Path path, Throwable failure) {
        if (failure == null && path != null) {
            minecraft.keyboardHandler.setClipboard(path.toAbsolutePath().toString());
            setFeedback(Component.translatable("menu.stowling.exported",
                    path.getFileName().toString()), false);
        } else {
            setFeedback(label("export_failed"), true);
        }
    }

    private void runBackground(Runnable action, Component actionLabel) {
        setFeedback(Component.translatable("menu.stowling.submitting", actionLabel), false);
        CompletableFuture.runAsync(action).whenComplete((ok, failure) -> minecraft.execute(() -> {
            setFeedback(failure == null
                    ? Component.translatable("menu.stowling.accepted", actionLabel)
                    : label("action_failed"), failure != null);
            refresh();
        }));
    }

    private void setFeedback(Component message, boolean error) {
        feedback = message;
        feedbackError = error;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        int left = panelLeft();
        int totalWidth = panelWidth();
        var run = detail == null ? null : detail.run();
        if (run != null) {
            var line1 = Component.empty()
                    .append(run.taskName()).append("  [")
                    .append(stateLabel(run.state().name())).append("]");
            if (run.totalSteps() > 0) {
                line1.append("  ").append(run.completedSteps() + "/" + run.totalSteps());
            }
            if (run.updatedAt() != null) {
                line1.append("  ").append(TIME.format(run.updatedAt()));
            }
            graphics.text(font, line1, left, SUB_CONTENT_Y, 0xFFFFFFFF);
            String msg = run.message() == null ? "" : run.message();
            graphics.text(font,
                    Component.literal(font.substrByWidth(Component.literal(msg), totalWidth)
                            .getString()),
                    left, SUB_CONTENT_Y + 12, 0xFFDDDDDD);
        }
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, left, LIST_Y, totalWidth, 0xFFDDDDDD, true);
        }
        if (feedback != null) {
            graphics.text(font, feedback, left + 160, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
