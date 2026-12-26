package dev.stowling.client.menu;

import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.v2.control.TaskFolderListResponse;
import dev.stowling.v2.control.TaskRequest;
import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.TaskUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class MoveTaskEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final TaskFolderListResponse folders;
    private final String revision;
    private final TaskDefinition editing;
    private String name;
    private UUID folderId;
    private boolean manualMode;
    private String targetRef;
    private String xText;
    private String yText;
    private String zText;
    private boolean interactWithTarget;
    private EditBox xBox;
    private EditBox yBox;
    private EditBox zBox;
    private Button folderButton;
    private Component feedback;
    private boolean feedbackError;

    MoveTaskEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            TaskFolderListResponse folders, String revision, TaskDefinition editing) {
        super(parent, label("task_type.move"));
        this.context = context;
        this.directory = directory;
        this.folders = folders;
        this.revision = revision;
        this.editing = editing;
        if (editing == null) {
            this.name = "";
            this.folderId = null;
            this.manualMode = false;
            this.targetRef = "";
            this.xText = "0";
            this.yText = "64";
            this.zText = "0";
            this.interactWithTarget = false;
        } else {
            this.name = editing.name();
            this.folderId = editing.folderId();
            var params = editing.steps().getFirst().parameters();
            String ref = params.getOrDefault("targetRef", "");
            if (ref.isBlank() && params.containsKey("coordinateId")) {
                ref = "coordinate:" + params.get("coordinateId");
            }
            this.targetRef = ref;
            this.manualMode = ref.isBlank() && params.containsKey("x");
            this.xText = params.getOrDefault("x", "0");
            this.yText = params.getOrDefault("y", "64");
            this.zText = params.getOrDefault("z", "0");
            this.interactWithTarget = "true".equalsIgnoreCase(params.get("interactWithTarget"));
        }
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int fx = left + 82;
        int fw = Math.min(280, panelWidth() - 86);
        int y = SUB_CONTENT_Y + 4;

        addInput(label("name"), fx, y, fw, name, v -> name = v);
        y += ROW + 2;

        folderButton = addButton(folderLabel(), fx, y, 136, this::cycleFolder);
        addButton(Component.literal(manualMode ? "方式: 手动坐标" : "方式: 已保存坐标"),
                fx + 140, y, 140, () -> {
                    manualMode = !manualMode;
                    rebuildWidgets();
                });
        y += ROW + 4;

        if (!manualMode) {
            addButton(Component.literal("目标: "
                    + TaskEditorData.resolveRefLabel(directory, targetRef)),
                    fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                            this, label("pick_location"), directory,
                            EnumSet.of(Kind.COORDINATE), targetRef, false,
                            picked -> targetRef = picked)));
            y += ROW + 2;
            addToggle(label("move_interact"), fx, y, 160, interactWithTarget,
                    v -> interactWithTarget = v);
        } else {
            int cw = 80;
            xBox = addCoordinateInput(Component.literal("X"), fx, y, cw, xText, v -> xText = v,
                    parsed -> setCoords(parsed[0], parsed[1], parsed[2]));
            yBox = addCoordinateInput(Component.literal("Y"), fx + cw + 6, y, cw, yText,
                    v -> yText = v, parsed -> setCoords(parsed[0], parsed[1], parsed[2]));
            zBox = addCoordinateInput(Component.literal("Z"), fx + (cw + 6) * 2, y, cw, zText,
                    v -> zText = v, parsed -> setCoords(parsed[0], parsed[1], parsed[2]));
            y += ROW + 2;
            addButton(label("fill_feet"), fx, y, 64, this::fillFeet);
            addButton(label("fill_crosshair"), fx + 68, y, 64, this::fillCrosshair);
            addButton(label("paste_f3i"), fx + 136, y, 76, this::pasteF3I);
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

    private void fillFeet() {
        var pos = MenuItems.playerFeet(minecraft);
        if (pos != null) {
            setCoords(pos.getX(), pos.getY(), pos.getZ());
        }
    }

    private void fillCrosshair() {
        var pos = MenuItems.crosshairBlock(minecraft);
        if (pos == null) {
            feedback = label("no_crosshair_block");
            feedbackError = true;
            return;
        }
        setCoords(pos.getX(), pos.getY(), pos.getZ());
    }

    private void pasteF3I() {
        int[] parsed = MenuItems.parseCoordinateTriple(minecraft.keyboardHandler.getClipboard());
        if (parsed == null) {
            feedback = label("invalid_clipboard_coords");
            feedbackError = true;
            return;
        }
        setCoords(parsed[0], parsed[1], parsed[2]);
    }

    private void setCoords(int x, int y, int z) {
        xText = Integer.toString(x);
        yText = Integer.toString(y);
        zText = Integer.toString(z);
        if (xBox != null) {
            xBox.setValue(xText);
        }
        if (yBox != null) {
            yBox.setValue(yText);
        }
        if (zBox != null) {
            zBox.setValue(zText);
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
        Map<String, String> params = new LinkedHashMap<>();
        if (manualMode) {
            try {
                params.put("x", Integer.toString(Integer.parseInt(xText.strip())));
                params.put("y", Integer.toString(Integer.parseInt(yText.strip())));
                params.put("z", Integer.toString(Integer.parseInt(zText.strip())));
            } catch (NumberFormatException error) {
                feedback = label("invalid_number");
                feedbackError = true;
                return;
            }
        } else {
            if (targetRef == null || targetRef.isBlank()) {
                feedback = label("pick_location_required");
                feedbackError = true;
                return;
            }
            params.put("targetRef", targetRef);
            if (interactWithTarget) {
                params.put("interactWithTarget", "true");
            }
        }
        String stepId = editing != null && !editing.steps().isEmpty()
                && editing.steps().getFirst().id() != null
                ? editing.steps().getFirst().id().toString() : null;
        var steps = List.of(new TaskStepRequest(stepId, "MOVE_TO_COORDINATE", params));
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
        ry += ROW + 4;
        graphics.text(font, Component.literal("目标位置"), left, ry, 0xFFDDDDDD);
        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
