package dev.stowling.client.menu;

import dev.stowling.v2.control.RevisionRequest;
import dev.stowling.v2.control.TaskFolderListResponse;
import dev.stowling.v2.control.TaskFolderRequest;
import dev.stowling.v2.control.TaskFolderUpdateRequest;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class TaskFoldersScreen extends MenuScreen {
    private static final int LIST_Y = SUB_CONTENT_Y + ROW + 8;
    private final MenuContext context;
    private TaskFolderListResponse data;
    private String nameInput = "";
    private UUID renamingId;
    private EditBox inputBox;
    private AbstractScrollArea list;
    private Component notice;
    private Component feedback;
    private boolean feedbackError;

    TaskFoldersScreen(Screen parent, MenuContext context) {
        super(parent, label("task_folders"));
        this.context = context;
    }

    @Override
    protected void init() {
        int left = panelLeft();
        inputBox = addInput(label("folder_name_hint"), left, SUB_CONTENT_Y + 2, 180,
                nameInput, v -> nameInput = v);
        addButton(label(renamingId == null ? "add_folder" : "rename_folder"),
                left + 184, SUB_CONTENT_Y + 2, 76, this::saveFolder);
        addButton(Component.translatable("gui.back"), left, footerY(), 84, this::onClose);
        if (data == null) {
            notice = label("loading");
            reload();
        } else {
            showList();
        }
    }

    private void reload() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        CompletableFuture.supplyAsync(controls::taskFolders)
                .whenComplete((res, failure) -> minecraft.execute(() -> {
                    if (failure == null && res != null) {
                        data = res;
                        showList();
                    } else {
                        notice = label("load_failed");
                    }
                }));
    }

    private void showList() {
        if (list != null) {
            removeWidget(list);
            list = null;
        }
        var folders = data == null ? java.util.List.<dev.stowling.v2.model
                .TaskFolderDefinition>of() : data.folders();
        if (folders.isEmpty()) {
            notice = label("empty.task_folders");
            return;
        }
        notice = null;
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(4);
        for (var folder : folders) {
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            line.addChild(button(label("rename"), 44, () -> {
                renamingId = folder.id();
                nameInput = folder.name();
                rebuildWidgets();
            }));
            line.addChild(button(label("delete"), 44,
                    () -> deleteFolder(folder.id(), folder.name())));
            line.addChild(new MultiLineTextWidget(Component.literal(folder.name()), font)
                    .setMaxWidth(Math.max(80, rowWidth - 100)));
        }
        var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
        layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
    }

    private void saveFolder() {
        var controls = context.controls();
        String trimmed = nameInput == null ? "" : nameInput.strip();
        if (controls == null || trimmed.isEmpty()) {
            setFeedback(label("name_required"), true);
            return;
        }
        UUID id = renamingId;
        String rev = data == null ? "" : data.revision();
        setFeedback(label("saving"), false);
        CompletableFuture.supplyAsync(() -> id == null
                ? controls.createTaskFolder(new TaskFolderRequest(trimmed))
                : controls.updateTaskFolder(id, new TaskFolderUpdateRequest(rev, trimmed)))
                .whenComplete((res, failure) -> minecraft.execute(() -> {
                    if (failure == null && res != null) {
                        data = res;
                        renamingId = null;
                        nameInput = "";
                        if (inputBox != null) {
                            inputBox.setValue("");
                        }
                        setFeedback(label("saved"), false);
                        rebuildWidgets();
                    } else {
                        setFeedback(errorText(failure), true);
                    }
                }));
    }

    private void deleteFolder(UUID id, String name) {
        var controls = context.controls();
        if (controls == null || data == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.gui.setScreen(this);
            if (!confirmed) {
                return;
            }
            var req = new RevisionRequest(data.revision());
            CompletableFuture.supplyAsync(() -> controls.deleteTaskFolder(id, req))
                    .whenComplete((res, failure) -> minecraft.execute(() -> {
                        if (failure == null && res != null) {
                            data = res;
                            setFeedback(label("deleted"), false);
                            showList();
                        } else {
                            setFeedback(errorText(failure), true);
                        }
                    }));
        }, label("delete"), Component.translatable("menu.stowling.confirm_delete_folder", name)));
    }

    private Component errorText(Throwable failure) {
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
        return cause != null && cause.getMessage() != null
                ? Component.literal(cause.getMessage()) : label("action_failed");
    }

    private void setFeedback(Component message, boolean error) {
        feedback = message;
        feedbackError = error;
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
