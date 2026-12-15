package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.*;
import dev.stowling.v2.model.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import dev.stowling.v2.scan.CategoryScanBlock;
import dev.stowling.v2.scan.CategoryScanSnapshot;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.ShelfBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.core.BlockPos;

/** A zone's world observations are captured before walking away to open its sample chests. */
final class ClassificationZoneSurvey {
    private record Section(CategoryZoneClassifier.Scan scan, List<ContainerTarget> samples) {}

    private final List<Section> sections = new ArrayList<>();
    private final Map<BlockPosition, ContainerTarget> samples = new LinkedHashMap<>();
    private final Map<BlockPosition, List<String>> contents = new HashMap<>();
    private final CategoryZoneDefinition zone;

    private static final Set<String> FRAME_TYPES = Set.of("minecraft:item_frame", "minecraft:glow_item_frame");

    ClassificationZoneSurvey(MaterialCollectionPreparation.RegionScan scanner, CategoryZoneDefinition configured,
            String currentDimension, int minY, int maxY) {
        zone = UnstackableZoneRouting.forExecution(configured, true);
        String dimension = zone.scan() == null ? currentDimension : zone.scan().dimension();
        AreaBounds overall = zone.scan() == null ? zone.overallArea() : zone.scan().area();
        var observations = new LinkedHashMap<AreaBounds, WorldScanResult>();
        var types = new WorldScanModule.Targets(Set.of(), FRAME_TYPES, true);
        java.util.function.Consumer<AreaBounds> scan = area -> {
            if (observations.keySet().stream().anyMatch(bounds -> bounds.contains(area))) return;
            observations.put(area, checked(scanner.scan(dimension, area, types).join()));
        };
        if (overall != null) scan.accept(overall);
        for (var binding : zone.bindings()) {
            scan.accept(binding.markerArea());
            scan.accept(binding.storageArea());
        }
        var all = ContainerTarget.distinct(observations.values().stream()
                .flatMap(result -> containers(result).stream()).toList());
        var blocks = new LinkedHashMap<BlockPos, WorldScanResult.BlockHit>();
        var frames = new LinkedHashMap<UUID, WorldScanResult.EntityHit>();
        for (var result : observations.values()) {
            result.blocks().forEach(hit -> blocks.put(hit.position(), hit));
            result.entities().forEach(hit -> frames.put(hit.id(), hit));
        }
        var partners = new HashMap<BlockPosition, BlockPosition>();
        for (var target : all) {
            if (target.partner() == null) continue;
            partners.put(target.position(), target.partner());
            partners.put(target.partner(), target.position());
        }
        var segments = CategoryStandingSubregions.segments(zone, true, partners);
        // A frame on the outside face of a selected block occupies the adjacent cell.
        var margins = new java.util.LinkedHashSet<AreaBounds>();
        for (var segment : segments) {
            var binding = segment.binding();
            if (ContainerContentsCategoryRule.ID.equals(binding.ruleId())
                    || zone.scan() != null && DirectBlockIdCategoryRule.ID.equals(binding.ruleId())) continue;
            for (var side : Direction.values()) {
                var area = binding.markerArea();
                int x = side.getStepX(), y = side.getStepY(), z = side.getStepZ();
                if (y < 0 && area.minY() == minY || y > 0 && area.maxY() == maxY) continue;
                margins.add(new AreaBounds(x > 0 ? area.maxX() : area.minX(), y > 0 ? area.maxY() : area.minY(),
                        z > 0 ? area.maxZ() : area.minZ(), x < 0 ? area.minX() : area.maxX(),
                        y < 0 ? area.minY() : area.maxY(), z < 0 ? area.minZ() : area.maxZ()).shift(x, y, z));
            }
        }
        var frameTypes = new WorldScanModule.Targets(Set.of(), FRAME_TYPES, false);
        for (var area : margins) {
            if (observations.keySet().stream().noneMatch(bounds -> bounds.contains(area))) {
                checked(scanner.scan(dimension, area, frameTypes).join()).entities()
                        .forEach(hit -> frames.put(hit.id(), hit));
            }
        }
        MinecraftCategoryZoneResolver.BindingMarkers reader = (binding, sources, excluded) ->
                markers(binding, blocks.values(), frames.values(), excluded);
        if (zone.scan() != null && segments.stream().anyMatch(segment ->
                DirectBlockIdCategoryRule.ID.equals(segment.binding().ruleId()))) {
            reader = MinecraftCategoryZoneResolver.bindingMarkers(zone,
                    () -> snapshot(overall, dimension, observations.get(overall)), reader);
        }

        Map<BlockPosition, AreaBounds> stands = new HashMap<>();
        for (var segment : segments) {
            var binding = segment.binding();
            var options = segment.options();
            var policy = CategoryZoneOptions.classificationStoragePolicy(options, binding.storagePolicy(), true);
            var storage = within(all, binding.storageArea()).stream().map(t ->
                    t.withStandingArea(binding.standingArea(), policy).forClassificationStanding()).toList();
            storage.forEach(t -> checkStand(stands, t));
            var excluded = exclusions(options);
            var markers = List.<CategoryMarker>of();
            var boxes = List.<ContainerTarget>of();
            if (ContainerContentsCategoryRule.ID.equals(binding.ruleId())) {
                boxes = within(all, binding.markerArea()).stream()
                        .filter(t -> t.entrances().stream().anyMatch(p -> binding.markerArea().contains(p)
                                && !excluded.contains(p)))
                        .map(t -> t.withStandingArea(binding.standingArea(), policy).forClassificationStanding()).toList();
                for (var box : boxes) {
                    checkStand(stands, box);
                    samples.putIfAbsent(box.physicalPosition(), box);
                }
            } else {
                markers = reader.read(binding, MinecraftCategoryZoneResolver.markerSourcesFor(binding.ruleId(), null),
                        excluded);
            }
            sections.add(new Section(new CategoryZoneClassifier.Scan(physicalOverrides(binding, storage),
                    options, segment.scopeId(), markers, storage, reader.supportItems(binding)), boxes));
        }
    }

    private static Set<BlockPosition> exclusions(CategoryZoneOptions options) {
        return options != null
                ? Set.copyOf(options.excludedMarkerPositions()) : Set.of();
    }

    private static WorldScanResult checked(WorldScanResult result) {
        if (!result.succeeded()) throw new IllegalStateException(result.error());
        return result;
    }

    private static List<ContainerTarget> containers(WorldScanResult result) {
        return result.blocks().stream().filter(hit -> ContainerContentsCategoryRule.CONTAINER_TYPES.contains(hit.type()))
                .map(hit -> new ContainerTarget(position(hit.position()), hit.type(), null, null,
                        hit.partner() == null ? null : position(hit.partner())))
                .sorted(Comparator.comparing(ContainerTarget::physicalPosition, ContainerTarget.POSITION_ORDER)).toList();
    }

    private static List<CategoryMarker> markers(CategoryBindingDefinition binding,
            java.util.Collection<WorldScanResult.BlockHit> blocks,
            java.util.Collection<WorldScanResult.EntityHit> frames, Set<BlockPosition> excluded) {
        var markers = new ArrayList<CategoryMarker>();
        var area = binding.markerArea();
        boolean unstackable = UnstackableCategoryRule.ID.equals(binding.ruleId());
        if (!unstackable) {
            for (var block : blocks) {
                var cell = position(block.position());
                if (area.contains(cell) && !excluded.contains(cell)) addBlockMarkers(block, markers, false);
            }
        }
        boolean attached = unstackable && area.contains(binding.storageArea()) && binding.storageArea().contains(area);
        for (var frame : frames) {
            if (frame.item() == null) continue;
            var cell = position(frame.cell());
            var support = position(frame.support());
            var pos = attached || !area.contains(cell) ? support : cell;
            if (!area.contains(pos) || excluded.contains(pos)) continue;
            markers.removeIf(marker -> marker.source() == CategoryMarkerSource.PLACED_ITEM
                    && marker.position().equals(support));
            markers.add(new CategoryMarker(pos, frame.item().type(), CategoryMarkerSource.ITEM_FRAME, -1));
        }
        markers.sort(Comparator.<CategoryMarker>comparingLong(m -> Math.abs((long) m.position().x() - area.firstX()))
                .thenComparingLong(m -> Math.abs((long) m.position().y() - area.firstY()))
                .thenComparingLong(m -> Math.abs((long) m.position().z() - area.firstZ()))
                .thenComparingInt(CategoryMarker::slotIndex));
        return markers;
    }

    private static void addBlockMarkers(WorldScanResult.BlockHit hit, List<CategoryMarker> markers,
            boolean includeEmptyShelf) {
        var pos = position(hit.position());
        var block = hit.state().getBlock();
        if (block instanceof ShelfBlock) {
            hit.displaySlots().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                    markers.add(new CategoryMarker(pos, entry.getValue().type(), CategoryMarkerSource.SHELF, entry.getKey())));
            if (!includeEmptyShelf || !hit.displaySlots().isEmpty()) return;
        }
        boolean potted = block instanceof FlowerPotBlock && hit.type().contains(":potted_");
        var item = potted ? ((FlowerPotBlock) block).getPotted().asItem() : block.asItem();
        if (item != Items.AIR) markers.add(new CategoryMarker(pos, BuiltInRegistries.ITEM.getKey(item).toString(),
                potted ? CategoryMarkerSource.FLOWER_POT : CategoryMarkerSource.PLACED_ITEM, -1));
    }

    private static CategoryScanSnapshot snapshot(AreaBounds area, String dimension, WorldScanResult result) {
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        var anchors = new LinkedHashMap<BlockPosition, BlockPosition>();
        var occupied = new java.util.HashSet<BlockPosition>();
        for (var hit : result.blocks()) {
            var pos = position(hit.position());
            var partner = hit.partner() == null ? null : position(hit.partner());
            occupied.add(pos);
            if (partner != null) occupied.add(partner);
            var direction = MinecraftCategoryZoneResolver.supportDirection(hit.state());
            var support = direction == null ? null : position(hit.position().relative(direction));
            if (support != null) anchors.put(pos, support);
            var state = hit.state();
            Direction facing = state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
                    ? state.getValue(BlockStateProperties.HORIZONTAL_FACING)
                    : state.hasProperty(BlockStateProperties.FACING) ? state.getValue(BlockStateProperties.FACING)
                            : Direction.NORTH;
            blocks.add(new CategoryScanBlock(pos, hit.type(), partner == null ? "direct" : "chest",
                    facing.getName(), partner, 0, false, support));
            addBlockMarkers(hit, markers, true);
        }
        anchors.values().removeIf(support -> !occupied.contains(support));
        var frames = new ArrayList<CategoryScanSnapshot.Frame>();
        for (var hit : result.entities()) {
            var pos = position(hit.cell());
            String item = hit.item() == null ? null : hit.item().type();
            frames.add(new CategoryScanSnapshot.Frame(pos, position(hit.support()), item));
            if (item != null) markers.add(new CategoryMarker(pos, item, CategoryMarkerSource.ITEM_FRAME, -1));
        }
        return new CategoryScanSnapshot(area, dimension, blocks, markers, anchors, frames);
    }

    static void checkStand(Map<BlockPosition, AreaBounds> stands, ContainerTarget target) {
        var key = target.physicalPosition();
        if (stands.containsKey(key) && !java.util.Objects.equals(stands.get(key), target.standingArea())) {
            throw new IllegalArgumentException("双箱或容器跨越不同站位的子区：" + key);
        }
        stands.put(key, target.standingArea());
    }

    static CategoryBindingDefinition physicalOverrides(CategoryBindingDefinition binding, List<ContainerTarget> storage) {
        if (binding.containerOverrides().isEmpty()) return binding;
        var overrides = binding.containerOverrides().stream().map(rule -> {
            var target = storage.stream().filter(t -> t.entrances().contains(rule.storagePosition())).findFirst();
            return target.map(t -> new CategoryContainerOverrideDefinition(rule.id(), t.position(),
                    rule.mode(), rule.itemIds())).orElse(rule);
        }).toList();
        return new CategoryBindingDefinition(binding.id(), binding.markerArea(), binding.storageArea(),
                binding.ruleId(), binding.ignoredMarkerBlockIds(), overrides, binding.standingArea(),
                binding.storagePolicy(), binding.wholeStorage(), binding.name(), binding.optionsEnabled(),
                binding.categoryOptions(), binding.standingPlan());
    }

    private static List<ContainerTarget> within(List<ContainerTarget> all, AreaBounds area) {
        return all.stream().filter(t -> t.entrances().stream().anyMatch(area::contains)).toList();
    }

    List<ContainerTarget> samples() { return List.copyOf(samples.values()); }

    void recordSample(ContainerTarget target, List<String> itemIds) {
        contents.put(target.physicalPosition(), List.copyOf(itemIds));
    }

    CategoryRuleResult resolve() {
        var scans = new ArrayList<CategoryZoneClassifier.Scan>();
        for (var section : sections) {
            var scan = section.scan();
            var markers = new ArrayList<>(scan.markers());
            for (var box : section.samples()) {
                var ids = contents.get(box.physicalPosition());
                if (ids == null) throw new IllegalStateException("样品箱尚未读取：" + box.position());
                var excluded = exclusions(scan.options());
                var pos = box.entrances().stream().filter(scan.binding().markerArea()::contains)
                        .filter(p -> !excluded.contains(p)).findFirst().orElseThrow();
                for (int i = 0; i < ids.size(); i++) markers.add(new CategoryMarker(pos, ids.get(i),
                        CategoryMarkerSource.CONTAINER_CONTENTS, i));
            }
            scans.add(new CategoryZoneClassifier.Scan(scan.binding(), scan.options(), scan.scopeId(),
                    markers, scan.containers(), scan.supportItems()));
        }
        var result = CategoryZoneClassifier.resolve(scans, CategoryRuleRegistry.standard(), null);
        if (!result.succeeded()) throw new IllegalStateException(zone.name() + "：" + result.message());
        if (result.categories().isEmpty() && !UnstackableZoneRouting.isDedicated(zone)) {
            throw new IllegalStateException(zone.name() + " 没有识别出分类");
        }
        return result;
    }

    private static BlockPosition position(BlockPos pos) {
        return new BlockPosition(pos.getX(), pos.getY(), pos.getZ());
    }
}
