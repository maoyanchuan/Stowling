package dev.stowling.v2.scan;

import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryStandingPlan;
import dev.stowling.v2.scan.CategoryScanDefinition.UnassignedStation;
import dev.stowling.v2.scan.CategoryScanResult.StationPreservation;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Transfers station ownership after a fresh layout has been inferred and verified. */
public final class CategoryRescan {
    private CategoryRescan() {}

    public static CategoryScanResult fromPrevious(CategoryScanResult preview, CategoryScanDefinition previous) {
        var scan = preview.scan();
        var groups = new ArrayList<>(scan.templates());
        var unassigned = new LinkedHashSet<UnassignedStation>();
        StationPreservation summary = null;
        if (previous.preserveStationsOnRescan()) {
            if (!previous.dimension().equals(scan.dimension()) || !previous.axis().equals(scan.axis())
                    || previous.step() != scan.step()) {
                summary = new StationPreservation(0, 0, 0, "切片维度、轴向或步长已变化，未能自动保留旧站位");
            } else {
                summary = transfer(previous, scan, groups, unassigned);
            }
        } else if (previous.markerRefreshMode().equals(scan.markerRefreshMode())) {
            return preview;
        }
        var updated = new CategoryScanDefinition(scan.area(), scan.dimension(), scan.axis(), scan.step(),
                scan.templateIndex(), scan.sliceCount(), groups, scan.blocks(), scan.slices(), scan.canvasSize(),
                scan.markerAnchors(), scan.attachmentSlots(), List.copyOf(unassigned), scan.facilities(),
                previous.markerRefreshMode(), previous.preserveStationsOnRescan());
        var bindings = summary != null && summary.matchedGroups() > 0
                ? CategoryScanEngine.savedBindings(updated) : preview.bindings();
        return new CategoryScanResult(updated, bindings, preview.diagnosticId(), preview.detectedSupportBlockIds(),
                null, summary);
    }

    private static StationPreservation transfer(CategoryScanDefinition previous, CategoryScanDefinition scan,
            List<CategoryBindingDefinition> groups, LinkedHashSet<UnassignedStation> unassigned) {
        int delta = previous.delta(scan.templateIndex());
        String axis = scan.axis();
        Map<AreaBounds, Long> oldCounts = previous.templates().stream().collect(Collectors.groupingBy(
                group -> normalized(CategoryScanEngine.shift(group.storageArea(), axis, delta)), Collectors.counting()));
        var targets = java.util.stream.IntStream.range(0, groups.size()).boxed().collect(
                Collectors.groupingBy(index -> normalized(groups.get(index).storageArea())));
        var assigned = new LinkedHashSet<UnassignedStation>();
        int matched = 0;
        for (var old : previous.templates()) {
            if (old.standingPlan().points().isEmpty()) continue;
            var area = normalized(CategoryScanEngine.shift(old.storageArea(), axis, delta));
            var matches = targets.getOrDefault(area, List.of());
            var plan = old.standingPlan().shift(axis.equals("X") ? delta : 0, axis.equals("Z") ? delta : 0);
            var stations = unassigned;
            if (oldCounts.get(area) == 1 && matches.size() == 1) {
                int index = matches.getFirst();
                var group = groups.get(index);
                if (subregionsFit(plan, group)) {
                    groups.set(index, new CategoryBindingDefinition(group.id(), group.markerArea(), group.storageArea(),
                            group.ruleId(), group.ignoredMarkerBlockIds(), group.containerOverrides(), group.standingArea(),
                            group.storagePolicy(), group.wholeStorage(), group.name(), group.optionsEnabled(),
                            group.categoryOptions(), plan));
                    stations = assigned;
                    matched++;
                }
            }
            for (var point : plan.points()) {
                var p = point.position();
                // Disabled plans can contain unfinished drafts. Only complete cells identify stations.
                if (p != null && p.x() != null && p.y() != null && p.z() != null) {
                    stations.add(new UnassignedStation(point.standingId(), p.blockPosition()));
                }
            }
        }
        for (var station : previous.unassignedStations()) {
            unassigned.add(new UnassignedStation(station.standingId(),
                    CategoryScanEngine.shift(station.position(), axis, delta)));
        }
        unassigned.removeAll(assigned);
        unassigned.removeIf(station -> !scan.area().contains(station.position()));
        return new StationPreservation(matched, assigned.size(), unassigned.size(), null);
    }

    private static boolean subregionsFit(CategoryStandingPlan plan, CategoryBindingDefinition group) {
        return plan.points().stream().filter(point -> point.usesSubregions()).allMatch(point ->
                point.markerArea() != null && group.markerArea().contains(point.markerArea())
                        && point.storageArea() != null && group.storageArea().contains(point.storageArea()));
    }

    private static AreaBounds normalized(AreaBounds area) {
        return new AreaBounds(area.minX(), area.minY(), area.minZ(), area.maxX(), area.maxY(), area.maxZ());
    }
}
