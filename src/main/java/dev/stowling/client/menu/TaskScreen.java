package dev.stowling.client.menu;

import dev.stowling.client.menu.TaskEditorData.TaskEntry;
import dev.stowling.v2.control.AutoClassifyTaskListResponse;
import dev.stowling.v2.control.AutoEatTaskListResponse;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import dev.stowling.v2.control.TaskFolderListResponse;
import dev.stowling.v2.control.TaskListResponse;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import java.util.List;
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
    private static final int SEARCH_Y = CONTENT_Y + ROW + 2;
    private static final int LIST_Y = SEARCH_Y + ROW + 4;
    private final MenuContext context;
    private Loaded data;
    private List<TaskEntry> entries = List.of();
    private String query = "";
    private AbstractScrollArea list;
    private Component notice;
    private Component feedback;
    private boolean feedbackError;
    private CompletableFuture<Loaded> loading;
    private long configVersion;
    private long runtimeVersion;
    private int ticks;

    private record Loaded(List<TaskEntry> entries, CoordinateDirectory directory,
            TaskFolderListResponse folders, TaskListResponse tasks,
            AutoEatTaskListResponse eatTasks, AutoClassifyTaskListResponse classifyTasks) {}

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
        addButton(label("new_task"), left, CONTENT_Y, 80, this::openCreator);
        addButton(label("task_folders"), left + 84, CONTENT_Y, 76,
                () -> minecraft.gui.setScreen(new TaskFoldersScreen(this, context)));
        addButton(label("triggers"), left + 164, CONTENT_Y, 76,
                () -> minecraft.gui.setScreen(new TriggerListScreen(this, context)));

        addInput(label("search"), left, SEARCH_Y, totalWidth - 68, query, value -> {
            query = value;
            showEntries(false);
        });
        addButton(label("refresh"), left + totalWidth - 64, SEARCH_Y, 64, this::refresh);

        list = null;
        if (entries.isEmpty()) {
            notice = label("loading");
        } else {
            showEntries(false);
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
        loading = CompletableFuture.supplyAsync(() -> new Loaded(
                TaskEditorData.listAll(controls),
                controls.coordinateDirectory(),
                controls.taskFolders(),
                controls.tasks(),
                controls.autoEatTasks(),
                controls.autoClassifyTasks()));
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
                boolean changed = list == null || !entries.equals(next.entries());
                data = next;
                if (changed) {
                    entries = next.entries();
                    showEntries(true);
                }
            } catch (CompletionException error) {
                entries = List.of();
                showEntries(false);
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

    private void showEntries(boolean preserveScroll) {
        double scroll = 0;
        if (list != null) {
            if (preserveScroll) {
                scroll = list.scrollAmount();
            }
            removeWidget(list);
            list = null;
        }
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(3);
        int count = 0;
        for (var entry : entries) {
            if (!entry.matches(query)) {
                continue;
            }
            count++;
            var line = contents.addChild(LinearLayout.horizontal().spacing(3));
            int buttonsWidth = 0;
            if (entry.command() != null) {
                var cmd = button(label(entry.command().label()), 48, () -> act(entry));
                cmd.setTooltip(Tooltip.create(Component.literal(entry.name())));
                line.addChild(cmd);
                buttonsWidth += 51;
            }
            line.addChild(button(label("edit"), 38, () -> openEdit(entry)));
            line.addChild(button(label("copy"), 38, () -> copyEntry(entry)));
            line.addChild(button(label("delete"), 38, () -> confirmDelete(entry)));
            buttonsWidth += 123;
            if (entry.runId() != null) {
                line.addChild(button(label("details"), 40, () -> minecraft.gui.setScreen(
                        new RunDetailScreen(this, context, entry.runId()))));
                buttonsWidth += 43;
            }
            int textWidth = Math.max(80, rowWidth - buttonsWidth);
            var text = Component.empty()
                    .append(Component.literal("[" + entry.type().shortLabel() + "] ")
                            .withStyle(ChatFormatting.AQUA))
                    .append(stateLabel(entry.state())).append("  ")
                    .append(Component.literal(entry.name()).withStyle(ChatFormatting.WHITE));
            if (!entry.folderName().isBlank()) {
                text.append(Component.literal(" [" + entry.folderName() + "]")
                        .withStyle(ChatFormatting.GRAY));
            }
            if (!entry.message().isBlank()) {
                text.append("\n").append(entry.message());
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

    private void openCreator() {
        if (data == null) {
            return;
        }
        minecraft.gui.setScreen(new TaskCreatorScreen(this, context, data.directory(),
                data.folders(), data.tasks().revision(), data.eatTasks().revision()));
    }

    private void openEdit(TaskEntry entry) {
        if (data == null) {
            return;
        }
        switch (entry.type()) {
            case AUTO_EAT -> data.eatTasks().items().stream()
                    .filter(t -> t.id().equals(entry.id())).findFirst()
                    .ifPresent(t -> minecraft.gui.setScreen(new AutoEatEditorScreen(
                            this, context, data.directory(), data.eatTasks().revision(), t)));
            case PICKUP, CLASSIFICATION, COMBINED -> data.classifyTasks().items().stream()
                    .filter(t -> t.id().equals(entry.id())).findFirst()
                    .ifPresent(t -> minecraft.gui.setScreen(new AutoClassifyEditorScreen(
                            this, context, data.directory(), t.kind(),
                            data.classifyTasks().revision(), t)));
            default -> data.tasks().tasks().stream()
                    .filter(t -> t.id().equals(entry.id())).findFirst()
                    .ifPresent(task -> openRegularEditor(entry.type(), task));
        }
    }

    private void openRegularEditor(TaskEditorData.TaskType type,
            dev.stowling.v2.model.TaskDefinition task) {
        String rev = data.tasks().revision();
        var schedule = data.tasks().schedules().get(task.id());
        var screen = switch (type) {
            case MOVE -> new MoveTaskEditorScreen(this, context, data.directory(),
                    data.folders(), rev, task);
            case REFRESH_CACHE -> new RefreshCacheEditorScreen(this, context, data.directory(),
                    data.folders(), rev, task, schedule);
            case ORGANIZE_ZONES -> new OrganizeZonesEditorScreen(this, context, data.directory(),
                    data.folders(), rev, task);
            case COLLECT_MATERIALS -> new MaterialCollectionEditorScreen(this, context,
                    data.directory(), data.folders(), rev, task);
            case CRAFT_RESTOCK -> new CraftRestockEditorScreen(this, context, data.directory(),
                    data.folders(), rev, task, schedule);
            default -> new GenericTaskEditorScreen(this, context, data.folders(), rev, task);
        };
        minecraft.gui.setScreen(screen);
    }

    private void copyEntry(TaskEntry entry) {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        feedback = label("saving");
        feedbackError = false;
        CompletableFuture.runAsync(() -> TaskEditorData.copyTask(controls, entry))
                .whenComplete((ok, failure) -> minecraft.execute(() -> {
                    feedback = failure == null ? label("copied_item") : errorText(failure);
                    feedbackError = failure != null;
                    refresh();
                }));
    }

    private void confirmDelete(TaskEntry entry) {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.gui.setScreen(this);
            if (!confirmed) {
                return;
            }
            feedback = label("saving");
            feedbackError = false;
            CompletableFuture.runAsync(() -> TaskEditorData.deleteTask(controls, entry))
                    .whenComplete((ok, failure) -> minecraft.execute(() -> {
                        feedback = failure == null ? label("deleted") : errorText(failure);
                        feedbackError = failure != null;
                        refresh();
                    }));
        }, label("delete"),
                Component.translatable("menu.stowling.confirm_delete_task", entry.name())));
    }

    private void act(TaskEntry entry) {
        var command = entry.command();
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
                                    Component.literal(entry.name() + "  ").append(result));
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
                            : errorText(failure);
                    feedbackError = failure != null;
                    refresh();
                }));
    }

    private Component errorText(Throwable failure) {
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
        return cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()
                ? Component.literal(cause.getMessage()) : label("action_failed");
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
