package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Separate from legacy expansion: templates never occupy slots in the effective binding list. */
public record CategoryScanDefinition(AreaBounds area, String dimension, String axis, int step,
        int templateIndex, int sliceCount, List<CategoryBindingDefinition> templates,
        List<CategoryScanBlock> blocks, List<CategoryScanSlice> slices, CanvasSize canvasSize,
        Map<UUID, List<BlockPosition>> markerAnchors, Map<UUID, BlockPosition> attachmentSlots,
        List<UnassignedStation> unassignedStations, List<Facility> facilities,
        String markerRefreshMode, boolean autoStandingEnabled, Double playerReach,
        boolean boxPlacementEnabled, BlockPosition boxPlacementPosition) {
    public CategoryScanDefinition(AreaBounds area, String dimension, String axis, int step,
            int templateIndex, int sliceCount, List<CategoryBindingDefinition> templates,
            List<CategoryScanBlock> blocks, List<CategoryScanSlice> slices, CanvasSize canvasSize,
            Map<UUID, List<BlockPosition>> markerAnchors, Map<UUID, BlockPosition> attachmentSlots,
            List<UnassignedStation> unassignedStations, List<Facility> facilities) {
        this(area, dimension, axis, step, templateIndex, sliceCount, templates, blocks, slices,
                canvasSize, markerAnchors, attachmentSlots, unassignedStations, facilities, MANUAL,
                false, null, false, null);
    }

    public CategoryScanDefinition(AreaBounds area, String dimension, String axis, int step,
            int templateIndex, int sliceCount, List<CategoryBindingDefinition> templates,
            List<CategoryScanBlock> blocks, List<CategoryScanSlice> slices, CanvasSize canvasSize,
            Map<UUID, List<BlockPosition>> markerAnchors, Map<UUID, BlockPosition> attachmentSlots,
            List<UnassignedStation> unassignedStations, List<Facility> facilities,
            String markerRefreshMode) {
        this(area, dimension, axis, step, templateIndex, sliceCount, templates, blocks, slices,
                canvasSize, markerAnchors, attachmentSlots, unassignedStations, facilities,
                markerRefreshMode, false, null, false, null);
    }

    public record Facility(BlockPosition position, List<String> blockIds, boolean required) {
        public Facility {
            Objects.requireNonNull(position);
            blockIds = List.copyOf(blockIds);
            if (blockIds.isEmpty() || !CategoryScanBlock.CONTAINER_IDS.containsAll(blockIds)
                    || new HashSet<>(blockIds).size() != blockIds.size()) {
                throw new IllegalArgumentException("设施需要不重复的受支持容器 ID");
            }
        }
    }

    public CategoryScanDefinition(AreaBounds area, String dimension, String axis, int step,
            int templateIndex, int sliceCount, List<CategoryBindingDefinition> templates,
            List<CategoryScanBlock> blocks, List<CategoryScanSlice> slices, CanvasSize canvasSize,
            Map<UUID, List<BlockPosition>> markerAnchors, Map<UUID, BlockPosition> attachmentSlots,
            List<UnassignedStation> unassignedStations) {
        this(area, dimension, axis, step, templateIndex, sliceCount, templates, blocks, slices,
                canvasSize, markerAnchors, attachmentSlots, unassignedStations, List.of());
    }

    public record UnassignedStation(String standingId, BlockPosition position) {}

    public CategoryScanDefinition(AreaBounds area, String dimension, String axis, int step,
            int templateIndex, int sliceCount, List<CategoryBindingDefinition> templates,
            List<CategoryScanBlock> blocks, List<CategoryScanSlice> slices, CanvasSize canvasSize,
            Map<UUID, List<BlockPosition>> markerAnchors) {
        this(area, dimension, axis, step, templateIndex, sliceCount, templates, blocks, slices,
                canvasSize, markerAnchors, Map.of(), List.of());
    }

    public static final String MANUAL = "manual";
    public static final String BEFORE_TASK = "before-task";
    public static final int MAX_VOLUME = 65536;

    public record CanvasSize(int columns, int rows) {
        public CanvasSize {
            if (columns < 1 || rows < 1 || columns > 4096 || rows > 4096) {
                throw new IllegalArgumentException("画布行列数必须在 1 到 4096 之间");
            }
        }
    }

    public CategoryScanDefinition(AreaBounds area, String dimension, String axis, int step,
            int templateIndex, int sliceCount, List<CategoryBindingDefinition> templates,
            List<CategoryScanBlock> blocks, List<CategoryScanSlice> slices, CanvasSize canvasSize) {
        this(area, dimension, axis, step, templateIndex, sliceCount, templates, blocks, slices,
                canvasSize, Map.of());
    }

    public CategoryScanDefinition(AreaBounds area, String dimension, String axis, int step,
            int templateIndex, int sliceCount, List<CategoryBindingDefinition> templates,
            List<CategoryScanBlock> blocks, List<CategoryScanSlice> slices) {
        this(area, dimension, axis, step, templateIndex, sliceCount, templates, blocks, slices, null);
    }

    public CategoryScanDefinition {
        markerRefreshMode = markerRefreshMode == null ? MANUAL : markerRefreshMode;
        if (playerReach != null && (!Double.isFinite(playerReach) || playerReach <= 0.0)) {
            throw new IllegalArgumentException("playerReach must be a finite positive number");
        }
        validateArea(area);
        Objects.requireNonNull(dimension, "dimension");
        if (dimension.isBlank() || !Set.of("X", "Z").contains(axis) || step < 1) {
            throw new IllegalArgumentException("扫描方向、维度或间距无效");
        }
        int length = axis.equals("X") ? area.maxX() - area.minX() + 1
                : area.maxZ() - area.minZ() + 1;
        if (sliceCount < 1 || sliceCount > 256 || sliceCount != (length + step - 1) / step
                || templateIndex < 0 || templateIndex >= sliceCount) {
            throw new IllegalArgumentException("扫描片数或母版位置无效");
        }
        templates = List.copyOf(templates);
        blocks = List.copyOf(blocks);
        slices = List.copyOf(slices);
        unassignedStations = unassignedStations == null
                ? List.of() : List.copyOf(unassignedStations);
        markerAnchors = markerAnchors == null ? Map.of() : markerAnchors.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,
                        entry -> List.copyOf(entry.getValue())));
        if (templates.isEmpty() || templates.size() > 256 || blocks.size() > 4096) {
            throw new IllegalArgumentException("扫描母版为空或过大");
        }
        var mother = slab(area, axis, step, templateIndex);
        var ids = new HashSet<>();
        for (var template : templates) {
            if (!ids.add(template.id()) || !mother.contains(template.markerArea())
                    || !mother.contains(template.storageArea())) {
                throw new IllegalArgumentException("母版组标识重复或区域越出母版片");
            }
        }
        if (!ids.containsAll(markerAnchors.keySet())
                || markerAnchors.values().stream().anyMatch(List::isEmpty)
                || markerAnchors.values().stream().flatMap(List::stream)
                        .anyMatch(anchor -> !mother.contains(anchor))) {
            throw new IllegalArgumentException("逻辑展示位必须关联有效母版组并位于单片内");
        }
        attachmentSlots = attachmentSlots == null ? Map.of() : Map.copyOf(attachmentSlots);
        if (!ids.containsAll(attachmentSlots.keySet())) {
            throw new IllegalArgumentException("预留附着格缺少所属绑定组");
        }
        for (var template : templates) {
            var item = attachmentSlots.get(template.id());
            if (item == null) continue;
            var supports = markerAnchors.getOrDefault(template.id(), List.of());
            if (supports.size() != 1) throw new IllegalArgumentException("预留附着格需要一个支撑格");
            var support = supports.getFirst();
            var areaPair = new AreaBounds(item.x(), item.y(), item.z(),
                    support.x(), support.y(), support.z());
            long distance = Math.abs((long) item.x() - support.x())
                    + Math.abs((long) item.y() - support.y()) + Math.abs((long) item.z() - support.z());
            if (distance != 1 || !template.markerArea().contains(areaPair)
                    || !areaPair.contains(template.markerArea())) {
                throw new IllegalArgumentException("预留附着格和支撑格必须相邻并构成识别区");
            }
        }
        facilities = facilities == null ? List.of() : List.copyOf(facilities);
        var positions = new HashSet<BlockPosition>();
        for (var facility : facilities) {
            if (!mother.contains(facility.position()) || !positions.add(facility.position())
                    || templates.stream().anyMatch(group -> group.storageArea().contains(facility.position())
                            || group.markerArea().contains(facility.position()))) {
                throw new IllegalArgumentException("设施位置必须在母版内且不能与其他声明重叠");
            }
        }
        var occupied = new HashSet<>();
        for (var block : blocks) {
            if (!mother.contains(block.bounds()) || !occupied.add(block.position())
                    || block.partner() != null && !occupied.add(block.partner())) {
                throw new IllegalArgumentException("母版方块越界或重叠");
            }
        }
        if (!slices.isEmpty()) {
            if (slices.size() != sliceCount) throw new IllegalArgumentException("扫描片结果不完整");
            for (int i = 0; i < slices.size(); i++) {
                var bounds = slab(area, axis, step, i);
                var origin = new dev.stowling.domain.BlockPosition(
                        bounds.minX(), bounds.minY(), bounds.minZ());
                var slice = slices.get(i);
                if (slice.index() != i || !slice.origin().equals(origin)) {
                    throw new IllegalArgumentException("扫描片位置或顺序无效");
                }
                var skipped = slice.skippedTemplateIds();
                if (!ids.containsAll(skipped) || new HashSet<>(skipped).size() != skipped.size()) {
                    throw new IllegalArgumentException("扫描片跳过的母版组不存在或重复");
                }
                if (slice.reason().isEmpty() ? skipped.size() == templates.size() : !skipped.isEmpty()) {
                    throw new IllegalArgumentException("扫描片核对结果与跳过的母版组不一致");
                }
            }
        }
    }

    public static void validateArea(AreaBounds area) {
        Objects.requireNonNull(area, "area");
        try {
            long volume = Math.multiplyExact(Math.multiplyExact(
                    (long) area.maxX() - area.minX() + 1,
                    (long) area.maxY() - area.minY() + 1),
                    (long) area.maxZ() - area.minZ() + 1);
            if (volume > MAX_VOLUME) throw new ArithmeticException();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("扫描总选区体积不能超过 " + MAX_VOLUME, exception);
        }
    }

    public static AreaBounds slab(AreaBounds area, String axis, int step, int index) {
        int x = axis.equals("X") ? Math.addExact(area.minX(), Math.multiplyExact(step, index))
                : area.minX();
        int z = axis.equals("Z") ? Math.addExact(area.minZ(), Math.multiplyExact(step, index))
                : area.minZ();
        return new AreaBounds(x, area.minY(), z,
                axis.equals("X") ? (int) Math.min(area.maxX(), (long) x + step - 1) : area.maxX(),
                area.maxY(),
                axis.equals("Z") ? (int) Math.min(area.maxZ(), (long) z + step - 1) : area.maxZ());
    }

    public AreaBounds mother() {
        return slab(area, axis, step, templateIndex);
    }

    public int delta(int index) {
        return Math.multiplyExact(index - templateIndex, step);
    }

    public CategoryScanDefinition withTemplates(List<CategoryBindingDefinition> values) {
        Map<UUID, List<BlockPosition>> anchors = new java.util.LinkedHashMap<>();
        Map<UUID, BlockPosition> slots = new java.util.LinkedHashMap<>();
        for (int i = 0; i < Math.min(values.size(), templates.size()); i++) {
            var prior = templates.get(i);
            var value = values.get(i);
            if (prior.markerArea().equals(value.markerArea())
                    && markerAnchors.containsKey(prior.id())) {
                anchors.put(value.id(), markerAnchors.get(prior.id()));
                var slot = attachmentSlots.get(prior.id());
                if (slot != null) slots.put(value.id(), slot);
            }
        }
        return new CategoryScanDefinition(area, dimension, axis, step, templateIndex, sliceCount,
                values, blocks, List.of(), canvasSize, anchors, slots, unassignedStations, facilities,
                markerRefreshMode, autoStandingEnabled, playerReach, boxPlacementEnabled,
                boxPlacementPosition);
    }
}
