package dev.stowling.client.menu;

import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.v2.control.TaskFolderListResponse;
import dev.stowling.v2.control.TaskRequest;
import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.TaskUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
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

final class OrganizeZonesEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final TaskFolderListResponse folders;
    private final String revision;
    private final TaskDefinition editing;
    private String name;
    private UUID folderId;
    private boolean allZones;
    private List<String> targetRefs;
    private boolean cachedOnly;
    private String overflowRef;
    private String emptyBoxRef;
    private Button folderButton;
    private Component feedback;
    private boolean feedbackError;

    OrganizeZonesEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            TaskFolderListResponse folders, String revision, TaskDefinition editing) {
        super(parent, label("task_type.organize_zones"));
        this.context = context;
        this.directory = directory;
        this.folders = folders;
        this.revision = revision;
        this.editing = editing;
        if (editing == null) {
            this.name = "整理分类区";
            this.folderId = null;
            this.allZones = true;
            this.targetRefs = new ArrayList<>();
            this.cachedOnly = true;
            this.overflowRef = "";
            this.emptyBoxRef = "";
        } else {
            this.name = editing.name();
            this.folderId = editing.folderId();
            var params = editing.steps().getFirst().parameters();
            this.allZones = "true".equalsIgnoreCase(params.get("allZones"));
            this.targetRefs = new ArrayList<>(
                    TaskEditorData.parseStringList(params.get("targetRefs")));
            this.cachedOnly = "true".equalsIgnoreCase(params.get("cachedOnly"));
            this.overflowRef = params.getOrDefault("overflowRef", "");
            this.emptyBoxRef = params.getOrDefault("emptyBoxRef", "");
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
        addToggle(label("org_cached_only"), fx + 150, y, 150, cachedOnly, v -> cachedOnly = v);
        y += ROW + 2;

        addToggle(label("org_all_zones"), fx, y, 146, allZones, v -> {
            allZones = v;
            rebuildWidgets();
        });
        if (!allZones) {
            addButton(Component.literal("目标: "
                    + TaskEditorData.summarizeRefs(directory, targetRefs)),
                    fx + 150, y, 150, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                            this, label("pick_location"), directory,
                            EnumSet.of(Kind.CATEGORY_ZONE, Kind.FOLDER),
                            targetRefs, picked -> targetRefs = new ArrayList<>(picked))));
        }
        y += ROW + 4;

        addButton(Component.literal("溢出区(选填): "
                + TaskEditorData.resolveRefLabel(directory, overflowRef)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION, Kind.WAREHOUSE),
                        overflowRef, true, picked -> overflowRef = picked)));
        y += ROW + 2;

        addButton(Component.literal("空盒库(选填): "
                + TaskEditorData.resolveRefLabel(directory, emptyBoxRef)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION, Kind.WAREHOUSE),
                        emptyBoxRef, true, picked -> emptyBoxRef = picked)));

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

    private void save() {
        var controls = context.controls();
        String trimmed = name == null ? "" : name.strip();
        if (controls == null || trimmed.isEmpty()) {
            feedback = label("name_required");
            feedbackError = true;
            return;
        }
        if (!allZones && targetRefs.isEmpty()) {
            feedback = label("pick_location_required");
            feedbackError = true;
            return;
        }
        if (!overflowRef.isBlank() && overflowRef.equals(emptyBoxRef)) {
            feedback = label("org_same_overflow_empty");
            feedbackError = true;
            return;
        }
        Map<String, String> params = new LinkedHashMap<>();
        if (allZones) {
            params.put("allZones", "true");
        } else {
            params.put("targetRefs", TaskEditorData.toJsonStringList(targetRefs));
        }
        params.put("cachedOnly", Boolean.toString(cachedOnly));
        if (!overflowRef.isBlank()) {
            params.put("overflowRef", overflowRef);
        }
        if (!emptyBoxRef.isBlank()) {
            params.put("emptyBoxRef", emptyBoxRef);
        }
        String stepId = editing != null && !editing.steps().isEmpty()
                && editing.steps().getFirst().id() != null
                ? editing.steps().getFirst().id().toString() : null;
        var steps = List.of(new TaskStepRequest(stepId, "ORGANIZE_CATEGORY_ZONES", params));
        feedback = label("saving");
        feedbackError = false;
        CompletableFuture.runAsync(() -> {
            if (editing == null) {
                controls.createTask(new TaskRequest(trimmed, TaskPriority.NORMAL, false, steps,
                        null, null, false, false, folderId, null, null));
            } else {
                controls.updateTask(editing.id(), new TaskUpdateRequest(
                        revision, trimmed, editing.priority(), editing.repeatWhenIdle(), steps,
                        editing.interruptionMode(), editing.interruptionTaskRef(),
                        editing.defaultInterruptionFlow(), editing.requeueAfterInterruption(),
                        folderId, editing.cleanupPolicy(), null));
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
        graphics.text(font, Component.literal("整理范围"), left, ry, 0xFFDDDDDD);
        ry += ROW + 4;
        graphics.text(font, Component.literal("溢出位置"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("空盒仓库"), left, ry, 0xFFDDDDDD);
        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
