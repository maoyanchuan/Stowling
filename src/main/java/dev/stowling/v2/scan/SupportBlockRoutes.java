package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.SupportBlockAssignment;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Compiled from one live observation. Never cached or replicated from a template. */
public final class SupportBlockRoutes {
    private final Map<BlockPosition, Set<String>> supports = new HashMap<>();
    private final Map<BlockPosition, List<SupportBlockAssignment>> destinations = new HashMap<>();

    public SupportBlockRoutes(CategoryScanSnapshot world, CategoryScanDefinition scan,
            CategoryZoneOptions options, List<SupportBlockAssignment> assignments) {
        if (assignments.isEmpty()) return;
        var view = SupportBlockSelection.inspect(world, scan, options, assignments, List.of());
        for (var item : view.items()) {
            if (item.selectedPosition() == null || item.candidates() == null) continue;
            for (var candidate : item.candidates()) {
                if (candidate.sliceIndex() < 0) continue;
                supports.computeIfAbsent(candidate.position(), ignored -> new HashSet<>()).add(item.itemId());
                if (item.stale() || !candidate.available()
                        || !candidate.position().equals(item.selectedPosition())) continue;
                var assignment = new SupportBlockAssignment(item.itemId(), item.dimension(), item.selectedPosition());
                for (var target : candidate.storagePositions()) {
                    destinations.computeIfAbsent(target, ignored -> new ArrayList<>()).add(assignment);
                }
            }
        }
    }

    public boolean keepDisplay(CategoryMarker marker) {
        return marker.source() != CategoryMarkerSource.PLACED_ITEM
                || !supports.getOrDefault(marker.position(), Set.of()).contains(marker.itemId());
    }

    public List<String> forBinding(CategoryBindingDefinition binding) {
        if (destinations.isEmpty()) return List.of();
        var area = binding.storageArea();
        var first = new BlockPosition(area.minX(), area.minY(), area.minZ());
        var last = new BlockPosition(area.maxX(), area.maxY(), area.maxZ());
        // A scanned binding represents one physical container. Its observed half can differ by reader.
        var result = new ArrayList<String>();
        for (var entrance : first.equals(last) ? List.of(first) : List.of(first, last)) {
            for (var assignment : destinations.getOrDefault(entrance, List.of())) {
                if (binding.markerArea().contains(assignment.position())) result.add(assignment.itemId());
            }
        }
        return List.copyOf(result);
    }
}
