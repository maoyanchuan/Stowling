package dev.stowling.client.menu;

import dev.stowling.v2.control.RegionRequest;
import dev.stowling.v2.control.RegionUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.TaskFolderDefinition;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class RegionEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final RegionDefinition editing;
    private final List<TaskFolderDefinition> folders;
    private String name;
    private UUID folderId;
    private boolean storageEnabled;
    private RegionStorageMode storageMode;
    private String x1;
    private String y1;
    private String z1;
    private String x2;
    private String y2;
    private String z2;
    private EditBox x1Box;
    private EditBox y1Box;
    private EditBox z1Box;
    private EditBox x2Box;
    private EditBox y2Box;
    private EditBox z2Box;
    private Button folderButton;
    private Button modeButton;
    private boolean saving;
    private Component feedback;
    private boolean feedbackError;

    RegionEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            RegionDefinition editing) {
        super(parent, label(editing == null ? "loc_add_region" : "loc_edit_region"));
        this.context = context;
        this.directory = directory;
        this.editing = editing;
        this.folders = LocationMenuData.folders(directory);
        if (editing == null) {
            this.name = "";
            this.folderId = null;
            this.storageMode = RegionStorageMode.NORMAL;
            this.x1 = "0";
            this.y1 = "64";
            this.z1 = "0";
            this.x2 = "0";
            this.y2 = "64";
            this.z2 = "0";
        } else {
            this.name = editing.name();
            this.folderId = directory.catalog() == null ? null
                    : directory.catalog().placements().get("region:" + editing.id());
            this.storageEnabled = editing.storageEnabled();
            this.storageMode = editing.storageMode();
            this.x1 = Integer.toString(editing.firstX());
            this.y1 = Integer.toString(editing.firstY());
            this.z1 = Integer.toString(editing.firstZ());
            this.x2 = Integer.toString(editing.secondX());
            this.y2 = Integer.toString(editing.secondY());
            this.z2 = Integer.toString(editing.secondZ());
        }
    }

    @Override
    protected void init() {
        int left = panelLeft();
        int fieldX = left + 76;
        int fieldWidth = Math.min(280, panelWidth() - 80);
        int y = SUB_CONTENT_Y + 4;

        addInput(label("name"), fieldX, y, fieldWidth, name, v -> name = v);
        y += ROW + 2;

        folderButton = addButton(folderLabel(), fieldX, y, 136, this::cycleFolder);
        addToggle(Component.literal("设为储存区"), fieldX + 140, y, 140, storageEnabled, enabled -> {
            storageEnabled = enabled;
            modeButton.active = enabled;
        });
        y += ROW + 4;

        addButton(label("read_litematica"), fieldX, y, 136, this::readLitematica);
        modeButton = addButton(modeLabel(), fieldX + 140, y, 140, this::cycleMode);
        modeButton.active = storageEnabled;
        y += ROW + 6;

        int col1X = left + 18;
        int col2X = left + 180;
        int boxW = 90;
        int cornerY = y + 12;

        x1Box = addCoordinateInput(Component.literal("X1"), col1X, cornerY, boxW, x1, v -> x1 = v,
                parsed -> {
                    setCorner(true, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        y1Box = addCoordinateInput(Component.literal("Y1"), col1X, cornerY + ROW, boxW, y1,
                v -> y1 = v, parsed -> {
                    setCorner(true, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        z1Box = addCoordinateInput(Component.literal("Z1"), col1X, cornerY + ROW * 2, boxW, z1,
                v -> z1 = v, parsed -> {
                    setCorner(true, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        addButton(label("fill_feet"), col1X, cornerY + ROW * 3 + 2, 44, () -> fillFeet(true));
        addButton(label("fill_crosshair"), col1X + 46, cornerY + ROW * 3 + 2, 44,
                () -> fillCrosshair(true));
        addButton(label("paste_f3i"), col1X, cornerY + ROW * 4 + 4, 90, () -> pasteF3I(true));

        x2Box = addCoordinateInput(Component.literal("X2"), col2X, cornerY, boxW, x2, v -> x2 = v,
                parsed -> {
                    setCorner(false, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        y2Box = addCoordinateInput(Component.literal("Y2"), col2X, cornerY + ROW, boxW, y2,
                v -> y2 = v, parsed -> {
                    setCorner(false, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        z2Box = addCoordinateInput(Component.literal("Z2"), col2X, cornerY + ROW * 2, boxW, z2,
                v -> z2 = v, parsed -> {
                    setCorner(false, parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        addButton(label("fill_feet"), col2X, cornerY + ROW * 3 + 2, 44, () -> fillFeet(false));
        addButton(label("fill_crosshair"), col2X + 46, cornerY + ROW * 3 + 2, 44,
                () -> fillCrosshair(false));
        addButton(label("paste_f3i"), col2X, cornerY + ROW * 4 + 4, 90, () -> pasteF3I(false));

        addButton(label("save"), left, footerY(), 80, this::save).active = !saving;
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

    private Component modeLabel() {
        return Component.literal("储存: " + LocationMenuData.storageModeLabel(storageMode));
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

    private void cycleMode() {
        var modes = RegionStorageMode.values();
        storageMode = modes[(storageMode.ordinal() + 1) % modes.length];
        if (modeButton != null) {
            modeButton.setMessage(modeLabel());
        }
    }

    private void readLitematica() {
        setFeedback(label("loading"), false);
        CompletableFuture.supplyAsync(() -> context.litematicaReader().get())
                .whenComplete((snap, failure) -> minecraft.execute(() -> {
                    if (failure != null || snap == null) {
                        setFeedback(label("action_failed"), true);
                        return;
                    }
                    if (!snap.hasSelection()) {
                        String msg = snap.message() == null || snap.message().isBlank()
                                ? label("action_failed").getString() : snap.message();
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
        if (pos == null) {
            return;
        }
        setCorner(first, pos.getX(), pos.getY(), pos.getZ());
        setFeedback(label("filled_feet"), false);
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
        if (controls == null || saving) {
            return;
        }
        String trimmedName = name == null ? "" : name.strip();
        if (trimmedName.isEmpty()) {
            setFeedback(label("name_required"), true);
            return;
        }
        int px1;
        int py1;
        int pz1;
        int px2;
        int py2;
        int pz2;
        try {
            px1 = Integer.parseInt(x1.strip());
            py1 = Integer.parseInt(y1.strip());
            pz1 = Integer.parseInt(z1.strip());
            px2 = Integer.parseInt(x2.strip());
            py2 = Integer.parseInt(y2.strip());
            pz2 = Integer.parseInt(z2.strip());
        } catch (NumberFormatException error) {
            setFeedback(label("invalid_number"), true);
            return;
        }
        UUID targetFolder = folderId;
        boolean enabled = storageEnabled;
        var mode = storageMode;
        saving = true;
        setFeedback(label("saving"), false);
        CompletableFuture.runAsync(() -> {
            if (editing == null) {
                var res = controls.createRegion(new RegionRequest(
                        trimmedName, px1, py1, pz1, px2, py2, pz2, mode), enabled);
                if (targetFolder != null) {
                    var created = res.regions().stream()
                            .filter(r -> trimmedName.equals(r.name()))
                            .reduce((a, b) -> b).orElse(null);
                    if (created != null) {
                        controls.placeCoordinateBookmark(res.revision(),
                                "region:" + created.id(), targetFolder, null);
                    }
                }
            } else {
                var res = controls.updateRegion(editing.id(), new RegionUpdateRequest(
                        directory.revision(), trimmedName, px1, py1, pz1, px2, py2, pz2, mode), enabled);
                UUID oldFolder = directory.catalog() == null ? null
                        : directory.catalog().placements().get("region:" + editing.id());
                if (oldFolder == null ? targetFolder != null : !oldFolder.equals(targetFolder)) {
                    controls.placeCoordinateBookmark(res.revision(),
                            "region:" + editing.id(), targetFolder, null);
                }
            }
        }).whenComplete((ok, failure) -> minecraft.execute(() -> {
            saving = false;
            if (failure == null) {
                onClose();
            } else {
                Throwable cause = failure instanceof CompletionException
                        && failure.getCause() != null ? failure.getCause() : failure;
                String msg = cause != null && cause.getMessage() != null
                        ? cause.getMessage() : label("action_failed").getString();
                setFeedback(Component.literal(msg), true);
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
        graphics.text(font, label("folder"), left, rowY, 0xFFDDDDDD);

        int cornerHeaderY = SUB_CONTENT_Y + 4 + (ROW + 2) * 2 + 2 + ROW + 6;
        graphics.text(font, Component.literal("角点 1"), left + 18, cornerHeaderY, 0xFFFFFFFF);
        graphics.text(font, Component.literal("角点 2"), left + 180, cornerHeaderY, 0xFFFFFFFF);
        int cy = cornerHeaderY + 18;
        graphics.text(font, Component.literal("X:"), left + 4, cy, 0xFFDDDDDD);
        graphics.text(font, Component.literal("Y:"), left + 4, cy + ROW, 0xFFDDDDDD);
        graphics.text(font, Component.literal("Z:"), left + 4, cy + ROW * 2, 0xFFDDDDDD);
        graphics.text(font, Component.literal("X:"), left + 166, cy, 0xFFDDDDDD);
        graphics.text(font, Component.literal("Y:"), left + 166, cy + ROW, 0xFFDDDDDD);
        graphics.text(font, Component.literal("Z:"), left + 166, cy + ROW * 2, 0xFFDDDDDD);

        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
