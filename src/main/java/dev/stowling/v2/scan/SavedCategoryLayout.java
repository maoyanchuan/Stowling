package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.Objects;
import dev.stowling.v2.category.CategoryRuleRegistry;
import java.util.stream.Stream;

/** Geometry and validation for previously saved layouts. Does not observe the world. */
public final class SavedCategoryLayout {
    private SavedCategoryLayout() {}

    private static String formatPosition(BlockPosition position) {
        return "(" + position.x() + ", " + position.y() + ", " + position.z() + ")";
    }

    static String formatBounds(AreaBounds bounds) {
        var min = new BlockPosition(bounds.minX(), bounds.minY(), bounds.minZ());
        var max = new BlockPosition(bounds.maxX(), bounds.maxY(), bounds.maxZ());
        return min.equals(max) ? formatPosition(min) : formatPosition(min) + " → " + formatPosition(max);
    }

    public static List<CategoryBindingDefinition> savedBindings(CategoryScanDefinition scan) {
        return savedTargets(scan).map(target -> {
            var binding = runtimeBinding(target.template(), target.block(), scan, target.sliceIndex());
            if (!scan.area().contains(binding.markerArea()) || !scan.area().contains(binding.storageArea())) {
                throw new IllegalArgumentException("有效扫描片越出总选区");
            }
            return binding;
        }).toList();
    }

    private record SavedTarget(int sliceIndex, CategoryBindingDefinition template, CategoryScanBlock block) {}

    private static Stream<SavedTarget> savedTargets(CategoryScanDefinition scan) {
        if (scan.slices().size() != scan.sliceCount()) {
            throw new IllegalArgumentException("扫描结果尚未核对");
        }
        var containers = storageBlocks(scan);
        if (containers.isEmpty()) throw new IllegalArgumentException("扫描母版没有储存容器");
        for (var block : scan.blocks().stream().filter(CategoryScanBlock::container).toList()) {
            long owners = scan.templates().stream().filter(template ->
                    template.storageArea().contains(block.bounds())).count();
            boolean markerContainer = scan.templates().stream().anyMatch(template ->
                    template.markerArea().contains(block.bounds()));
            boolean declared = markerContainer || ScanFacilities.display(scan, block, 0)
                    || scan.facilities().stream()
                            .anyMatch(f -> ScanFacilities.matches(f, block, scan.axis(), 0));
            if (owners > 1 || owners == 0 && !declared) {
                throw new IllegalArgumentException("扫描母版的容器归属不完整或重叠");
            }
        }
        return scan.slices().stream().filter(slice -> slice.reason().isEmpty())
                .flatMap(slice -> scan.templates().stream()
                        .filter(template -> !slice.skippedTemplateIds().contains(template.id()))
                        .flatMap(template -> containers.stream()
                                .filter(block -> template.storageArea().contains(block.bounds()))
                                .map(block -> new SavedTarget(slice.index(), template,
                                        block.shift(scan.axis(), scan.delta(slice.index()))))));
    }

    /**
     * Reuses verified slices when only storage policy, group names, standing plans, unassigned
     * stations, or canvas size changed. Returns {@code null} when geometry or recognition rules
     * changed and world verification is required.
     */
    public static CategoryScanResult reuseVerifiedSlices(
            CategoryScanDefinition previous,
            CategoryZoneOptions previousOptions,
            CategoryScanDefinition requested,
            List<CategoryBindingDefinition> templates,
            CategoryZoneOptions nextOptions
    ) {
        if (previous == null || previous.slices().size() != previous.sliceCount()) return null;
        if (!sameArea(previous.area(), requested.area())
                || !previous.dimension().equals(requested.dimension())
                || !previous.axis().equals(requested.axis())
                || previous.step() != requested.step()
                || previous.templateIndex() != requested.templateIndex()
                || previous.sliceCount() != requested.sliceCount()
                || !previous.facilities().equals(requested.facilities())
                || !previous.blocks().equals(requested.blocks())
                || !previous.markerAnchors().equals(requested.markerAnchors())
                || !previous.attachmentSlots().equals(requested.attachmentSlots())
                || previous.autoStandingEnabled() != requested.autoStandingEnabled()
                || previous.boxPlacementEnabled() != requested.boxPlacementEnabled()
                || !Objects.equals(previous.boxPlacementPosition(), requested.boxPlacementPosition())) {
            return null;
        }
        var priorTemplates = previous.templates();
        if (templates.size() != priorTemplates.size()
                || requested.templates().size() != priorTemplates.size()) {
            return null;
        }
        for (int index = 0; index < priorTemplates.size(); index++) {
            var prior = priorTemplates.get(index);
            var req = requested.templates().get(index);
            var next = templates.get(index);
            if (!prior.id().equals(req.id()) || !prior.id().equals(next.id())
                    || !prior.markerArea().equals(req.markerArea())
                    || !prior.markerArea().equals(next.markerArea())
                    || !prior.storageArea().equals(req.storageArea())
                    || !prior.storageArea().equals(next.storageArea())
                    || !prior.containerOverrides().equals(next.containerOverrides())
                    || !prior.ruleId().equals(next.ruleId())
                    || !("DIRECT_BLOCK_ID".equals(next.ruleId())
                    || CategoryRuleRegistry.CONTAINER_CONTENTS.equals(next.ruleId()))) {
                return null;
            }
            var priorEffective = prior.optionsEnabled() ? prior.categoryOptions() : previousOptions;
            var nextEffective = next.optionsEnabled() ? next.categoryOptions() : nextOptions;
            if (!sameRecognitionOptions(priorEffective, nextEffective,
                    prior.ignoredMarkerBlockIds(), next.ignoredMarkerBlockIds())) {
                return null;
            }
        }
        var updatedScan = new CategoryScanDefinition(
                previous.area(), previous.dimension(), previous.axis(), previous.step(),
                previous.templateIndex(), previous.sliceCount(), templates, previous.blocks(),
                previous.slices(), requested.canvasSize(), previous.markerAnchors(),
                previous.attachmentSlots(), requested.unassignedStations(),
                requested.facilities(), requested.markerRefreshMode(), requested.autoStandingEnabled(),
                requested.playerReach(), requested.boxPlacementEnabled(), requested.boxPlacementPosition());
        return new CategoryScanResult(updatedScan, savedBindings(updatedScan));
    }

    private static boolean sameRecognitionOptions(
            CategoryZoneOptions previous,
            CategoryZoneOptions next,
            List<String> previousIgnored,
            List<String> nextIgnored
    ) {
        String prevMode = previous == null ? "auto" : previous.recognitionMode();
        String nextMode = next == null ? "auto" : next.recognitionMode();
        boolean prevSupported = "auto".equals(prevMode) || "marker".equals(prevMode)
                || "container-item".equals(prevMode);
        boolean nextSupported = "auto".equals(nextMode) || "marker".equals(nextMode)
                || "container-item".equals(nextMode);
        if (!prevSupported || !nextSupported || !prevMode.equals(nextMode)) return false;
        if (!previousIgnored.equals(nextIgnored)) return false;
        var prevExcluded = previous == null ? List.<BlockPosition>of()
                : previous.excludedMarkerPositions();
        var nextExcluded = next == null ? List.<BlockPosition>of()
                : next.excludedMarkerPositions();
        if (!prevExcluded.equals(nextExcluded)) return false;
        boolean prevRepeated = previous != null && previous.ignoreRepeatedBlocks();
        boolean nextRepeated = next != null && next.ignoreRepeatedBlocks();
        if (prevRepeated != nextRepeated) return false;
        boolean prevMulti = previous != null && previous.multiItemBindingsEnabled();
        boolean nextMulti = next != null && next.multiItemBindingsEnabled();
        if (prevMulti != nextMulti) return false;
        if (!nextMulti) return true;
        return sameItemBindings(previous.multiItemBindings(), next.multiItemBindings());
    }

    private static boolean sameItemBindings(
            List<dev.stowling.v2.model.CategoryItemBinding> previous,
            List<dev.stowling.v2.model.CategoryItemBinding> next
    ) {
        if (previous.size() != next.size()) return false;
        for (int index = 0; index < previous.size(); index++) {
            var a = previous.get(index);
            var b = next.get(index);
            if (!a.targetType().equals(b.targetType()) || !a.itemIdList().equals(b.itemIdList())) {
                return false;
            }
            if ("marker-id".equals(a.targetType())) {
                if (!a.markerId().trim().equals(b.markerId().trim())) return false;
            } else if (!java.util.Objects.equals(a.position(), b.position())) {
                return false;
            }
        }
        return true;
    }

    public static CategoryBindingDefinition templateFor(CategoryScanDefinition scan, int index) {
        int count = storageBlocks(scan).size();
        int slot = index % count;
        for (var template : scan.templates()) {
            int size = (int) scan.blocks().stream().filter(CategoryScanBlock::container)
                    .filter(block -> template.storageArea().contains(block.bounds())).count();
            if (slot < size) return template;
            slot -= size;
        }
        throw new IllegalArgumentException("扫描绑定与母版不一致");
    }

    public static CategoryBindingDefinition templateFor(CategoryScanDefinition scan, UUID bindingId) {
        return savedTargets(scan)
                .filter(target -> bindingId(target.template(), target.sliceIndex(), target.block()).equals(bindingId))
                .map(SavedTarget::template).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("扫描绑定不属于已保存的有效片"));
    }

    private static UUID bindingId(CategoryBindingDefinition template, int index, CategoryScanBlock target) {
        String key = template.id() + ":scan:" + index + ":" + target.position();
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    private static CategoryBindingDefinition runtimeBinding(CategoryBindingDefinition template,
            CategoryScanBlock target, CategoryScanDefinition scan, int index) {
        int delta = scan.delta(index);
        var storage = target.bounds();
        var markers = shift(template.markerArea(), scan.axis(), delta);
        var plan = template.standingPlan().shift(scan.axis().equals("X") ? delta : 0,
                scan.axis().equals("Z") ? delta : 0);
        if (plan.enabled()) {
            for (var point : plan.points()) {
                if (point.usesSubregions() && overlaps(point.storageArea(), storage)
                        && !point.storageArea().contains(storage)) {
                    throw new IllegalArgumentException("站位子区切开了完整容器：" + formatPosition(target.position()));
                }
            }
            var points = plan.points().stream()
                    .filter(point -> !point.usesSubregions() || point.storageArea().contains(storage))
                    .map(point -> point.usesSubregions()
                            ? new dev.stowling.v2.model.CategoryStandingPoint(point.position(),
                                    point.markerArea(), storage, point.expanded(), true,
                                    point.standingId()) : point).toList();
            plan = new dev.stowling.v2.model.CategoryStandingPlan(!points.isEmpty(), points);
        }
        // A scanned group may cover several containers. Each effective binding has one physical
        // container, so the existing column matcher maps all of this group's candidates together.
        return new CategoryBindingDefinition(
                bindingId(template, index, target),
                markers, storage, template.ruleId(), template.ignoredMarkerBlockIds(),
                template.containerOverrides().stream().map(override -> {
                    var position = override.storagePosition();
                    var shifted = new BlockPosition(
                            Math.addExact(position.x(), scan.axis().equals("X") ? delta : 0),
                            position.y(),
                            Math.addExact(position.z(), scan.axis().equals("Z") ? delta : 0));
                    String overrideKey = override.id() + ":scan:" + index;
                    return new dev.stowling.v2.model.CategoryContainerOverrideDefinition(
                            UUID.nameUUIDFromBytes(overrideKey.getBytes(StandardCharsets.UTF_8)),
                            shifted, override.mode(), override.itemIds());
                })
                        .filter(override -> storage.contains(override.storagePosition())).toList(),
                template.standingArea() == null ? null
                        : shift(template.standingArea(), scan.axis(), delta),
                packingPolicy(template.storagePolicy(), scan, delta), false, template.name(),
                template.optionsEnabled(), template.categoryOptions(), plan);
    }

    private static dev.stowling.v2.model.StoragePolicy packingPolicy(
            dev.stowling.v2.model.StoragePolicy source, CategoryScanDefinition scan, int delta) {
        AreaBounds packing = null;
        if (scan.boxPlacementEnabled() && scan.boxPlacementPosition() != null) {
            var position = shift(scan.boxPlacementPosition(), scan.axis(), delta);
            packing = point(position);
        }
        return new dev.stowling.v2.model.StoragePolicy(source.mode(), source.loosePercent(),
                source.allowPartialBoxes(), packing, source.refillLoose(), source.looseSlots(),
                source.partialBoxDestinationRef(), source.refillLooseFullBoxes(), source.arrangement());
    }

    static AreaBounds shift(AreaBounds bounds, String axis, int delta) {
        return bounds.shift(axis.equals("X") ? delta : 0, 0, axis.equals("Z") ? delta : 0);
    }

    static BlockPosition shift(BlockPosition p, String axis, int delta) {
        return new BlockPosition(Math.addExact(p.x(), axis.equals("X") ? delta : 0), p.y(),
                Math.addExact(p.z(), axis.equals("Z") ? delta : 0));
    }

    static AreaBounds point(BlockPosition p) {
        return new AreaBounds(p.x(), p.y(), p.z(), p.x(), p.y(), p.z());
    }

    static AreaBounds enclosing(AreaBounds a, AreaBounds b) {
        return new AreaBounds(Math.min(a.minX(), b.minX()), Math.min(a.minY(), b.minY()),
                Math.min(a.minZ(), b.minZ()), Math.max(a.maxX(), b.maxX()),
                Math.max(a.maxY(), b.maxY()), Math.max(a.maxZ(), b.maxZ()));
    }

    public static List<CategoryScanBlock> storageBlocks(CategoryScanDefinition scan) {
        return scan.blocks().stream().filter(CategoryScanBlock::container).filter(block ->
                scan.templates().stream().anyMatch(template ->
                        template.storageArea().contains(block.bounds()))).toList();
    }

    private static boolean overlaps(AreaBounds a, AreaBounds b) {
        return a.minX() <= b.maxX() && a.maxX() >= b.minX()
                && a.minY() <= b.maxY() && a.maxY() >= b.minY()
                && a.minZ() <= b.maxZ() && a.maxZ() >= b.minZ();
    }

    public static boolean sameArea(AreaBounds first, AreaBounds second) {
        return first != null && second != null && first.contains(second) && second.contains(first);
    }
}
