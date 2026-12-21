package dev.stowling.v2.runtime.modules;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/** Only configured ranges define shared evidence. Never merge boxes by distance alone. */
record WarehouseCacheAreas(Map<UUID, CoordinateCatalog.Warehouse> warehouses,
        Map<UUID, RegionDefinition> regions, Map<UUID, CategoryZoneDefinition> zones,
        Map<UUID, CoordinatePoint> points) {
    private record Area(String id, AreaBounds bounds, int priority) {
        double volume() {
            return (1.0 + bounds.maxX() - bounds.minX()) * (1.0 + bounds.maxY() - bounds.minY())
                    * (1.0 + bounds.maxZ() - bounds.minZ());
        }
    }

    private static AreaBounds bounds(RegionDefinition region) {
        return new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ());
    }

    Function<BlockPosition, String> index() {
        var areas = new ArrayList<Area>();
        for (var warehouse : warehouses.values()) {
            String id = "warehouse:" + warehouse.id();
            for (var member : warehouse.members()) {
                var ref = ResourceReference.parse(member);
                if (ref.type() == ResourceType.REGION) {
                    var region = regions.get(ref.uuid());
                    if (region != null) areas.add(new Area(id, bounds(region), 0));
                } else {
                    var p = points.get(ref.uuid());
                    if (p != null) areas.add(new Area(id,
                            new AreaBounds(p.x(), p.y(), p.z(), p.x(), p.y(), p.z()), 0));
                }
            }
        }
        for (var zone : zones.values()) {
            String id = "category-zone:" + zone.id();
            for (var binding : zone.bindings()) areas.add(new Area(id, binding.storageArea(), 1));
        }
        for (var region : regions.values()) areas.add(new Area("region:" + region.id(), bounds(region), 2));
        areas.sort(Comparator.comparingInt(Area::priority).thenComparingDouble(Area::volume).thenComparing(Area::id));
        Map<BlockPosition, String> known = new HashMap<>();
        return position -> {
            if (known.containsKey(position)) return known.get(position);
            for (var area : areas) {
                if (area.bounds.contains(position)) {
                    known.put(position, area.id);
                    return area.id;
                }
            }
            known.put(position, null);
            return null;
        };
    }
}
