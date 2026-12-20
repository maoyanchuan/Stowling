package dev.stowling.client.menu;

import dev.stowling.client.menu.LocationMenuData.Entry;
import dev.stowling.client.menu.LocationMenuData.KindFilter;
import dev.stowling.v2.control.RevisionRequest;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;

final class LocationScreen extends MenuScreen {
    private static final int SEARCH_Y = CONTENT_Y + ROW + 2;
    private static final int LIST_Y = SEARCH_Y + ROW + 4;
    private final MenuContext context;
    private CoordinateDirectory directory;
    private List<Entry> entries = List.of();
    private KindFilter filter = KindFilter.ALL;
    private String query = "";
    private AbstractScrollArea list;
    private Component notice;
    private Component feedback;
    private boolean feedbackError;
    private CompletableFuture<CoordinateDirectory> loading;
    private long configVersion;
    private int ticks;

    LocationScreen(MenuContext context) {
        super(null, label("locations"));
        this.context = context;
    }

    @Override
    protected void init() {
        addNavBar(context, ConsoleSection.LOCATIONS);
        int left = panelLeft();
        int totalWidth = panelWidth();
        addButton(Component.translatable("menu.returnToGame"), left, footerY(), 84, this::onClose);
        if (!context.available()) {
            notice = label("unavailable");
            return;
        }
        int x = left;
        for (var kind : KindFilter.values()) {
            int w = kind == KindFilter.CATEGORY_ZONE ? 52 : 46;
            var btn = addButton(label("loc_filter." + kind.key()), x, CONTENT_Y, w, () -> {
                filter = kind;
                rebuildWidgets();
            });
            btn.active = kind != filter;
            x += w + 2;
        }
        x += 6;
        addButton(label("loc_add_point"), x, CONTENT_Y, 64, this::openNewPoint);
        x += 66;
        addButton(label("loc_add_region"), x, CONTENT_Y, 58, this::openNewRegion);
        x += 60;
        addButton(label("loc_add_zone"), x, CONTENT_Y, 64, this::openNewZone);
        x += 66;
        addButton(label("loc_folders"), x, CONTENT_Y, 76, this::openFolders);

        addInput(label("loc_search"), left, SEARCH_Y, totalWidth - 68, query, value -> {
            query = value;
            showEntries(false);
        });
        addButton(label("refresh"), left + totalWidth - 64, SEARCH_Y, 64, this::refresh);

        list = null;
        if (directory == null) {
            notice = label("loading");
        } else {
            showEntries(false);
        }
        refresh();
    }

    private void refresh() {
        var controls = context.controls();
        if (controls == null || loading != null) {
            return;
        }
        configVersion = controls.syncVersions().version(Domain.CONFIG);
        loading = CompletableFuture.supplyAsync(controls::coordinateDirectory);
    }

    @Override
    public void tick() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        if (loading != null && loading.isDone()) {
            try {
                directory = loading.join();
                entries = LocationMenuData.listEntries(directory);
                showEntries(true);
            } catch (CompletionException error) {
                notice = label("load_failed");
            } finally {
                loading = null;
            }
        }
        if (++ticks % 15 == 0
                && controls.syncVersions().version(Domain.CONFIG) != configVersion) {
            refresh();
        }
    }

    private void showEntries(boolean preserveScroll) {
        double scroll = 0;
        if (list != null) {
            if (preserveScroll) {
                scroll = list.scrollAmount();
            }
            removeWidget(list);
            list = null;
        }
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(3);
        int count = 0;
        for (var entry : entries) {
            if (!entry.matches(filter, query)) {
                continue;
            }
            count++;
            var line = contents.addChild(LinearLayout.horizontal().spacing(3));
            line.addChild(button(label("edit"), 40, () -> openEdit(entry)));
            line.addChild(button(label("copy"), 40, () -> copyEntry(entry)));
            line.addChild(button(label("delete"), 40, () -> confirmDelete(entry)));

            var text = Component.empty()
                    .append(kindBadge(entry.kind())).append(" ")
                    .append(Component.literal(entry.name()).withStyle(ChatFormatting.WHITE));
            if (!entry.folderName().isBlank()) {
                text.append(Component.literal(" [" + entry.folderName() + "]")
                        .withStyle(ChatFormatting.GRAY));
            }
            if (entry.refCount() > 0) {
                text.append(Component.literal(" (引用:" + entry.refCount() + ")")
                        .withStyle(ChatFormatting.YELLOW));
            }
            text.append(Component.literal("  " + entry.summary()).withStyle(ChatFormatting.GRAY));
            line.addChild(new MultiLineTextWidget(text, font)
                    .setMaxWidth(Math.max(80, rowWidth - 134)));
        }
        if (count == 0) {
            notice = query.isBlank() ? label("empty.locations") : label("empty");
        } else {
            notice = null;
            var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
            layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
            list.setScrollAmount(scroll);
        }
    }

    private Component kindBadge(KindFilter kind) {
        return switch (kind) {
            case POINT -> Component.literal("[点]").withStyle(ChatFormatting.AQUA);
            case REGION -> Component.literal("[区]").withStyle(ChatFormatting.GREEN);
            case CATEGORY_ZONE -> Component.literal("[分类]").withStyle(ChatFormatting.GOLD);
            case ALL -> Component.empty();
        };
    }

    private void openNewPoint() {
        if (directory != null) {
            minecraft.gui.setScreen(new CoordinateEditorScreen(this, context, directory, null));
        }
    }

    private void openNewRegion() {
        if (directory != null) {
            minecraft.gui.setScreen(new RegionEditorScreen(this, context, directory, null));
        }
    }

    private void openNewZone() {
        if (directory != null) {
            minecraft.gui.setScreen(new CategoryZoneEditorScreen(this, context, directory, null));
        }
    }

    private void openFolders() {
        if (directory != null) {
            minecraft.gui.setScreen(new FolderWarehouseScreen(this, context, directory));
        }
    }

    private void openEdit(Entry entry) {
        if (directory == null) {
            return;
        }
        switch (entry.kind()) {
            case POINT -> directory.coordinates().stream()
                    .filter(p -> p.id().equals(entry.id())).findFirst()
                    .ifPresent(p -> minecraft.gui.setScreen(
                            new CoordinateEditorScreen(this, context, directory, p)));
            case REGION -> directory.regions().stream()
                    .filter(r -> r.id().equals(entry.id())).findFirst()
                    .ifPresent(r -> minecraft.gui.setScreen(
                            new RegionEditorScreen(this, context, directory, r)));
            case CATEGORY_ZONE -> directory.categoryZones().stream()
                    .filter(z -> z.id().equals(entry.id())).findFirst()
                    .ifPresent(z -> minecraft.gui.setScreen(
                            new CategoryZoneEditorScreen(this, context, directory, z)));
            case ALL -> {
                // Ignored.
            }
        }
    }

    private void copyEntry(Entry entry) {
        var controls = context.controls();
        var current = directory;
        if (controls == null || current == null) {
            return;
        }
        setFeedback(label("saving"), false);
        CompletableFuture.supplyAsync(() -> LocationMenuData.copyEntry(controls, current, entry))
                .whenComplete((copy, failure) -> minecraft.execute(() -> {
                    if (copy != null) {
                        setFeedback(null, false);
                        if (minecraft.gui.screen() == this) {
                            minecraft.gui.setScreen(new CategoryZoneEditorScreen(
                                    this, context, current, null, copy));
                        }
                        return;
                    }
                    if (failure == null) {
                        setFeedback(label("copied_item"), false);
                    } else {
                        setFeedback(errorText(failure), true);
                    }
                    refresh();
                }));
    }

    private void confirmDelete(Entry entry) {
        var controls = context.controls();
        var current = directory;
        if (controls == null || current == null) {
            return;
        }
        var prompt = Component.translatable("menu.stowling.confirm_delete_location", entry.name());
        minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            minecraft.gui.setScreen(this);
            if (!confirmed) {
                return;
            }
            var req = new RevisionRequest(current.revision());
            setFeedback(label("saving"), false);
            CompletableFuture.runAsync(() -> {
                switch (entry.kind()) {
                    case POINT -> controls.deleteCoordinate(entry.id(), req);
                    case REGION -> controls.deleteRegion(entry.id(), req);
                    case CATEGORY_ZONE -> controls.deleteCategoryZone(entry.id(), req);
                    case ALL -> {
                        // Ignored.
                    }
                }
            }).whenComplete((ok, failure) -> minecraft.execute(() -> {
                if (failure == null) {
                    setFeedback(label("deleted"), false);
                } else {
                    setFeedback(errorText(failure), true);
                }
                refresh();
            }));
        }, label("delete"), prompt));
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
        int left = panelLeft();
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, left, LIST_Y, panelWidth(), 0xFFDDDDDD, true);
        }
        if (feedback != null) {
            graphics.text(font, feedback, left + 92, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
