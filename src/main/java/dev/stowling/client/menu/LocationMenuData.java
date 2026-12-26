package dev.stowling.client.menu;

import dev.stowling.v2.control.CategoryBindingRequest;
import dev.stowling.v2.control.CategoryContainerOverrideRequest;
import dev.stowling.v2.control.CategoryZoneExpansionRequest;
import dev.stowling.v2.control.CategoryZoneRequest;
import dev.stowling.v2.control.CoordinateRequest;
import dev.stowling.v2.control.RegionRequest;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryContainerOverrideDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CategoryZoneExpansionDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.model.TaskFolderDefinition;
import dev.stowling.v2.scan.CategoryScanDefinition;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class LocationMenuData {
    private LocationMenuData() {}

    enum KindFilter {
        ALL, POINT, REGION, CATEGORY_ZONE;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    record Entry(KindFilter kind, UUID id, String ref, String name, UUID folderId,
            String folderName, String summary, int refCount) {
        boolean matches(KindFilter filter, String query) {
            if (filter != KindFilter.ALL && kind != filter) {
                return false;
            }
            if (query == null || query.isBlank()) {
                return true;
            }
            String q = query.strip().toLowerCase(Locale.ROOT);
            return (name + " " + folderName + " " + summary).toLowerCase(Locale.ROOT).contains(q);
        }
    }

    static List<Entry> listEntries(CoordinateDirectory directory) {
        if (directory == null) {
            return List.of();
        }
        var catalog = directory.catalog();
        Map<UUID, String> folderNames = new HashMap<>();
        if (catalog != null && catalog.folders() != null) {
            for (var folder : catalog.folders()) {
                folderNames.put(folder.id(), folder.name());
            }
        }
        Map<String, UUID> placements = catalog == null || catalog.placements() == null
                ? Map.of() : catalog.placements();
        var references = directory.references() == null
                ? Map.<String, List<String>>of() : directory.references();

        List<Entry> entries = new ArrayList<>();
        for (var point : directory.coordinates()) {
            String ref = "coordinate:" + point.id();
            UUID folderId = placements.get(ref);
            String folder = folderId == null ? "" : folderNames.getOrDefault(folderId, "");
            String summary = formatPoint(point);
            int refs = references.getOrDefault(ref, List.of()).size();
            entries.add(new Entry(KindFilter.POINT, point.id(), ref, point.name(),
                    folderId, folder, summary, refs));
        }
        for (var region : directory.regions()) {
            String ref = "region:" + region.id();
            UUID folderId = placements.get(ref);
            String folder = folderId == null ? "" : folderNames.getOrDefault(folderId, "");
            String summary = formatBounds(region.firstX(), region.firstY(), region.firstZ(),
                    region.secondX(), region.secondY(), region.secondZ())
                    + " · " + region.effectiveStorageMode().map(LocationMenuData::storageModeLabel).orElse("普通区域");
            int refs = references.getOrDefault(ref, List.of()).size();
            entries.add(new Entry(KindFilter.REGION, region.id(), ref, region.name(),
                    folderId, folder, summary, refs));
        }
        for (var zone : directory.categoryZones()) {
            String ref = "category-zone:" + zone.id();
            UUID folderId = placements.get(ref);
            String folder = folderId == null ? "" : folderNames.getOrDefault(folderId, "");
            String summary = formatCategoryZone(zone);
            int refs = references.getOrDefault(ref, List.of()).size();
            entries.add(new Entry(KindFilter.CATEGORY_ZONE, zone.id(), ref, zone.name(),
                    folderId, folder, summary, refs));
        }
        entries.sort((a, b) -> {
            int folderCompare = a.folderName().compareToIgnoreCase(b.folderName());
            if (folderCompare != 0) {
                return folderCompare;
            }
            return a.name().compareToIgnoreCase(b.name());
        });
        return List.copyOf(entries);
    }

    static String formatPoint(CoordinatePoint point) {
        String base = point.x() + ", " + point.y() + ", " + point.z();
        if (point.dimension() != null && !point.dimension().isBlank()) {
            base += " [" + shortDimension(point.dimension()) + "]";
        }
        if (point.radius() != null) {
            base += " R=" + point.radius();
        }
        return base;
    }

    static String formatBounds(int x1, int y1, int z1, int x2, int y2, int z2) {
        return "(" + x1 + "," + y1 + "," + z1 + ") -> (" + x2 + "," + y2 + "," + z2 + ")";
    }

    static String formatBounds(AreaBounds bounds) {
        if (bounds == null) {
            return "-";
        }
        return formatBounds(bounds.firstX(), bounds.firstY(), bounds.firstZ(),
                bounds.secondX(), bounds.secondY(), bounds.secondZ());
    }

    static String formatCategoryZone(CategoryZoneDefinition zone) {
        var parts = new ArrayList<String>();
        if (zone.overallArea() != null) {
            parts.add(formatBounds(zone.overallArea()));
        }
        int groups = zone.bindings() == null ? 0 : zone.bindings().size();
        parts.add(groups + " 组绑定");
        if (zone.scan() != null) {
            parts.add("已扫描");
        }
        if (zone.categoryOptions() != null) {
            parts.add(recognitionLabel(zone.categoryOptions().recognitionMode()));
            parts.add(storageMethodLabel(zone.categoryOptions().storageMethod()));
        }
        return String.join(" · ", parts);
    }

    static String shortDimension(String dimension) {
        if (dimension == null || dimension.isBlank()) {
            return "";
        }
        return switch (dimension) {
            case "minecraft:overworld" -> "主世界";
            case "minecraft:the_nether" -> "下界";
            case "minecraft:the_end" -> "末地";
            default -> dimension;
        };
    }

    static String storageModeLabel(RegionStorageMode mode) {
        if (mode == null) {
            return "普通散装";
        }
        return switch (mode) {
            case NORMAL -> "普通散装";
            case BOX_MIXED -> "混杂潜影盒";
            case BOX_PURE -> "纯净潜影盒";
        };
    }

    static String recognitionLabel(String mode) {
        if (mode == null || mode.isBlank()) {
            return "自动";
        }
        return switch (mode) {
            case "auto" -> "自动";
            case "container-item" -> "容器内识别";
            case "unstackable" -> "不可堆叠";
            default -> "展示方块";
        };
    }

    static String storageMethodLabel(String method) {
        if (method == null || method.isBlank()) {
            return "普通散装";
        }
        return switch (method) {
            case "mixed" -> "散装与潜影盒混合";
            case "per-item" -> "按物品混合";
            case "box" -> "纯潜影盒";
            default -> "普通散装";
        };
    }

    static List<CategoryBindingRequest> toBindingRequests(
            List<CategoryBindingDefinition> bindings, CategoryScanDefinition scan,
            StoragePolicy overridePolicy) {
        if (bindings == null || bindings.isEmpty()) {
            return List.of();
        }
        // The panel counts all verified groups. Saving expands the scan templates again.
        var definitions = scan == null ? bindings : scan.templates();
        List<CategoryBindingRequest> result = new ArrayList<>(definitions.size());
        for (var def : definitions) {
            var m = def.markerArea();
            var s = def.storageArea();
            List<CategoryContainerOverrideRequest> overrides = def.containerOverrides() == null
                    ? List.of()
                    : def.containerOverrides().stream()
                            .map(LocationMenuData::toOverrideRequest)
                            .toList();
            var policy = scan == null && overridePolicy != null
                    ? overridePolicy
                    : (def.storagePolicy() == null ? StoragePolicy.DEFAULT : def.storagePolicy());
            result.add(new CategoryBindingRequest(
                    m.firstX(), m.firstY(), m.firstZ(),
                    m.secondX(), m.secondY(), m.secondZ(),
                    s.firstX(), s.firstY(), s.firstZ(),
                    s.secondX(), s.secondY(), s.secondZ(),
                    def.ruleId(),
                    def.ignoredMarkerBlockIds(),
                    overrides,
                    def.standingArea(),
                    policy,
                    def.wholeStorage(),
                    def.name(),
                    def.optionsEnabled(),
                    def.categoryOptions(),
                    def.standingPlan()));
        }
        return List.copyOf(result);
    }

    static CategoryContainerOverrideRequest toOverrideRequest(
            CategoryContainerOverrideDefinition def) {
        var pos = def.storagePosition();
        return new CategoryContainerOverrideRequest(
                pos.x(), pos.y(), pos.z(),
                def.mode() == null ? null : def.mode().name(),
                def.itemIds());
    }

    static CategoryZoneExpansionRequest toExpansionRequest(CategoryZoneExpansionDefinition def) {
        if (def == null || def.area() == null) {
            return null;
        }
        var a = def.area();
        return new CategoryZoneExpansionRequest(
                a.firstX(), a.firstY(), a.firstZ(),
                a.secondX(), a.secondY(), a.secondZ(),
                def.direction() == null ? null : def.direction().name(),
                def.step());
    }

    static CategoryZoneOptions defaultOptions() {
        return new CategoryZoneOptions(
                "selection",
                "marker",
                "bulk",
                "inside-box",
                null,
                false,
                null,
                null,
                false,
                List.of(),
                false,
                false,
                List.of(),
                null,
                false,
                false,
                null,
                50,
                "none");
    }

    record ScanCopy(String name, UUID folderId, AreaBounds area, CategoryZoneOptions options) {}

    // The original chests already belong to a zone. Only copy settings independent of their positions.
    private static CategoryZoneOptions copyScanOptions(CategoryZoneOptions source) {
        if (source == null) return defaultOptions();
        var rules = source.multiItemBindings().stream()
                .filter(rule -> "marker-id".equals(rule.targetType())).toList();
        return new CategoryZoneOptions(source.scopeMode(), source.recognitionMode(),
                source.storageMethod(), source.noCacheLocation(), source.cacheDestination(),
                source.ignoreSupportBlock(), source.supportBlock(), source.bulkStacks(),
                false, List.of(), source.ignoreRepeatedBlocks(),
                source.multiItemBindingsEnabled() && !rules.isEmpty(), rules,
                source.unstackableOverflowRef(), source.refillLoose(), source.refillLooseFullBoxes(),
                source.perItemLooseStacks(), source.bulkPercent(), source.arrangement());
    }

    static ScanCopy copyEntry(V2ControlService controls, CoordinateDirectory directory, Entry entry) {
        String copyName = entry.name() + " 副本";
        switch (entry.kind()) {
            case POINT -> {
                var point = directory.coordinates().stream()
                        .filter(p -> p.id().equals(entry.id())).findFirst().orElse(null);
                if (point != null) {
                    var res = controls.createCoordinate(new CoordinateRequest(
                            copyName, point.x(), point.y(), point.z(),
                            point.dimension(), point.radius()));
                    placeInFolder(controls, res.revision(),
                            res.coordinates(), copyName, "coordinate:", entry.folderId());
                }
            }
            case REGION -> {
                var region = directory.regions().stream()
                        .filter(r -> r.id().equals(entry.id())).findFirst().orElse(null);
                if (region != null) {
                    var res = controls.createRegion(new RegionRequest(
                            copyName, region.firstX(), region.firstY(), region.firstZ(),
                            region.secondX(), region.secondY(), region.secondZ(),
                            region.storageMode()), region.storageEnabled());
                    placeRegionInFolder(controls, res.revision(),
                            res.regions(), copyName, entry.folderId());
                }
            }
            case CATEGORY_ZONE -> {
                var zone = directory.categoryZones().stream()
                        .filter(z -> z.id().equals(entry.id())).findFirst().orElse(null);
                if (zone != null) {
                    if (zone.scan() != null) {
                        return new ScanCopy(copyName, entry.folderId(), zone.scan().area(),
                                copyScanOptions(zone.categoryOptions()));
                    }
                    var res = controls.createCategoryZone(new CategoryZoneRequest(
                            copyName,
                            toBindingRequests(zone.bindings(), zone.scan(), null),
                            toExpansionRequest(zone.expansion()),
                            zone.categoryOptions(),
                            zone.overallArea(),
                            zone.scan(),
                            zone.supportBlockAssignments()));
                    placeZoneInFolder(controls, res.revision(),
                            res.categoryZones(), copyName, entry.folderId());
                }
            }
            case ALL -> {
                // Not an entry kind.
            }
        }
        return null;
    }

    static List<TaskFolderDefinition> folders(CoordinateDirectory directory) {
        if (directory == null || directory.catalog() == null
                || directory.catalog().folders() == null) {
            return List.of();
        }
        return directory.catalog().folders();
    }

    static List<CoordinateCatalog.Warehouse> warehouses(CoordinateDirectory directory) {
        if (directory == null || directory.catalog() == null
                || directory.catalog().warehouses() == null) {
            return List.of();
        }
        return directory.catalog().warehouses();
    }

    private static void placeInFolder(V2ControlService controls, String revision,
            List<CoordinatePoint> points, String name, String prefix, UUID folderId) {
        if (folderId == null) {
            return;
        }
        for (int i = points.size() - 1; i >= 0; i--) {
            if (name.equals(points.get(i).name())) {
                controls.placeCoordinateBookmark(revision, prefix + points.get(i).id(),
                        folderId, null);
                return;
            }
        }
    }

    private static void placeRegionInFolder(V2ControlService controls, String revision,
            List<RegionDefinition> regions, String name, UUID folderId) {
        if (folderId == null) {
            return;
        }
        for (int i = regions.size() - 1; i >= 0; i--) {
            if (name.equals(regions.get(i).name())) {
                controls.placeCoordinateBookmark(revision, "region:" + regions.get(i).id(),
                        folderId, null);
                return;
            }
        }
    }

    private static void placeZoneInFolder(V2ControlService controls, String revision,
            List<CategoryZoneDefinition> zones, String name, UUID folderId) {
        if (folderId == null) {
            return;
        }
        for (int i = zones.size() - 1; i >= 0; i--) {
            if (name.equals(zones.get(i).name())) {
                controls.placeCoordinateBookmark(revision, "category-zone:" + zones.get(i).id(),
                        folderId, null);
                return;
            }
        }
    }
}
