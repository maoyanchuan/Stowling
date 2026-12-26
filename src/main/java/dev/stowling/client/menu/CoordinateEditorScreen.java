package dev.stowling.client.menu;

import dev.stowling.v2.control.CoordinateRequest;
import dev.stowling.v2.control.CoordinateUpdateRequest;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.CoordinatePoint;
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

final class CoordinateEditorScreen extends MenuScreen {
    private final MenuContext context;
    private final CoordinateDirectory directory;
    private final CoordinatePoint editing;
    private final List<TaskFolderDefinition> folders;
    private String name;
    private UUID folderId;
    private String dimension;
    private String xText;
    private String yText;
    private String zText;
    private String radiusText;
    private EditBox xBox;
    private EditBox yBox;
    private EditBox zBox;
    private EditBox dimBox;
    private Button folderButton;
    private boolean saving;
    private Component feedback;
    private boolean feedbackError;

    CoordinateEditorScreen(Screen parent, MenuContext context, CoordinateDirectory directory,
            CoordinatePoint editing) {
        super(parent, label(editing == null ? "loc_add_point" : "loc_edit_point"));
        this.context = context;
        this.directory = directory;
        this.editing = editing;
        this.folders = LocationMenuData.folders(directory);
        if (editing == null) {
            this.name = "";
            this.folderId = null;
            this.dimension = "";
            this.xText = "0";
            this.yText = "64";
            this.zText = "0";
            this.radiusText = "";
        } else {
            this.name = editing.name();
            this.folderId = directory.catalog() == null ? null
                    : directory.catalog().placements().get("coordinate:" + editing.id());
            this.dimension = editing.dimension() == null ? "" : editing.dimension();
            this.xText = Integer.toString(editing.x());
            this.yText = Integer.toString(editing.y());
            this.zText = Integer.toString(editing.z());
            this.radiusText = editing.radius() == null ? "" : Integer.toString(editing.radius());
        }
    }

    @Override
    protected void init() {
        if (editing == null && dimension.isBlank()) {
            var feet = MenuItems.playerFeet(minecraft);
            if (feet != null) {
                xText = Integer.toString(feet.getX());
                yText = Integer.toString(feet.getY());
                zText = Integer.toString(feet.getZ());
            }
            dimension = MenuItems.currentDimension(minecraft);
        }
        int left = panelLeft();
        int fieldX = left + 76;
        int fieldWidth = Math.min(260, panelWidth() - 80);
        int y = SUB_CONTENT_Y + 4;

        addInput(label("name"), fieldX, y, fieldWidth, name, v -> name = v);
        y += ROW + 2;

        folderButton = addButton(folderLabel(), fieldX, y, fieldWidth, this::cycleFolder);
        y += ROW + 2;

        dimBox = addInput(label("dimension"), fieldX, y, fieldWidth, dimension, v -> dimension = v);
        y += ROW + 2;

        int coordWidth = 76;
        xBox = addCoordinateInput(Component.literal("X"), fieldX, y, coordWidth, xText,
                v -> xText = v, parsed -> {
                    setCoords(parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        yBox = addCoordinateInput(Component.literal("Y"), fieldX + coordWidth + 6, y, coordWidth,
                yText, v -> yText = v, parsed -> {
                    setCoords(parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        zBox = addCoordinateInput(Component.literal("Z"), fieldX + (coordWidth + 6) * 2, y,
                coordWidth, zText, v -> zText = v, parsed -> {
                    setCoords(parsed[0], parsed[1], parsed[2]);
                    setFeedback(label("pasted_coords"), false);
                });
        y += ROW + 2;

        addButton(label("fill_feet"), fieldX, y, 80, this::fillFeet);
        addButton(label("fill_crosshair"), fieldX + 84, y, 80, this::fillCrosshair);
        addButton(label("paste_f3i"), fieldX + 168, y, 86, this::pasteF3I);
        y += ROW + 4;

        addInput(label("radius_optional"), fieldX, y, 100, radiusText, v -> radiusText = v);

        addButton(label("save"), left, footerY(), 80, this::save).active = !saving;
        addButton(Component.translatable("gui.cancel"), left + 84, footerY(), 80, this::onClose);
    }

    private Component folderLabel() {
        String label = "无（根目录）";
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

    private void fillFeet() {
        var pos = MenuItems.playerFeet(minecraft);
        if (pos == null) {
            return;
        }
        setCoords(pos.getX(), pos.getY(), pos.getZ());
        String dim = MenuItems.currentDimension(minecraft);
        if (!dim.isBlank()) {
            dimension = dim;
            if (dimBox != null) {
                dimBox.setValue(dim);
            }
        }
        setFeedback(label("filled_feet"), false);
    }

    private void fillCrosshair() {
        var pos = MenuItems.crosshairBlock(minecraft);
        if (pos == null) {
            setFeedback(label("no_crosshair_block"), true);
            return;
        }
        setCoords(pos.getX(), pos.getY(), pos.getZ());
        String dim = MenuItems.currentDimension(minecraft);
        if (!dim.isBlank()) {
            dimension = dim;
            if (dimBox != null) {
                dimBox.setValue(dim);
            }
        }
        setFeedback(label("filled_crosshair"), false);
    }

    private void pasteF3I() {
        String raw = minecraft.keyboardHandler.getClipboard();
        int[] parsed = MenuItems.parseCoordinateTriple(raw);
        if (parsed == null) {
            setFeedback(label("invalid_clipboard_coords"), true);
            return;
        }
        setCoords(parsed[0], parsed[1], parsed[2]);
        setFeedback(label("pasted_coords"), false);
    }

    private void setCoords(int x, int y, int z) {
        xText = Integer.toString(x);
        yText = Integer.toString(y);
        zText = Integer.toString(z);
        if (xBox != null) {
            xBox.setValue(xText);
        }
        if (yBox != null) {
            yBox.setValue(yText);
        }
        if (zBox != null) {
            zBox.setValue(zText);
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
        int x;
        int y;
        int z;
        Integer radius = null;
        try {
            x = Integer.parseInt(xText.strip());
            y = Integer.parseInt(yText.strip());
            z = Integer.parseInt(zText.strip());
            if (!radiusText.strip().isEmpty()) {
                radius = Integer.parseInt(radiusText.strip());
                if (radius < 0 || radius > 128) {
                    setFeedback(label("invalid_radius"), true);
                    return;
                }
            }
        } catch (NumberFormatException error) {
            setFeedback(label("invalid_number"), true);
            return;
        }
        String dim = dimension == null || dimension.isBlank() ? null : dimension.strip();
        Integer finalRadius = radius;
        UUID targetFolder = folderId;
        saving = true;
        setFeedback(label("saving"), false);
        CompletableFuture.runAsync(() -> {
            if (editing == null) {
                var res = controls.createCoordinate(new CoordinateRequest(
                        trimmedName, x, y, z, dim, finalRadius));
                if (targetFolder != null) {
                    var created = res.coordinates().stream()
                            .filter(p -> trimmedName.equals(p.name()))
                            .reduce((a, b) -> b).orElse(null);
                    if (created != null) {
                        controls.placeCoordinateBookmark(res.revision(),
                                "coordinate:" + created.id(), targetFolder, null);
                    }
                }
            } else {
                var res = controls.updateCoordinate(editing.id(), new CoordinateUpdateRequest(
                        directory.revision(), trimmedName, x, y, z, dim, finalRadius));
                UUID oldFolder = directory.catalog() == null ? null
                        : directory.catalog().placements().get("coordinate:" + editing.id());
                if (oldFolder == null ? targetFolder != null : !oldFolder.equals(targetFolder)) {
                    controls.placeCoordinateBookmark(res.revision(),
                            "coordinate:" + editing.id(), targetFolder, null);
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
        rowY += ROW + 2;
        graphics.text(font, label("dimension"), left, rowY, 0xFFDDDDDD);
        rowY += ROW + 2;
        graphics.text(font, Component.literal("X / Y / Z"), left, rowY, 0xFFDDDDDD);
        rowY += (ROW + 2) * 2 + 2;
        graphics.text(font, label("radius"), left, rowY, 0xFFDDDDDD);
        if (feedback != null) {
            graphics.text(font, feedback, left + 172, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
