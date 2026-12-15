package dev.stowling.v2.scan;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryRuleRegistry;
import dev.stowling.v2.category.CategoryZoneClassifier;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.SupportBlockAssignment;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** Pure geometry inference and atomic slice validation, independent of Minecraft and HTTP. */
public final class CategoryScanEngine {
    private static final CategoryRuleRegistry RULES = CategoryRuleRegistry.standard();

    private record Candidate(String axis, int step, int count, int mother, int hits, int score,
            List<CategoryScanBlock> layout) {
    }

    private CategoryScanEngine() {
    }

    public static CategoryScanResult preview(CategoryScanSnapshot world, CategoryZoneOptions options) {
        return preview(world, options, (stage, data) -> {});
    }

    public static CategoryScanResult preview(CategoryScanSnapshot world, CategoryZoneOptions options,
            java.util.function.BiConsumer<String, Object> trace) {
        return preview(world, options, trace, List.of());
    }

    public static CategoryScanResult preview(CategoryScanSnapshot world, CategoryZoneOptions options,
            java.util.function.BiConsumer<String, Object> trace, List<SupportBlockAssignment> assignments) {
        return preview(world, options, trace, assignments, null);
    }

    public static CategoryScanResult preview(CategoryScanSnapshot world, CategoryZoneOptions options,
            java.util.function.BiConsumer<String, Object> trace, List<SupportBlockAssignment> assignments,
            CategoryScanDefinition previous) {
        List<CategoryScanBlock> containers = world.blocks().stream()
                .filter(CategoryScanBlock::container).toList();
        if (containers.isEmpty()) throw new IllegalArgumentException("总选区内没有储存容器");
        var pairs = containers.stream().filter(b -> b.partner() != null).toList();
        var candidates = pairs.size() >= 2 ? layoutCandidates(world, pairs) : List.<Candidate>of();
        if (candidates.isEmpty()) candidates = layoutCandidates(world, containers);
        trace.accept("LAYOUT_CANDIDATES", candidates.stream().limit(16).map(candidate -> Map.of(
                "axis", candidate.axis(), "step", candidate.step(), "count", candidate.count(),
                "mother", candidate.mother(), "hits", candidate.hits(), "score", candidate.score(),
                "storageLayout", candidate.layout())).toList());
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("没有唯一的重复储存布局；请核对选区或使用手动配置");
        }
        Candidate best = candidates.getFirst();
        if (best.count() > 256) {
            throw new IllegalArgumentException("重复储存布局超过 256 片，请缩小总选区后重新扫描");
        }
        if (candidates.stream().anyMatch(candidate -> !candidate.axis().equals(best.axis())
                && candidate.score() == best.score() && candidate.hits() == best.hits())) {
            throw new IllegalArgumentException("X、Z 两个方向的重复布局并列，请缩小选区消除歧义");
        }
        AreaBounds mother = CategoryScanDefinition.slab(world.area(), best.axis(), best.step(),
                best.mother());
        return previewSlots(world, options == null ? new CategoryZoneOptions(null, null, null, null, null, false, null)
                : options, trace, best, mother, assignments, previous);
    }

    private static List<Candidate> layoutCandidates(CategoryScanSnapshot world, List<CategoryScanBlock> containers) {
        List<Candidate> candidates = new ArrayList<>();
        for (String axis : List.of("X", "Z")) {
            int length = axis.equals("X") ? world.area().maxX() - world.area().minX() + 1
                    : world.area().maxZ() - world.area().minZ() + 1;
            for (int step = 1; step <= length / 2; step++) {
                int count = (length + step - 1) / step;
                Map<List<String>, List<Integer>> layouts = new HashMap<>();
                Map<Integer, List<CategoryScanBlock>> partitions = new HashMap<>();
                var crossing = new java.util.HashSet<Integer>();
                for (var block : containers) {
                    int coordinate = axis.equals("X") ? block.position().x() : block.position().z();
                    int minimum = axis.equals("X") ? world.area().minX() : world.area().minZ();
                    int slot = (coordinate - minimum) / step;
                    var slab = CategoryScanDefinition.slab(world.area(), axis, step, slot);
                    if (!slab.contains(block.bounds())) {
                        crossing.add(slot);
                        if (block.partner() != null) {
                            int partner = axis.equals("X") ? block.partner().x() : block.partner().z();
                            crossing.add((partner - minimum) / step);
                        }
                    }
                    partitions.computeIfAbsent(slot, ignored -> new ArrayList<>()).add(block);
                }
                for (int index = 0; index < count; index++) {
                    var inside = partitions.getOrDefault(index, List.of());
                    // A chest crossing a boundary is never compared as an independent half.
                    if (inside.isEmpty() || crossing.contains(index)) continue;
                    List<String> layout = signature(inside, axis, -index * step);
                    layouts.computeIfAbsent(layout, ignored -> new ArrayList<>()).add(index);
                }
                var ranked = layouts.entrySet().stream()
                        .sorted(Comparator.<Map.Entry<List<String>, List<Integer>>>comparingInt(
                                entry -> entry.getValue().size()).reversed()).toList();
                if (ranked.isEmpty()) continue;
                Map<String, Integer> occurrences = new HashMap<>();
                for (var entry : ranked) {
                    for (String key : entry.getKey()) {
                        occurrences.merge(key, entry.getValue().size(), Integer::sum);
                    }
                }
                var core = occurrences.entrySet().stream()
                        .filter(entry -> entry.getValue() > count / 2)
                        .map(Map.Entry::getKey).sorted().toList();
                int hits;
                int mother;
                if (!core.isEmpty()) {
                    var stableKeys = core;
                    var matching = ranked.stream()
                            .filter(entry -> entry.getKey().containsAll(stableKeys))
                            .toList();
                    hits = matching.stream().mapToInt(entry -> entry.getValue().size()).sum();
                    if (hits < 2) continue;
                    mother = matching.stream().min(Comparator.comparingInt(entry ->
                            entry.getKey().size())).orElseThrow().getValue().getFirst();
                } else {
                    hits = ranked.getFirst().getValue().size();
                    if (hits < 2) continue;
                    if (ranked.size() > 1 && ranked.get(1).getValue().size() == hits) continue;
                    core = ranked.getFirst().getKey();
                    mother = ranked.getFirst().getValue().getFirst();
                }
                var keys = Set.copyOf(core);
                int displacement = -mother * step;
                var layout = partitions.get(mother).stream().filter(block ->
                        keys.contains(shapeKey(block.shift(axis, displacement)))).toList();
                candidates.add(new Candidate(axis, step, count, mother, hits,
                        hits * layout.size(), layout));
                if (hits == count && hits * layout.size() == containers.size()) {
                    break;
                }
            }
        }
        candidates.sort(Comparator.comparingInt(Candidate::score).reversed()
                .thenComparing(Comparator.comparingInt(Candidate::hits).reversed())
                .thenComparingInt(Candidate::step));
        return candidates;
    }

    private static CategoryScanResult previewSlots(CategoryScanSnapshot world, CategoryZoneOptions options,
            java.util.function.BiConsumer<String, Object> trace, Candidate layout, AreaBounds mother,
            List<SupportBlockAssignment> assignments, CategoryScanDefinition previous) {
        var pairs = layout.layout().stream().filter(block -> block.partner() != null).toList();
        var targets = pairs.isEmpty() ? layout.layout() : pairs;
        var storage = targets.stream().map(CategoryScanBlock::bounds).toList();
        var facilities = pairs.isEmpty() ? List.<CategoryScanDefinition.Facility>of()
                : ScanFacilities.discover(world, storage, layout.axis(), layout.step(), layout.mother(), layout.count());
        var facilityCells = facilities.stream().map(CategoryScanDefinition.Facility::position)
                .collect(java.util.stream.Collectors.toSet());
        var observations = new RoleSlotObservation(world);
        var ignoredIds = Set.copyOf(options.ignoredBlockIds());
        var excluded = Set.copyOf(options.excludedMarkerPositions());
        var selected = new HashSet<BlockPosition>();
        if (!assignments.isEmpty()) {
            var observed = new HashMap<BlockPosition, String>();
            world.blocks().stream().filter(block -> !block.container())
                    .forEach(block -> observed.put(block.position(), block.blockId()));
            for (var assignment : assignments) {
                if (assignment.dimension().equals(world.dimension())
                        && assignment.itemId().equals(observed.get(assignment.position()))
                        && !excluded.contains(assignment.position())) selected.add(assignment.position());
            }
        }
        var candidates = new ArrayList<List<RoleSlotObservation.CandidateSlot>>();
        var classic = layout.step() == 1 ? ClassicDisplayLayout.match(targets, layout.axis(), mother,
                observations.attachedCells()) : Map.<AreaBounds, ClassicDisplayLayout.Slot>of();
        for (var target : targets) {
            var slot = classic.get(target.bounds());
            var group = new ArrayList<RoleSlotObservation.CandidateSlot>();
            for (var main : candidatePositions(target, layout, mother, storage)) {
                if (facilityCells.contains(main)) continue;
                var reserved = slot != null && slot.support().equals(main) ? slot.attachment() : null;
                var candidate = observations.candidate(main, reserved, target.bounds(), layout.axis(),
                        layout.step(), layout.count(), layout.mother(), mother, storage, facilityCells,
                        ignoredIds, excluded, selected);
                group.add(candidate);
            }
            if (group.isEmpty()) throw new IllegalArgumentException("储存容器无可用展示位：" + formatPosition(target.position()));
            candidates.add(group);
        }
        var choices = candidates.stream().map(group -> group.stream()
                .map(RoleSlotObservation.CandidateSlot::choice).toList()).toList();
        var assignment = CategoryScanAssignment.assign(choices);
        trace.accept("ROLE_SLOT_ASSIGNMENT", Map.of("choices", choices, "assignment", assignment,
                "facilities", facilities));
        if (!assignment.ambiguous().isEmpty()) {
            throw new IllegalArgumentException("展示主格无法唯一归属，请核对储存箱与展示位置：" +
                    assignment.ambiguous().stream().map(i -> formatPosition(targets.get(i).position())).toList());
        }
        var templates = new ArrayList<CategoryBindingDefinition>();
        var anchors = new LinkedHashMap<UUID, List<BlockPosition>>();
        var attachments = new LinkedHashMap<UUID, BlockPosition>();
        for (int i = 0; i < targets.size(); i++) {
            var choice = assignment.choices().get(i);
            var neighbors = candidates.get(i).stream().filter(slot -> slot.choice().equals(choice))
                    .findFirst().orElseThrow().neighbors();
            if (neighbors.size() > 1) throw new IllegalArgumentException("展示主格存在多个附着方向：" + formatPosition(choice.anchor()));
            var id = UUID.randomUUID();
            anchors.put(id, List.of(choice.anchor()));
            neighbors.forEach(p -> attachments.put(id, p));
            templates.add(new CategoryBindingDefinition(id, choice.area(), targets.get(i).bounds(),
                    "DIRECT_BLOCK_ID", List.of(), List.of(), null, null, false, "扫描组 " + (i + 1), false, null));
        }
        if (!pairs.isEmpty()) {
            facilities = ScanFacilities.withFixedContainers(facilities, world.blocks(), mother,
                    layout.axis(), layout.step(), layout.mother(), layout.count(), templates);
        }
        var scan = new CategoryScanDefinition(world.area(), world.dimension(), layout.axis(),
                layout.step(), layout.mother(), layout.count(), templates, motherBlocks(world, mother),
                List.of(), null, anchors, attachments, List.of(), facilities);
        var detected = observations.detectedSupports(scan);
        if (previous != null) {
            var restored = CategoryRescan.restore(scan, previous);
            // Only new zones adopt recommendations automatically. Re-evaluate the restored rules
            // on the very same observation, before determining valid slices and skipped slots.
            var checked = evaluate(world, restored.scan(), options, trace, List.of(), assignments);
            return new CategoryScanResult(checked.scan(), checked.bindings(), null, detected, null, restored.summary());
        }
        var result = evaluate(world, scan, options, trace, detected, assignments);
        return new CategoryScanResult(result.scan(), result.bindings(), null, detected);
    }

    static List<CategoryScanBlock> motherBlocks(CategoryScanSnapshot world, AreaBounds mother) {
        var links = new HashMap<>(world.markerAnchors());
        var blocks = world.blocks().stream().filter(b -> mother.contains(b.bounds())).toList();
        var visible = new HashSet<BlockPosition>();
        for (var block : blocks) {
            visible.add(block.position());
            if (block.partner() != null) visible.add(block.partner());
        }
        for (var block : world.blocks()) {
            if (block.displaySupport() != null) {
                links.putIfAbsent(block.position(), block.displaySupport());
            }
        }
        // The frame may be empty or across the slice boundary. Keep its visible support role.
        var loneSupports = new HashSet<BlockPosition>();
        links.forEach((physical, support) -> {
            if (!visible.contains(physical)) loneSupports.add(support);
        });
        return blocks.stream().map(block -> {
            var support = links.get(block.position());
            if (support == null && loneSupports.contains(block.position())) {
                support = block.position();
            }
            if (support == null || support.equals(block.displaySupport())) return block;
            return new CategoryScanBlock(block.position(), block.blockId(), block.kind(),
                    block.facing(), block.partner(), block.turns(), block.upper(), support);
        }).toList();
    }

    private static Set<BlockPosition> candidatePositions(CategoryScanBlock container, Candidate candidate,
            AreaBounds mother, List<AreaBounds> storage) {
        var box = container.bounds();
        boolean repeatedX = candidate.axis().equals("X");
        long minimumDepth = repeatedX ? box.minX() : box.minZ();
        long maximumDepth = repeatedX ? box.maxX() : box.maxZ();
        long minimumHorizontal = repeatedX ? box.minZ() : box.minX();
        long maximumHorizontal = repeatedX ? box.maxZ() : box.maxX();
        var positions = new java.util.LinkedHashSet<BlockPosition>();
        long y = box.minY();
        for (long depth = minimumDepth; depth <= maximumDepth; depth++) {
            for (long horizontal = minimumHorizontal - 1;
                    horizontal <= maximumHorizontal + 1; horizontal++) {
                for (long height = y - 1; height <= y + 1; height++) {
                    long x = repeatedX ? depth : horizontal;
                    long z = repeatedX ? horizontal : depth;
                    if (x < mother.minX() || x > mother.maxX() || z < mother.minZ()
                            || z > mother.maxZ() || height < mother.minY()
                            || height > mother.maxY()) continue;
                    var p = new BlockPosition((int) x, (int) height, (int) z);
                    if (storage.stream().noneMatch(bounds -> bounds.contains(p))) positions.add(p);
                }
            }
        }
        if (positions.isEmpty()) throw new IllegalArgumentException(
                "储存容器 " + formatPosition(container.position()) + " 的相邻候选位置均越出当前单片或被储存箱体占用，"
                        + "请核对总选区与分片布局");
        return positions;
    }

    static long distance(BlockPosition p, AreaBounds area) {
        return Math.max(0L, Math.max((long) area.minX() - p.x(), (long) p.x() - area.maxX()))
                + Math.max(0L, Math.max((long) area.minY() - p.y(), (long) p.y() - area.maxY()))
                + Math.max(0L, Math.max((long) area.minZ() - p.z(), (long) p.z() - area.maxZ()));
    }

    public static CategoryScanResult evaluate(CategoryScanSnapshot world,
            CategoryScanDefinition requested, CategoryZoneOptions global) {
        return evaluate(world, requested, global, (stage, data) -> {});
    }

    public static CategoryScanResult evaluate(CategoryScanSnapshot world,
            CategoryScanDefinition requested, CategoryZoneOptions global,
            java.util.function.BiConsumer<String, Object> trace) {
        return evaluate(world, requested, global, trace, List.of(), List.of());
    }

    public static CategoryScanResult refresh(CategoryScanSnapshot world, CategoryScanDefinition scan,
            CategoryZoneOptions options, java.util.function.BiConsumer<String, Object> trace) {
        return refresh(world, scan, options, trace, List.of());
    }

    public static CategoryScanResult refresh(CategoryScanSnapshot world, CategoryScanDefinition scan,
            CategoryZoneOptions options, java.util.function.BiConsumer<String, Object> trace,
            List<SupportBlockAssignment> assignments) {
        var cells = new LinkedHashSet<BlockPosition>();
        scan.markerAnchors().values().forEach(cells::addAll);
        cells.addAll(scan.attachmentSlots().values());
        var blocks = new LinkedHashMap<BlockPosition, CategoryScanBlock>();
        for (var block : scan.blocks()) {
            blocks.put(block.position(), block);
            if (!block.container() && scan.templates().stream()
                    .anyMatch(group -> group.markerArea().contains(block.position()))) {
                cells.add(block.position());
            }
        }
        var observed = new HashMap<BlockPosition, CategoryScanBlock>();
        for (var block : motherBlocks(world, scan.mother())) observed.put(block.position(), block);
        int updated = 0;
        for (var cell : cells) {
            if (scan.templates().stream().anyMatch(group -> group.storageArea().contains(cell))) continue;
            var prior = blocks.get(cell);
            var current = observed.get(cell);
            if ((prior != null && prior.container()) || (current != null && current.container())) continue;
            if (current == null) {
                if (blocks.remove(cell) != null) updated++;
            } else if (prior == null || !current.blockId().equals(prior.blockId())) {
                blocks.put(cell, current);
                updated++;
            }
        }
        var refreshed = new CategoryScanDefinition(scan.area(), scan.dimension(), scan.axis(), scan.step(),
                scan.templateIndex(), scan.sliceCount(), scan.templates(), List.copyOf(blocks.values()),
                scan.slices(), scan.canvasSize(), scan.markerAnchors(), scan.attachmentSlots(),
                scan.unassignedStations(), scan.facilities(), scan.markerRefreshMode());
        var result = evaluate(world, refreshed, options, trace, List.of(), assignments);
        int valid = 0;
        int recovered = 0;
        int skipped = 0;
        for (var slice : result.scan().slices()) {
            if (!slice.reason().isEmpty()) continue;
            valid++;
            skipped += slice.skippedTemplateIds().size();
            if (scan.slices().isEmpty()) continue;
            var previous = scan.slices().get(slice.index());
            recovered += previous.reason().isEmpty()
                    ? (int) previous.skippedTemplateIds().stream()
                            .filter(id -> !slice.skippedTemplateIds().contains(id)).count()
                    : scan.templates().size() - slice.skippedTemplateIds().size();
        }
        return new CategoryScanResult(result.scan(), result.bindings(), null, List.of(),
                new CategoryScanResult.RefreshSummary(valid, scan.sliceCount(), recovered, skipped, updated), null);
    }

    public static CategoryScanResult evaluate(CategoryScanSnapshot world, CategoryScanDefinition requested,
            CategoryZoneOptions global, java.util.function.BiConsumer<String, Object> trace,
            List<String> detected, List<SupportBlockAssignment> assignments) {
        var templates = requested.templates().stream().map(template -> {
            var options = template.optionsEnabled() ? template.categoryOptions() : global;
            if (options == null) return template;
            options.validateActiveRules();
            var ignored = options.ignoredBlockIds();
            if (!detected.isEmpty() && !template.optionsEnabled()) {
                var merged = new LinkedHashSet<>(ignored);
                merged.addAll(detected);
                ignored = List.copyOf(merged);
            }
            return new CategoryBindingDefinition(template.id(), template.markerArea(),
                    template.storageArea(), options.ruleId(), ignored,
                    template.containerOverrides(), template.standingArea(),
                    options.storagePolicy(template.storagePolicy()), false, template.name(),
                    template.optionsEnabled(), template.categoryOptions(), template.standingPlan());
        }).toList();
        var compiled = requested.withTemplates(templates);
        trace.accept("FINAL_TEMPLATE", compiled);
        var routes = new SupportBlockRoutes(world, compiled, global, assignments);
        var result = evaluateCompiled(world, compiled, global, trace, routes);
        trace.accept("SLICE_RESULTS", result.scan().slices());
        return result;
    }

    private static CategoryScanResult evaluateCompiled(CategoryScanSnapshot world,
            CategoryScanDefinition scan, CategoryZoneOptions global,
            java.util.function.BiConsumer<String, Object> trace, SupportBlockRoutes routes) {
        if (!sameArea(world.area(), scan.area()) || !world.dimension().equals(scan.dimension())) {
            throw new IllegalArgumentException("总选区或游戏维度已改变，请重新扫描");
        }
        var expected = storageBlocks(scan);
        if (expected.isEmpty()) throw new IllegalArgumentException("母版中必须保留储存容器");
        for (var template : scan.templates()) {
            var effective = template.optionsEnabled() ? template.categoryOptions() : global;
            if (!"DIRECT_BLOCK_ID".equals(template.ruleId())
                    || effective != null && !"marker".equals(effective.recognitionMode())) {
                throw new IllegalArgumentException("扫描生成仅支持标识物识别，不开箱读取库存");
            }
        }
        for (var block : expected) {
            if (scan.templates().stream().filter(template ->
                    template.storageArea().contains(block.bounds())).count() != 1) {
                throw new IllegalArgumentException("母版容器 " + formatPosition(block.position())
                        + " 必须且只能属于一个完整储存范围");
            }
        }
        var observations = new RoleSlotObservation(world);
        Map<Integer, List<CategoryZoneClassifier.Scan>> planned = new LinkedHashMap<>();
        Map<Integer, String> failures = new HashMap<>();
        Map<UUID, UUID> owners = new HashMap<>();
        for (int index = 0; index < scan.sliceCount(); index++) {
            int delta = scan.delta(index);
            var slab = CategoryScanDefinition.slab(scan.area(), scan.axis(), scan.step(), index);
            var physical = world.blocks().stream().filter(CategoryScanBlock::container)
                    .filter(block -> slab.contains(block.position())
                            || block.partner() != null && slab.contains(block.partner())).toList();
            var shifted = expected.stream().map(block -> block.shift(scan.axis(), delta)).toList();
            var missing = scan.facilities().stream().filter(CategoryScanDefinition.Facility::required)
                    .filter(f -> physical.stream().noneMatch(b -> ScanFacilities.matches(f, b, scan.axis(), delta)))
                    .findFirst();
            if (missing.isPresent()) {
                failures.put(index, "必需设施缺失或类型不符：" + formatPosition(shift(missing.get().position(), scan.axis(), delta)));
                continue;
            }
            var actual = physical.stream().filter(block -> !ScanFacilities.display(scan, block, delta)
                    && scan.facilities().stream().noneMatch(f -> ScanFacilities.matches(f, block, scan.axis(), delta)))
                    .toList();
            String difference = difference(shifted, actual);
            if (difference != null) { failures.put(index, difference); continue; }
            List<CategoryZoneClassifier.Scan> groupScans = new ArrayList<>();
            for (var template : scan.templates()) {
                var storage = shift(template.storageArea(), scan.axis(), scan.delta(index));
                var targets = shifted.stream().filter(block -> storage.contains(block.bounds())).toList();
                if (targets.isEmpty()) {
                    failures.put(index, "组「" + template.name() + "」的储存范围没有容器：" + formatBounds(storage));
                    break;
                }
                var options = template.optionsEnabled() ? template.categoryOptions() : global;
                var groupMarkers = observations.groupItems(scan, template, delta);
                var effectiveMarkers = groupMarkers.stream().filter(routes::keepDisplay)
                        .filter(marker -> shifted.stream()
                        .noneMatch(block -> block.bounds().contains(marker.position()))).toList();
                var excluded = options == null ? List.<BlockPosition>of() : options.excludedMarkerPositions();
                var conflict = RoleSlotObservation.conflict(scan, template, delta, effectiveMarkers, excluded);
                if (conflict != null) {
                    failures.put(index, conflict);
                    break;
                }
                for (var target : targets) {
                    var binding = runtimeBinding(template, target, scan, index);
                    owners.put(binding.id(), template.id());
                    groupScans.add(new CategoryZoneClassifier.Scan(binding, options,
                            template.optionsEnabled() ? template.id() : null, effectiveMarkers,
                            List.of(new ContainerTarget(target.position(), target.blockId(),
                                    binding.standingArea(), binding.storagePolicy(), target.partner())),
                            routes.forBinding(binding)));
                }
            }
            if (!failures.containsKey(index)) planned.put(index, groupScans);
        }
        var prepared = CategoryZoneClassifier.prepare(planned.values().stream()
                .flatMap(List::stream).toList(), RULES, null);
        Map<UUID, CategoryZoneClassifier.Scan> byId = new HashMap<>();
        prepared.forEach(value -> byId.put(value.binding().id(), value));
        List<CategoryBindingDefinition> bindings = new ArrayList<>();
        List<CategoryScanSlice> slices = new ArrayList<>();
        for (int index = 0; index < scan.sliceCount(); index++) {
            var slab = CategoryScanDefinition.slab(scan.area(), scan.axis(), scan.step(), index);
            var origin = new BlockPosition(slab.minX(), slab.minY(), slab.minZ());
            String reason = failures.get(index);
            if (reason != null) {
                slices.add(new CategoryScanSlice(index, origin, reason));
                continue;
            }
            var checks = planned.get(index).stream().map(value -> byId.get(value.binding().id()))
                    .toList();
            trace.accept("SLICE_MARKERS", Map.of("slice", index, "groups", checks.stream()
                    .map(check -> Map.of("templateId", owners.get(check.binding().id()),
                            "markerArea", check.binding().markerArea(),
                            "storageArea", check.binding().storageArea(),
                            "markers", check.markers())).toList()));
            var slice = verifyMarkers(checks, owners, index, origin, scan.templates().size(), trace);
            slices.add(slice);
            if (slice.reason().isEmpty()) {
                checks.stream().map(CategoryZoneClassifier.Scan::binding)
                        .filter(binding -> !slice.skippedTemplateIds().contains(owners.get(binding.id())))
                        .forEach(bindings::add);
            }
        }
        return new CategoryScanResult(new CategoryScanDefinition(scan.area(), scan.dimension(),
                scan.axis(), scan.step(), scan.templateIndex(), scan.sliceCount(), scan.templates(),
                scan.blocks(), slices, scan.canvasSize(), scan.markerAnchors(),
                scan.attachmentSlots(), scan.unassignedStations(),
                scan.facilities(), scan.markerRefreshMode()), bindings);
    }

    private static CategoryScanSlice verifyMarkers(List<CategoryZoneClassifier.Scan> scans,
            Map<UUID, UUID> owners, int index, BlockPosition origin, int totalGroups,
            java.util.function.BiConsumer<String, Object> trace) {
        for (var scan : scans) {
            for (var marker : scan.markers()) {
                if (scans.stream().anyMatch(other ->
                        !owners.get(other.binding().id()).equals(owners.get(scan.binding().id()))
                                && other.markers().contains(marker))) {
                    return new CategoryScanSlice(index, origin, "展示物 " + formatPosition(marker.position())
                            + " 同时落入多个组，无法可靠归属");
                }
            }
        }
        var result = CategoryZoneClassifier.resolvePrepared(scans, RULES, null, false);
        trace.accept("SLICE_CATEGORIES", Map.of("slice", index, "succeeded", result.succeeded(),
                "message", result.message(), "categories", result.categories()));
        if (!result.succeeded()) {
            // Classifier diagnostics can include both the recognition origin and a conflicting marker.
            String reason = result.message().replaceAll("BlockPosition\\[x=(-?\\d+), y=(-?\\d+), z=(-?\\d+)\\]",
                    "($1, $2, $3)");
            return new CategoryScanSlice(index, origin, reason);
        }
        var classified = new HashSet<ContainerTarget>();
        result.categories().values().forEach(classified::addAll);
        var missingTemplateIds = new LinkedHashSet<UUID>();
        for (var scan : scans) {
            if (!classified.contains(scan.containers().getFirst())) {
                missingTemplateIds.add(owners.get(scan.binding().id()));
            }
        }
        if (missingTemplateIds.size() == totalGroups) {
            if (totalGroups == 1) {
                var first = scans.getFirst().binding();
                return new CategoryScanSlice(index, origin, "组「" + first.name() + "」的候选展示位 "
                        + formatBounds(first.markerArea()) + " 没有有效标记");
            }
            return new CategoryScanSlice(index, origin, "本片全部 " + totalGroups + " 个组的候选展示位均没有有效标记");
        }
        return new CategoryScanSlice(index, origin, "", List.copyOf(missingTemplateIds));
    }

    private static String formatPosition(BlockPosition position) {
        return "(" + position.x() + ", " + position.y() + ", " + position.z() + ")";
    }

    static String formatBounds(AreaBounds bounds) {
        var min = new BlockPosition(bounds.minX(), bounds.minY(), bounds.minZ());
        var max = new BlockPosition(bounds.maxX(), bounds.maxY(), bounds.maxZ());
        return min.equals(max) ? formatPosition(min) : formatPosition(min) + " → " + formatPosition(max);
    }

    private static String difference(List<CategoryScanBlock> expected, List<CategoryScanBlock> actual) {
        for (var block : expected) {
            if (actual.stream().noneMatch(value -> shapeKey(value).equals(shapeKey(block)))) {
                return "容器 " + formatPosition(block.position()) + " 预期 " + (block.partner() == null ? "单格容器" : "双箱")
                        + "（" + block.blockId() + "，朝向 " + block.facing()
                        + "），现场缺失、箱体组合或位置不同";
            }
        }
        if (actual.size() != expected.size()) {
            var extra = actual.stream().filter(block -> expected.stream().noneMatch(value ->
                    shapeKey(value).equals(shapeKey(block)))).findFirst().orElse(actual.getFirst());
            return "存在母版之外的储存容器：" + formatPosition(extra.position());
        }
        return null;
    }

    /** Reconstruct saved effective bindings without filling skipped slices or consulting the world. */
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
            boolean declared = ScanFacilities.display(scan, block, 0) || scan.facilities().stream()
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
                || !previous.attachmentSlots().equals(requested.attachmentSlots())) {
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
                    || !"DIRECT_BLOCK_ID".equals(next.ruleId())) {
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
                requested.facilities(), requested.markerRefreshMode());
        return new CategoryScanResult(updatedScan, savedBindings(updatedScan));
    }

    private static boolean sameRecognitionOptions(
            CategoryZoneOptions previous,
            CategoryZoneOptions next,
            List<String> previousIgnored,
            List<String> nextIgnored
    ) {
        String prevMode = previous == null ? "marker" : previous.recognitionMode();
        String nextMode = next == null ? "marker" : next.recognitionMode();
        if (!"marker".equals(prevMode) || !"marker".equals(nextMode)) return false;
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
                template.storagePolicy().shift(scan.axis().equals("X") ? delta : 0,
                        scan.axis().equals("Z") ? delta : 0),
                false, template.name(), template.optionsEnabled(), template.categoryOptions(),
                plan);
    }

    private static List<String> signature(List<CategoryScanBlock> blocks, String axis, int delta) {
        return blocks.stream().map(block -> shapeKey(block.shift(axis, delta))).sorted().toList();
    }

    private static String shapeKey(CategoryScanBlock block) {
        return block.position() + ":" + block.partner() + ":" + block.blockId() + ":" + block.facing();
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
