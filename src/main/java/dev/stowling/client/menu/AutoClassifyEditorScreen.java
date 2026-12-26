package dev.stowling.client.menu;

import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.v2.control.AutoClassifyAreaRequest;
import dev.stowling.v2.control.AutoClassifyDetectionRequest;
import dev.stowling.v2.control.AutoClassifyTask;
import dev.stowling.v2.control.AutoClassifyTaskRequest;
import dev.stowling.v2.control.AutoClassifyTaskUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.CacheIntakePolicy;
import dev.stowling.v2.model.ClassificationRemainderPolicy;
import dev.stowling.v2.model.EmptyBoxWarehousePolicy;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.model.TaskCleanupPolicy.YieldMode;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskResumeMode;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class AutoClassifyEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final AutoClassifyDefinition.Kind kind;
    private final String revision;
    private final AutoClassifyTask editing;
    private String name;
    private String detectionRef;
    private String pickupRadiusText;
    private String intervalText;
    private String cacheLocationRef;
    private List<String> zoneRefs;
    private boolean sourceBoxPreprocess;
    private boolean emptyWarehouseEnabled;
    private String emptyWarehouseRef;
    private String emptyCacheLimitText;
    private boolean overflowEnabled;
    private String overflowDestRef;
    private boolean robotOverflowEnabled;
    private YieldMode yieldMode;
    private String cleanupDestRef;
    private boolean cachePackingEnabled;
    private String cachePackingEmptyBoxRef;
    private String cachePackingThresholdText;
    private CacheIntakePolicy.PackingMode cachePackingMode;
    private Component feedback;
    private boolean feedbackError;

    AutoClassifyEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            AutoClassifyDefinition.Kind kind, String revision, AutoClassifyTask editing) {
        super(parent, label(kind == AutoClassifyDefinition.Kind.PICKUP
                ? "task_type.pickup" : "task_type.classification"));
        this.context = context;
        this.directory = directory;
        this.kind = editing == null ? kind : editing.kind();
        this.revision = revision;
        this.editing = editing;
        if (editing == null) {
            this.name = this.kind == AutoClassifyDefinition.Kind.PICKUP ? "掉落物拾取" : "自动分类";
            this.detectionRef = "";
            this.pickupRadiusText = "";
            this.intervalText = "5";
            this.cacheLocationRef = "";
            this.zoneRefs = new ArrayList<>();
            this.sourceBoxPreprocess = false;
            this.emptyWarehouseEnabled = false;
            this.emptyWarehouseRef = "";
            this.emptyCacheLimitText = "9";
            this.overflowEnabled = false;
            this.overflowDestRef = "";
            this.robotOverflowEnabled = false;
            this.yieldMode = YieldMode.STAGE;
            this.cleanupDestRef = "";
            this.cachePackingEnabled = false;
            this.cachePackingEmptyBoxRef = "";
            this.cachePackingThresholdText = "80";
            this.cachePackingMode = CacheIntakePolicy.PackingMode.SAME_ITEM;
        } else {
            this.name = editing.name();
            this.detectionRef = editing.detection() == null
                    || editing.detection().coordinateRef() == null
                    ? "" : editing.detection().coordinateRef();
            this.pickupRadiusText = editing.detection() == null
                    || editing.detection().pickupRadius() == null
                    ? "" : Integer.toString(editing.detection().pickupRadius());
            this.intervalText = editing.detection() == null
                    || editing.detection().intervalSeconds() == null
                    ? "5" : Integer.toString(editing.detection().intervalSeconds());
            this.cacheLocationRef = editing.cacheLocationRef() == null
                    ? "" : editing.cacheLocationRef();
            var pack = editing.cachePolicy();
            this.cachePackingEnabled = pack != null && pack.enabled();
            this.cachePackingEmptyBoxRef = pack == null || pack.emptyBoxSourceRef() == null
                    ? "" : pack.emptyBoxSourceRef();
            this.cachePackingThresholdText = pack == null
                    ? "80" : Integer.toString(pack.thresholdPercent());
            this.cachePackingMode = pack == null || pack.packingMode() == null
                    ? CacheIntakePolicy.PackingMode.SAME_ITEM : pack.packingMode();
            this.zoneRefs = new ArrayList<>();
            if (editing.classificationAreas() != null) {
                for (var area : editing.classificationAreas()) {
                    this.zoneRefs.add(area.categoryZoneRef());
                }
            }
            this.sourceBoxPreprocess = editing.sourceBoxPreprocessingEnabled();
            var cleanup = editing.cleanupPolicy();
            var ebw = cleanup == null ? null : cleanup.emptyBoxWarehouse();
            this.emptyWarehouseEnabled = ebw != null && ebw.enabled();
            this.emptyWarehouseRef = ebw == null || ebw.warehouseRef() == null
                    ? "" : ebw.warehouseRef();
            this.emptyCacheLimitText = ebw == null || ebw.cacheLimit() == null
                    ? "9" : Integer.toString(ebw.cacheLimit());
            var rem = editing.remainderPolicy();
            this.overflowEnabled = rem != null && rem.overflowEnabled();
            this.overflowDestRef = rem != null && rem.overflowDestinationRef() != null
                    ? rem.overflowDestinationRef()
                    : (editing.overflowDestinationRef() == null
                            ? "" : editing.overflowDestinationRef());
            this.robotOverflowEnabled = editing.overflowEnabled();
            this.yieldMode = cleanup != null && cleanup.yieldMode() != null
                    ? cleanup.yieldMode() : YieldMode.STAGE;
            this.cleanupDestRef = cleanup == null || cleanup.destinationRef() == null
                    ? "" : cleanup.destinationRef();
        }
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int fx = left + 82;
        int fw = Math.min(340, panelWidth() - 86);
        int y = SUB_CONTENT_Y + 4;

        addInput(label("name"), fx, y, fw, name, v -> name = v);
        y += ROW + 2;

        boolean hasPickup = kind != AutoClassifyDefinition.Kind.CLASSIFICATION;
        boolean hasClassify = kind != AutoClassifyDefinition.Kind.PICKUP;

        if (hasPickup) {
            boolean isRegionDetection = detectionRef != null && detectionRef.startsWith("region:");
            addButton(Component.literal("检测位置: "
                    + TaskEditorData.resolveRefLabel(directory, detectionRef)),
                    fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                            this, label("pick_location"), directory,
                            EnumSet.of(Kind.COORDINATE, Kind.REGION), detectionRef, false,
                            picked -> {
                                detectionRef = picked;
                                if (picked != null && picked.startsWith("region:")) {
                                    pickupRadiusText = "";
                                }
                            })));
            y += ROW + 2;
            if (!isRegionDetection) {
                addInput(Component.literal("半径(默认4)"), fx, y, 86, pickupRadiusText,
                        v -> pickupRadiusText = v);
                addInput(Component.literal("间隔(秒)"), fx + 92, y, 80, intervalText,
                        v -> intervalText = v);
            } else {
                addInput(Component.literal("间隔(秒)"), fx, y, 80, intervalText,
                        v -> intervalText = v);
            }
            y += ROW + 2;
        }

        addButton(Component.literal((hasClassify ? "待分类/缓存: " : "存入缓存: ")
                + TaskEditorData.resolveRefLabel(directory, cacheLocationRef)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION, Kind.WAREHOUSE), cacheLocationRef, false,
                        picked -> cacheLocationRef = picked)));
        y += ROW + 2;

        if (kind == AutoClassifyDefinition.Kind.PICKUP) {
            addToggle(Component.literal("缓存打包"), fx, y, 96, cachePackingEnabled, v -> {
                cachePackingEnabled = v;
                rebuildWidgets();
            });
            if (cachePackingEnabled) {
                addInput(Component.literal("阈值%"), fx + 100, y, 56, cachePackingThresholdText,
                        v -> cachePackingThresholdText = v);
                addButton(Component.literal(cachePackingMode == CacheIntakePolicy.PackingMode.MIXED_ITEM
                        ? "混杂打包" : "同类打包"), fx + 160, y, 84, () -> {
                    cachePackingMode = cachePackingMode == CacheIntakePolicy.PackingMode.MIXED_ITEM
                            ? CacheIntakePolicy.PackingMode.SAME_ITEM
                            : CacheIntakePolicy.PackingMode.MIXED_ITEM;
                    rebuildWidgets();
                });
                y += ROW + 2;
                addButton(Component.literal("空盒位置: "
                        + TaskEditorData.resolveRefLabel(directory, cachePackingEmptyBoxRef)),
                        fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                                this, label("pick_location"), directory,
                                EnumSet.of(Kind.COORDINATE, Kind.REGION, Kind.WAREHOUSE),
                                cachePackingEmptyBoxRef, false,
                                picked -> cachePackingEmptyBoxRef = picked)));
            }
            y += ROW + 2;
        }

        if (hasClassify) {
            addButton(Component.literal("目标分类区: "
                    + TaskEditorData.summarizeRefs(directory, zoneRefs)),
                    fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                            this, label("pick_location"), directory,
                            EnumSet.of(Kind.CATEGORY_ZONE, Kind.FOLDER), zoneRefs,
                            picked -> zoneRefs = new ArrayList<>(picked))));
            y += ROW + 2;

            addToggle(label("classify_preprocess"), fx, y, 166, sourceBoxPreprocess,
                    v -> sourceBoxPreprocess = v);
            addButton(Component.literal("让位: "
                    + RefreshCacheEditorScreen.yieldLabel(yieldMode)),
                    fx + 170, y, 170, () -> {
                        yieldMode = yieldMode == YieldMode.NEVER
                                ? YieldMode.STAGE : YieldMode.NEVER;
                        rebuildWidgets();
                    });
            y += ROW + 2;

            addToggle(label("empty_box_warehouse"), fx, y, 116, emptyWarehouseEnabled, v -> {
                emptyWarehouseEnabled = v;
                rebuildWidgets();
            });
            if (emptyWarehouseEnabled) {
                addButton(Component.literal(
                        TaskEditorData.resolveRefLabel(directory, emptyWarehouseRef)),
                        fx + 120, y, 154, () -> minecraft.gui.setScreen(
                                ResourcePickerScreen.single(this, label("pick_location"),
                                        directory, EnumSet.of(Kind.COORDINATE, Kind.REGION),
                                        emptyWarehouseRef, false,
                                        picked -> emptyWarehouseRef = picked)));
                addInput(Component.literal("留盒"), fx + 278, y, 62, emptyCacheLimitText,
                        v -> emptyCacheLimitText = v);
            }
            y += ROW + 2;

            addToggle(label("overflow_dest"), fx, y, 116, overflowEnabled, v -> {
                overflowEnabled = v;
                rebuildWidgets();
            });
            if (overflowEnabled) {
                addButton(Component.literal(
                        TaskEditorData.resolveRefLabel(directory, overflowDestRef)),
                        fx + 120, y, 130, () -> minecraft.gui.setScreen(
                                ResourcePickerScreen.single(this, label("pick_location"),
                                        directory,
                                        EnumSet.of(Kind.COORDINATE, Kind.REGION, Kind.WAREHOUSE),
                                        overflowDestRef, true,
                                        picked -> overflowDestRef = picked)));
            }
            addToggle(label("robot_warehouse"), fx + 254, y, 86, robotOverflowEnabled,
                    v -> robotOverflowEnabled = v);
            y += ROW + 2;

            addButton(Component.literal("中断暂存(选填): "
                    + TaskEditorData.resolveRefLabel(directory, cleanupDestRef)),
                    fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                            this, label("pick_location"), directory,
                            EnumSet.of(Kind.COORDINATE, Kind.REGION), cleanupDestRef, true,
                            picked -> cleanupDestRef = picked)));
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
        boolean hasPickup = kind != AutoClassifyDefinition.Kind.CLASSIFICATION;
        boolean hasClassify = kind != AutoClassifyDefinition.Kind.PICKUP;
        if (cacheLocationRef == null || cacheLocationRef.isBlank()) {
            feedback = label("pick_location_required");
            feedbackError = true;
            return;
        }
        AutoClassifyDetectionRequest detection = null;
        if (hasPickup) {
            if (detectionRef == null || detectionRef.isBlank()) {
                feedback = label("pick_location_required");
                feedbackError = true;
                return;
            }
            try {
                boolean isRegion = detectionRef.startsWith("region:");
                Integer radius = isRegion || pickupRadiusText == null || pickupRadiusText.isBlank()
                        ? null : Integer.parseInt(pickupRadiusText.strip());
                int interval = Integer.parseInt(intervalText.strip());
                detection = new AutoClassifyDetectionRequest(detectionRef, radius, interval);
            } catch (NumberFormatException error) {
                feedback = label("invalid_number");
                feedbackError = true;
                return;
            }
        }
        CacheIntakePolicy packPolicy = editing == null ? CacheIntakePolicy.DEFAULT : editing.cachePolicy();
        if (kind == AutoClassifyDefinition.Kind.PICKUP) {
            int threshold = 80;
            try {
                if (cachePackingThresholdText != null && !cachePackingThresholdText.isBlank()) {
                    threshold = Integer.parseInt(cachePackingThresholdText.strip());
                }
            } catch (NumberFormatException error) {
                feedback = label("invalid_number");
                feedbackError = true;
                return;
            }
            if (cachePackingEnabled && (cachePackingEmptyBoxRef == null || cachePackingEmptyBoxRef.isBlank())) {
                feedback = Component.literal("请选择空盒位置");
                feedbackError = true;
                return;
            }
            packPolicy = new CacheIntakePolicy(cachePackingEnabled, CacheIntakePolicy.Mode.PACK_FIRST,
                    threshold, cachePackingEnabled ? cachePackingEmptyBoxRef : null, cachePackingMode);
        }
        List<AutoClassifyAreaRequest> areas = hasClassify
                ? zoneRefs.stream().map(AutoClassifyAreaRequest::new).toList() : List.of();
        if (hasClassify && areas.isEmpty()) {
            feedback = label("pick_location_required");
            feedbackError = true;
            return;
        }
        int cacheLimit = 9;
        try {
            if (!emptyCacheLimitText.isBlank()) {
                cacheLimit = Integer.parseInt(emptyCacheLimitText.strip());
            }
        } catch (NumberFormatException error) {
            feedback = label("invalid_number");
            feedbackError = true;
            return;
        }
        var oldCleanup = editing == null ? null : editing.cleanupPolicy();
        var ebw = new EmptyBoxWarehousePolicy(
                emptyWarehouseEnabled,
                emptyWarehouseEnabled && !emptyWarehouseRef.isBlank() ? emptyWarehouseRef : null,
                true, cacheLimit);
        var cleanup = new TaskCleanupPolicy(
                cleanupDestRef.isBlank() ? null : cleanupDestRef,
                TaskResumeMode.RESTART,
                oldCleanup == null ? List.of() : oldCleanup.emptyBoxRefs(),
                oldCleanup == null ? null : oldCleanup.packingPositionRef(),
                ebw,
                oldCleanup == null ? null : oldCleanup.storageExperiments(),
                yieldMode);
        var oldRem = editing == null ? null : editing.remainderPolicy();
        var remainder = hasClassify ? new ClassificationRemainderPolicy(
                oldRem != null && oldRem.unclassifiableEnabled(),
                oldRem == null ? null : oldRem.unclassifiableDestinationRef(),
                overflowEnabled,
                overflowEnabled && !overflowDestRef.isBlank() ? overflowDestRef : null,
                oldRem != null && oldRem.overflowPackingEnabled(),
                oldRem == null ? List.of() : oldRem.overflowDestinationRefs()) : null;

        var finalDetection = detection;
        var finalPackPolicy = packPolicy;
        feedback = label("saving");
        feedbackError = false;
        CompletableFuture.runAsync(() -> {
            if (editing == null) {
                controls.createAutoClassifyTask(new AutoClassifyTaskRequest(
                        trimmed, false, hasPickup, hasClassify, finalDetection,
                        cacheLocationRef, areas, TaskPriority.NORMAL,
                        hasClassify && robotOverflowEnabled, cleanup,
                        overflowEnabled && !overflowDestRef.isBlank() ? overflowDestRef : null,
                        finalPackPolicy, kind, null, null, false, remainder,
                        null, false, sourceBoxPreprocess));
            } else {
                controls.updateAutoClassifyTask(editing.id(), new AutoClassifyTaskUpdateRequest(
                        revision, trimmed, editing.enabled(), hasPickup, hasClassify,
                        finalDetection, cacheLocationRef, areas, editing.collectionPriority(),
                        hasClassify && robotOverflowEnabled, cleanup,
                        overflowEnabled && !overflowDestRef.isBlank() ? overflowDestRef : null,
                        finalPackPolicy, kind, editing.followUpTaskRef(),
                        editing.followUpDelaySeconds(), editing.followUpEnabled(), remainder,
                        editing.robotWarehouseMixedBoxes(),
                        editing.packingRecoveryStandBeforePlaceEnabled(),
                        sourceBoxPreprocess));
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
        if (kind != AutoClassifyDefinition.Kind.CLASSIFICATION) {
            graphics.text(font, Component.literal("检测位置"), left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
            boolean isRegionDetection = detectionRef != null && detectionRef.startsWith("region:");
            graphics.text(font, Component.literal(isRegionDetection ? "检测间隔" : "半径 / 间隔"),
                    left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
        }
        graphics.text(font, Component.literal("缓存位置"), left, ry, 0xFFDDDDDD);
        if (kind == AutoClassifyDefinition.Kind.PICKUP) {
            ry += ROW + 2;
            graphics.text(font, Component.literal("缓存打包"), left, ry, 0xFFDDDDDD);
            if (cachePackingEnabled) {
                ry += ROW + 2;
                graphics.text(font, Component.literal("空盒位置"), left, ry, 0xFFDDDDDD);
            }
        }
        if (kind != AutoClassifyDefinition.Kind.PICKUP) {
            ry += ROW + 2;
            graphics.text(font, Component.literal("目标分类区"), left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
            graphics.text(font, Component.literal("预处理/让位"), left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
            graphics.text(font, Component.literal("空盒仓库"), left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
            graphics.text(font, Component.literal("溢出处理"), left, ry, 0xFFDDDDDD);
            ry += ROW + 2;
            graphics.text(font, Component.literal("收尾暂存"), left, ry, 0xFFDDDDDD);
        }
        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
