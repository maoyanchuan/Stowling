package dev.stowling.client.menu;

import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.v2.control.TaskFolderListResponse;
import dev.stowling.v2.control.TaskRequest;
import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.TaskUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.model.TaskCleanupPolicy.YieldMode;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskResumeMode;
import dev.stowling.v2.model.TaskSchedule;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class RefreshCacheEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final TaskFolderListResponse folders;
    private final String revision;
    private final TaskDefinition editing;
    private String name;
    private UUID folderId;
    private boolean smart;
    private List<String> targetRefs;
    private TaskSchedule.Mode scheduleMode;
    private String dailyTime;
    private String intervalMinutesText;
    private YieldMode yieldMode;
    private Button folderButton;
    private Component feedback;
    private boolean feedbackError;

    RefreshCacheEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            TaskFolderListResponse folders, String revision, TaskDefinition editing,
            TaskSchedule currentSchedule) {
        super(parent, label("task_type.refresh_cache"));
        this.context = context;
        this.directory = directory;
        this.folders = folders;
        this.revision = revision;
        this.editing = editing;
        if (editing == null) {
            this.name = "刷新缓存";
            this.folderId = null;
            this.targetRefs = new ArrayList<>();
            this.scheduleMode = TaskSchedule.Mode.MANUAL;
            this.dailyTime = "04:00";
            this.intervalMinutesText = "60";
            this.yieldMode = YieldMode.IMMEDIATE;
        } else {
            this.name = editing.name();
            this.folderId = editing.folderId();
            var params = editing.steps().getFirst().parameters();
            smart = Boolean.parseBoolean(params.get("smartRefresh"));
            var refs = TaskEditorData.parseStringList(params.get("targetRefs"));
            if (refs.isEmpty() && params.containsKey("targetRef")) {
                refs = List.of(params.get("targetRef"));
            }
            this.targetRefs = new ArrayList<>(refs);
            if (currentSchedule == null || currentSchedule.mode() == null) {
                this.scheduleMode = TaskSchedule.Mode.MANUAL;
                this.dailyTime = "04:00";
                this.intervalMinutesText = "60";
            } else {
                this.scheduleMode = currentSchedule.mode();
                this.dailyTime = currentSchedule.time() == null ? "04:00" : currentSchedule.time();
                this.intervalMinutesText = currentSchedule.intervalMinutes() == null
                        ? "60" : Integer.toString(currentSchedule.intervalMinutes());
            }
            this.yieldMode = editing.cleanupPolicy() != null
                    && editing.cleanupPolicy().yieldMode() != null
                    ? editing.cleanupPolicy().yieldMode() : YieldMode.IMMEDIATE;
        }
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int fx = left + 82;
        int fw = Math.min(300, panelWidth() - 86);
        int y = SUB_CONTENT_Y + 4;

        addInput(label("name"), fx, y, fw, name, v -> name = v);
        y += ROW + 2;

        folderButton = addButton(folderLabel(), fx, y, 146, this::cycleFolder);
        addButton(Component.literal("让位: " + yieldLabel(yieldMode)), fx + 150, y, 150, () -> {
            var values = YieldMode.values();
            yieldMode = values[(yieldMode.ordinal() + 1) % values.length];
            rebuildWidgets();
        });
        y += ROW + 2;

        addButton(Component.literal("刷新选区: "
                + TaskEditorData.summarizeRefs(directory, targetRefs)),
                fx, y, fw - 82, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.REGION, Kind.CATEGORY_ZONE, Kind.FOLDER),
                        targetRefs, picked -> targetRefs = new ArrayList<>(picked))));
        addButton(Component.literal(smart ? "自适应缓存" : "全量刷新"), fx + fw - 78, y, 78, () -> {
            smart = !smart;
            rebuildWidgets();
        });
        y += ROW + 4;

        addButton(Component.literal("定时模式: " + scheduleLabel(scheduleMode)), fx, y, 146, () -> {
            var values = TaskSchedule.Mode.values();
            scheduleMode = values[(scheduleMode.ordinal() + 1) % values.length];
            rebuildWidgets();
        });
        if (scheduleMode == TaskSchedule.Mode.DAILY) {
            addInput(Component.literal("HH:mm"), fx + 150, y, 150, dailyTime,
                    v -> dailyTime = v);
        } else if (scheduleMode == TaskSchedule.Mode.INTERVAL) {
            addInput(Component.literal("间隔分钟"), fx + 150, y, 150, intervalMinutesText,
                    v -> intervalMinutesText = v);
        }

        addButton(label("save"), left, footerY(), 80, this::save);
        addButton(Component.translatable("gui.cancel"), left + 84, footerY(), 80, this::onClose);
    }

    private Component folderLabel() {
        String label = "无文件夹";
        if (folderId != null && folders != null) {
            for (var f : folders.folders()) {
                if (f.id().equals(folderId)) {
                    label = f.name();
                    break;
                }
            }
        }
        return Component.literal("文件夹: " + label);
    }

    private void cycleFolder() {
        var list = folders == null ? List.<dev.stowling.v2.model.TaskFolderDefinition>of()
                : folders.folders();
        if (list.isEmpty()) {
            folderId = null;
        } else if (folderId == null) {
            folderId = list.getFirst().id();
        } else {
            int idx = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id().equals(folderId)) {
                    idx = i;
                    break;
                }
            }
            folderId = (idx < 0 || idx + 1 >= list.size()) ? null : list.get(idx + 1).id();
        }
        if (folderButton != null) {
            folderButton.setMessage(folderLabel());
        }
    }

    static String scheduleLabel(TaskSchedule.Mode mode) {
        return switch (mode) {
            case MANUAL -> "手动";
            case DAILY -> "每日定时";
            case INTERVAL -> "间隔定时";
        };
    }

    static String yieldLabel(YieldMode mode) {
        return switch (mode) {
            case IMMEDIATE -> "随时让位";
            case STAGE -> "阶段让位";
            case NEVER -> "不可中断";
        };
    }

    private void save() {
        var controls = context.controls();
        String trimmed = name == null ? "" : name.strip();
        if (controls == null || trimmed.isEmpty()) {
            feedback = label("name_required");
            feedbackError = true;
            return;
        }
        if (targetRefs.isEmpty()) {
            feedback = label("pick_location_required");
            feedbackError = true;
            return;
        }
        TaskSchedule schedule;
        if (scheduleMode == TaskSchedule.Mode.DAILY) {
            schedule = new TaskSchedule(TaskSchedule.Mode.DAILY, dailyTime.strip(),
                    ZoneId.systemDefault().getId(), null, null);
        } else if (scheduleMode == TaskSchedule.Mode.INTERVAL) {
            try {
                int mins = Integer.parseInt(intervalMinutesText.strip());
                if (mins < 1) {
                    feedback = label("invalid_number");
                    feedbackError = true;
                    return;
                }
                schedule = new TaskSchedule(TaskSchedule.Mode.INTERVAL, null, null, mins, null);
            } catch (NumberFormatException error) {
                feedback = label("invalid_number");
                feedbackError = true;
                return;
            }
        } else {
            schedule = new TaskSchedule(TaskSchedule.Mode.MANUAL, null, null, null, null);
        }

        Map<String, String> params = new LinkedHashMap<>();
        if (smart) params.put("smartRefresh", "true");
        params.put("targetRefs", TaskEditorData.toJsonStringList(targetRefs));
        String stepId = editing != null && !editing.steps().isEmpty()
                && editing.steps().getFirst().id() != null
                ? editing.steps().getFirst().id().toString() : null;
        var steps = List.of(new TaskStepRequest(stepId, "REFRESH_CONTAINER_CACHE", params));
        var oldCleanup = editing == null ? null : editing.cleanupPolicy();
        var cleanup = new TaskCleanupPolicy(
                oldCleanup == null ? null : oldCleanup.destinationRef(),
                oldCleanup == null ? TaskResumeMode.RESTART : oldCleanup.resumeMode(),
                oldCleanup == null ? List.of() : oldCleanup.emptyBoxRefs(),
                oldCleanup == null ? null : oldCleanup.packingPositionRef(),
                oldCleanup == null ? null : oldCleanup.emptyBoxWarehouse(),
                oldCleanup == null ? null : oldCleanup.storageExperiments(),
                yieldMode);
        feedback = label("saving");
        feedbackError = false;
        CompletableFuture.runAsync(() -> {
            if (editing == null) {
                controls.createTask(new TaskRequest(trimmed, TaskPriority.NORMAL, false, steps,
                        null, null, false, false, folderId, cleanup, schedule));
            } else {
                controls.updateTask(editing.id(), new TaskUpdateRequest(
                        revision, trimmed, editing.priority(), editing.repeatWhenIdle(), steps,
                        editing.interruptionMode(), editing.interruptionTaskRef(),
                        editing.defaultInterruptionFlow(), editing.requeueAfterInterruption(),
                        folderId, cleanup, schedule));
            }
        }).whenComplete((ok, failure) -> minecraft.execute(() -> {
            if (failure == null) {
                context.open(minecraft, ConsoleSection.TASKS);
            } else {
                Throwable cause = failure instanceof CompletionException
                        && failure.getCause() != null ? failure.getCause() : failure;
                feedback = Component.literal(cause != null && cause.getMessage() != null
                        ? cause.getMessage() : label("action_failed").getString());
                feedbackError = true;
            }
        }));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        int left = panelLeft();
        int ry = SUB_CONTENT_Y + 10;
        graphics.text(font, label("name"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, label("folder"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("刷新目标"), left, ry, 0xFFDDDDDD);
        ry += ROW + 4;
        graphics.text(font, Component.literal("定时计划"), left, ry, 0xFFDDDDDD);
        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
