package dev.stowling.client.menu;

import dev.stowling.v2.control.TaskFolderListResponse;
import dev.stowling.v2.control.TaskUpdateRequest;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class GenericTaskEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final TaskFolderListResponse folders;
    private final String revision;
    private final TaskDefinition editing;
    private String name;
    private UUID folderId;
    private TaskPriority priority;
    private boolean repeatWhenIdle;
    private Button folderButton;
    private Component feedback;
    private boolean feedbackError;

    GenericTaskEditorScreen(Screen parent, MenuContext context, TaskFolderListResponse folders,
            String revision, TaskDefinition editing) {
        super(parent, Component.literal(editing.name()));
        this.context = context;
        this.folders = folders;
        this.revision = revision;
        this.editing = editing;
        this.name = editing.name();
        this.folderId = editing.folderId();
        this.priority = editing.priority() == null ? TaskPriority.NORMAL : editing.priority();
        this.repeatWhenIdle = editing.repeatWhenIdle();
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int totalW = panelWidth();
        int y = SUB_CONTENT_Y + 2;
        addInput(label("name"), left, y, Math.min(260, totalW), name, v -> name = v);
        y += ROW + 2;
        folderButton = addButton(folderLabel(), left, y, 128, this::cycleFolder);
        addButton(Component.literal("优先级: " + priority), left + 132, y, 128, () -> {
            var values = TaskPriority.values();
            priority = values[(priority.ordinal() + 1) % values.length];
            rebuildWidgets();
        });
        addToggle(label("repeat_idle"), left + 264, y, 120, repeatWhenIdle,
                v -> repeatWhenIdle = v);
        y += ROW + 8;

        var contents = LinearLayout.vertical().spacing(3);
        int rowWidth = totalW - 12;
        contents.addChild(new MultiLineTextWidget(
                Component.literal("步骤列表（保存时原样保留全部步骤参数）："), font)
                .setMaxWidth(rowWidth));
        for (int i = 0; i < editing.steps().size(); i++) {
            var step = editing.steps().get(i);
            String text = (i + 1) + ". [" + step.kind() + "] "
                    + (step.moduleId() == null ? "-" : step.moduleId());
            contents.addChild(new MultiLineTextWidget(Component.literal(text), font)
                    .setMaxWidth(rowWidth));
        }
        addList(contents, left, y, footerY() - y - 8);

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
        var steps = TaskEditorData.toStepRequests(editing.steps(), true);
        feedback = label("saving");
        feedbackError = false;
        CompletableFuture.runAsync(() -> controls.updateTask(editing.id(), new TaskUpdateRequest(
                revision, trimmed, priority, repeatWhenIdle, steps,
                editing.interruptionMode(), editing.interruptionTaskRef(),
                editing.defaultInterruptionFlow(), editing.requeueAfterInterruption(),
                folderId, editing.cleanupPolicy(), null)))
                .whenComplete((ok, failure) -> minecraft.execute(() -> {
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
