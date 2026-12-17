package dev.stowling.client.menu;

import dev.stowling.client.menu.ResourcePickerScreen.Kind;
import dev.stowling.v2.config.StorageSettingsStore;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.StorageAutomationSettings;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class StorageSettingsScreen extends MenuScreen {
    private final MenuContext context;
    private CoordinateDirectory directory;
    private StorageSettingsStore.Snapshot snapshot;
    private boolean cleanupEnabled;
    private List<String> tempRefs = new ArrayList<>();
    private List<String> emptyBoxRefs = new ArrayList<>();
    private String fallbackRef = "";
    private List<String> overflowRefs = new ArrayList<>();
    private String unstackableRef = "";
    private boolean robotEnabled;
    private List<String> robotRefs = new ArrayList<>();
    private Component notice;
    private Component feedback;
    private boolean feedbackError;

    StorageSettingsScreen(Screen parent, MenuContext context) {
        super(parent, label("global_storage_settings"));
        this.context = context;
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int totalW = panelWidth();
        addButton(Component.translatable("gui.back"), left, footerY(), 80, this::onClose);
        if (snapshot == null) {
            notice = label("loading");
            load();
            return;
        }
        notice = null;
        int fx = left + 96;
        int fw = Math.min(340, totalW - 100);
        int y = SUB_CONTENT_Y + 4;

        addToggle(label("storage_cleanup_enabled"), fx, y, 160, cleanupEnabled,
                v -> cleanupEnabled = v);
        addToggle(label("robot_warehouse"), fx + 164, y, 160, robotEnabled,
                v -> robotEnabled = v);
        y += ROW + 4;

        addButton(Component.literal(TaskEditorData.summarizeRefs(directory, tempRefs)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION), tempRefs,
                        picked -> tempRefs = new ArrayList<>(picked))));
        y += ROW + 2;

        addButton(Component.literal(TaskEditorData.summarizeRefs(directory, emptyBoxRefs)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE), emptyBoxRefs,
                        picked -> emptyBoxRefs = new ArrayList<>(picked))));
        y += ROW + 2;

        addButton(Component.literal(TaskEditorData.resolveRefLabel(directory, fallbackRef)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE), fallbackRef, true,
                        picked -> fallbackRef = picked)));
        y += ROW + 2;

        addButton(Component.literal(TaskEditorData.summarizeRefs(directory, overflowRefs)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION), overflowRefs,
                        picked -> overflowRefs = new ArrayList<>(picked))));
        y += ROW + 2;

        addButton(Component.literal(TaskEditorData.resolveRefLabel(directory, unstackableRef)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.single(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.REGION), unstackableRef, true,
                        picked -> unstackableRef = picked)));
        y += ROW + 2;

        addButton(Component.literal(TaskEditorData.summarizeRefs(directory, robotRefs)),
                fx, y, fw, () -> minecraft.gui.setScreen(ResourcePickerScreen.multi(
                        this, label("pick_location"), directory,
                        EnumSet.of(Kind.COORDINATE, Kind.REGION), robotRefs,
                        picked -> robotRefs = new ArrayList<>(picked))));

        addButton(label("save"), left + 84, footerY(), 80, this::save);
    }

    private void load() {
        var controls = context.controls();
        if (controls == null) {
            notice = label("unavailable");
            return;
        }
        CompletableFuture.runAsync(() -> {
            directory = controls.coordinateDirectory();
            snapshot = controls.storageSettings();
        }).whenComplete((ok, failure) -> minecraft.execute(() -> {
            if (failure == null && snapshot != null) {
                populate(snapshot.settings());
                rebuildWidgets();
            } else {
                notice = label("load_failed");
            }
        }));
    }

    private void populate(StorageAutomationSettings s) {
        cleanupEnabled = s.cleanupEnabled();
        tempRefs = combineRefs(s.temporaryCoordinateIds(), s.temporaryRegionIds());
        emptyBoxRefs = prefixIds("coordinate:", s.emptyBoxCoordinateIds());
        fallbackRef = s.fallbackCoordinateId() == null
                ? "" : "coordinate:" + s.fallbackCoordinateId();
        overflowRefs = combineRefs(s.overflowCoordinateIds(), s.overflowRegionIds());
        unstackableRef = s.unstackableOverflowRegionId() == null
                ? "" : "region:" + s.unstackableOverflowRegionId();
        robotEnabled = Boolean.TRUE.equals(s.robotWarehouseEnabled());
        robotRefs = combineRefs(s.robotWarehouseCoordinateIds(), s.robotWarehouseRegionIds());
    }

    private static List<String> combineRefs(List<UUID> coords, List<UUID> regions) {
        List<String> out = new ArrayList<>();
        out.addAll(prefixIds("coordinate:", coords));
        out.addAll(prefixIds("region:", regions));
        return out;
    }

    private static List<String> prefixIds(String prefix, List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return ids.stream().map(id -> prefix + id).toList();
    }

    private static List<UUID> extractIds(List<String> refs, String prefix) {
        List<UUID> out = new ArrayList<>();
        for (String ref : refs) {
            if (ref != null && ref.startsWith(prefix)) {
                try {
                    out.add(UUID.fromString(ref.substring(prefix.length())));
                } catch (IllegalArgumentException ignored) {
                    // Skip invalid UUID.
                }
            }
        }
        return List.copyOf(out);
    }

    private static UUID extractSingle(String ref, String prefix) {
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
        if (controls == null || snapshot == null) {
            return;
        }
        var old = snapshot.settings();
        var next = new StorageAutomationSettings(
                cleanupEnabled,
                old.temporaryContainers(),
                old.emptyBoxContainers(),
                old.fallbackPackingPosition(),
                extractIds(tempRefs, "coordinate:"),
                extractIds(emptyBoxRefs, "coordinate:"),
                extractSingle(fallbackRef, "coordinate:"),
                extractIds(tempRefs, "region:"),
                extractIds(overflowRefs, "coordinate:"),
                extractIds(overflowRefs, "region:"),
                extractSingle(unstackableRef, "region:"),
                robotEnabled,
                extractIds(robotRefs, "coordinate:"),
                extractIds(robotRefs, "region:"));
        String rev = snapshot.revision();
        feedback = label("saving");
        feedbackError = false;
        CompletableFuture.supplyAsync(() -> controls.saveStorageSettings(rev, next))
                .whenComplete((saved, failure) -> minecraft.execute(() -> {
                    if (failure == null && saved != null) {
                        snapshot = saved;
                        feedback = label("saved");
                        feedbackError = false;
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
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, left, SUB_CONTENT_Y + 6,
                    panelWidth(), 0xFFDDDDDD, true);
            return;
        }
        int ry = SUB_CONTENT_Y + 10;
        graphics.text(font, Component.literal("全局开关"), left, ry, 0xFFDDDDDD);
        ry += ROW + 4;
        graphics.text(font, Component.literal("临时存放点"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("空盒供应箱"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("备用打包点"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("总溢出位置"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("不可堆叠溢出"), left, ry, 0xFFDDDDDD);
        ry += ROW + 2;
        graphics.text(font, Component.literal("机器人仓库"), left, ry, 0xFFDDDDDD);
        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
