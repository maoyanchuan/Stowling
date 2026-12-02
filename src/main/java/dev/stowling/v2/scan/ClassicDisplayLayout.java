package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Seven double chests per side of the confirmed 19-column cross section. */
final class ClassicDisplayLayout {
    private record Row(int chest, int level, int support, int height, int item, int itemHeight) {}

    private static final List<Row> SIDE = List.of(
            new Row(0, 2, 1, 1, 2, 1), new Row(0, 4, 1, 3, 2, 3),
            new Row(1, 6, 2, 5, 3, 5), new Row(2, 0, 4, 0, 4, 1),
            new Row(4, 7, 3, 7, 3, 6), new Row(5, 0, 7, 1, 7, 2),
            new Row(7, 7, 6, 7, 6, 6));

    record Slot(BlockPosition support, BlockPosition attachment) {}

    private ClassicDisplayLayout() {}

    static Map<AreaBounds, Slot> match(List<CategoryScanBlock> boxes, String axis,
            AreaBounds mother, Map<BlockPosition, Set<BlockPosition>> observed) {
        if (boxes.size() != 2 * SIDE.size()) return Map.of();
        boolean alongZ = axis.equals("Z");
        int left = Integer.MAX_VALUE;
        int bottom = Integer.MAX_VALUE;
        int plane = alongZ ? boxes.getFirst().position().z() : boxes.getFirst().position().x();
        for (var box : boxes) {
            if (box.partner() == null || !box.kind().equals("chest")) return Map.of();
            for (var p : List.of(box.position(), box.partner())) {
                if ((alongZ ? p.z() : p.x()) != plane) return Map.of();
                left = Math.min(left, alongZ ? p.x() : p.z());
                bottom = Math.min(bottom, p.y());
            }
        }
        if ((long) left + 18 > Integer.MAX_VALUE || (long) bottom + 7 > Integer.MAX_VALUE) {
            return Map.of();
        }
        var slots = new HashMap<AreaBounds, Slot>();
        for (var row : SIDE) {
            for (boolean right : List.of(false, true)) {
                int chest = left + (right ? 17 - row.chest() : row.chest());
                var a = point(alongZ, chest, bottom + row.level(), plane);
                var b = point(alongZ, chest + 1, bottom + row.level(), plane);
                var bounds = new AreaBounds(a.x(), a.y(), a.z(), b.x(), b.y(), b.z());
                var support = point(alongZ, left + (right ? 18 - row.support() : row.support()),
                        bottom + row.height(), plane);
                var item = point(alongZ, left + (right ? 18 - row.item() : row.item()),
                        bottom + row.itemHeight(), plane);
                if (!mother.contains(support) || !mother.contains(item)) return Map.of();
                slots.put(bounds, new Slot(support, item));
            }
        }
        var result = new HashMap<AreaBounds, Slot>();
        for (var box : boxes) {
            var bounds = box.bounds();
            var normalized = new AreaBounds(bounds.minX(), bounds.minY(), bounds.minZ(),
                    bounds.maxX(), bounds.maxY(), bounds.maxZ());
            var slot = slots.get(normalized);
            if (slot == null) return Map.of();
            result.put(bounds, slot);
        }
        // The same chest ring can carry a different display layout. Respect observed faces.
        var attachments = new HashMap<BlockPosition, BlockPosition>();
        for (var slot : result.values()) attachments.put(slot.support(), slot.attachment());
        for (var entry : observed.entrySet()) {
            var support = entry.getKey();
            var base = point(alongZ, alongZ ? support.x() : support.z(), support.y(), plane);
            var expected = attachments.get(base);
            if (expected == null) continue;
            for (var at : entry.getValue()) {
                if ((alongZ ? at.z() != support.z() : at.x() != support.x())
                        || !point(alongZ, alongZ ? at.x() : at.z(), at.y(), plane).equals(expected)) {
                    return Map.of();
                }
            }
        }
        return result;
    }

    private static BlockPosition point(boolean alongZ, int horizontal, int y, int plane) {
        return alongZ ? new BlockPosition(horizontal, y, plane)
                : new BlockPosition(plane, y, horizontal);
    }
}
