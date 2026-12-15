package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryContainerOverrideMode;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.SupportBlockAssignment;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A transient view of actual cells. No world observation is accepted from the editor. */
public record SupportBlockSelection(boolean supportSelectionAvailable, String dimension, String problem,
        List<Item> items) {
    public record Item(String itemId, boolean ignoreAsSupport, String dimension, BlockPosition selectedPosition,
            List<Candidate> candidates, String problem, String conflictNote, boolean stale) {}

    public record Candidate(BlockPosition position, int sliceIndex, String columnLabel,
            List<BlockPosition> storagePositions, List<String> displayItems, boolean available, String reason) {}

    public static SupportBlockSelection unavailable(CategoryScanDefinition scan, CategoryZoneOptions options,
            List<SupportBlockAssignment> assignments, List<String> manual, String reason) {
        return collect(scan, options, assignments, manual, null, reason == null ? "无法读取选区，请重新核对" : reason);
    }

    public static SupportBlockSelection inspect(CategoryScanSnapshot world, CategoryScanDefinition scan,
            CategoryZoneOptions options, List<SupportBlockAssignment> assignments, List<String> manual) {
        if (!world.dimension().equals(scan.dimension()) || !CategoryScanEngine.sameArea(world.area(), scan.area())) {
            return unavailable(scan, options, assignments, manual, "选区或当前维度与扫描布局不符，请重新核对");
        }
        return collect(scan, options, assignments, manual, new Survey(scan, world, options), "");
    }

    private static void configured(Set<String> ids, CategoryZoneOptions options) {
        if (options == null) return;
        for (var id : options.supportBlock().split("[\\s,，;；]+")) {
            if (!id.isBlank()) ids.add(id);
        }
    }

    private static SupportBlockSelection collect(CategoryScanDefinition scan, CategoryZoneOptions options,
            List<SupportBlockAssignment> assignments, List<String> manual, Survey survey, String problem) {
        Set<String> ids = new LinkedHashSet<>();
        if (survey != null) ids.addAll(survey.roles.detectedSupports(scan));
        configured(ids, options);
        for (var group : scan.templates()) {
            ids.addAll(group.ignoredMarkerBlockIds());
            if (group.optionsEnabled()) configured(ids, group.categoryOptions());
        }
        ids.addAll(manual);
        var saved = new LinkedHashMap<String, SupportBlockAssignment>();
        for (var assignment : assignments) saved.put(assignment.itemId(), assignment);
        ids.addAll(saved.keySet());
        var ignored = new LinkedHashSet<String>();
        if (options != null && options.ignoreSupportBlock()) configured(ignored, options);
        if (options == null) scan.templates().forEach(group -> ignored.addAll(group.ignoredMarkerBlockIds()));
        var items = new ArrayList<Item>();
        for (var id : ids) {
            var assignment = saved.get(id);
            var position = assignment == null ? null : assignment.position();
            var dimension = assignment == null ? scan.dimension() : assignment.dimension();
            var candidates = new ArrayList<Candidate>();
            String issue = problem;
            String note = "";
            if (survey != null) {
                for (var p : survey.byMaterial.getOrDefault(id, List.of())) {
                    var candidate = survey.candidate(p, id);
                    if (candidate != null) candidates.add(candidate);
                }
                if (assignment == null && candidates.isEmpty() && ignored.contains(id)) {
                    issue = "选区内未找到已保存的支撑种类，请核对位置和材质";
                }
                if (assignment != null) {
                    var match = candidates.stream().filter(c -> c.position().equals(position)).findFirst().orElse(null);
                    if (!dimension.equals(scan.dimension())) issue = "指定位置维度与当前分类区不符";
                    else if (!scan.area().contains(position)) issue = "指定位置已超出选区";
                    else if (match == null) {
                        var block = survey.cells.get(position);
                        issue = block == null ? "指定方块已被拆除" : !id.equals(block.blockId())
                                ? "指定方块材质已变化，当前为 " + block.blockId() : "指定位置已不属于该布局的展示位";
                    } else issue = match.reason();
                    if (match == null && dimension.equals(scan.dimension())) {
                        var old = scan.area().contains(position) ? survey.candidate(position, id) : null;
                        candidates.add(old == null
                                ? new Candidate(position, -1, "", List.of(), List.of(), false, issue)
                                : new Candidate(position, old.sliceIndex(), old.columnLabel(), old.storagePositions(),
                                        old.displayItems(), false, issue));
                    }
                    if (match != null && match.available()) note = survey.otherRoutes(id, match);
                }
            }
            items.add(new Item(id, ignored.contains(id), dimension, position,
                    survey == null ? null : List.copyOf(candidates), issue, note, !issue.isEmpty()));
        }
        return new SupportBlockSelection(true, scan.dimension(), problem, List.copyOf(items));
    }

    /** Only a freshly checked scan can disqualify a choice because of another fault in the slice. */
    public SupportBlockSelection afterVerification(CategoryScanDefinition verified) {
        var updated = new ArrayList<Item>();
        for (var item : items) {
            if (item.stale() || item.selectedPosition() == null) {
                updated.add(item);
                continue;
            }
            var reason = verified.slices().get(sliceIndex(verified, item.selectedPosition())).reason();
            if (reason.isEmpty()) {
                updated.add(item);
                continue;
            }
            var candidates = item.candidates().stream().map(candidate ->
                    !candidate.position().equals(item.selectedPosition()) ? candidate
                            : new Candidate(candidate.position(), candidate.sliceIndex(), candidate.columnLabel(),
                                    candidate.storagePositions(), candidate.displayItems(), false, reason)).toList();
            updated.add(new Item(item.itemId(), item.ignoreAsSupport(), item.dimension(), item.selectedPosition(),
                    candidates, reason, item.conflictNote(), true));
        }
        return new SupportBlockSelection(supportSelectionAvailable, dimension, problem, List.copyOf(updated));
    }

    /** A layout edit must never move an unchanged selection to another physical bank. */
    public void checkPreviousColumns(CategoryScanDefinition prior, List<SupportBlockAssignment> previous) {
        if (prior == null || previous.isEmpty()) return;
        for (var item : items) {
            if (item.selectedPosition() == null || item.stale()) continue;
            var p = item.selectedPosition();
            if (!prior.area().contains(p) || !prior.dimension().equals(item.dimension())
                    || !previous.contains(new SupportBlockAssignment(item.itemId(), item.dimension(), p))) continue;
            var selected = item.candidates().stream().filter(c -> c.position().equals(p)).findFirst().orElseThrow();
            int delta = prior.delta(sliceIndex(prior, p));
            var local = CategoryScanEngine.shift(p, prior.axis(), -delta);
            var owners = prior.templates().stream().filter(group -> owns(prior, group, local)).toList();
            if (owners.size() != 1) continue;
            var oldStorage = CategoryScanEngine.shift(owners.getFirst().storageArea(), prior.axis(), delta);
            if (selected.storagePositions().stream().noneMatch(oldStorage::contains)) {
                throw new IllegalArgumentException("指定位置 " + p + " 对应的储存列已改变，已停止自动改绑，请先核对原列或解除指定");
            }
        }
    }

    private static int sliceIndex(CategoryScanDefinition scan, BlockPosition p) {
        return (scan.axis().equals("X") ? p.x() - scan.area().minX() : p.z() - scan.area().minZ()) / scan.step();
    }

    private static boolean owns(CategoryScanDefinition scan, CategoryBindingDefinition group, BlockPosition local) {
        var anchors = scan.markerAnchors().get(group.id());
        return group.markerArea().contains(local) && (anchors == null || anchors.contains(local));
    }

    public void validateChanges(List<SupportBlockAssignment> previous) {
        for (var item : items) {
            if (item.selectedPosition() == null || !item.stale()) continue;
            var assignment = new SupportBlockAssignment(item.itemId(), item.dimension(), item.selectedPosition());
            if (!previous.contains(assignment)) {
                throw new IllegalArgumentException(item.itemId() + " " + item.selectedPosition() + "："
                        + item.problem() + "，请重新选择或核对");
            }
        }
    }

    private static final class Survey {
        private final CategoryScanDefinition scan;
        private final CategoryZoneOptions options;
        private final RoleSlotObservation roles;
        private final Map<BlockPosition, CategoryScanBlock> cells = new HashMap<>();
        private final Map<String, List<BlockPosition>> byMaterial = new HashMap<>();
        private final List<CategoryScanBlock> storage;

        Survey(CategoryScanDefinition scan, CategoryScanSnapshot world, CategoryZoneOptions options) {
            this.scan = scan;
            this.options = options;
            roles = new RoleSlotObservation(world);
            storage = CategoryScanEngine.storageBlocks(scan);
            for (var block : world.blocks()) {
                cells.put(block.position(), block);
                if (block.partner() != null) cells.put(block.partner(), block);
                if (block.container() || !scan.area().contains(block.position())
                        || block.blockId().equals("minecraft:item_frame")
                        || block.blockId().equals("minecraft:glow_item_frame")) continue;
                byMaterial.computeIfAbsent(block.blockId(), ignored -> new ArrayList<>()).add(block.position());
            }
        }

        Candidate candidate(BlockPosition p, String id) {
            int index = sliceIndex(scan, p);
            int delta = scan.delta(index);
            var local = CategoryScanEngine.shift(p, scan.axis(), -delta);
            var owners = scan.templates().stream().filter(group -> owns(scan, group, local)).toList();
            if (owners.isEmpty()) return null;
            if (owners.size() != 1) {
                return new Candidate(p, index, "", List.of(), List.of(), false, "位置同时属于多个组，无法确定储存列");
            }
            var group = owners.getFirst();
            int number = index * scan.templates().size() + scan.templates().indexOf(group) + 1;
            var effective = group.optionsEnabled() ? group.categoryOptions() : options;
            var excluded = effective == null ? List.<BlockPosition>of() : effective.excludedMarkerPositions();
            var targets = storage.stream().filter(block -> group.storageArea().contains(block.bounds())).toList();
            var actual = targets.stream().map(block -> block.shift(scan.axis(), delta)).toList();
            var display = roles.groupItems(scan, group, delta).stream()
                    .filter(marker -> !excluded.contains(marker.position()))
                    .filter(marker -> marker.source() != CategoryMarkerSource.PLACED_ITEM
                            || !marker.position().equals(p) && !group.ignoredMarkerBlockIds().contains(marker.itemId()))
                    .map(CategoryMarker::itemId).distinct().toList();
            String reason = "";
            if (excluded.contains(p) || options != null && options.excludedMarkerPositions().contains(p)) {
                reason = "该位置已被手动排除";
            } else if (!"DIRECT_BLOCK_ID".equals(group.ruleId())
                    || effective != null && !"marker".equals(effective.recognitionMode())) {
                reason = "该组识别规则不支持支撑方块指定";
            } else if (actual.isEmpty() || actual.stream().anyMatch(block -> !matches(block))) {
                reason = "储存列没有箱子，或箱体组合、位置或朝向已改变";
            } else if (targets.stream().anyMatch(block -> !sameColumn(targets.getFirst(), block))) {
                reason = "该组包含多列箱子，无法唯一确定储存列";
            } else if (targets.stream().anyMatch(block -> scan.templates().stream()
                    .filter(other -> other.storageArea().contains(block.bounds())).count() != 1)) {
                reason = "储存容器归属不唯一";
            } else if (group.standingPlan().enabled() && targets.stream().anyMatch(target ->
                    group.standingPlan().points().stream().noneMatch(point -> !point.usesSubregions()
                            || point.markerArea().contains(local) && point.storageArea().contains(target.bounds())))) {
                reason = "指定位置与储存箱不在同一站位子区";
            } else if (group.containerOverrides().stream().anyMatch(rule ->
                    rule.mode() == CategoryContainerOverrideMode.REPLACE && !rule.itemIds().contains(id))) {
                reason = "该列已有单箱替换规则，请先核对";
            } else if (group.optionsEnabled() && options != null && options.ignoreSupportBlock()
                    && options.ignoredBlockIds().contains(id) && (effective == null || !effective.ignoredBlockIds().contains(id))) {
                reason = "组内独立设置与全区支撑方块规则冲突，请先核对";
            }
            return new Candidate(p, index, "第 " + number + " 列",
                    actual.stream().map(CategoryScanBlock::position).distinct().toList(), display, reason.isEmpty(), reason);
        }

        private static boolean sameColumn(CategoryScanBlock first, CategoryScanBlock other) {
            var a = first.bounds();
            var b = other.bounds();
            return a.minX() <= b.maxX() && a.maxX() >= b.minX()
                    && a.minZ() <= b.maxZ() && a.maxZ() >= b.minZ();
        }

        private boolean matches(CategoryScanBlock expected) {
            var observed = cells.get(expected.position());
            return observed != null && expected.blockId().equals(observed.blockId())
                    && expected.facing().equals(observed.facing())
                    && CategoryScanEngine.sameArea(expected.bounds(), observed.bounds());
        }

        String otherRoutes(String id, Candidate selected) {
            for (var group : scan.templates()) {
                if (group.containerOverrides().stream().anyMatch(rule -> rule.itemIds().contains(id))) {
                    return "该物品还有单箱规则，原有去向将保留";
                }
                var effective = group.optionsEnabled() ? group.categoryOptions() : options;
                if (effective == null || !effective.multiItemBindingsEnabled()) continue;
                for (var binding : effective.multiItemBindings()) {
                    if (!binding.itemIdList().contains(id)) continue;
                    if ("container".equals(binding.targetType()) && binding.position() != null) {
                        var target = cells.get(binding.position().blockPosition());
                        if (target != null && selected.storagePositions().stream().anyMatch(target.bounds()::contains)) continue;
                    }
                    return "该物品还有手动绑定「" + binding.name() + "」，原有去向将保留";
                }
            }
            return "";
        }
    }
}
