package dev.stowling.client.menu;

import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.v2.control.AutoEatTask;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.TaskPriority;
import java.util.EnumSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class AutoEatEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final String revision;
    private final AutoEatTask editing;
    private String name;
    private String foodItemId;
    private String thresholdText;
    private String intervalText;
    private boolean autoRefill;
    private String refillCountText;
    private String refillRef;
    private boolean special;
    private boolean stopWhenFull;
    private TaskPriority priority;
    private Component feedback;
    private boolean feedbackError;

    AutoEatEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            String revision, AutoEatTask editing) {
        super(parent, label("task_type.auto_eat"));
        this.context = context;
        this.directory = directory;
        this.revision = revision;
        this.editing = editing;
        if (editing == null) {
            this.name = "自动进食";
            this.foodItemId = "minecraft:bread";
            this.thresholdText = "14";
            this.intervalText = "5";
            this.autoRefill = false;
            this.refillCountText = "64";
            this.refillRef = "";
            this.special = true;
            this.stopWhenFull = true;
            this.priority = TaskPriority.URGENT;
        } else {
            var s = editing.settings();
            this.name = s.name();
            this.foodItemId = s.foodItemId() == null ? "minecraft:bread" : s.foodItemId();
            this.thresholdText = Integer.toString(s.foodLevelThreshold());
            this.intervalText = Integer.toString(s.intervalSeconds());
            this.autoRefill = s.autoRefill();
            this.refillCountText = Integer.toString(s.refillCount());
            if (s.categoryZoneId() != null) {
                this.refillRef = "category-zone:" + s.categoryZoneId();
            } else if (s.coordinateId() != null) {
                this.refillRef = "coordinate:" + s.coordinateId();
            } else {
                this.refillRef = "";
            }
            this.special = !Boolean.FALSE.equals(s.special());
            this.stopWhenFull = !Boolean.FALSE.equals(s.stopWhenFull());
            this.priority = s.priority() == null ? TaskPriority.URGENT : s.priority();
        }
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int fx = left + 86;
        int fw = Math.min(280, panelWidth() - 90);
        int y = SUB_CONTENT_Y + 4;

        addInput(label("name"), fx, y, fw, name, v -> name = v);
        y += ROW + 2;

        addButton(Component.literal("食物: " + foodItemId), fx, y, fw, () ->
                minecraft.gui.setScreen(ItemPickerScreen.foods(this, label("pick_food"),
                        picked -> foodItemId = picked.id())));
        y += ROW + 2;

        addInput(Component.literal("饱食度阈值(0-19)"), fx, y, 136, thresholdText,
                v -> thresholdText = v);
        addInput(Component.literal("检查间隔(1-60秒)"), fx + 140, y, 140, intervalText,
                v -> intervalText = v);
        y += ROW + 2;

        addToggle(label("eat_special"), fx, y, 136, special, v -> special = v);
        addToggle(label("eat_refill"), fx + 140, y, 140, autoRefill, v -> {
            autoRefill = v;
            rebuildWidgets();
        });
        y += ROW + 2;

        addButton(Component.literal("停止方式: " + (stopWhenFull ? "吃饱停" : "吃一口就停")),
                fx, y, fw, () -> {
                    stopWhenFull = !stopWhenFull;
                    rebuildWidgets();
                });
        y += ROW + 4;

        if (autoRefill) {
            addInput(Component.literal("补给数量"), fx, y, 100, refillCountText,
                    v -> refillCountText = v);
            addButton(Component.literal("补给位置: "
                    + TaskEditorData.resolveRefLabel(directory, refillRef)),
                    fx + 104, y, fw - 104, () -> minecraft.gui.setScreen(
                            ResourcePickerScreen.single(this, label("pick_location"), directory,
                                    EnumSet.of(Kind.COORDINATE, Kind.CATEGORY_ZONE),
                                    refillRef, true, picked -> refillRef = picked)));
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
        int threshold;
        int interval;
        int refillCount = 64;
        try {
            threshold = Integer.parseInt(thresholdText.strip());
            interval = Integer.parseInt(intervalText.strip());
            if (autoRefill) {
                refillCount = Integer.parseInt(refillCountText.strip());
            }
        } catch (NumberFormatException error) {
            feedback = label("invalid_number");
            feedbackError = true;
            return;
        }
        UUID coordId = null;
        UUID zoneId = null;
        if (autoRefill && refillRef != null) {
            if (refillRef.startsWith("coordinate:")) {
                coordId = UUID.fromString(refillRef.substring("coordinate:".length()));
            } else if (refillRef.startsWith("category-zone:")) {
                zoneId = UUID.fromString(refillRef.substring("category-zone:".length()));
            }
        }
        boolean enabled = editing != null && editing.settings().enabled();
        var settings = new AutoEatTask.Settings(
                trimmed, foodItemId, coordId, threshold, interval, enabled,
                priority, autoRefill, refillCount, zoneId, special, null, stopWhenFull);
        UUID id = editing == null ? null : editing.id();
        feedback = label("saving");
        feedbackError = false;
        CompletableFuture.runAsync(() -> controls.saveAutoEatTask(id, revision, settings))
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
        int left = panelLeft();
        int ry = SUB_CONTENT_Y + 10;
        graphics.text(font, label("name"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("目标食物"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("阈值 / 间隔"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("插队 / 补给"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("停止方式"), left, ry, 0xFFDDDDDD);
        if (autoRefill) {
            ry += ROW + 4;
            graphics.text(font, Component.literal("补给数量/点"), left, ry, 0xFFDDDDDD);
        }
        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
