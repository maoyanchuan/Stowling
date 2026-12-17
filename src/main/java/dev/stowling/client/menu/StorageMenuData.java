package dev.stowling.client.menu;

import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.inventory.WarehouseInventory.Area;
import dev.stowling.inventory.WarehouseInventory.Container;
import dev.stowling.v2.model.AreaBounds;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

final class StorageMenuData {
    static final int PAGE_SIZE = 50;

    private StorageMenuData() {}

    record ItemLocation(Container container, String partition, long loose, long boxed,
            int boxCount) {}

    record AggregatedItem(String key, String itemId, String name, long loose, long boxed,
            long total, int boxCount, List<ItemLocation> locations) {}

    record Summary(int itemCount, int containerCount, int fullBoxes, int partialBoxes,
            int emptyBoxes, List<AggregatedItem> items) {}

    static boolean contains(BlockPosition point, AreaBounds bounds) {
        int minX = Math.min(bounds.firstX(), bounds.secondX());
        int maxX = Math.max(bounds.firstX(), bounds.secondX());
        int minY = Math.min(bounds.firstY(), bounds.secondY());
        int maxY = Math.max(bounds.firstY(), bounds.secondY());
        int minZ = Math.min(bounds.firstZ(), bounds.secondZ());
        int maxZ = Math.max(bounds.firstZ(), bounds.secondZ());
        return point.x() >= minX && point.x() <= maxX
                && point.y() >= minY && point.y() <= maxY
                && point.z() >= minZ && point.z() <= maxZ;
    }

    static int match(Container container, Area area) {
        if (area == null || container == null) {
            return -1;
        }
        if (area.dimension() != null && !area.dimension().isBlank()
                && !area.dimension().equals(container.dimension())) {
            return -1;
        }
        var boundsList = area.bounds();
        for (int i = 0; i < boundsList.size(); i++) {
            var bound = boundsList.get(i);
            for (var pos : container.positions()) {
                if (contains(pos, bound)) {
                    return i;
                }
            }
        }
        return -1;
    }

    static String partition(Container container, List<Area> areas, String selectedAreaId) {
        String zone = "";
        String region = "";
        for (var area : areas) {
            int index = match(container, area);
            if (index < 0) {
                continue;
            }
            String label = area.label() != null && !area.label().isBlank()
                    ? area.label() : area.name();
            if (area.id() != null && area.id().startsWith("category-zone:")) {
                String group = area.bindingNames() != null && index < area.bindingNames().size()
                        ? area.bindingNames().get(index) : "";
                String name = group != null && !group.isBlank() && !group.equals(label)
                        ? label + " · " + group : label;
                if (area.id().equals(selectedAreaId)) {
                    return name;
                }
                if (zone.isEmpty()) {
                    zone = name;
                }
            } else if (region.isEmpty() || (area.id() != null
                    && area.id().equals(selectedAreaId))) {
                region = label;
            }
        }
        if (!zone.isEmpty()) {
            return zone;
        }
        return region.isEmpty() ? "未分区" : region;
    }

    static Summary summarize(WarehouseInventory snapshot, String areaId, String query) {
        if (snapshot == null) {
            return new Summary(0, 0, 0, 0, 0, List.of());
        }
        var areas = snapshot.areas() == null ? List.<Area>of() : snapshot.areas();
        Area selectedArea = null;
        if (areaId != null && !areaId.isBlank()) {
            for (var area : areas) {
                if (areaId.equals(area.id())) {
                    selectedArea = area;
                    break;
                }
            }
        }
        var uniqueContainers = new LinkedHashMap<String, Container>();
        var rawContainers = snapshot.containers() == null
                ? List.<Container>of() : snapshot.containers();
        for (var container : rawContainers) {
            if (selectedArea != null && match(container, selectedArea) < 0) {
                continue;
            }
            uniqueContainers.put(container.id(), container);
        }

        int full = 0;
        int partial = 0;
        int empty = 0;
        var grouped = new LinkedHashMap<String, MutableItem>();
        for (var container : uniqueContainers.values()) {
            full += container.fullBoxes();
            partial += container.partialBoxes();
            empty += container.emptyBoxes();
            String part = partition(container, areas, areaId);
            for (var entry : container.items()) {
                var item = grouped.computeIfAbsent(entry.key(),
                        ignored -> new MutableItem(entry.key(), entry.itemId(), entry.name()));
                item.loose += entry.loose();
                item.boxed += entry.boxed();
                item.boxCount += entry.boxCount();
                item.locations.add(new ItemLocation(
                        container, part, entry.loose(), entry.boxed(), entry.boxCount()));
            }
        }

        String search = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        List<AggregatedItem> result = new ArrayList<>();
        for (var item : grouped.values()) {
            if (!search.isEmpty()) {
                String haystack = (item.name + " " + item.itemId).toLowerCase(Locale.ROOT);
                if (!haystack.contains(search)) {
                    continue;
                }
            }
            result.add(new AggregatedItem(
                    item.key, item.itemId, item.name, item.loose, item.boxed,
                    item.loose + item.boxed, item.boxCount, List.copyOf(item.locations)));
        }
        result.sort(Comparator.comparingLong(AggregatedItem::total).reversed()
                .thenComparing(AggregatedItem::name, String.CASE_INSENSITIVE_ORDER));
        return new Summary(result.size(), uniqueContainers.size(), full, partial, empty,
                List.copyOf(result));
    }

    static List<AggregatedItem> pageSlice(List<AggregatedItem> items, int page) {
        if (items.isEmpty()) {
            return List.of();
        }
        int start = Math.max(0, page) * PAGE_SIZE;
        if (start >= items.size()) {
            return List.of();
        }
        int end = Math.min(items.size(), start + PAGE_SIZE);
        return items.subList(start, end);
    }

    static int totalPages(int count) {
        return Math.max(1, (count + PAGE_SIZE - 1) / PAGE_SIZE);
    }

    static String formatPositions(Container container) {
        if (container == null || container.positions().isEmpty()) {
            return "-";
        }
        var first = container.positions().getFirst();
        return first.x() + ", " + first.y() + ", " + first.z();
    }

    private static final class MutableItem {
        final String key;
        final String itemId;
        final String name;
        long loose;
        long boxed;
        int boxCount;
        final List<ItemLocation> locations = new ArrayList<>();

        MutableItem(String key, String itemId, String name) {
            this.key = key;
            this.itemId = itemId == null ? "" : itemId;
            this.name = name == null ? "" : name;
        }
    }
}
