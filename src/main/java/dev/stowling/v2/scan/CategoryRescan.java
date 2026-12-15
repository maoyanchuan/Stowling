package dev.stowling.v2.scan;

import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryContainerOverrideDefinition;
import dev.stowling.v2.model.CategoryStandingPlan;
import dev.stowling.v2.scan.CategoryScanDefinition.UnassignedStation;
import dev.stowling.v2.scan.CategoryScanResult.StationPreservation;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Match the old physical storage footprint before evaluating a newly inferred layout. */
public final class CategoryRescan {
    private CategoryRescan() {}

    public static CategoryScanResult fromPrevious(CategoryScanResult preview, CategoryScanDefinition previous) {
        var restored = restore(preview.scan(), previous);
        return new CategoryScanResult(restored.scan(), CategoryScanEngine.savedBindings(restored.scan()),
                preview.diagnosticId(), preview.detectedSupportBlockIds(), null, restored.summary());
    }

    /** Existing groups keep legacy fields. A fresh scan already carries the matched column's rules. */
    public static List<CategoryBindingDefinition> defaultsForSave(CategoryScanDefinition previous,
            CategoryScanDefinition requested) {
        var byId = previous.templates().stream().collect(Collectors.toMap(CategoryBindingDefinition::id, group -> group));
        return requested.templates().stream().map(group -> byId.getOrDefault(group.id(), group)).toList();
    }

    record RestoredLayout(CategoryScanDefinition scan, StationPreservation summary) {}

    static RestoredLayout restore(CategoryScanDefinition scan, CategoryScanDefinition previous) {
        var groups = new ArrayList<>(scan.templates());
        var unassigned = new LinkedHashSet<UnassignedStation>();
        StationPreservation summary;
        boolean x = scan.axis().equals("X");
        long delta = x ? (long) scan.mother().minX() - previous.mother().minX()
                : (long) scan.mother().minZ() - previous.mother().minZ();
        boolean overlap = x ? scan.area().minX() <= previous.area().maxX()
                && previous.area().minX() <= scan.area().maxX()
                : scan.area().minZ() <= previous.area().maxZ() && previous.area().minZ() <= scan.area().maxZ();
        boolean changed = !previous.dimension().equals(scan.dimension()) || !previous.axis().equals(scan.axis())
                || previous.step() != scan.step();
        if (changed || !overlap || delta % scan.step() != 0) {
            for (var group : previous.templates()) {
                if (hasRules(group)) throw unmatched(group);
            }
            summary = new StationPreservation(0, 0, 0, changed
                    ? "切片维度、轴向或步长已变化，未能自动保留旧站位"
                    : "切片范围已变化，未能自动保留旧站位");
        } else {
            summary = transfer(previous, scan, groups, unassigned, Math.toIntExact(delta));
        }
        var updated = new CategoryScanDefinition(scan.area(), scan.dimension(), scan.axis(), scan.step(),
                scan.templateIndex(), scan.sliceCount(), groups, scan.blocks(), scan.slices(), scan.canvasSize(),
                scan.markerAnchors(), scan.attachmentSlots(), List.copyOf(unassigned), scan.facilities(),
                previous.markerRefreshMode());
        return new RestoredLayout(updated, summary);
    }

    private static boolean hasRules(CategoryBindingDefinition group) {
        return group.optionsEnabled() || group.categoryOptions() != null || !group.containerOverrides().isEmpty();
    }

    private static IllegalArgumentException unmatched(CategoryBindingDefinition group) {
        return new IllegalArgumentException("原组「" + group.name() + "」的储存列 "
                + CategoryScanEngine.formatBounds(group.storageArea())
                + " 无法唯一对应新布局，已保留原规则。请核对选区和箱子位置后重新扫描");
    }

    private static CategoryBindingDefinition withRules(CategoryBindingDefinition group,
            CategoryBindingDefinition old, String axis, int delta) {
        var overrides = old.containerOverrides().stream().map(rule -> new CategoryContainerOverrideDefinition(
                rule.id(), CategoryScanEngine.shift(rule.storagePosition(), axis, delta),
                rule.mode(), rule.itemIds())).toList();
        var policy = old.storagePolicy().shift(axis.equals("X") ? delta : 0, axis.equals("Z") ? delta : 0);
        return new CategoryBindingDefinition(group.id(), group.markerArea(), group.storageArea(),
                old.optionsEnabled() ? old.ruleId() : group.ruleId(),
                old.optionsEnabled() ? old.ignoredMarkerBlockIds() : group.ignoredMarkerBlockIds(),
                overrides, group.standingArea(), old.optionsEnabled() ? policy : group.storagePolicy(),
                group.wholeStorage(), old.name(), old.optionsEnabled(), old.categoryOptions(), group.standingPlan());
    }

    private static StationPreservation transfer(CategoryScanDefinition previous, CategoryScanDefinition scan,
            List<CategoryBindingDefinition> groups, LinkedHashSet<UnassignedStation> unassigned, int delta) {
        String axis = scan.axis();
        Map<AreaBounds, Long> oldCounts = previous.templates().stream().collect(Collectors.groupingBy(
                group -> normalized(CategoryScanEngine.shift(group.storageArea(), axis, delta)), Collectors.counting()));
        var targets = java.util.stream.IntStream.range(0, groups.size()).boxed().collect(
                Collectors.groupingBy(index -> normalized(groups.get(index).storageArea())));
        var assigned = new LinkedHashSet<UnassignedStation>();
        int matched = 0;
        for (var old : previous.templates()) {
            var area = normalized(CategoryScanEngine.shift(old.storageArea(), axis, delta));
            var matches = targets.getOrDefault(area, List.of());
            boolean unique = oldCounts.get(area) == 1 && matches.size() == 1;
            if (hasRules(old)) {
                if (!unique) throw unmatched(old);
                int index = matches.getFirst();
                groups.set(index, withRules(groups.get(index), old, axis, delta));
            }
            if (old.standingPlan().points().isEmpty()) continue;
            var plan = old.standingPlan().shift(axis.equals("X") ? delta : 0, axis.equals("Z") ? delta : 0);
            var stations = unassigned;
            if (unique) {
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
