package dev.stowling.client.menu;

import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.v2.control.RevisionRequest;
import dev.stowling.v2.control.TaskTriggerListResponse;
import dev.stowling.v2.control.TaskTriggerRequest;
import dev.stowling.v2.control.TaskTriggerUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.model.TaskTriggerType;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class TriggerListScreen extends MenuScreen {
    private static final int LIST_Y = SUB_CONTENT_Y + ROW + 6;
    private final MenuContext context;
    private TaskTriggerListResponse triggersData;
    private List<TaskDefinition> tasks = List.of();
    private CoordinateDirectory directory;
    private AbstractScrollArea list;
    private Component notice;
    private Component feedback;
    private boolean feedbackError;

    TriggerListScreen(Screen parent, MenuContext context) {
        super(parent, label("triggers"));
        this.context = context;
    }

    @Override
    protected void init() {
        int left = panelLeft();
        addButton(label("add_trigger"), left, SUB_CONTENT_Y, 88, this::openNew);
        addButton(label("refresh"), left + 92, SUB_CONTENT_Y, 64, this::reload);
        addButton(Component.translatable("gui.back"), left, footerY(), 84, this::onClose);
        list = null;
        if (triggersData == null) {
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
        CompletableFuture.runAsync(() -> {
            triggersData = controls.taskTriggers();
            tasks = controls.tasks().tasks();
            directory = controls.coordinateDirectory();
        }).whenComplete((ok, failure) -> minecraft.execute(() -> {
            if (failure == null) {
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
        var items = triggersData == null ? List.<TaskTriggerDefinition>of()
                : triggersData.triggers();
        if (items.isEmpty()) {
            notice = label("empty.triggers");
            return;
        }
        notice = null;
        Map<UUID, String> taskNames = new HashMap<>();
        for (var t : tasks) {
            taskNames.put(t.id(), t.name());
        }
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(4);
        for (var trig : items) {
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            if (trig.type() != TaskTriggerType.SCHEDULED) {
                line.addChild(button(label("edit"), 40, () -> openEdit(trig)));
                line.addChild(button(label("delete"), 40, () -> confirmDelete(trig)));
            }
            String targetName = taskNames.getOrDefault(trig.targetTaskId(), "-");
            String text = "[" + typeLabel(trig.type()) + "] " + trig.name()
                    + " -> " + targetName + "  (" + trig.priority() + ")";
            line.addChild(new MultiLineTextWidget(Component.literal(text), font)
                    .setMaxWidth(Math.max(80, rowWidth - 92)));
        }
        var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
        layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
    }

    private static String typeLabel(TaskTriggerType type) {
        return switch (type) {
            case DROPPED_ITEMS -> "掉落物";
            case FOOD_LEVEL_AT_OR_BELOW -> "饱食度";
            case CACHE_UPDATED -> "缓存更新";
            case SCHEDULED -> "定时";
        };
    }

    private void openNew() {
        if (triggersData == null || tasks.isEmpty()) {
            feedback = label("trigger_need_task");
            feedbackError = true;
            return;
        }
        minecraft.gui.setScreen(new TriggerEditorScreen(this, context, triggersData.revision(),
                tasks, directory, null, this::reload));
    }

    private void openEdit(TaskTriggerDefinition trig) {
        minecraft.gui.setScreen(new TriggerEditorScreen(this, context, triggersData.revision(),
                tasks, directory, trig, this::reload));
    }

    private void confirmDelete(TaskTriggerDefinition trig) {
        var controls = context.controls();
        if (controls == null || triggersData == null) {
            return;
        }
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.gui.setScreen(this);
            if (!confirmed) {
                return;
            }
            var req = new RevisionRequest(triggersData.revision());
            CompletableFuture.supplyAsync(() -> controls.deleteTaskTrigger(trig.id(), req))
                    .whenComplete((res, failure) -> minecraft.execute(() -> {
                        if (failure == null) {
                            feedback = label("deleted");
                            feedbackError = false;
                            reload();
                        } else {
                            feedback = label("action_failed");
                            feedbackError = true;
                        }
                    }));
        }, label("delete"),
                Component.translatable("menu.stowling.confirm_delete_task", trig.name())));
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

    private static final class TriggerEditorScreen extends MenuScreen {
        private static final List<TaskTriggerType> EDITABLE_TYPES = List.of(
                TaskTriggerType.DROPPED_ITEMS,
                TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW,
                TaskTriggerType.CACHE_UPDATED);
        private final MenuContext context;
        private final String revision;
        private final List<TaskDefinition> tasks;
        private final CoordinateDirectory directory;
        private final TaskTriggerDefinition editing;
        private final Runnable onSaved;
        private String name;
        private TaskTriggerType type;
        private UUID targetTaskId;
        private TaskPriority priority;
        private String intervalText;
        private String cooldownText;
        private String coordinateRef;
        private String itemFilter;
        private String foodThresholdText;
        private String cacheRegionRef;
        private Button typeButton;
        private Button targetButton;
        private Button priorityButton;
        private Component feedback;
        private boolean feedbackError;

        TriggerEditorScreen(Screen parent, MenuContext context, String revision,
                List<TaskDefinition> tasks, CoordinateDirectory directory,
                TaskTriggerDefinition editing, Runnable onSaved) {
            super(parent, label(editing == null ? "add_trigger" : "edit_trigger"));
            this.context = context;
            this.revision = revision;
            this.tasks = tasks;
            this.directory = directory;
            this.editing = editing;
            this.onSaved = onSaved;
            if (editing == null) {
                this.name = "新触发器";
                this.type = TaskTriggerType.DROPPED_ITEMS;
                this.targetTaskId = tasks.getFirst().id();
                this.priority = TaskPriority.NORMAL;
                this.intervalText = "20";
                this.cooldownText = "100";
                this.coordinateRef = "";
                this.itemFilter = "";
                this.foodThresholdText = "18";
                this.cacheRegionRef = "";
            } else {
                this.name = editing.name();
                this.type = editing.type();
                this.targetTaskId = editing.targetTaskId();
                this.priority = editing.priority();
                this.intervalText = Integer.toString(editing.intervalTicks());
                this.cooldownText = Integer.toString(editing.cooldownTicks());
                this.coordinateRef = editing.coordinateId() == null ? ""
                        : "coordinate:" + editing.coordinateId();
                this.itemFilter = editing.itemFilter() == null ? "" : editing.itemFilter();
                this.foodThresholdText = editing.foodLevelThreshold() == null ? "18"
                        : Integer.toString(editing.foodLevelThreshold());
                this.cacheRegionRef = editing.cacheRegionId() == null ? ""
                        : "region:" + editing.cacheRegionId();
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

            typeButton = addButton(Component.literal("类型: " + typeLabel(type)),
                    fx, y, 136, this::cycleType);
            priorityButton = addButton(Component.literal("优先级: " + priority),
                    fx + 140, y, 140, this::cyclePriority);
            y += ROW + 2;

            targetButton = addButton(targetTaskLabel(), fx, y, fw, this::cycleTarget);
            y += ROW + 2;

            addInput(Component.literal("间隔tick"), fx, y, 136, intervalText,
                    v -> intervalText = v);
            addInput(Component.literal("冷却tick"), fx + 140, y, 140, cooldownText,
                    v -> cooldownText = v);
            y += ROW + 4;

            if (type == TaskTriggerType.DROPPED_ITEMS) {
                addButton(Component.literal("检测点: "
                        + TaskEditorData.resolveRefLabel(directory, coordinateRef)),
                        fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                                this, label("pick_location"), directory,
                                EnumSet.of(Kind.COORDINATE), coordinateRef, false,
                                picked -> coordinateRef = picked)));
                y += ROW + 2;
                addInput(Component.literal("物品过滤(选填)"), fx, y, fw, itemFilter,
                        v -> itemFilter = v);
            } else if (type == TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW) {
                addInput(Component.literal("饱食度阈值(0-19)"), fx, y, 140, foodThresholdText,
                        v -> foodThresholdText = v);
            } else if (type == TaskTriggerType.CACHE_UPDATED) {
                addButton(Component.literal("缓存区域: "
                        + TaskEditorData.resolveRefLabel(directory, cacheRegionRef)),
                        fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                                this, label("pick_location"), directory,
                                EnumSet.of(Kind.REGION), cacheRegionRef, false,
                                picked -> cacheRegionRef = picked)));
            }

            addButton(label("save"), left, footerY(), 80, this::save);
            addButton(Component.translatable("gui.cancel"), left + 84, footerY(), 80,
                    this::onClose);
        }

        private Component targetTaskLabel() {
            String found = tasks.stream().filter(t -> t.id().equals(targetTaskId))
                    .map(TaskDefinition::name).findFirst().orElse("未选择");
            return Component.literal("目标任务: " + found);
        }

        private void cycleType() {
            int idx = EDITABLE_TYPES.indexOf(type);
            type = EDITABLE_TYPES.get((idx + 1) % EDITABLE_TYPES.size());
            rebuildWidgets();
        }

        private void cyclePriority() {
            var values = TaskPriority.values();
            priority = values[(priority.ordinal() + 1) % values.length];
            if (priorityButton != null) {
                priorityButton.setMessage(Component.literal("优先级: " + priority));
            }
        }

        private void cycleTarget() {
            int idx = -1;
            for (int i = 0; i < tasks.size(); i++) {
                if (tasks.get(i).id().equals(targetTaskId)) {
                    idx = i;
                    break;
                }
            }
            targetTaskId = tasks.get((idx + 1) % tasks.size()).id();
            if (targetButton != null) {
                targetButton.setMessage(targetTaskLabel());
            }
        }

        private UUID parseUuid(String ref, String prefix) {
            if (ref == null || !ref.startsWith(prefix)) {
                return null;
            }
            try {
                return UUID.fromString(ref.substring(prefix.length()));
            } catch (IllegalArgumentException error) {
                return null;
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
            int interval;
            int cooldown;
            Integer food = null;
            try {
                interval = Integer.parseInt(intervalText.strip());
                cooldown = Integer.parseInt(cooldownText.strip());
                if (type == TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW) {
                    food = Integer.parseInt(foodThresholdText.strip());
                }
            } catch (NumberFormatException error) {
                feedback = label("invalid_number");
                feedbackError = true;
                return;
            }
            UUID coordId = type == TaskTriggerType.DROPPED_ITEMS
                    ? parseUuid(coordinateRef, "coordinate:") : null;
            UUID regionId = type == TaskTriggerType.CACHE_UPDATED
                    ? parseUuid(cacheRegionRef, "region:") : null;
            String filter = type == TaskTriggerType.DROPPED_ITEMS && !itemFilter.isBlank()
                    ? itemFilter.strip() : null;
            Integer finalFood = food;
            feedback = label("saving");
            feedbackError = false;
            CompletableFuture.runAsync(() -> {
                if (editing == null) {
                    controls.createTaskTrigger(new TaskTriggerRequest(
                            trimmed, type, targetTaskId, priority, interval, cooldown,
                            coordId, filter, finalFood, regionId));
                } else {
                    controls.updateTaskTrigger(editing.id(), new TaskTriggerUpdateRequest(
                            revision, trimmed, type, targetTaskId, priority, interval, cooldown,
                            coordId, filter, finalFood, regionId));
                }
            }).whenComplete((ok, failure) -> minecraft.execute(() -> {
                if (failure == null) {
                    onSaved.run();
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
            int left = panelLeft();
            int ry = SUB_CONTENT_Y + 10;
            graphics.text(font, label("name"), left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
            graphics.text(font, Component.literal("触发方式"), left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
            graphics.text(font, Component.literal("目标任务"), left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
            graphics.text(font, Component.literal("间隔 / 冷却"), left, ry, 0xFFDDDDDD);
            ry += ROW + 4;
            graphics.text(font, Component.literal("触发条件"), left, ry, 0xFFDDDDDD);
            if (feedback != null) {
                graphics.text(font, feedback, left + 172, footerY() + 6,
                        feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
            }
        }
    }
}
