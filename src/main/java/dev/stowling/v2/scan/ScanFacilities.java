package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Declarations are learned during preview; subsequent reads only compare against them. */
final class ScanFacilities {
    private ScanFacilities() {}

    static List<CategoryScanDefinition.Facility> discover(CategoryScanSnapshot world,
            List<AreaBounds> boxes, String axis, int step, int mother, int count) {
        Map<BlockPosition, Map<Integer, String>> singles = new LinkedHashMap<>();
        boolean alongZ = axis.equals("Z");
        for (var block : world.blocks()) {
            if (!block.container() || block.partner() != null) continue;
            var p = block.position();
            int index = (alongZ ? p.z() - world.area().minZ() : p.x() - world.area().minX()) / step;
            var local = CategoryScanEngine.shift(p, axis, (mother - index) * step);
            if (boxes.stream().noneMatch(box -> box.contains(local))) {
                singles.computeIfAbsent(local, ignored -> new LinkedHashMap<>()).put(index, block.blockId());
            }
        }
        var result = new LinkedHashMap<BlockPosition, CategoryScanDefinition.Facility>();
        singles.forEach((cell, observations) -> {
            if (observations.size() == count && observations.values().stream().allMatch("minecraft:hopper"::equals)) {
                declare(result, cell, observations, Set.of("minecraft:hopper"), count);
            }
            // A recurring barrel/shulker column over hoppers between two chest banks
            // identifies the corridor without extending an exemption to its whole floor.
            var below = cell.offset(0, -1, 0);
            var lower = singles.get(below);
            if (lower == null || !betweenBanks(cell, boxes, alongZ)) return;
            var upperIds = Set.of("minecraft:barrel", "minecraft:shulker_box");
            long upperHits = observations.values().stream().filter(upperIds::contains).count();
            long lowerHits = lower.values().stream().filter("minecraft:hopper"::equals).count();
            if (upperHits >= 2 && lowerHits >= 2 && observations.entrySet().stream().anyMatch(entry ->
                    upperIds.contains(entry.getValue()) && "minecraft:hopper".equals(lower.get(entry.getKey())))) {
                declare(result, cell, observations, upperIds, count);
                declare(result, below, lower, Set.of("minecraft:hopper"), count);
            }
        });
        return List.copyOf(result.values());
    }

    private static boolean betweenBanks(BlockPosition cell, List<AreaBounds> boxes, boolean alongZ) {
        boolean left = false;
        boolean right = false;
        for (var box : boxes) {
            if (alongZ ? cell.z() < box.minZ() || cell.z() > box.maxZ()
                    : cell.x() < box.minX() || cell.x() > box.maxX()) continue;
            left |= alongZ ? box.maxX() < cell.x() : box.maxZ() < cell.z();
            right |= alongZ ? box.minX() > cell.x() : box.minZ() > cell.z();
        }
        return left && right;
    }

    private static void declare(Map<BlockPosition, CategoryScanDefinition.Facility> result,
            BlockPosition cell, Map<Integer, String> observations, Set<String> allowed, int count) {
        var ids = observations.values().stream().filter(allowed::contains).distinct().sorted().toList();
        result.put(cell, new CategoryScanDefinition.Facility(cell, ids, observations.size() == count));
    }

    static List<CategoryScanDefinition.Facility> withFixedContainers(
            List<CategoryScanDefinition.Facility> facilities, List<CategoryScanBlock> all,
            AreaBounds mother, String axis, int step, int first, int count,
            List<dev.stowling.v2.model.CategoryBindingDefinition> groups) {
        var result = new ArrayList<>(facilities);
        var singles = new java.util.HashMap<BlockPosition, String>();
        for (var block : all) {
            if (block.container() && block.partner() == null) singles.put(block.position(), block.blockId());
        }
        for (var block : all) {
            var p = block.position();
            if (!mother.contains(p) || !singles.containsKey(p)
                    || groups.stream().anyMatch(group -> group.markerArea().contains(p) || group.storageArea().contains(p))
                    || facilities.stream().anyMatch(facility -> facility.position().equals(p))) continue;
            boolean fixed = java.util.stream.IntStream.range(0, count).allMatch(index -> block.blockId().equals(
                    singles.get(CategoryScanEngine.shift(p, axis, (index - first) * step))));
            if (fixed) result.add(new CategoryScanDefinition.Facility(p, List.of(block.blockId()), true));
        }
        return result;
    }

    static boolean matches(CategoryScanDefinition.Facility facility, CategoryScanBlock block,
            String axis, int delta) {
        return block.partner() == null && facility.blockIds().contains(block.blockId())
                && CategoryScanEngine.shift(facility.position(), axis, delta).equals(block.position());
    }

    static boolean display(CategoryScanDefinition scan, CategoryScanBlock block, int delta) {
        if (block.partner() != null) return false;
        var local = CategoryScanEngine.shift(block.position(), scan.axis(), -delta);
        return scan.templates().stream().anyMatch(group -> scan.markerAnchors()
                .getOrDefault(group.id(), List.of()).contains(local));
    }
}
