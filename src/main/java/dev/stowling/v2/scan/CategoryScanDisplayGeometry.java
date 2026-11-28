package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Complete an unused display cell from attachments on this slot or its reflected peer. */
final class CategoryScanDisplayGeometry {
    private CategoryScanDisplayGeometry() {
    }

    static Map<Integer, Set<BlockPosition>> extensions(CategoryScanSnapshot world,
            AreaBounds mother, String axis, int step, List<CategoryScanBlock> storage,
            List<AreaBounds> areas, List<List<CategoryScanAssignment.Choice>> choices,
            Set<Integer> ambiguous) {
        boolean repeatX = axis.equals("X");
        Map<BlockPosition, Set<BlockPosition>> attached = new HashMap<>();
        world.markerAnchors().forEach((physical, support) -> {
            if (!world.area().contains(support) || !world.area().contains(physical)) return;
            var base = project(support, mother, repeatX, step);
            var cell = project(physical, mother, repeatX, step);
            int displacement = repeatX ? support.x() - base.x() : support.z() - base.z();
            int physicalShift = repeatX ? physical.x() - cell.x() : physical.z() - cell.z();
            if (displacement != physicalShift || distance(cell, base) != 1) return;
            attached.computeIfAbsent(base, key -> new HashSet<>()).add(cell);
        });
        if (attached.isEmpty()) return Map.of();

        var occupied = new HashSet<BlockPosition>();
        for (var block : world.blocks()) {
            occupied.add(project(block.position(), mother, repeatX, step));
            if (block.partner() != null) {
                occupied.add(project(block.partner(), mother, repeatX, step));
            }
        }
        for (var marker : world.markers()) {
            occupied.add(project(marker.position(), mother, repeatX, step));
        }
        attached.values().forEach(occupied::addAll);

        Map<BlockPosition, Integer> bodies = new HashMap<>();
        for (int i = 0; i < storage.size(); i++) {
            var block = storage.get(i);
            bodies.put(block.position(), i);
            if (block.partner() != null) bodies.put(block.partner(), i);
        }
        var limits = bodies.keySet().stream().mapToInt(p -> repeatX ? p.z() : p.x())
                .summaryStatistics();
        long sum = (long) limits.getMin() + limits.getMax();
        var peers = new HashMap<Integer, Integer>();
        for (var entry : bodies.entrySet()) {
            var other = bodies.get(reflect(entry.getKey(), sum, repeatX));
            int index = entry.getValue();
            var source = storage.get(index);
            var prior = peers.get(index);
            if (other == null || !source.blockId().equals(storage.get(other).blockId())
                    || (source.partner() == null) != (storage.get(other).partner() == null)
                    || !mirrorFacing(source.facing(), repeatX).equals(storage.get(other).facing())
                    || prior != null && !prior.equals(other)) {
                peers.clear();
                break;
            }
            peers.put(index, other);
        }

        Map<Integer, Set<BlockPosition>> result = new HashMap<>();
        Map<BlockPosition, Integer> owners = new HashMap<>();
        for (int i = 0; i < storage.size(); i++) {
            if (ambiguous.contains(i) || choices.get(i).size() != 1) continue;
            var base = choices.get(i).getFirst().anchor();
            var observed = attached.getOrDefault(base, Set.of());
            var candidates = new HashSet<>(observed);
            var peer = peers.get(i);
            if (observed.isEmpty() && pointArea(areas.get(i)) && peer != null && peer != i
                    && !ambiguous.contains(peer) && choices.get(peer).size() == 1) {
                var opposite = choices.get(peer).getFirst().anchor();
                var evidence = attached.getOrDefault(opposite, Set.of());
                if (opposite.equals(reflect(base, sum, repeatX)) && evidence.size() == 1) {
                    var extra = reflect(evidence.iterator().next(), sum, repeatX);
                    if (extra != null && !occupied.contains(extra)) candidates.add(extra);
                }
            }
            for (var cell : candidates) {
                if (!mother.contains(cell) || bodies.containsKey(cell)
                        || areas.stream().anyMatch(a -> a.contains(cell))) {
                    continue;
                }
                owners.merge(cell, i, (left, right) -> -1);
                result.computeIfAbsent(i, key -> new HashSet<>()).add(cell);
            }
        }
        result.forEach((index, cells) -> cells.removeIf(cell -> !index.equals(owners.get(cell))));
        return result;
    }

    private static long distance(BlockPosition a, BlockPosition b) {
        return Math.abs((long) a.x() - b.x()) + Math.abs((long) a.y() - b.y())
                + Math.abs((long) a.z() - b.z());
    }

    private static boolean pointArea(AreaBounds area) {
        return area.minX() == area.maxX() && area.minY() == area.maxY()
                && area.minZ() == area.maxZ();
    }

    private static BlockPosition project(BlockPosition p, AreaBounds mother, boolean repeatX,
            int step) {
        int min = repeatX ? mother.minX() : mother.minZ();
        int depth = min + Math.floorMod((repeatX ? p.x() : p.z()) - min, step);
        return repeatX ? new BlockPosition(depth, p.y(), p.z())
                : new BlockPosition(p.x(), p.y(), depth);
    }

    private static String mirrorFacing(String facing, boolean repeatX) {
        if (repeatX && facing.equals("north")) return "south";
        if (repeatX && facing.equals("south")) return "north";
        if (!repeatX && facing.equals("east")) return "west";
        if (!repeatX && facing.equals("west")) return "east";
        return facing;
    }

    private static BlockPosition reflect(BlockPosition p, long sum, boolean repeatX) {
        long n = sum - (repeatX ? p.z() : p.x());
        if (n < Integer.MIN_VALUE || n > Integer.MAX_VALUE) return null;
        return repeatX ? new BlockPosition(p.x(), p.y(), (int) n)
                : new BlockPosition((int) n, p.y(), p.z());
    }
}
