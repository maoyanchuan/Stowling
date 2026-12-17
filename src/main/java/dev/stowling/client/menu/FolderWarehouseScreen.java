package dev.stowling.client.menu;

import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.CoordinateCatalog.Warehouse;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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

final class FolderWarehouseScreen extends MenuScreen {
    private static final int LIST_Y = SUB_CONTENT_Y + ROW + 8;
    private final MenuContext context;
    private CoordinateDirectory directory;
    private String folderNameInput = "";
    private UUID renamingFolderId;
    private EditBox folderInput;
    private AbstractScrollArea list;
    private Component feedback;
    private boolean feedbackError;

    FolderWarehouseScreen(Screen parent, MenuContext context, CoordinateDirectory directory) {
        super(parent, label("loc_folders"));
        this.context = context;
        this.directory = directory;
    }

    @Override
    protected void init() {
        int left = panelLeft();
        folderInput = addInput(label("folder_name_hint"), left, SUB_CONTENT_Y + 2, 180,
                folderNameInput, v -> folderNameInput = v);
        addButton(label(renamingFolderId == null ? "add_folder" : "rename_folder"),
                left + 184, SUB_CONTENT_Y + 2, 76, this::saveFolder);
        addButton(label("add_warehouse"), left + 264, SUB_CONTENT_Y + 2, 76,
                () -> openWarehouseEditor(null));
        addButton(Component.translatable("gui.back"), left, footerY(), 84, this::onClose);
        showContents();
    }

    private void showContents() {
        if (list != null) {
            removeWidget(list);
            list = null;
        }
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(4);
        var folders = LocationMenuData.folders(directory);
        contents.addChild(new MultiLineTextWidget(
                Component.literal("文件夹 (" + folders.size() + ")"), font).setMaxWidth(rowWidth));
        for (var folder : folders) {
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            line.addChild(button(label("rename"), 44, () -> {
                renamingFolderId = folder.id();
                folderNameInput = folder.name();
                rebuildWidgets();
            }));
            line.addChild(button(label("delete"), 44, () -> deleteFolder(folder.id(),
                    folder.name())));
            line.addChild(new MultiLineTextWidget(Component.literal(folder.name()), font)
                    .setMaxWidth(Math.max(80, rowWidth - 100)));
        }

        var warehouses = LocationMenuData.warehouses(directory);
        contents.addChild(new MultiLineTextWidget(
                Component.literal("仓库分组 (" + warehouses.size() + ")"), font)
                .setMaxWidth(rowWidth));
        for (var wh : warehouses) {
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            line.addChild(button(label("edit"), 44, () -> openWarehouseEditor(wh)));
            line.addChild(button(label("delete"), 44, () -> deleteWarehouse(wh.id(), wh.name())));
            String info = wh.name() + "  (" + wh.members().size() + " 个成员)";
            line.addChild(new MultiLineTextWidget(Component.literal(info), font)
                    .setMaxWidth(Math.max(80, rowWidth - 100)));
        }

        var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
        layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
    }

    private void openWarehouseEditor(Warehouse editing) {
        minecraft.gui.setScreen(new WarehouseEditorScreen(this, context, directory, editing,
                updated -> directory = updated));
    }

    private void saveFolder() {
        var controls = context.controls();
        String trimmed = folderNameInput == null ? "" : folderNameInput.strip();
        if (controls == null || trimmed.isEmpty()) {
            setFeedback(label("name_required"), true);
            return;
        }
        UUID id = renamingFolderId == null ? UUID.randomUUID() : renamingFolderId;
        String rev = directory.revision();
        setFeedback(label("saving"), false);
        CompletableFuture.supplyAsync(() -> controls.editCoordinateDirectory(rev,
                catalog -> catalog.editFolder(id, trimmed)))
                .whenComplete((next, failure) -> minecraft.execute(() -> {
                    if (failure == null && next != null) {
                        directory = next;
                        renamingFolderId = null;
                        folderNameInput = "";
                        if (folderInput != null) {
                            folderInput.setValue("");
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
        if (controls == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.gui.setScreen(this);
            if (!confirmed) {
                return;
            }
            String rev = directory.revision();
            CompletableFuture.supplyAsync(() -> controls.editCoordinateDirectory(rev,
                    catalog -> catalog.editFolder(id, null)))
                    .whenComplete((next, failure) -> minecraft.execute(() -> {
                        if (failure == null && next != null) {
                            directory = next;
                            setFeedback(label("deleted"), false);
                            showContents();
                        } else {
                            setFeedback(errorText(failure), true);
                        }
                    }));
        }, label("delete"), Component.translatable("menu.stowling.confirm_delete_folder", name)));
    }

    private void deleteWarehouse(UUID id, String name) {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.gui.setScreen(this);
            if (!confirmed) {
                return;
            }
            String rev = directory.revision();
            CompletableFuture.supplyAsync(() -> controls.editCoordinateDirectory(rev,
                    catalog -> catalog.editWarehouse(id, null, new ArrayList<String>())))
                    .whenComplete((next, failure) -> minecraft.execute(() -> {
                        if (failure == null && next != null) {
                            directory = next;
                            setFeedback(label("deleted"), false);
                            showContents();
                        } else {
                            setFeedback(errorText(failure), true);
                        }
                    }));
        }, label("delete"),
                Component.translatable("menu.stowling.confirm_delete_warehouse", name)));
    }

    private Component errorText(Throwable failure) {
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
        if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            return Component.literal(cause.getMessage());
        }
        return label("action_failed");
    }

    private void setFeedback(Component message, boolean error) {
        feedback = message;
        feedbackError = error;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        if (feedback != null) {
            graphics.text(font, feedback, panelLeft() + 92, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }

    private static final class WarehouseEditorScreen extends MenuScreen {
        private final MenuContext context;
        private final CoordinateDirectory directory;
        private final Warehouse editing;
        private final java.util.function.Consumer<CoordinateDirectory> onSaved;
        private String name;
        private final Set<String> selected = new LinkedHashSet<>();
        private Component feedback;
        private boolean feedbackError;

        WarehouseEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
                Warehouse editing, java.util.function.Consumer<CoordinateDirectory> onSaved) {
            super(parent, label(editing == null ? "add_warehouse" : "edit_warehouse"));
            this.context = context;
            this.directory = directory;
            this.editing = editing;
            this.onSaved = onSaved;
            this.name = editing == null ? "" : editing.name();
            if (editing != null && editing.members() != null) {
                this.selected.addAll(editing.members());
            }
        }

        @Override
        protected void init() {
            int left = panelLeft();
            addInput(label("name"), left, SUB_CONTENT_Y + 2, 220, name, v -> name = v);
            addButton(label("save"), left, footerY(), 80, this::save);
            addButton(Component.translatable("gui.cancel"), left + 84, footerY(), 80,
                    this::onClose);

            int rowWidth = panelWidth() - 12;
            var contents = LinearLayout.vertical().spacing(3);
            for (var p : directory.coordinates()) {
                addMemberRow(contents, "coordinate:" + p.id(), "[点] " + p.name(), rowWidth);
            }
            for (var r : directory.regions()) {
                addMemberRow(contents, "region:" + r.id(), "[区] " + r.name(), rowWidth);
            }
            addList(contents, left, SUB_CONTENT_Y + ROW + 8, footerY() - SUB_CONTENT_Y - ROW - 16);
        }

        private void addMemberRow(LinearLayout contents, String ref, String title, int rowWidth) {
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            boolean checked = selected.contains(ref);
            line.addChild(button(Component.literal(checked ? "[已选]" : "[选择]"), 50, () -> {
                if (selected.contains(ref)) {
                    selected.remove(ref);
                } else {
                    selected.add(ref);
                }
                rebuildWidgets();
            }));
            line.addChild(new MultiLineTextWidget(Component.literal(title), font)
                    .setMaxWidth(Math.max(80, rowWidth - 58)));
        }

        private void save() {
            var controls = context.controls();
            String trimmed = name == null ? "" : name.strip();
            if (controls == null || trimmed.isEmpty()) {
                feedback = label("name_required");
                feedbackError = true;
                return;
            }
            if (selected.isEmpty()) {
                feedback = label("warehouse_need_member");
                feedbackError = true;
                return;
            }
            UUID id = editing == null ? UUID.randomUUID() : editing.id();
            List<String> members = List.copyOf(selected);
            String rev = directory.revision();
            feedback = label("saving");
            feedbackError = false;
            CompletableFuture.supplyAsync(() -> controls.editCoordinateDirectory(rev,
                    catalog -> catalog.editWarehouse(id, trimmed, members)))
                    .whenComplete((next, failure) -> minecraft.execute(() -> {
                        if (failure == null && next != null) {
                            onSaved.accept(next);
                            onClose();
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
}
