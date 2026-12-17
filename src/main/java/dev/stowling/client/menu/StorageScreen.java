package dev.stowling.client.menu;

import dev.stowling.client.menu.StorageMenuData.AggregatedItem;
import dev.stowling.client.menu.StorageMenuData.Summary;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.inventory.WarehouseInventory.Area;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.network.chat.Component;

final class StorageScreen extends MenuScreen {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final int METRICS_Y = CONTENT_Y + ROW + 4;
    private static final int LIST_Y = METRICS_Y + 14;
    private final MenuContext context;
    private WarehouseInventory snapshot;
    private Summary summary = new Summary(0, 0, 0, 0, 0, List.of());
    private String selectedAreaId = "";
    private String query = "";
    private int page;
    private AbstractScrollArea list;
    private Button areaButton;
    private Button prevButton;
    private Button nextButton;
    private Component notice;
    private Component statusText;
    private boolean statusError;
    private CompletableFuture<WarehouseInventory> loading;
    private long warehouseVersion;
    private int ticks;

    StorageScreen(MenuContext context) {
        super(null, label("storage"));
        this.context = context;
    }

    @Override
    protected void init() {
        addNavBar(context, ConsoleSection.STORAGE);
        int left = panelLeft();
        int totalWidth = panelWidth();
        addButton(Component.translatable("menu.returnToGame"), left, footerY(), 84, this::onClose);
        if (!context.available()) {
            notice = label("unavailable");
            return;
        }
        int areaWidth = Math.min(148, totalWidth / 3);
        areaButton = addButton(areaButtonLabel(), left, CONTENT_Y, areaWidth, this::cycleArea);
        int searchX = left + areaWidth + 4;
        int searchWidth = Math.max(80, totalWidth - areaWidth - 136);
        addInput(label("storage_search"), searchX, CONTENT_Y, searchWidth, query, value -> {
            query = value;
            page = 0;
            rebuildList(false);
        });
        addButton(label("storage_reload"), left + totalWidth - 128, CONTENT_Y, 64,
                () -> load(true));
        addButton(label("refresh"), left + totalWidth - 60, CONTENT_Y, 60,
                () -> load(false));

        prevButton = addButton(label("prev_page"), left + 92, footerY(), 56, () -> {
            if (page > 0) {
                page--;
                rebuildList(false);
            }
        });
        nextButton = addButton(label("next_page"), left + 152, footerY(), 56, () -> {
            if (page + 1 < StorageMenuData.totalPages(summary.itemCount())) {
                page++;
                rebuildList(false);
            }
        });

        list = null;
        if (snapshot == null) {
            notice = label("loading");
            updatePagination();
            load(false);
        } else {
            rebuildList(false);
        }
    }

    private Component areaButtonLabel() {
        String name = "整个仓库";
        if (snapshot != null && !selectedAreaId.isEmpty()) {
            for (var area : snapshot.areas()) {
                if (selectedAreaId.equals(area.id())) {
                    name = area.name();
                    break;
                }
            }
        }
        return Component.literal("范围: " + name);
    }

    private void cycleArea() {
        List<Area> areas = snapshot == null || snapshot.areas() == null
                ? List.of() : snapshot.areas();
        List<String> ids = new ArrayList<>();
        ids.add("");
        for (var area : areas) {
            ids.add(area.id());
        }
        int idx = ids.indexOf(selectedAreaId);
        selectedAreaId = ids.get((idx + 1) % ids.size());
        page = 0;
        if (areaButton != null) {
            areaButton.setMessage(areaButtonLabel());
        }
        rebuildList(false);
    }

    private void load(boolean force) {
        var controls = context.controls();
        if (controls == null || loading != null) {
            return;
        }
        warehouseVersion = controls.syncVersions().version(Domain.WAREHOUSE);
        statusText = label("loading");
        statusError = false;
        loading = CompletableFuture.supplyAsync(() -> controls.warehouseInventory(force));
    }

    @Override
    public void tick() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        if (loading != null && loading.isDone()) {
            try {
                snapshot = loading.join();
                if (!selectedAreaId.isEmpty() && snapshot.areas().stream()
                        .noneMatch(a -> selectedAreaId.equals(a.id()))) {
                    selectedAreaId = "";
                }
                if (areaButton != null) {
                    areaButton.setMessage(areaButtonLabel());
                }
                String readTime = snapshot.readAt() == null ? "" : TIME.format(snapshot.readAt());
                String msg = snapshot.message() == null ? "" : snapshot.message();
                statusText = Component.literal(msg + (readTime.isEmpty() ? "" : " · " + readTime));
                statusError = false;
                rebuildList(true);
            } catch (CompletionException error) {
                statusText = label("load_failed");
                statusError = true;
                if (snapshot == null) {
                    notice = label("load_failed");
                }
            } finally {
                loading = null;
            }
        }
        if (++ticks % 30 == 0
                && controls.syncVersions().version(Domain.WAREHOUSE) != warehouseVersion) {
            load(false);
        }
    }

    private void rebuildList(boolean preserveScroll) {
        double scroll = 0;
        if (list != null) {
            if (preserveScroll) {
                scroll = list.scrollAmount();
            }
            removeWidget(list);
            list = null;
        }
        summary = StorageMenuData.summarize(snapshot, selectedAreaId, query);
        int pages = StorageMenuData.totalPages(summary.itemCount());
        if (page >= pages) {
            page = pages - 1;
        }
        updatePagination();

        List<AggregatedItem> slice = StorageMenuData.pageSlice(summary.items(), page);
        if (slice.isEmpty()) {
            notice = query.isBlank() ? label("empty.storage") : label("empty");
            return;
        }
        notice = null;
        int rowWidth = panelWidth() - 12;
        var contents = LinearLayout.vertical().spacing(3);
        for (var item : slice) {
            var line = contents.addChild(LinearLayout.horizontal().spacing(4));
            line.addChild(button(label("storage_locations"), 60, () ->
                    minecraft.gui.setScreen(new StorageItemDetailScreen(this, item))));
            String text = item.name() + "   总计: " + item.total()
                    + "  (散装 " + item.loose() + " / 盒内 " + item.boxed()
                    + " · " + item.boxCount() + "盒)   [" + item.locations().size() + "处]";
            line.addChild(new MultiLineTextWidget(Component.literal(text), font)
                    .setMaxWidth(Math.max(80, rowWidth - 68)));
        }
        var layout = addList(contents, panelLeft(), LIST_Y, footerY() - LIST_Y - 8);
        layout.visitWidgets(widget -> list = (AbstractScrollArea) widget);
        list.setScrollAmount(scroll);
    }

    private void updatePagination() {
        int pages = StorageMenuData.totalPages(summary.itemCount());
        if (prevButton != null) {
            prevButton.active = page > 0;
        }
        if (nextButton != null) {
            nextButton.active = page + 1 < pages;
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        int left = panelLeft();
        int totalWidth = panelWidth();
        if (!context.available()) {
            graphics.textWithWordWrap(font, label("unavailable"), left, CONTENT_Y,
                    totalWidth, 0xFFFF8888, true);
            return;
        }
        String metrics = "物品: " + summary.itemCount()
                + "   容器: " + summary.containerCount()
                + "   满盒: " + summary.fullBoxes()
                + "   未满盒: " + summary.partialBoxes()
                + "   空盒: " + summary.emptyBoxes();
        graphics.text(font, Component.literal(metrics), left, METRICS_Y, 0xFFDDDDDD);
        if (notice != null) {
            graphics.textWithWordWrap(font, notice, left, LIST_Y, totalWidth, 0xFFDDDDDD, true);
        }
        int pages = StorageMenuData.totalPages(summary.itemCount());
        String pageInfo = "第 " + (page + 1) + "/" + pages + " 页";
        graphics.text(font, Component.literal(pageInfo), left + 216, footerY() + 6, 0xFFDDDDDD);
        if (statusText != null) {
            int maxW = Math.max(80, totalWidth - 290);
            var clipped = Component.literal(
                    font.substrByWidth(statusText, maxW).getString());
            graphics.text(font, clipped, left + 290, footerY() + 6,
                    statusError ? 0xFFFF8888 : 0xFFAAAAAA);
        }
    }
}
