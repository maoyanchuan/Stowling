package dev.stowling.v2.api;

import com.google.gson.JsonArray;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.inventory.WarehouseInventory.Area;
import dev.stowling.inventory.WarehouseInventory.Container;
import dev.stowling.inventory.WarehouseInventory.Entry;
import dev.stowling.v2.control.CategoryZoneListResponse;
import dev.stowling.v2.control.RunListResponse;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.scan.CategoryScanDefinition;
import dev.stowling.v2.scan.CategoryScanResult;
import dev.stowling.v2.runtime.TaskRunState;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Read-only projections for the console. Full API responses remain available to other clients. */
final class WebViews {
    private static final int PAGE_SIZE = 50;

    private WebViews() {}

    static Set<String> domains(String query) {
        return switch (query) {
            case "page=dashboard" -> Set.of("auth", "runtime", "anomalies");
            case "page=tasks" -> Set.of("auth", "runtime", "scans");
            case "page=storage" -> Set.of("auth", "warehouse");
            case "page=backpack" -> Set.of("auth", "backpack");
            default -> Set.of();
        };
    }

    static Object overview(RunListResponse data) {
        var recent = data.runs().stream().filter(run -> run.state() != TaskRunState.QUEUED).limit(8)
                .map(run -> Map.of("taskName", run.taskName(), "state", run.state(),
                        "updatedAt", run.updatedAt(), "message", run.message())).toList();
        var waiting = data.queue().stream().filter(run -> run.state() == TaskRunState.QUEUED).toList();
        var paused = data.queue().stream().filter(run -> run.state() != TaskRunState.QUEUED).toList();
        var running = data.runs().stream().filter(run -> switch (run.state()) {
            case RUNNING, WAITING, INTERRUPTING, INTERRUPTION_FAILED -> true;
            default -> false;
        }).filter(run -> paused.stream().noneMatch(item -> item.runId().equals(run.runId()))).findFirst();
        var result = new LinkedHashMap<String, Object>();
        result.put("runs", recent);
        result.put("triggers", data.triggers());
        result.put("queuedCount", waiting.size());
        if (!waiting.isEmpty()) result.put("nextTask", waiting.getFirst().taskName());
        if (!paused.isEmpty()) result.put("paused", progress(paused.getFirst()));
        running.ifPresent(run -> result.put("active", progress(run)));
        return result;
    }

    private static Object progress(TaskRunSnapshot run) {
        return Map.of("taskName", run.taskName(), "state", run.state(), "message", run.message(),
                "completedSteps", run.completedSteps(), "totalSteps", run.totalSteps());
    }

    static Object directory(CoordinateDirectory data, String view, boolean litematicaInstalled) {
        if ("library".equals(view) || "picker".equals(view)) {
            var zones = data.categoryZones().stream().map(zone -> {
                var summary = new LinkedHashMap<String, Object>();
                summary.put("id", zone.id());
                summary.put("name", zone.name());
                if ("library".equals(view)) {
                    summary.put("summary", true);
                } else {
                    summary.put("bindings", zone.bindings().stream().map(binding ->
                            Map.of("ruleId", binding.ruleId(), "storageArea", binding.storageArea(),
                                    "markerArea", binding.markerArea())).toList());
                }
                return summary;
            }).toList();
            var result = new LinkedHashMap<String, Object>();
            result.put("revision", data.revision());
            result.put("coordinates", data.coordinates());
            result.put("regions", data.regions());
            result.put("categoryZones", zones);
            result.put("catalog", data.catalog());
            if ("library".equals(view)) result.put("litematicaInstalled", litematicaInstalled);
            return result;
        }
        if (view != null && view.startsWith("zone:")) {
            var zone = data.categoryZones().stream().filter(item -> view.equals("zone:" + item.id()))
                    .findFirst().orElseThrow(() -> new V2ControlServer.RequestFailure(404, "not_found", "分类区已不存在"));
            return Map.of("revision", data.revision(), "categoryZones", List.of(editorZone(zone)));
        }
        return data;
    }

    static Object savedZones(CategoryZoneListResponse response) {
        return Map.of("revision", response.revision(), "categoryZones",
                response.categoryZones().stream().map(WebViews::editorZone).toList());
    }

    static Object editorScan(CategoryScanResult result) {
        return editorGroups(result, result.bindings(), result.scan());
    }

    private static Object editorZone(CategoryZoneDefinition zone) {
        return editorGroups(zone, zone.bindings(), zone.scan());
    }

    // The editor infers an omitted quota from the policy, but treats an explicit null as invalid.
    // Project only legacy groups, without filling in a quota in the stored or effective rules.
    private static Object editorGroups(Object source, List<CategoryBindingDefinition> bindings,
            CategoryScanDefinition scan) {
        if (bindings.stream().noneMatch(WebViews::missingQuota)
                && (scan == null || scan.templates().stream().noneMatch(WebViews::missingQuota))) return source;
        var json = V2Json.gson().toJsonTree(source).getAsJsonObject();
        omitMissingQuotas(json.getAsJsonArray("bindings"), bindings);
        if (scan != null) omitMissingQuotas(json.getAsJsonObject("scan").getAsJsonArray("templates"), scan.templates());
        return json;
    }

    private static boolean missingQuota(CategoryBindingDefinition group) {
        var options = group.categoryOptions();
        return options != null && options.bulkStacks() == null && options.bulkPercent() == null;
    }

    private static void omitMissingQuotas(JsonArray rows, List<CategoryBindingDefinition> groups) {
        for (int i = 0; i < groups.size(); i++) {
            if (missingQuota(groups.get(i))) {
                rows.get(i).getAsJsonObject().getAsJsonObject("categoryOptions").remove("bulkStacks");
            }
        }
    }

    private static final class Row {
        final String key;
        final String itemId;
        final String name;
        final String icon;
        long loose;
        long total;
        long boxCount;
        int locationCount;

        Row(Entry item) {
            key = item.key();
            itemId = item.itemId();
            name = item.name();
            icon = item.icon();
        }

        void add(Entry item) {
            loose += item.loose();
            total += item.loose() + item.boxed();
            boxCount += item.boxCount();
            locationCount++;
        }
    }

    private static int match(Container container, Area area) {
        if (!container.dimension().equals(area.dimension())) return -1;
        for (int i = 0; i < area.bounds().size(); i++) {
            if (container.positions().stream().anyMatch(area.bounds().get(i)::contains)) return i;
        }
        return -1;
    }

    private static String partition(Container container, List<Area> areas, Area selected) {
        String zone = null;
        String region = null;
        for (var area : areas) {
            int index = match(container, area);
            if (index < 0) continue;
            String label = area.label() == null || area.label().isEmpty() ? area.name() : area.label();
            if (area.id().startsWith("category-zone:")) {
                String group = index < area.bindingNames().size() ? area.bindingNames().get(index) : "";
                String name = group.isEmpty() || group.equals(label) ? label : label + " · " + group;
                if (area == selected) return name;
                if (zone == null) zone = name;
            } else if (region == null || area == selected) {
                region = label;
            }
        }
        return zone != null ? zone : region != null ? region : "未分区";
    }

    private static Object location(Container container, Entry item, List<Area> areas, Area selected) {
        return Map.of("partition", partition(container, areas, selected), "loose", item.loose(), "boxCount", item.boxCount(),
                "container", new Location(container.name(), container.dimension(), container.positions(), container.recordedAt()));
    }

    private record Location(String name, String dimension, List<dev.stowling.domain.BlockPosition> positions,
                            java.time.Instant recordedAt) {}

    static Object inventory(WarehouseInventory data, String view) {
        if (view == null || !view.startsWith("inventory:")) return data;
        // The browser URI-encodes individual fields so search terms and item keys remain opaque.
        String[] args = view.split(":", -1);
        int page;
        String areaId;
        String search;
        String key;
        try {
            if (args.length != 5) throw new IllegalArgumentException();
            areaId = URLDecoder.decode(args[1], StandardCharsets.UTF_8);
            search = URLDecoder.decode(args[2], StandardCharsets.UTF_8).strip().toLowerCase(Locale.ROOT);
            page = Integer.parseInt(args[3]);
            key = URLDecoder.decode(args[4], StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            throw new V2ControlServer.RequestFailure(400, "invalid_request", "库存筛选条件无效");
        }
        Area area = data.areas().stream().filter(value -> value.id().equals(areaId)).findFirst().orElse(null);
        var unique = new LinkedHashMap<String, Container>();
        for (var container : data.containers()) {
            if (area == null || match(container, area) >= 0) unique.put(container.id(), container);
        }
        var rows = new LinkedHashMap<String, Row>();
        var locations = new ArrayList<Object>();
        long full = 0;
        long partial = 0;
        long empty = 0;
        for (var container : unique.values()) {
            full += container.fullBoxes();
            partial += container.partialBoxes();
            empty += container.emptyBoxes();
            for (var item : container.items()) {
                if (!key.isEmpty()) {
                    if (item.key().equals(key)) locations.add(location(container, item, data.areas(), area));
                } else {
                    rows.computeIfAbsent(item.key(), ignored -> new Row(item)).add(item);
                }
            }
        }
        if (!key.isEmpty()) return Map.of("locations", locations);
        var collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
        var sorted = rows.values().stream()
                .filter(row -> search.isEmpty() || (row.name + " " + row.itemId).toLowerCase(Locale.ROOT).contains(search))
                .sorted(Comparator.comparingLong((Row row) -> row.total).reversed().thenComparing(row -> row.name, collator))
                .toList();
        page = Math.clamp(page, 0, Math.max(0, (sorted.size() - 1) / PAGE_SIZE));
        int start = page * PAGE_SIZE;
        var areas = data.areas().stream().map(a -> Map.of("id", a.id(), "name", a.name())).toList();
        return new InventoryPage(data.state(), data.message(), data.readAt(), areas, unique.size(),
                full, partial, empty, sorted.size(), page, sorted.subList(start, Math.min(start + PAGE_SIZE, sorted.size())));
    }

    private record InventoryPage(String state, String message, java.time.Instant readAt, List<Map<String, String>> areas,
                                 int containerCount, long full, long partial, long empty, int count, int page,
                                 List<Row> rows) {}
}
