package dev.stowling.client.menu;

import dev.stowling.v2.control.TaskFolderListResponse;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.AutoClassifyDefinition.Kind;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class TaskCreatorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final TaskFolderListResponse folders;
    private final String taskRevision;
    private final String eatRevision;

    TaskCreatorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            TaskFolderListResponse folders, String taskRevision, String eatRevision) {
        super(parent, label("new_task"));
        this.context = context;
        this.directory = directory;
        this.folders = folders;
        this.taskRevision = taskRevision;
        this.eatRevision = eatRevision;
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int btnW = Math.min(200, (panelWidth() - 10) / 2);
        int right = left + btnW + 8;
        int y = SUB_CONTENT_Y + 14;

        addButton(label("task_type.classification"), left, y, btnW, () ->
                minecraft.gui.setScreen(new AutoClassifyEditorScreen(
                        this, context, directory, Kind.CLASSIFICATION, null, null)));
        addButton(label("task_type.craft_restock"), right, y, btnW, () ->
                minecraft.gui.setScreen(new CraftRestockEditorScreen(
                        this, context, directory, folders, taskRevision, null, null)));
        y += ROW + 2;

        addButton(label("task_type.organize_zones"), left, y, btnW, () ->
                minecraft.gui.setScreen(new OrganizeZonesEditorScreen(
                        this, context, directory, folders, taskRevision, null)));
        addButton(label("task_type.refresh_cache"), right, y, btnW, () ->
                minecraft.gui.setScreen(new RefreshCacheEditorScreen(
                        this, context, directory, folders, taskRevision, null, null)));
        y += ROW + 18;

        addButton(label("task_type.pickup"), left, y, btnW, () ->
                minecraft.gui.setScreen(new AutoClassifyEditorScreen(
                        this, context, directory, Kind.PICKUP, null, null)));
        addButton(label("task_type.auto_eat"), right, y, btnW, () ->
                minecraft.gui.setScreen(new AutoEatEditorScreen(
                        this, context, directory, eatRevision, null)));
        y += ROW + 18;

        addButton(label("task_type.collect_materials"), left, y, btnW, () ->
                minecraft.gui.setScreen(new MaterialCollectionEditorScreen(
                        this, context, directory, folders, taskRevision, null)));
        addButton(label("task_type.move"), right, y, btnW, () ->
                minecraft.gui.setScreen(new MoveTaskEditorScreen(
                        this, context, directory, folders, taskRevision, null)));

        addButton(Component.translatable("gui.back"), left, footerY(), 84, this::onClose);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        int left = panelLeft();
        int rowY = SUB_CONTENT_Y + 2;
        graphics.text(font, Component.literal("仓库整理与补货"), left, rowY, 0xFFAAAAAA);
        rowY += 12 + (ROW + 2) * 2 + 4;
        graphics.text(font, Component.literal("持续监听 · 自动化"), left, rowY, 0xFFAAAAAA);
        rowY += 12 + ROW + 4;
        graphics.text(font, Component.literal("按需工具"), left, rowY, 0xFFAAAAAA);
    }
}
