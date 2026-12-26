package dev.stowling.client.menu;

import dev.stowling.v2.control.CategoryScanRequest;
import dev.stowling.v2.control.CategoryZoneRequest;
import dev.stowling.v2.control.CategoryZoneUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.model.SupportBlockAssignment;
import dev.stowling.v2.model.TaskFolderDefinition;
import dev.stowling.v2.scan.CategoryScanDefinition;
import dev.stowling.v2.scan.CategoryScanDiagnosticLog;
import dev.stowling.v2.scan.CategoryScanResult;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class CategoryZoneEditorScreen extends MenuScreen {
    private static final List<String> RECOGNITION_MODES = List.of(
            "auto", "marker", "container-item", "unstackable");
    private static final List<String> STORAGE_METHODS = List.of(
            "bulk", "mixed", "per-item", "box");
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final CategoryZoneDefinition editing;
    private final CategoryZoneOptions baseOptions;
    private final List<TaskFolderDefinition> folders;
    private String name;
    private UUID folderId;
    private String x1;
    private String y1;
    private String z1;
    private String x2;
    private String y2;
    private String z2;
    private String recognitionMode;
    private String storageMethod;
    private String bulkPercentText;
    private boolean refillLoose;
    private boolean ignoreSupportBlock;
    private String supportBlock;
    private boolean ignoreRepeatedBlocks;
    private boolean autoStandingEnabled;
    private boolean boxPlacementEnabled;
    private CategoryScanDefinition scan;
    private List<CategoryBindingDefinition> bindings;
    private List<SupportBlockAssignment> supportAssignments;
    private EditBox x1Box;
    private EditBox y1Box;
    private EditBox z1Box;
    private EditBox x2Box;
    private EditBox y2Box;
    private EditBox z2Box;
    private Button folderButton;
    private Button recognitionButton;
    private Button storageButton;
    private Button scanButton;
    private boolean busy;
    private Component feedback;
    private boolean feedbackError;

    CategoryZoneEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            CategoryZoneDefinition editing) {
        this(parent, context, directory, editing, null);
    }

    CategoryZoneEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            CategoryZoneDefinition editing, LocationMenuData.ScanCopy copy) {
        super(parent, label(editing == null ? "loc_add_zone" : "loc_edit_zone"));
        this.context = context;
        this.directory = directory;
        this.editing = editing;
        this.folders = LocationMenuData.folders(directory);
        var opts = copy != null ? copy.options() : editing != null && editing.categoryOptions() != null
                ? editing.categoryOptions() : LocationMenuData.defaultOptions();
        this.baseOptions = opts;
        this.recognitionMode = opts.recognitionMode() == null ? "auto" : opts.recognitionMode();
        this.storageMethod = opts.storageMethod() == null ? "bulk" : opts.storageMethod();
        this.bulkPercentText = opts.bulkPercent() == null
                ? "50" : Integer.toString(opts.bulkPercent());
        this.refillLoose = Boolean.TRUE.equals(opts.refillLoose());
        this.ignoreSupportBlock = opts.ignoreSupportBlock();
        this.supportBlock = opts.supportBlock() == null ? "" : opts.supportBlock();
        this.ignoreRepeatedBlocks = opts.ignoreRepeatedBlocks();
        AreaBounds area;
        if (editing == null) {
            this.name = copy == null ? "" : copy.name();
            this.folderId = copy == null ? null : copy.folderId();
            area = copy == null ? null : copy.area();
            if (copy != null) {
                setFeedback(Component.literal("已复制通用设置，请选择新位置并扫描布局"), false);
            }
            this.scan = null;
            this.autoStandingEnabled = false;
            this.boxPlacementEnabled = false;
            this.bindings = List.of();
            this.supportAssignments = List.of();
        } else {
            this.name = editing.name();
            this.folderId = directory.catalog() == null ? null
                    : directory.catalog().placements().get("category-zone:" + editing.id());
            area = editing.overallArea();
            if (area == null && editing.bindings() != null && !editing.bindings().isEmpty()) {
                area = editing.bindings().getFirst().storageArea();
            }
            this.scan = editing.scan();
            this.autoStandingEnabled = this.scan != null && this.scan.autoStandingEnabled();
            this.boxPlacementEnabled = this.scan != null && this.scan.boxPlacementEnabled();
            this.bindings = editing.bindings();
            this.supportAssignments = editing.supportBlockAssignments() == null
                    ? List.of() : editing.supportBlockAssignments();
        }
        this.x1 = area == null ? "0" : Integer.toString(area.firstX());
        this.y1 = area == null ? "64" : Integer.toString(area.firstY());
        this.z1 = area == null ? "0" : Integer.toString(area.firstZ());
        this.x2 = area == null ? "0" : Integer.toString(area.secondX());
        this.y2 = area == null ? "64" : Integer.toString(area.secondY());
        this.z2 = area == null ? "0" : Integer.toString(area.secondZ());
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int fieldX = left + 74;
        int y = SUB_CONTENT_Y + 4;

        addInput(label("name"), fieldX, y, 160, name, v -> name = v);
        folderButton = addButton(folderLabel(), fieldX + 164, y, 140, this::cycleFolder);
        y += ROW + 2;

        recognitionButton = addButton(recognitionLabel(), fieldX, y, 150, this::cycleRecognition);
        storageButton = addButton(storageLabel(), fieldX + 154, y, 150, this::cycleStorage);
        y += ROW + 2;

        addInput(Component.literal("散装%"), fieldX, y, 56, bulkPercentText,
                v -> bulkPercentText = v);
        addToggle(label("zone_refill_loose"), fieldX + 60, y, 118, refillLoose,
                v -> refillLoose = v);
        addToggle(label("zone_ignore_repeat"), fieldX + 182, y, 122, ignoreRepeatedBlocks,
                v -> ignoreRepeatedBlocks = v);
        y += ROW + 2;

        addToggle(label("zone_ignore_support"), fieldX, y, 124, ignoreSupportBlock,
                v -> ignoreSupportBlock = v);
        addInput(label("zone_support_block"), fieldX + 128, y, 176, supportBlock,
                v -> supportBlock = v);
        y += ROW + 4;

        int boxW = 66;
        x1Box = addCoordinateInput(Component.literal("X1"), fieldX, y, boxW, x1, v -> x1 = v,
                parsed -> {
                    setCorner(true, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        y1Box = addCoordinateInput(Component.literal("Y1"), fieldX + 70, y, boxW, y1, v -> y1 = v,
                parsed -> {
                    setCorner(true, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        z1Box = addCoordinateInput(Component.literal("Z1"), fieldX + 140, y, boxW, z1, v -> z1 = v,
                parsed -> {
                    setCorner(true, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        addButton(label("fill_feet"), fieldX + 210, y, 44, () -> fillFeet(true));
        addButton(label("fill_crosshair"), fieldX + 256, y, 44, () -> fillCrosshair(true));
        addButton(label("paste_f3i"), fieldX + 302, y, 60, () -> pasteF3I(true));
        y += ROW + 2;

        x2Box = addCoordinateInput(Component.literal("X2"), fieldX, y, boxW, x2, v -> x2 = v,
                parsed -> {
                    setCorner(false, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        y2Box = addCoordinateInput(Component.literal("Y2"), fieldX + 70, y, boxW, y2, v -> y2 = v,
                parsed -> {
                    setCorner(false, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        z2Box = addCoordinateInput(Component.literal("Z2"), fieldX + 140, y, boxW, z2, v -> z2 = v,
                parsed -> {
                    setCorner(false, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        addButton(label("fill_feet"), fieldX + 210, y, 44, () -> fillFeet(false));
        addButton(label("fill_crosshair"), fieldX + 256, y, 44, () -> fillCrosshair(false));
        addButton(label("paste_f3i"), fieldX + 302, y, 60, () -> pasteF3I(false));
        y += ROW + 4;

        addButton(label("read_litematica"), fieldX, y, 108, this::readLitematica);
        scanButton = addButton(label("zone_scan_now"), fieldX + 112, y, 104, this::runScan);
        scanButton.active = !busy;
        addButton(label("zone_scan_logs"), fieldX + 220, y, 84, this::openScanLogs);
        y += ROW + 2;

        addToggle(Component.literal("手长站位"), fieldX, y, 148, autoStandingEnabled,
                v -> autoStandingEnabled = v);
        addToggle(Component.literal("指定放盒"), fieldX + 152, y, 152, boxPlacementEnabled,
                v -> boxPlacementEnabled = v);

        addButton(label("save"), left, footerY(), 80, this::save).active = !busy;
        addButton(Component.translatable("gui.cancel"), left + 84, footerY(), 80, this::onClose);
    }

    private Component folderLabel() {
        String label = "根目录";
        if (folderId != null) {
            for (var folder : folders) {
                if (folder.id().equals(folderId)) {
                    label = folder.name();
                    break;
                }
            }
        }
        return Component.literal("文件夹: " + label);
    }

    private Component recognitionLabel() {
        return Component.literal("识别: " + LocationMenuData.recognitionLabel(recognitionMode));
    }

    private Component storageLabel() {
        return Component.literal("储存: " + LocationMenuData.storageMethodLabel(storageMethod));
    }

    private void cycleFolder() {
        if (folders.isEmpty()) {
            folderId = null;
        } else if (folderId == null) {
            folderId = folders.getFirst().id();
        } else {
            int idx = -1;
            for (int i = 0; i < folders.size(); i++) {
                if (folders.get(i).id().equals(folderId)) {
                    idx = i;
                    break;
                }
            }
            folderId = (idx < 0 || idx + 1 >= folders.size()) ? null : folders.get(idx + 1).id();
        }
        if (folderButton != null) {
            folderButton.setMessage(folderLabel());
        }
    }

    private void cycleRecognition() {
        int idx = RECOGNITION_MODES.indexOf(recognitionMode);
        recognitionMode = RECOGNITION_MODES.get((idx + 1) % RECOGNITION_MODES.size());
        if (recognitionButton != null) {
            recognitionButton.setMessage(recognitionLabel());
        }
    }

    private void cycleStorage() {
        int idx = STORAGE_METHODS.indexOf(storageMethod);
        storageMethod = STORAGE_METHODS.get((idx + 1) % STORAGE_METHODS.size());
        if (storageButton != null) {
            storageButton.setMessage(storageLabel());
        }
    }

    private AreaBounds parseBounds() {
        try {
            return new AreaBounds(
                    Integer.parseInt(x1.strip()), Integer.parseInt(y1.strip()),
                    Integer.parseInt(z1.strip()), Integer.parseInt(x2.strip()),
                    Integer.parseInt(y2.strip()), Integer.parseInt(z2.strip()));
        } catch (NumberFormatException error) {
            setFeedback(label("invalid_number"), true);
            return null;
        }
    }

    private CategoryZoneOptions buildOptions() {
        var base = baseOptions;
        Integer bulkPercent = base.bulkPercent();
        try {
            if (!bulkPercentText.strip().isEmpty()) {
                bulkPercent = Math.max(0, Math.min(100,
                        Integer.parseInt(bulkPercentText.strip())));
            }
        } catch (NumberFormatException ignored) {
            // Keep existing value if invalid.
        }
        String sup = supportBlock == null || supportBlock.isBlank() ? null : supportBlock.strip();
        return new CategoryZoneOptions(
                base.scopeMode(),
                recognitionMode,
                storageMethod,
                base.noCacheLocation(),
                base.cacheDestination(),
                ignoreSupportBlock,
                sup,
                base.bulkStacks(),
                base.ignoreMarkerPositions(),
                base.ignoredMarkerPositions(),
                ignoreRepeatedBlocks,
                base.multiItemBindingsEnabled(),
                base.multiItemBindings(),
                base.unstackableOverflowRef(),
                refillLoose,
                base.refillLooseFullBoxes(),
                base.perItemLooseStacks(),
                bulkPercent,
                base.arrangement());
    }

    private void runScan() {
        var controls = context.controls();
        var bounds = parseBounds();
        if (controls == null || bounds == null || busy) {
            return;
        }
        var options = buildOptions();
        busy = true;
        if (scanButton != null) {
            scanButton.active = false;
        }
        setFeedback(label("zone_scanning"), false);
        CompletableFuture.supplyAsync(() -> {
            CategoryScanResult preview = controls.scanCategoryZone(
                    new CategoryScanRequest(bounds, null, options, false, null,
                            supportAssignments, List.of(), false,
                            autoStandingEnabled, boxPlacementEnabled));
            return controls.scanCategoryZone(
                    new CategoryScanRequest(bounds, preview.scan(), options, false, null,
                            supportAssignments, List.of(), false,
                            autoStandingEnabled, boxPlacementEnabled));
        }).whenComplete((confirmed, failure) -> minecraft.execute(() -> {
            busy = false;
            if (scanButton != null) {
                scanButton.active = true;
            }
            if (failure == null && confirmed != null) {
                scan = confirmed.scan();
                bindings = confirmed.bindings();
                String extra = confirmed.boxPlacementWarning() == null
                        || confirmed.boxPlacementWarning().isBlank()
                        ? "" : "（" + confirmed.boxPlacementWarning() + "）";
                setFeedback(Component.literal("扫描完成：识别 " + bindings.size()
                        + " 组绑定，点保存生效" + extra), false);
            } else {
                Throwable cause = failure instanceof CompletionException
                        && failure.getCause() != null ? failure.getCause() : failure;
                String msg = cause != null && cause.getMessage() != null
                        ? cause.getMessage() : label("action_failed").getString();
                setFeedback(Component.literal(msg), true);
            }
        }));
    }

    private void openScanLogs() {
        minecraft.gui.setScreen(new ScanLogsScreen(this, context));
    }

    private void readLitematica() {
        setFeedback(label("loading"), false);
        CompletableFuture.supplyAsync(() -> context.litematicaReader().get())
                .whenComplete((snap, failure) -> minecraft.execute(() -> {
                    if (failure != null || snap == null || !snap.hasSelection()) {
                        String msg = snap != null && snap.message() != null
                                && !snap.message().isBlank()
                                ? snap.message() : label("action_failed").getString();
                        setFeedback(Component.literal(msg), true);
                        return;
                    }
                    setCorner(true, snap.firstX(), snap.firstY(), snap.firstZ());
                    setCorner(false, snap.secondX(), snap.secondY(), snap.secondZ());
                    setFeedback(label("litematica_loaded"), false);
                }));
    }

    private void fillFeet(boolean first) {
        var pos = MenuItems.playerFeet(minecraft);
        if (pos != null) {
            setCorner(first, pos.getX(), pos.getY(), pos.getZ());
            setFeedback(label("filled_feet"), false);
        }
    }

    private void fillCrosshair(boolean first) {
        var pos = MenuItems.crosshairBlock(minecraft);
        if (pos == null) {
            setFeedback(label("no_crosshair_block"), true);
            return;
        }
        setCorner(first, pos.getX(), pos.getY(), pos.getZ());
        setFeedback(label("filled_crosshair"), false);
    }

    private void pasteF3I(boolean first) {
        int[] parsed = MenuItems.parseCoordinateTriple(minecraft.keyboardHandler.getClipboard());
        if (parsed == null) {
            setFeedback(label("invalid_clipboard_coords"), true);
            return;
        }
        setCorner(first, parsed[0], parsed[1], parsed[2]);
        setFeedback(label("pasted_coords"), false);
    }

    private void setCorner(boolean first, int x, int y, int z) {
        if (first) {
            x1 = Integer.toString(x);
            y1 = Integer.toString(y);
            z1 = Integer.toString(z);
            if (x1Box != null) {
                x1Box.setValue(x1);
            }
            if (y1Box != null) {
                y1Box.setValue(y1);
            }
            if (z1Box != null) {
                z1Box.setValue(z1);
            }
        } else {
            x2 = Integer.toString(x);
            y2 = Integer.toString(y);
            z2 = Integer.toString(z);
            if (x2Box != null) {
                x2Box.setValue(x2);
            }
            if (y2Box != null) {
                y2Box.setValue(y2);
            }
            if (z2Box != null) {
                z2Box.setValue(z2);
            }
        }
    }

    private void save() {
        var controls = context.controls();
        if (controls == null || busy) {
            return;
        }
        String trimmedName = name == null ? "" : name.strip();
        if (trimmedName.isEmpty()) {
            setFeedback(label("name_required"), true);
            return;
        }
        var bounds = parseBounds();
        if (bounds == null) {
            return;
        }
        var options = buildOptions();
        var policy = options.storagePolicy(StoragePolicy.DEFAULT);
        var payloadBindings = LocationMenuData.toBindingRequests(bindings, scan, policy);
        if (payloadBindings.isEmpty()) {
            setFeedback(label("zone_need_scan_or_binding"), true);
            return;
        }
        var expansion = editing == null || scan != null
                ? null : LocationMenuData.toExpansionRequest(editing.expansion());
        var targetScan = scan;
        var targetSupports = supportAssignments;
        UUID targetFolder = folderId;
        busy = true;
        setFeedback(label("saving"), false);
        CompletableFuture.runAsync(() -> {
            if (editing == null) {
                var res = controls.createCategoryZone(new CategoryZoneRequest(
                        trimmedName, payloadBindings, expansion, options,
                        bounds, targetScan, targetSupports));
                if (targetFolder != null) {
                    var created = res.categoryZones().stream()
                            .filter(z -> trimmedName.equals(z.name()))
                            .reduce((a, b) -> b).orElse(null);
                    if (created != null) {
                        controls.placeCoordinateBookmark(res.revision(),
                                "category-zone:" + created.id(), targetFolder, null);
                    }
                }
            } else {
                var res = controls.updateCategoryZone(editing.id(), new CategoryZoneUpdateRequest(
                        directory.revision(), trimmedName, payloadBindings, expansion, options,
                        bounds, targetScan, false, targetSupports));
                UUID oldFolder = directory.catalog() == null ? null
                        : directory.catalog().placements().get("category-zone:" + editing.id());
                if (oldFolder == null ? targetFolder != null : !oldFolder.equals(targetFolder)) {
                    controls.placeCoordinateBookmark(res.revision(),
                            "category-zone:" + editing.id(), targetFolder, null);
                }
            }
        }).whenComplete((ok, failure) -> minecraft.execute(() -> {
            busy = false;
            if (failure == null) {
                onClose();
            } else {
                Throwable cause = failure instanceof CompletionException
                        && failure.getCause() != null ? failure.getCause() : failure;
                String msg = cause != null && cause.getMessage() != null
                        ? cause.getMessage() : label("action_failed").getString();
                setFeedback(Component.literal("category storage areas must not overlap".equals(msg)
                        ? "箱子已属于其他分类区，请换个位置重新扫描" : msg), true);
            }
        }));
    }

    private void setFeedback(Component message, boolean error) {
        feedback = message;
        feedbackError = error;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        int left = panelLeft();
        int rowY = SUB_CONTENT_Y + 10;
        graphics.text(font, label("name"), left, rowY, 0xFFDDDDDD);
        rowY += ROW + 2;
        graphics.text(font, label("zone_mode"), left, rowY, 0xFFDDDDDD);
        rowY += ROW + 2;
        graphics.text(font, label("zone_bulk_ratio"), left, rowY, 0xFFDDDDDD);
        rowY += ROW + 2;
        graphics.text(font, label("zone_support"), left, rowY, 0xFFDDDDDD);
        rowY += ROW + 4;
        graphics.text(font, Component.literal("总选区 角点1"), left, rowY, 0xFFDDDDDD);
        rowY += ROW + 2;
        graphics.text(font, Component.literal("总选区 角点2"), left, rowY, 0xFFDDDDDD);
        rowY += ROW + 28;
        String status = "当前绑定组: " + bindings.size()
                + (scan == null ? " (未扫描)" : " (已附带扫描布局)");
        graphics.text(font, Component.literal(status), left, rowY, 0xFFAAAAAA);

        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }

    private static final class ScanLogsScreen extends MenuScreen {
        private final MenuContext context;
        private CategoryScanDiagnosticLog.History history;
        private Component notice;

        ScanLogsScreen(Screen parent, MenuContext context) {
            super(parent, label("zone_scan_logs"));
            this.context = context;
        }

        @Override
        protected void init() {
            int left = panelLeft();
            addButton(Component.translatable("gui.back"), left, footerY(), 80, this::onClose);
            addButton(label("clear"), left + 84, footerY(), 76, this::clearLogs);
            notice = label("loading");
            var controls = context.controls();
            if (controls != null) {
                CompletableFuture.supplyAsync(controls::categoryScanDiagnostics)
                        .whenComplete((h, err) -> minecraft.execute(() -> {
                            if (err == null && h != null) {
                                history = h;
                                showHistory();
                            } else {
                                notice = label("load_failed");
                            }
                        }));
            }
        }

        private void clearLogs() {
            var controls = context.controls();
            if (controls == null) {
                return;
            }
            CompletableFuture.supplyAsync(controls::clearCategoryScanDiagnostics)
                    .whenComplete((h, err) -> minecraft.execute(() -> {
                        history = h;
                        rebuildWidgets();
                    }));
        }

        private void showHistory() {
            var scans = history == null ? List.<CategoryScanDiagnosticLog.Summary>of()
                    : history.scans();
            if (scans.isEmpty()) {
                notice = label("empty.scan_logs");
                return;
            }
            notice = null;
            int rowWidth = panelWidth() - 12;
            var contents = LinearLayout.vertical().spacing(4);
            for (var s : scans) {
                String line = "[" + s.state() + "] " + s.operation()
                        + " · 有效分片 " + s.validSlices() + "/" + s.totalSlices()
                        + " (" + s.elapsedMillis() + "ms)\n" + s.message();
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
