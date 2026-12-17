package dev.stowling.client.menu;

import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.client.menu.TaskEditorData.RestockSource;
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
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class CraftRestockEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final TaskFolderListResponse folders;
    private final String revision;
    private final TaskDefinition editing;
    private String name;
    private UUID folderId;
    private List<String> targetRefs;
    private List<String> sourceRefs;
    private String emptyBoxSourceRef;
    private boolean areaWorkMode;
    private String workAreaRef;
    private String craftingTableRef;
    private String stonecutterRef;
    private String boxPlacementAreaRef;
    private String overflowRef;
    private String maxBoxesText;
    private String totalBoxesText;
    private String refreshMinutesText;
    private boolean continuous;
    private String stagesText;
    private TaskSchedule.Mode scheduleMode;
    private String scheduleParam;
    private YieldMode yieldMode;
    private Component feedback;
    private boolean feedbackError;

    CraftRestockEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            TaskFolderListResponse folders, String revision, TaskDefinition editing,
            TaskSchedule currentSchedule) {
        super(parent, label("task_type.craft_restock"));
        this.context = context;
        this.directory = directory;
        this.folders = folders;
        this.revision = revision;
        this.editing = editing;
        if (editing == null) {
            this.name = "自动合成补货";
            this.folderId = null;
            this.targetRefs = new ArrayList<>();
            this.sourceRefs = new ArrayList<>();
            this.emptyBoxSourceRef = "";
            this.areaWorkMode = true;
            this.workAreaRef = "";
            this.craftingTableRef = "";
            this.stonecutterRef = "";
            this.boxPlacementAreaRef = "";
            this.overflowRef = "";
            this.maxBoxesText = "3";
            this.totalBoxesText = "9";
            this.refreshMinutesText = "30";
            this.continuous = false;
            this.stagesText = "";
            this.scheduleMode = TaskSchedule.Mode.MANUAL;
            this.scheduleParam = "60";
            this.yieldMode = YieldMode.STAGE;
        } else {
            this.name = editing.name();
            this.folderId = editing.folderId();
            var params = editing.steps().getFirst().parameters();
            this.targetRefs = new ArrayList<>(
                    TaskEditorData.parseStringList(params.get("targetRefs")));
            this.sourceRefs = new ArrayList<>();
            for (var src : TaskEditorData.parseRestockSources(params.get("sources"))) {
                if (src.ref() != null && !src.ref().isBlank()) {
                    this.sourceRefs.add(src.ref());
                }
            }
            this.emptyBoxSourceRef = params.getOrDefault("emptyBoxSourceRef", "");
            this.workAreaRef = params.getOrDefault("workAreaRef", "");
            this.craftingTableRef = params.getOrDefault("craftingTableRef", "");
            this.stonecutterRef = params.getOrDefault("stonecutterRef", "");
            this.areaWorkMode = !workAreaRef.isBlank()
                    || (craftingTableRef.isBlank() && stonecutterRef.isBlank());
            this.boxPlacementAreaRef = params.getOrDefault("boxPlacementAreaRef", "");
            this.overflowRef = params.getOrDefault("overflowRef", "");
            this.maxBoxesText = params.getOrDefault("maxBoxes", "3");
            this.totalBoxesText = params.getOrDefault("totalBoxes", "9");
            this.refreshMinutesText = params.getOrDefault("refreshMinutes", "30");
            this.continuous = "true".equalsIgnoreCase(params.get("continuous"));
            var stages = TaskEditorData.parseIntList(params.get("boxStages"));
            this.stagesText = stages.isEmpty() ? ""
                    : String.join(",", stages.stream().map(String::valueOf).toList());
            if (currentSchedule == null || currentSchedule.mode() == null) {
                this.scheduleMode = TaskSchedule.Mode.MANUAL;
                this.scheduleParam = "60";
            } else {
                this.scheduleMode = currentSchedule.mode();
                this.scheduleParam = scheduleMode == TaskSchedule.Mode.DAILY
                        ? (currentSchedule.time() == null ? "04:00" : currentSchedule.time())
                        : (currentSchedule.intervalMinutes() == null
                                ? "60" : Integer.toString(currentSchedule.intervalMinutes()));
            }
            this.yieldMode = editing.cleanupPolicy() != null
                    && editing.cleanupPolicy().yieldMode() != null
                    ? editing.cleanupPolicy().yieldMode() : YieldMode.STAGE;
        }
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int totalW = panelWidth();
        int half = (totalW - 4) / 2;
        int y = SUB_CONTENT_Y;

        addInput(label("name"), left, y, half, name, v -> name = v);
        addButton(Component.literal("让位: "
                + RefreshCacheEditorScreen.yieldLabel(yieldMode)),
                left + half + 4, y, half, () -> {
                    yieldMode = yieldMode == YieldMode.NEVER ? YieldMode.STAGE : YieldMode.NEVER;
                    rebuildWidgets();
                });
        y += ROW + 2;

        addButton(Component.literal("补货目标: "
                + TaskEditorData.summarizeRefs(directory, targetRefs)),
                left, y, half, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.CATEGORY_ZONE, Kind.FOLDER), targetRefs,
                        picked -> targetRefs = new ArrayList<>(picked))));
        addButton(Component.literal("原料来源: "
                + TaskEditorData.summarizeRefs(directory, sourceRefs)),
                left + half + 4, y, half, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION, Kind.CATEGORY_ZONE,
                                Kind.WAREHOUSE, Kind.FOLDER),
                        sourceRefs, picked -> sourceRefs = new ArrayList<>(picked))));
        y += ROW + 2;

        addButton(Component.literal("空盒来源: "
                + TaskEditorData.resolveRefLabel(directory, emptyBoxSourceRef)),
                left, y, half, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION), emptyBoxSourceRef, false,
                        picked -> emptyBoxSourceRef = picked)));
        addButton(Component.literal("溢出(选填): "
                + TaskEditorData.resolveRefLabel(directory, overflowRef)),
                left + half + 4, y, half, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION, Kind.WAREHOUSE), overflowRef,
                        true, picked -> overflowRef = picked)));
        y += ROW + 2;

        addButton(Component.literal(areaWorkMode ? "工位: 工作区" : "工位: 单独指定"),
                left, y, 108, () -> {
                    areaWorkMode = !areaWorkMode;
                    rebuildWidgets();
                });
        if (areaWorkMode) {
            addButton(Component.literal("工作区: "
                    + TaskEditorData.resolveRefLabel(directory, workAreaRef)),
                    left + 112, y, totalW - 112, () -> minecraft.gui.setScreen(
                            ResourcePickerScreen.single(this, label("pick_location"), directory,
                                    EnumSet.of(Kind.REGION), workAreaRef, false,
                                    picked -> workAreaRef = picked)));
        } else {
            int sw = (totalW - 116) / 2;
            addButton(Component.literal("工作台: "
                    + TaskEditorData.resolveRefLabel(directory, craftingTableRef)),
                    left + 112, y, sw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                            this, label("pick_location"), directory,
                            EnumSet.of(Kind.COORDINATE), craftingTableRef, true,
                            picked -> craftingTableRef = picked)));
            addButton(Component.literal("切石机: "
                    + TaskEditorData.resolveRefLabel(directory, stonecutterRef)),
                    left + 116 + sw, y, sw, () -> minecraft.gui.setScreen(
                            ResourcePickerScreen.single(this, label("pick_location"), directory,
                                    EnumSet.of(Kind.COORDINATE), stonecutterRef, true,
                                    picked -> stonecutterRef = picked)));
        }
        y += ROW + 2;

        addButton(Component.literal("放盒区(选填): "
                + TaskEditorData.resolveRefLabel(directory, boxPlacementAreaRef)),
                left, y, half, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.REGION), boxPlacementAreaRef, true,
                        picked -> boxPlacementAreaRef = picked)));
        addToggle(label("restock_continuous"), left + half + 4, y, half, continuous,
                v -> continuous = v);
        y += ROW + 2;

        int numW = 68;
        addInput(Component.literal("单种盒"), left, y, numW, maxBoxesText, v -> maxBoxesText = v);
        addInput(Component.literal("总盒数"), left + numW + 4, y, numW, totalBoxesText,
                v -> totalBoxesText = v);
        addInput(Component.literal("刷新分"), left + (numW + 4) * 2, y, numW, refreshMinutesText,
                v -> refreshMinutesText = v);
        addInput(Component.literal("分阶段(如9,18)"), left + (numW + 4) * 3, y,
                Math.max(80, totalW - (numW + 4) * 3), stagesText, v -> stagesText = v);
        y += ROW + 2;

        addButton(Component.literal("定时: "
                + RefreshCacheEditorScreen.scheduleLabel(scheduleMode)), left, y, 120, () -> {
                    var values = TaskSchedule.Mode.values();
                    scheduleMode = values[(scheduleMode.ordinal() + 1) % values.length];
                    if (scheduleMode == TaskSchedule.Mode.DAILY
                            && !scheduleParam.contains(":")) {
                        scheduleParam = "04:00";
                    } else if (scheduleMode == TaskSchedule.Mode.INTERVAL
                            && scheduleParam.contains(":")) {
                        scheduleParam = "60";
                    }
                    rebuildWidgets();
                });
        if (scheduleMode != TaskSchedule.Mode.MANUAL) {
            addInput(Component.literal(scheduleMode == TaskSchedule.Mode.DAILY ? "HH:mm" : "分钟"),
                    left + 124, y, 110, scheduleParam, v -> scheduleParam = v);
        }

        addButton(label("save"), left, footerY(), 80, this::save);
        addButton(Component.translatable("gui.cancel"), left + 84, footerY(), 80, this::onClose);
    }

    private void save() {
        var controls = context.controls();
        String trimmed = name == null ? "" : name.strip();
        if (controls == null || trimmed.isEmpty()) {
            feedback = label("name_required");
            feedbackError = true;
            return;
        }
        if (targetRefs.isEmpty() || sourceRefs.isEmpty() || emptyBoxSourceRef.isBlank()) {
            feedback = label("pick_location_required");
            feedbackError = true;
            return;
        }
        int maxBoxes;
        int totalBoxes;
        int refreshMinutes;
        try {
            maxBoxes = Integer.parseInt(maxBoxesText.strip());
            totalBoxes = Integer.parseInt(totalBoxesText.strip());
            refreshMinutes = Integer.parseInt(refreshMinutesText.strip());
        } catch (NumberFormatException error) {
            feedback = label("invalid_number");
            feedbackError = true;
            return;
        }
        List<Integer> stages = new ArrayList<>();
        if (!stagesText.isBlank()) {
            for (String part : stagesText.split("[,，\\s]+")) {
                if (part.isBlank()) {
                    continue;
                }
                try {
                    stages.add(Integer.parseInt(part.strip()));
                } catch (NumberFormatException error) {
                    feedback = label("invalid_number");
                    feedbackError = true;
                    return;
                }
            }
        }
        TaskSchedule schedule;
        if (scheduleMode == TaskSchedule.Mode.DAILY) {
            schedule = new TaskSchedule(TaskSchedule.Mode.DAILY, scheduleParam.strip(),
                    ZoneId.systemDefault().getId(), null, null);
        } else if (scheduleMode == TaskSchedule.Mode.INTERVAL) {
            try {
                schedule = new TaskSchedule(TaskSchedule.Mode.INTERVAL, null, null,
                        Integer.parseInt(scheduleParam.strip()), null);
            } catch (NumberFormatException error) {
                feedback = label("invalid_number");
                feedbackError = true;
                return;
            }
        } else {
            schedule = new TaskSchedule(TaskSchedule.Mode.MANUAL, null, null, null, null);
        }

        Map<String, String> params = new LinkedHashMap<>();
        params.put("targetRefs", TaskEditorData.toJsonStringList(targetRefs));
        List<RestockSource> sources = sourceRefs.stream()
                .map(ref -> new RestockSource(TaskEditorData.restockKindForRef(ref), ref))
                .toList();
        params.put("sources", TaskEditorData.toJsonRestockSources(sources));
        params.put("emptyBoxSourceRef", emptyBoxSourceRef);
        if (areaWorkMode) {
            if (workAreaRef.isBlank()) {
                feedback = label("pick_location_required");
                feedbackError = true;
                return;
            }
            params.put("workAreaRef", workAreaRef);
        } else {
            if (craftingTableRef.isBlank() && stonecutterRef.isBlank()) {
                feedback = label("pick_location_required");
                feedbackError = true;
                return;
            }
            if (!craftingTableRef.isBlank()) {
                params.put("craftingTableRef", craftingTableRef);
            }
            if (!stonecutterRef.isBlank()) {
                params.put("stonecutterRef", stonecutterRef);
            }
        }
        if (!boxPlacementAreaRef.isBlank()) {
            params.put("boxPlacementAreaRef", boxPlacementAreaRef);
        }
        if (!overflowRef.isBlank()) {
            params.put("overflowRef", overflowRef);
        }
        params.put("maxBoxes", Integer.toString(maxBoxes));
        params.put("totalBoxes", Integer.toString(totalBoxes));
        params.put("refreshMinutes", Integer.toString(refreshMinutes));
        params.put("continuous", Boolean.toString(continuous));
        if (!stages.isEmpty()) {
            params.put("boxStages", TaskEditorData.toJsonIntList(stages));
        }

        var oldCleanup = editing == null ? null : editing.cleanupPolicy();
        var cleanup = new TaskCleanupPolicy(
                oldCleanup == null ? null : oldCleanup.destinationRef(),
                TaskResumeMode.CONTINUE,
                oldCleanup == null ? List.of() : oldCleanup.emptyBoxRefs(),
                oldCleanup == null ? null : oldCleanup.packingPositionRef(),
                oldCleanup == null ? null : oldCleanup.emptyBoxWarehouse(),
                oldCleanup == null ? null : oldCleanup.storageExperiments(),
                yieldMode);
        String stepId = editing != null && !editing.steps().isEmpty()
                && editing.steps().getFirst().id() != null
                ? editing.steps().getFirst().id().toString() : null;
        var steps = List.of(new TaskStepRequest(stepId, "AUTO_CRAFT_RESTOCK", params));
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
        if (feedback != null) {
            graphics.text(font, feedback, panelLeft() + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
