package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Physical observations indexed by cell. A frame and a placed block may share a cell. */
public final class RoleSlotObservation {
    private final AreaBounds area;
    private final Map<BlockPosition, List<CategoryMarker>> markers = new HashMap<>();
    private final Map<BlockPosition, List<CategoryScanSnapshot.Frame>> frames = new HashMap<>();
    private final Map<BlockPosition, Set<BlockPosition>> neighbors = new HashMap<>();
    private final Map<BlockPosition, BlockPosition> blockSupports;
    private final Map<BlockPosition, CategoryScanBlock> blocks = new HashMap<>();

    public RoleSlotObservation(CategoryScanSnapshot world) {
        area = world.area();
        blockSupports = world.markerAnchors();
        blockSupports.forEach((cell, base) ->
                neighbors.computeIfAbsent(base, ignored -> new LinkedHashSet<>()).add(cell));
        for (var frame : world.frames()) {
            frames.computeIfAbsent(frame.position(), ignored -> new ArrayList<>()).add(frame);
            neighbors.computeIfAbsent(frame.support(), ignored -> new LinkedHashSet<>()).add(frame.position());
        }
        for (var marker : world.markers()) {
            markers.computeIfAbsent(marker.position(), ignored -> new ArrayList<>()).add(marker);
        }
        for (var block : world.blocks()) {
            blocks.put(block.position(), block);
            if (block.partner() != null) blocks.put(block.partner(), block);
        }
    }

    Map<BlockPosition, Set<BlockPosition>> attachedCells() {
        return neighbors;
    }

    private List<CategoryMarker> at(BlockPosition cell) {
        return markers.getOrDefault(cell, List.of());
    }

    /** Resolve the physical slot before material, source and coordinate filtering. */
    List<CategoryMarker> items(BlockPosition main, BlockPosition neighbor) {
        if (neighbor == null) return at(main);
        var attachedFrames = frames.getOrDefault(neighbor, List.of()).stream()
                .filter(frame -> frame.support().equals(main)).toList();
        if (!attachedFrames.isEmpty()) {
            var contents = attachedFrames.stream().filter(frame -> frame.itemId() != null)
                    .map(frame -> new CategoryMarker(neighbor, frame.itemId(), CategoryMarkerSource.ITEM_FRAME, -1))
                    .toList();
            if (contents.isEmpty() || main.equals(blockSupports.get(neighbor))) return contents;
            // An entity can occupy the same cell as an unrelated physical block.
            var observed = new ArrayList<>(contents);
            at(neighbor).stream().filter(marker -> marker.source() != CategoryMarkerSource.ITEM_FRAME)
                    .forEach(observed::add);
            return observed;
        }
        if (attachedTo(main, neighbor)) return at(neighbor);
        var direct = at(main);
        if (direct.isEmpty() || at(neighbor).isEmpty()) return direct;
        var independent = new ArrayList<>(direct);
        independent.addAll(at(neighbor));
        return independent;
    }

    /** A declared pair can carry physical block evidence even when the marker has no exported edge. */
    private boolean attachedTo(BlockPosition main, BlockPosition neighbor) {
        var support = blockSupports.get(neighbor);
        if (support != null) return main.equals(support);
        var block = blocks.get(neighbor);
        if (block == null || !blocks.containsKey(main)) return false;
        if (block.displaySupport() != null) return main.equals(block.displaySupport());
        String id = block.blockId();
        if (!id.startsWith("minecraft:")) return false;
        if (id.endsWith("_wall_sign") || id.equals("minecraft:end_rod")) {
            var base = switch (block.facing()) {
                case "west" -> neighbor.offset(1, 0, 0);
                case "east" -> neighbor.offset(-1, 0, 0);
                case "north" -> neighbor.offset(0, 0, 1);
                case "south" -> neighbor.offset(0, 0, -1);
                case "up" -> neighbor.offset(0, -1, 0);
                case "down" -> neighbor.offset(0, 1, 0);
                default -> throw new IllegalStateException("未知展示物方向：" + block.facing());
            };
            return main.equals(base);
        }
        var below = neighbor.offset(0, -1, 0);
        if (id.equals("minecraft:tripwire") || id.equals("minecraft:sea_pickle")
                || id.endsWith("_coral_fan")) return main.equals(below);
        if (id.equals("minecraft:lantern") || id.equals("minecraft:soul_lantern")
                || id.endsWith("copper_lantern")) {
            // With no recorded hanging state, only a single possible vertical support is evidence.
            var above = neighbor.offset(0, 1, 0);
            var opposite = main.equals(below) ? above : below;
            return (main.equals(above) || main.equals(below)) && area.contains(opposite)
                    && !blocks.containsKey(opposite);
        }
        return false;
    }

    public List<CategoryMarker> groupItems(CategoryScanDefinition scan, CategoryBindingDefinition group,
            int delta) {
        var anchors = scan.markerAnchors().getOrDefault(group.id(), List.of());
        if (anchors.size() == 1) {
            var main = CategoryScanEngine.shift(anchors.getFirst(), scan.axis(), delta);
            var neighbor = scan.attachmentSlots().get(group.id());
            if (neighbor == null) return at(main);
            var cell = CategoryScanEngine.shift(neighbor, scan.axis(), delta);
            var block = blocks.get(cell);
            // A plain block can replace the frame in its reserved cell without an attachment edge.
            if (scan.refreshMarkersWithTemplate() && block != null && !block.container() && block.displaySupport() == null
                    && frames.getOrDefault(cell, List.of()).isEmpty() && !blockSupports.containsKey(cell)
                    && at(cell).stream().anyMatch(marker -> marker.source() == CategoryMarkerSource.PLACED_ITEM)) {
                return at(cell);
            }
            return items(main, cell);
        }
        // A manually redrawn region no longer declares a fixed pair. Resolve its local links.
        var area = CategoryScanEngine.shift(group.markerArea(), scan.axis(), delta);
        var result = new ArrayList<CategoryMarker>();
        markers.forEach((cell, values) -> {
            if (!area.contains(cell)) return;
            boolean support = neighbors.getOrDefault(cell, Set.of()).stream().anyMatch(area::contains);
            for (var marker : values) {
                if (!support || marker.source() != CategoryMarkerSource.PLACED_ITEM) result.add(marker);
            }
        });
        return result;
    }

    public static String conflict(CategoryScanDefinition scan, CategoryBindingDefinition group, int delta,
            List<CategoryMarker> markers, java.util.Collection<BlockPosition> excluded) {
        if (!scan.attachmentSlots().containsKey(group.id())) return null;
        var items = markers.stream().filter(marker -> !excluded.contains(marker.position()))
                .filter(marker -> marker.source() != CategoryMarkerSource.PLACED_ITEM
                        || !group.ignoredMarkerBlockIds().contains(marker.itemId()))
                .map(CategoryMarker::itemId).distinct().toList();
        return items.size() < 2 ? null : "展示位 " + CategoryScanEngine.formatBounds(
                CategoryScanEngine.shift(group.markerArea(), scan.axis(), delta)) + " 存在多个独立物品：" + items;
    }

    List<String> detectedSupports(CategoryScanDefinition scan) {
        var slicesById = new HashMap<String, Set<Integer>>();
        neighbors.forEach((base, attached) -> {
            var block = blocks.get(base);
            if (block == null || !commonSupport(block.blockId())) return;
            int coordinate = scan.axis().equals("X") ? base.x() - scan.area().minX() : base.z() - scan.area().minZ();
            slicesById.computeIfAbsent(block.blockId(), ignored -> new HashSet<>()).add(coordinate / scan.step());
        });
        return slicesById.entrySet().stream().filter(entry -> entry.getValue().size() >= 2)
                .map(Map.Entry::getKey).sorted().toList();
    }

    private static boolean commonSupport(String id) {
        return Set.of("minecraft:calcite", "minecraft:quartz_block", "minecraft:smooth_quartz",
                "minecraft:quartz_stairs", "minecraft:smooth_quartz_stairs").contains(id)
                || id.startsWith("minecraft:") && id.endsWith("_concrete");
    }

    record CandidateSlot(CategoryScanAssignment.Choice choice, Set<BlockPosition> neighbors) {}

    CandidateSlot candidate(BlockPosition main, BlockPosition reserved, AreaBounds box, String axis, int step, int count,
            int mother, AreaBounds slab, List<AreaBounds> storage, Set<BlockPosition> facilities,
            Set<String> ignoredIds, Set<BlockPosition> excluded) {
        var items = new HashSet<String>();
        var forms = new HashSet<CategoryMarkerSource>();
        var observedSlots = new LinkedHashSet<BlockPosition>();
        int occupied = 0;
        int visible = 0;
        for (int index = 0; index < count; index++) {
            int delta = (index - mother) * step;
            var base = CategoryScanEngine.shift(main, axis, delta);
            var support = blockSupports.get(base);
            if (support != null && storage.stream().noneMatch(bounds ->
                    bounds.contains(CategoryScanEngine.shift(support, axis, -delta)))) continue;
            var attached = new ArrayList<BlockPosition>();
            for (var cell : neighbors.getOrDefault(base, Set.of())) {
                var projected = CategoryScanEngine.shift(cell, axis, -delta);
                if (!slab.contains(projected) || facilities.contains(projected)
                        || storage.stream().anyMatch(bounds -> bounds.contains(projected))) continue;
                attached.add(cell);
                observedSlots.add(projected);
            }
            // A frame belongs to its own support, never to a second group at its physical cell.
            var values = attached.isEmpty() ? at(base).stream()
                    .filter(marker -> marker.source() != CategoryMarkerSource.ITEM_FRAME
                            || storage.stream().anyMatch(bounds -> frames.getOrDefault(base, List.of())
                                    .stream().anyMatch(frame -> bounds.contains(
                                            CategoryScanEngine.shift(frame.support(), axis, -delta)))))
                    .toList() : attached.stream().flatMap(cell -> items(base, cell).stream()).toList();
            var evidence = values.stream().filter(marker -> !excluded.contains(marker.position()))
                    .filter(marker -> marker.source() != CategoryMarkerSource.PLACED_ITEM
                            || !ignoredIds.contains(marker.itemId())).toList();
            if (!evidence.isEmpty()) {
                visible++;
                for (var marker : evidence) {
                    items.add(marker.itemId());
                    forms.add(marker.source());
                }
            }
            if (!evidence.isEmpty() || !attached.isEmpty()) occupied++;
        }
        boolean varies = items.size() > 1 || forms.size() > 1 || occupied > 1 && occupied < count;
        // Variety outranks occupancy: fixed wiring can alternate between two items in every slice.
        long score = (observedSlots.isEmpty() && !varies ? 0 : 1000000L)
                + items.size() * (count + 1L) * 4 + occupied * 2L + visible
                - CategoryScanEngine.distance(main, box);
        if (observedSlots.isEmpty() && items.size() == 1) {
            var id = items.iterator().next();
            if (occupied == count && (id.equals("minecraft:white_stained_glass")
                    || id.equals("minecraft:smooth_quartz"))) score = -1000000L;
            if (occupied == 1 && CategoryScanBlock.CONTAINER_IDS.contains(id)) score = -1000000L;
        }
        if (observedSlots.isEmpty() && reserved != null && !facilities.contains(reserved)) {
            // The known 19-column layout reserves an empty pair. Real display evidence still wins.
            observedSlots.add(reserved);
            if (occupied == 0) score = 0;
        }
        var area = CategoryScanEngine.point(main);
        if (observedSlots.size() == 1) {
            area = CategoryScanEngine.enclosing(area, CategoryScanEngine.point(observedSlots.iterator().next()));
        }
        return new CandidateSlot(new CategoryScanAssignment.Choice(main, area, score), observedSlots);
    }
}
