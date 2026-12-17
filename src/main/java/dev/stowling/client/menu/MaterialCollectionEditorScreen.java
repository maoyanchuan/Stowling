package dev.stowling.client.menu;

import dev.stowling.client.automation.LitematicMaterials;
import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.v2.control.TaskFolderListResponse;
import dev.stowling.v2.control.TaskRequest;
import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.TaskUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.EmptyBoxWarehousePolicy;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.model.TaskCleanupPolicy.YieldMode;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskResumeMode;
import dev.stowling.v2.runtime.MaterialHistory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class MaterialCollectionEditorScreen extends MenuScreen {
    private static final List<String> DELIVERY_MODES = List.of("INDEPENDENT", "TOP_UP", "APPEND");
    private static final int LIST_Y = SUB_CONTENT_Y + ROW * 5 + 16;
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final TaskFolderListResponse folders;
    private final String revision;
    private final TaskDefinition editing;
    private String name;
    private UUID folderId;
    private List<String> sourceRefs;
    private String targetRef;
    private String deliveryMode;
    private boolean boxedDelivery;
    private boolean singleMaterialBoxes;
    private String emptyBoxRef;
    private boolean iceInsteadOfWater;
    private boolean skipWater;
    private boolean skipLava;
    private YieldMode yieldMode;
    private Map<String, Integer> schematicMaterials;
    private Map<String, Integer> manualMaterials;
    private AbstractScrollArea list;
    private Component feedback;
    private boolean feedbackError;

    MaterialCollectionEditorScreen(Screen parent, MenuContext context,
            CoordinateDirectory directory, TaskFolderListResponse folders,
            String revision, TaskDefinition editing) {
        super(parent, label("task_type.collect_materials"));
        this.context = context;
        this.directory = directory;
        this.folders = folders;
        this.revision = revision;
        this.editing = editing;
        if (editing == null) {
            this.name = "自动收集材料";
            this.folderId = null;
            this.sourceRefs = new ArrayList<>();
            this.targetRef = "";
            this.deliveryMode = "INDEPENDENT";
            this.boxedDelivery = false;
            this.singleMaterialBoxes = false;
            this.emptyBoxRef = "";
            this.iceInsteadOfWater = false;
            this.skipWater = false;
            this.skipLava = false;
            this.yieldMode = YieldMode.STAGE;
            this.schematicMaterials = new LinkedHashMap<>();
            this.manualMaterials = new LinkedHashMap<>();
        } else {
            this.name = editing.name();
            this.folderId = editing.folderId();
            var params = editing.steps().getFirst().parameters();
            var refs = TaskEditorData.parseStringList(params.get("sourceZoneRefs"));
            if (refs.isEmpty() && params.containsKey("sourceZoneRef")) {
                refs = List.of(params.get("sourceZoneRef"));
            }
            this.sourceRefs = new ArrayList<>(refs);
            this.targetRef = params.getOrDefault("targetRef", "");
            this.deliveryMode = params.getOrDefault("deliveryMode", "TOP_UP");
            this.boxedDelivery = "true".equalsIgnoreCase(params.get("boxedDelivery"));
            this.singleMaterialBoxes = "true".equalsIgnoreCase(params.get("singleMaterialBoxes"));
            this.iceInsteadOfWater = "true".equalsIgnoreCase(params.get("iceInsteadOfWater"));
            this.skipWater = "true".equalsIgnoreCase(params.get("skipWaterBuckets"));
            this.skipLava = "true".equalsIgnoreCase(params.get("skipLava"));
            this.schematicMaterials = TaskEditorData.parseIntMap(params.get("materials"));
            this.manualMaterials = TaskEditorData.parseIntMap(params.get("manualMaterials"));
            var cleanup = editing.cleanupPolicy();
            this.yieldMode = cleanup != null && cleanup.yieldMode() != null
                    ? cleanup.yieldMode() : YieldMode.STAGE;
            if (cleanup != null && cleanup.emptyBoxWarehouse() != null
                    && cleanup.emptyBoxWarehouse().warehouseRef() != null) {
                this.emptyBoxRef = cleanup.emptyBoxWarehouse().warehouseRef();
            } else if (cleanup != null && cleanup.emptyBoxRefs() != null
                    && !cleanup.emptyBoxRefs().isEmpty()) {
                this.emptyBoxRef = cleanup.emptyBoxRefs().getFirst();
            } else {
                this.emptyBoxRef = "";
            }
        }
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int totalW = panelWidth();
        int half = (totalW - 4) / 2;
        int y = SUB_CONTENT_Y;

        addInput(label("name"), left, y, half, name, v -> name = v);
        addButton(Component.literal("交付: " + deliveryLabel(deliveryMode)),
                left + half + 4, y, half, () -> {
                    int idx = DELIVERY_MODES.indexOf(deliveryMode);
                    deliveryMode = DELIVERY_MODES.get((idx + 1) % DELIVERY_MODES.size());
                    rebuildWidgets();
                });
        y += ROW + 2;

        addButton(Component.literal("来源: "
                + TaskEditorData.summarizeRefs(directory, sourceRefs)),
                left, y, half, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.CATEGORY_ZONE, Kind.REGION, Kind.FOLDER),
                        sourceRefs, picked -> sourceRefs = new ArrayList<>(picked))));
        addButton(Component.literal("交付点: "
                + TaskEditorData.resolveRefLabel(directory, targetRef)),
                left + half + 4, y, half, () -> minecraft.gui.setScreen(
                        ResourcePickerScreen.single(this, label("pick_location"), directory,
                                EnumSet.of(Kind.COORDINATE, Kind.REGION), targetRef, false,
                                picked -> targetRef = picked)));
        y += ROW + 2;

        addToggle(label("mat_boxed"), left, y, 100, boxedDelivery, v -> {
            boxedDelivery = v;
            rebuildWidgets();
        });
        if (boxedDelivery) {
            addButton(Component.literal(singleMaterialBoxes ? "纯净盒" : "混杂盒"),
                    left + 104, y, 66, () -> {
                        singleMaterialBoxes = !singleMaterialBoxes;
                        rebuildWidgets();
                    });
            addButton(Component.literal("空盒: "
                    + TaskEditorData.resolveRefLabel(directory, emptyBoxRef)),
                    left + 174, y, Math.max(80, totalW - 174), () -> minecraft.gui.setScreen(
                            ResourcePickerScreen.single(this, label("pick_location"), directory,
                                    EnumSet.of(Kind.COORDINATE, Kind.REGION), emptyBoxRef, true,
                                    picked -> emptyBoxRef = picked)));
        }
        y += ROW + 2;

        addToggle(label("mat_ice"), left, y, 92, iceInsteadOfWater, v -> iceInsteadOfWater = v);
        addToggle(label("mat_skip_water"), left + 96, y, 84, skipWater, v -> skipWater = v);
        addToggle(label("mat_skip_lava"), left + 184, y, 88, skipLava, v -> skipLava = v);
        addButton(Component.literal("让位: "
                + RefreshCacheEditorScreen.yieldLabel(yieldMode)),
                left + 276, y, Math.max(76, totalW - 276), () -> {
                    yieldMode = yieldMode == YieldMode.NEVER ? YieldMode.STAGE : YieldMode.NEVER;
                    rebuildWidgets();
                });
        y += ROW + 2;

        addButton(label("mat_add_item"), left, y, 80, () -> minecraft.gui.setScreen(
                ItemPickerScreen.materials(this, label("mat_add_item"), picked -> {
                    manualMaterials.merge(picked.id(), 64, Integer::sum);
                    rebuildWidgets();
                })));
        addButton(label("mat_import_litematic"), left + 84, y, 96, this::openSchematicImport);
        addButton(label("mat_clear_list"), left + 184, y, 76, () -> {
            schematicMaterials.clear();
            manualMaterials.clear();
            showMaterials();
        });
        if (editing != null) {
            addButton(label("mat_history"), left + 264, y, 80, () -> minecraft.gui.setScreen(
                    new MaterialHistoryScreen(this, context, editing.id(), editing.name())));
        }

        addButton(label("save"), left, footerY(), 80, this::save);
        addButton(Component.translatable("gui.cancel"), left + 84, footerY(), 80, this::onClose);
        showMaterials();
    }

    private void openSchematicImport() {
        minecraft.gui.setScreen(new SchematicImportScreen(this, loaded -> {
            schematicMaterials = new LinkedHashMap<>(loaded);
            feedback = Component.literal("已导入 " + loaded.size() + " 种投影材料");
            feedbackError = false;
        }));
    }

    private void showMaterials() {
        if (list != null) {
            removeWidget(list);
            list = null;
        }
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(2);
        addMaterialGroup(contents, "手动材料", manualMaterials, rowWidth);
        addMaterialGroup(contents, "投影材料", schematicMaterials, rowWidth);
        if (manualMaterials.isEmpty() && schematicMaterials.isEmpty()) {
            contents.addChild(new MultiLineTextWidget(
                    Component.literal("材料清单为空，点击「添加物品」或「导入投影文件」。"), font)
                    .setMaxWidth(rowWidth));
        }
        var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
        layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
    }

    private void addMaterialGroup(LinearLayout contents, String heading,
            Map<String, Integer> map, int rowWidth) {
        if (map.isEmpty()) {
            return;
        }
        contents.addChild(new MultiLineTextWidget(
                Component.literal(heading + " (" + map.size() + " 种)"), font)
                .setMaxWidth(rowWidth));
        for (var entry : List.copyOf(map.entrySet())) {
            String id = entry.getKey();
            int count = entry.getValue();
            var line = contents.addChild(LinearLayout.horizontal().spacing(3));
            line.addChild(button(Component.literal("+64"), 34, () -> {
                map.put(id, count + 64);
                showMaterials();
            }));
            line.addChild(button(Component.literal("-64"), 34, () -> {
                if (count > 64) {
                    map.put(id, count - 64);
                } else {
                    map.remove(id);
                }
                showMaterials();
            }));
            line.addChild(button(label("delete"), 38, () -> {
                map.remove(id);
                showMaterials();
            }));
            line.addChild(new MultiLineTextWidget(
                    Component.literal(id + "  ×" + count), font)
                    .setMaxWidth(Math.max(80, rowWidth - 118)));
        }
    }

    private static String deliveryLabel(String mode) {
        return switch (mode) {
            case "TOP_UP" -> "补齐交付";
            case "APPEND" -> "追加交付";
            default -> "独立交付";
        };
    }

    private void save() {
        var controls = context.controls();
        String trimmed = name == null ? "" : name.strip();
        if (controls == null || trimmed.isEmpty()) {
            feedback = label("name_required");
            feedbackError = true;
            return;
        }
        if (sourceRefs.isEmpty() || targetRef == null || targetRef.isBlank()) {
            feedback = label("pick_location_required");
            feedbackError = true;
            return;
        }
        if (schematicMaterials.isEmpty() && manualMaterials.isEmpty()) {
            feedback = label("mat_need_items");
            feedbackError = true;
            return;
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("targetRef", targetRef);
        params.put("sourceZoneRefs", TaskEditorData.toJsonStringList(sourceRefs));
        params.put("materials", TaskEditorData.toJsonIntMap(schematicMaterials));
        if (!manualMaterials.isEmpty()) {
            params.put("manualMaterials", TaskEditorData.toJsonIntMap(manualMaterials));
        }
        params.put("deliveryMode", deliveryMode);
        params.put("boxedDelivery", Boolean.toString(boxedDelivery));
        params.put("singleMaterialBoxes", Boolean.toString(singleMaterialBoxes));
        params.put("iceInsteadOfWater", Boolean.toString(iceInsteadOfWater));
        params.put("skipWaterBuckets", Boolean.toString(skipWater));
        params.put("skipLava", Boolean.toString(skipLava));

        var oldCleanup = editing == null ? null : editing.cleanupPolicy();
        List<String> boxCoords = emptyBoxRef.startsWith("coordinate:")
                ? List.of(emptyBoxRef) : List.of();
        EmptyBoxWarehousePolicy ebw = emptyBoxRef.startsWith("region:")
                ? new EmptyBoxWarehousePolicy(boxedDelivery, emptyBoxRef, false, 0) : null;
        var cleanup = new TaskCleanupPolicy(
                oldCleanup == null ? null : oldCleanup.destinationRef(),
                TaskResumeMode.CONTINUE,
                boxCoords,
                oldCleanup == null ? null : oldCleanup.packingPositionRef(),
                ebw,
                oldCleanup == null ? null : oldCleanup.storageExperiments(),
                yieldMode);

        String stepId = editing != null && !editing.steps().isEmpty()
                && editing.steps().getFirst().id() != null
                ? editing.steps().getFirst().id().toString() : null;
        var steps = List.of(new TaskStepRequest(stepId, "COLLECT_SCHEMATIC_MATERIALS", params));
        feedback = label("saving");
        feedbackError = false;
        CompletableFuture.runAsync(() -> {
            if (editing == null) {
                controls.createTask(new TaskRequest(trimmed, TaskPriority.NORMAL, false, steps,
                        null, null, false, false, folderId, cleanup, null));
            } else {
                controls.updateTask(editing.id(), new TaskUpdateRequest(
                        revision, trimmed, editing.priority(), editing.repeatWhenIdle(), steps,
                        editing.interruptionMode(), editing.interruptionTaskRef(),
                        editing.defaultInterruptionFlow(), editing.requeueAfterInterruption(),
                        folderId, cleanup, null));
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

    private static final class SchematicImportScreen extends MenuScreen {
        private final java.util.function.Consumer<Map<String, Integer>> onLoaded;
        private String pathInput = "";
        private Component feedback;
        private boolean feedbackError;

        SchematicImportScreen(Screen parent,
                java.util.function.Consumer<Map<String, Integer>> onLoaded) {
            super(parent, label("mat_import_litematic"));
            this.onLoaded = onLoaded;
        }

        @Override
        protected void init() {
            int left = panelLeft();
            int totalW = panelWidth();
            addInput(Component.literal("粘贴 .litematic 文件路径"), left, SUB_CONTENT_Y,
                    totalW - 68, pathInput, v -> pathInput = v);
            addButton(label("import_now"), left + totalW - 64, SUB_CONTENT_Y, 64,
                    () -> importFile(Path.of(pathInput.strip())));
            addButton(Component.translatable("gui.back"), left, footerY(), 80, this::onClose);

            Path schematicsDir = FabricLoader.getInstance().getGameDir().resolve("schematics");
            var contents = LinearLayout.vertical().spacing(3);
            int rowWidth = totalW - 12;
            List<Path> files = new ArrayList<>();
            if (Files.isDirectory(schematicsDir)) {
                try (var stream = Files.walk(schematicsDir, 3)) {
                    stream.filter(p -> Files.isRegularFile(p)
                            && p.getFileName().toString().endsWith(".litematic"))
                            .limit(80)
                            .forEach(files::add);
                } catch (IOException ignored) {
                    // Directory unreadable.
                }
            }
            if (files.isEmpty()) {
                contents.addChild(new MultiLineTextWidget(
                        Component.literal("schematics 目录未找到投影文件，可在上方直接输入完整路径。"),
                        font).setMaxWidth(rowWidth));
            } else {
                for (var file : files) {
                    var line = contents.addChild(LinearLayout.horizontal().spacing(4));
                    line.addChild(button(label("import_now"), 56, () -> importFile(file)));
                    String rel = schematicsDir.relativize(file).toString();
                    line.addChild(new MultiLineTextWidget(Component.literal(rel), font)
                            .setMaxWidth(Math.max(80, rowWidth - 64)));
                }
            }
            addList(contents, left, SUB_CONTENT_Y + ROW + 6,
                    footerY() - SUB_CONTENT_Y - ROW - 14);
        }

        private void importFile(Path file) {
            feedback = label("loading");
            feedbackError = false;
            CompletableFuture.supplyAsync(() -> {
                try (var in = Files.newInputStream(file)) {
                    return LitematicMaterials.read(in);
                } catch (IOException error) {
                    throw new CompletionException(error);
                }
            }).whenComplete((preview, failure) -> minecraft.execute(() -> {
                if (failure == null && preview != null && !preview.items().isEmpty()) {
                    onLoaded.accept(preview.items());
                    onClose();
                } else {
                    feedback = label("import_failed");
                    feedbackError = true;
                }
            }));
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
            super.extractRenderState(graphics, x, y, delta);
            if (feedback != null) {
                graphics.text(font, feedback, panelLeft() + 92, footerY() + 6,
                        feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
            }
        }
    }

    private static final class MaterialHistoryScreen extends MenuScreen {
        private static final DateTimeFormatter TIME = DateTimeFormatter
                .ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
        private final MenuContext context;
        private final UUID taskId;
        private Component notice;

        MaterialHistoryScreen(Screen parent, MenuContext context, UUID taskId, String taskName) {
            super(parent, Component.literal(taskName + " · 交付历史"));
            this.context = context;
            this.taskId = taskId;
        }

        @Override
        protected void init() {
            int left = panelLeft();
            addButton(Component.translatable("gui.back"), left, footerY(), 80, this::onClose);
            notice = label("loading");
            var controls = context.controls();
            if (controls != null) {
                CompletableFuture.supplyAsync(() -> controls.materialHistory(taskId))
                        .whenComplete((entries, failure) -> minecraft.execute(() -> {
                            if (failure != null || entries == null) {
                                notice = label("load_failed");
                                return;
                            }
                            if (entries.isEmpty()) {
                                notice = label("empty.material_history");
                                return;
                            }
                            notice = null;
                            showEntries(entries);
                        }));
            }
        }

        private void showEntries(List<MaterialHistory.Entry> entries) {
            int rowWidth = panelWidth() - 12;
            var contents = LinearLayout.vertical().spacing(4);
            for (var e : entries) {
                int req = e.required().values().stream().mapToInt(Integer::intValue).sum();
                int del = e.delivered().values().stream().mapToInt(Integer::intValue).sum();
                int rem = e.remaining().values().stream().mapToInt(Integer::intValue).sum();
                String line = TIME.format(Instant.ofEpochMilli(e.time()))
                        + "  [" + e.state() + "]  需求:" + req
                        + "  已交付:" + del + "  剩余:" + rem
                        + "  箱数:" + e.chests().size();
                contents.addChild(new MultiLineTextWidget(Component.literal(line), font)
                        .setMaxWidth(rowWidth));
            }
            addList(contents, panelLeft(), SUB_CONTENT_Y + 4, footerY() - SUB_CONTENT_Y - 12);
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
            super.extractRenderState(graphics, x, y, delta);
            if (notice != null) {
                graphics.textWithWordWrap(font, notice, panelLeft(), SUB_CONTENT_Y + 6,
                        panelWidth(), 0xFFDDDDDD, true);
            }
        }
    }
}
