package dev.stowling.v2.scan;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryRuleRegistry;
import dev.stowling.v2.category.CategoryZoneClassifier;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
        List<CategoryScanBlock> containers = world.blocks().stream()
                .filter(CategoryScanBlock::container).toList();
        if (containers.isEmpty()) throw new IllegalArgumentException("总选区内没有储存容器");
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
        List<CategoryScanBlock> blocks = motherBlocks(world, mother);
        var slots = best.step() == 1 ? ClassicDisplayLayout.match(best.layout(), best.axis(),
                mother, world.markerAnchors()) : Map.<AreaBounds, ClassicDisplayLayout.Slot>of();
        var attachments = new LinkedHashMap<UUID, BlockPosition>();
        var storage = best.layout().stream()
                .map(CategoryScanBlock::bounds).toList();
        var evidence = candidateEvidence(world.markers(), options);
        List<List<CategoryScanAssignment.Choice>> choices = best.layout().stream().map(box -> {
            var slot = slots.get(box.bounds());
            if (slot == null) return candidateChoices(world, evidence, box, best, mother, storage);
            var pair = enclosing(point(slot.support()), point(slot.attachment()));
            return List.of(new CategoryScanAssignment.Choice(slot.support(), pair, 0));
        }).toList();
        var assignment = CategoryScanAssignment.assign(choices);
        var alternatives = slots.isEmpty() ? alternatives(choices, assignment) : choices;
        Map<UUID, List<BlockPosition>> anchors = new LinkedHashMap<>();
        List<CategoryBindingDefinition> templates = new ArrayList<>();
        for (int index = 0; index < best.layout().size(); index++) {
            var container = best.layout().get(index);
            UUID id = UUID.randomUUID();
            var markers = assignment.choices().get(index).area();
            var selected = alternatives.get(index);
            boolean ambiguous = assignment.ambiguous().contains(index);
            var slot = slots.get(container.bounds());
            var optionsForArea = ambiguous
                    ? choices.get(index).stream().filter(c -> c.score() > 0).toList() : selected;
            for (var option : optionsForArea) markers = enclosing(markers, option.area());
            if (slot != null) attachments.put(id, slot.attachment());
            if (!ambiguous) {
                anchors.put(id, selected.stream().map(CategoryScanAssignment.Choice::anchor)
                        .toList());
            }
            trace.accept("MARKER_CANDIDATES", Map.of("group", index + 1,
                    "storageArea", container.bounds(), "choices", choices.get(index),
                    "selected", selected, "ambiguous", ambiguous));
            templates.add(new CategoryBindingDefinition(id, markers,
                    container.bounds(), "DIRECT_BLOCK_ID", List.of(), List.of(), null, null,
                    false, "扫描组 " + (templates.size() + 1), false, null));
        }
        var scan = new CategoryScanDefinition(world.area(), world.dimension(), best.axis(),
                best.step(), best.mother(), best.count(), templates, blocks, List.of(), null, anchors,
                attachments, List.of());
        return evaluate(world, scan, options, trace);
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

    private static List<CategoryMarker> candidateEvidence(List<CategoryMarker> markers,
            CategoryZoneOptions options) {
        var ignored = options == null ? Set.<String>of() : Set.copyOf(options.ignoredBlockIds());
        var excluded = options == null ? Set.<BlockPosition>of()
                : Set.copyOf(options.excludedMarkerPositions());
        return markers.stream().filter(marker -> !excluded.contains(marker.position()))
                .filter(marker -> marker.source()
                        != dev.stowling.v2.category.CategoryMarkerSource.PLACED_ITEM
                        || !ignored.contains(marker.itemId())).toList();
    }

    private static List<CategoryScanAssignment.Choice> candidateChoices(CategoryScanSnapshot world,
            List<CategoryMarker> evidence,
            CategoryScanBlock container, Candidate candidate, AreaBounds mother,
            List<AreaBounds> storage) {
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
        List<CategoryScanAssignment.Choice> result = new ArrayList<>();
        for (var anchor : positions) {
            Set<Integer> covered = new java.util.HashSet<>();
            Set<String> items = new java.util.HashSet<>();
            Set<BlockPosition> physical = new java.util.LinkedHashSet<>();
            for (var marker : evidence) {
                var observed = world.anchor(marker);
                if (!world.area().contains(observed)) continue;
                int axisValue = repeatedX ? observed.x() : observed.z();
                int minimum = repeatedX ? world.area().minX() : world.area().minZ();
                int index = (axisValue - minimum) / candidate.step();
                int delta = (candidate.mother() - index) * candidate.step();
                var actual = shift(marker.position(), candidate.axis(), delta);
                var projected = shift(observed, candidate.axis(), delta);
                var slot = box.contains(projected) ? actual : projected;
                if (!slot.equals(anchor)) {
                    // Keep a real independent marker above the slot in conflict detection.
                    if (marker.position().equals(observed) && actual.x() == anchor.x()
                            && actual.z() == anchor.z() && actual.y() == (long) anchor.y() + 1
                            && mother.contains(actual)
                            && storage.stream().noneMatch(bounds -> bounds.contains(actual))) {
                        physical.add(actual);
                    }
                    continue;
                }
                if (!mother.contains(actual)
                        || storage.stream().anyMatch(bounds -> bounds.contains(actual))) continue;
                covered.add(index);
                items.add(marker.itemId());
                physical.add(actual);
            }
            AreaBounds area = point(anchor);
            for (var actual : physical) area = enclosing(area, point(actual));
            // Diversity breaks coverage ties between display slots and repeated architecture.
            long score = covered.size() * 1000000L
                    + Math.min(items.size(), 256) * 8L - distance(anchor, box);
            result.add(new CategoryScanAssignment.Choice(anchor, area, score, Set.copyOf(covered)));
        }
        return result.stream().sorted(Comparator.comparingLong(
                CategoryScanAssignment.Choice::score).reversed()).toList();
    }

    private static List<List<CategoryScanAssignment.Choice>> alternatives(
            List<List<CategoryScanAssignment.Choice>> options, CategoryScanAssignment.Result initial) {
        var selected = new ArrayList<List<CategoryScanAssignment.Choice>>();
        var covered = new ArrayList<Set<Integer>>();
        var used = new java.util.HashSet<BlockPosition>();
        for (var choice : initial.choices()) {
            selected.add(new ArrayList<>(List.of(choice)));
            covered.add(new java.util.HashSet<>(choice.slices()));
            used.add(choice.anchor());
        }
        while (true) {
            var remaining = new ArrayList<List<CategoryScanAssignment.Choice>>();
            var owners = new ArrayList<Integer>();
            for (int i = 0; i < options.size(); i++) {
                if (initial.ambiguous().contains(i)) continue;
                var known = covered.get(i);
                var choices = options.get(i).stream().filter(choice -> !used.contains(choice.anchor()))
                        .filter(choice -> choice.slices().stream()
                                .anyMatch(slice -> !known.contains(slice)))
                        .map(choice -> new CategoryScanAssignment.Choice(choice.anchor(), choice.area(),
                                choice.score() - choice.slices().size() * 1000000L
                                        + choice.slices().stream()
                                        .filter(slice -> !known.contains(slice)).count() * 1000000L,
                                choice.slices())).toList();
                if (!choices.isEmpty()) { owners.add(i); remaining.add(choices); }
            }
            if (remaining.isEmpty()) break;
            var next = CategoryScanAssignment.assign(remaining);
            boolean changed = false;
            for (int i = 0; i < next.choices().size(); i++) {
                if (next.ambiguous().contains(i)) continue;
                var choice = next.choices().get(i);
                int owner = owners.get(i);
                selected.get(owner).add(choice);
                covered.get(owner).addAll(choice.slices());
                used.add(choice.anchor());
                changed = true;
            }
            if (!changed) break;
        }
        return selected;
    }

    private static long distance(BlockPosition p, AreaBounds area) {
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
        var templates = requested.templates().stream().map(template -> {
            var options = template.optionsEnabled() ? template.categoryOptions() : global;
            if (options == null) return template;
            options.validateActiveRules();
            return new CategoryBindingDefinition(template.id(), template.markerArea(),
                    template.storageArea(), options.ruleId(), options.ignoredBlockIds(),
                    template.containerOverrides(), template.standingArea(),
                    options.storagePolicy(template.storagePolicy()), false, template.name(),
                    template.optionsEnabled(), template.categoryOptions(), template.standingPlan());
        }).toList();
        var compiled = requested.withTemplates(templates);
        trace.accept("FINAL_TEMPLATE", compiled);
        var result = evaluateCompiled(world, compiled, global, trace);
        trace.accept("SLICE_RESULTS", result.scan().slices());
        return result;
    }

    private static CategoryScanResult evaluateCompiled(CategoryScanSnapshot world,
            CategoryScanDefinition scan, CategoryZoneOptions global,
            java.util.function.BiConsumer<String, Object> trace) {
        if (!sameArea(world.area(), scan.area()) || !world.dimension().equals(scan.dimension())) {
            throw new IllegalArgumentException("总选区或游戏维度已改变，请重新扫描");
        }
        boolean skipEmptyMarkerGroups = global != null && global.scanSkipEmptyMarkerGroups();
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
        var corridors = corridorFloors(scan);
        Map<Integer, List<CategoryZoneClassifier.Scan>> planned = new LinkedHashMap<>();
        Map<Integer, String> failures = new HashMap<>();
        Map<UUID, UUID> owners = new HashMap<>();
        for (int index = 0; index < scan.sliceCount(); index++) {
            int delta = scan.delta(index);
            var slab = CategoryScanDefinition.slab(scan.area(), scan.axis(), scan.step(), index);
            var actual = world.blocks().stream().filter(CategoryScanBlock::container)
                    .filter(block -> slab.contains(block.position())
                            || block.partner() != null && slab.contains(block.partner()))
                    .filter(block -> expected.stream().anyMatch(template -> shapeKey(
                            template.shift(scan.axis(), delta)).equals(shapeKey(block)))
                            || !(displayContainer(scan, block, delta)
                                    || corridorFixture(scan, corridors, block, delta,
                                            world.blocks()))).toList();
            var shifted = expected.stream().map(block -> block.shift(scan.axis(), delta))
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
                var effectiveMarkers = world.markers().stream()
                        .filter(marker -> matchesMarker(scan, template, delta, marker,
                                world.anchor(marker)))
                        .filter(marker -> shifted.stream().noneMatch(block ->
                                block.bounds().contains(marker.position()))).toList();
                effectiveMarkers = displayItems(scan, template, delta, effectiveMarkers);
                for (var target : targets) {
                    var binding = runtimeBinding(template, target, scan, index);
                    owners.put(binding.id(), template.id());
                    groupScans.add(new CategoryZoneClassifier.Scan(binding, options,
                            template.optionsEnabled() ? template.id() : null, effectiveMarkers,
                            List.of(new ContainerTarget(target.position(), target.blockId(),
                                    binding.standingArea(), binding.storagePolicy(), target.partner()))));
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
            var slice = verifyMarkers(checks, owners, index, origin, scan.templates().size(),
                    skipEmptyMarkerGroups, trace);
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
                scan.attachmentSlots(), scan.unassignedStations()), bindings);
    }

    private static CategoryScanSlice verifyMarkers(List<CategoryZoneClassifier.Scan> scans,
            Map<UUID, UUID> owners, int index, BlockPosition origin, int totalGroups,
            boolean skipEmptyMarkerGroups, java.util.function.BiConsumer<String, Object> trace) {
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
        var missing = new LinkedHashMap<UUID, CategoryBindingDefinition>();
        for (var scan : scans) {
            if (!classified.contains(scan.containers().getFirst())) {
                missing.putIfAbsent(owners.get(scan.binding().id()), scan.binding());
            }
        }
        if (!skipEmptyMarkerGroups && !missing.isEmpty()) {
            var first = missing.firstEntry().getValue();
            String summary = missing.size() == 1 ? " 没有有效标记" : " 等 " + missing.size() + " 个组没有有效标记";
            return new CategoryScanSlice(index, origin, "组「" + first.name() + "」的候选展示位 "
                    + formatBounds(first.markerArea()) + summary);
        }
        if (missing.size() == totalGroups) {
            return new CategoryScanSlice(index, origin, "本片全部 " + totalGroups + " 个组的候选展示位均没有有效标记");
        }
        return new CategoryScanSlice(index, origin, "", List.copyOf(missing.keySet()));
    }

    private static String formatPosition(BlockPosition position) {
        return "(" + position.x() + ", " + position.y() + ", " + position.z() + ")";
    }

    private static String formatBounds(AreaBounds bounds) {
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
        var corridors = corridorFloors(scan);
        for (var block : scan.blocks().stream().filter(CategoryScanBlock::container).toList()) {
            long owners = scan.templates().stream().filter(template ->
                    template.storageArea().contains(block.bounds())).count();
            if (owners > 1 || owners == 0 && !displayContainer(scan, block, 0)
                    && !corridorFixture(scan, corridors, block, 0, scan.blocks())) {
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
        boolean previouslySkippedEmpty = previousOptions != null && previousOptions.scanSkipEmptyMarkerGroups();
        boolean nextSkipsEmpty = nextOptions != null && nextOptions.scanSkipEmptyMarkerGroups();
        if (previouslySkippedEmpty != nextSkipsEmpty) return null;
        if (!sameArea(previous.area(), requested.area())
                || !previous.dimension().equals(requested.dimension())
                || !previous.axis().equals(requested.axis())
                || previous.step() != requested.step()
                || previous.templateIndex() != requested.templateIndex()
                || previous.sliceCount() != requested.sliceCount()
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
                previous.attachmentSlots(), requested.unassignedStations());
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

    private static AreaBounds shift(AreaBounds bounds, String axis, int delta) {
        return bounds.shift(axis.equals("X") ? delta : 0, 0, axis.equals("Z") ? delta : 0);
    }

    private static BlockPosition shift(BlockPosition p, String axis, int delta) {
        return new BlockPosition(Math.addExact(p.x(), axis.equals("X") ? delta : 0), p.y(),
                Math.addExact(p.z(), axis.equals("Z") ? delta : 0));
    }

    private static AreaBounds point(BlockPosition p) {
        return new AreaBounds(p.x(), p.y(), p.z(), p.x(), p.y(), p.z());
    }

    private static AreaBounds enclosing(AreaBounds a, AreaBounds b) {
        return new AreaBounds(Math.min(a.minX(), b.minX()), Math.min(a.minY(), b.minY()),
                Math.min(a.minZ(), b.minZ()), Math.max(a.maxX(), b.maxX()),
                Math.max(a.maxY(), b.maxY()), Math.max(a.maxZ(), b.maxZ()));
    }

    public static List<CategoryScanBlock> storageBlocks(CategoryScanDefinition scan) {
        return scan.blocks().stream().filter(CategoryScanBlock::container).filter(block ->
                scan.templates().stream().anyMatch(template ->
                        template.storageArea().contains(block.bounds()))).toList();
    }

    /** Opposing display slots on adjacent bottom groups delimit the walkable floor. */
    private static List<AreaBounds> corridorFloors(CategoryScanDefinition scan) {
        boolean alongZ = scan.axis().equals("Z");
        var floors = new ArrayList<AreaBounds>();
        var storage = storageBlocks(scan);
        var bottom = storage.stream().mapToInt(block -> block.position().y()).min().orElseThrow();
        var starts = new ArrayList<BlockPosition>();
        var ends = new ArrayList<BlockPosition>();
        for (var group : scan.templates()) {
            var box = group.storageArea();
            if (box.minY() != bottom) continue;
            for (var p : scan.markerAnchors().getOrDefault(group.id(), List.of())) {
                if (p.y() < bottom || p.y() > bottom + 1L) continue;
                int depth = alongZ ? p.z() : p.x();
                int horizontal = alongZ ? p.x() : p.z();
                int minDepth = alongZ ? box.minZ() : box.minX();
                int maxDepth = alongZ ? box.maxZ() : box.maxX();
                if (depth < minDepth || depth > maxDepth) continue;
                if (horizontal == (alongZ ? box.maxX() : box.maxZ()) + 1L) starts.add(p);
                if (horizontal == (alongZ ? box.minX() : box.minZ()) - 1L) ends.add(p);
            }
        }
        int dx = alongZ ? 1 : 0;
        int dz = alongZ ? 0 : 1;
        for (var start : starts) {
            for (var end : ends) {
                if (start.y() != end.y() || (alongZ ? start.z() != end.z() : start.x() != end.x())
                        || (alongZ ? end.x() : end.z()) <= (alongZ ? start.x() : start.z()) + 1L) {
                    continue;
                }
                var floor = enclosing(point(start.offset(dx, 0, dz)),
                        point(end.offset(-dx, 0, -dz)));
                var footprint = floor.shift(0, bottom - start.y(), 0);
                if (storage.stream().noneMatch(block -> overlaps(block.bounds(), footprint)
                        || overlaps(block.bounds(), floor))) floors.add(floor);
            }
        }
        return floors;
    }

    private static boolean corridorFixture(CategoryScanDefinition scan, List<AreaBounds> floors,
            CategoryScanBlock block, int delta, List<CategoryScanBlock> observed) {
        var local = block.shift(scan.axis(), -delta).bounds();
        for (var floor : floors) {
            if (floor.contains(local)) return true;
            if (block.blockId().equals("minecraft:hopper") && local.maxY() + 1L == floor.minY()
                    && floor.contains(local.shift(0, 1, 0))
                    && observed.stream().anyMatch(upper -> upper.container()
                            && upper.bounds().contains(block.position().offset(0, 1, 0)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean displayContainer(CategoryScanDefinition scan, CategoryScanBlock block,
            int delta) {
        if (scan.templates().stream().anyMatch(template -> overlaps(
                shift(template.storageArea(), scan.axis(), delta), block.bounds()))) return false;
        return scan.templates().stream().anyMatch(template ->
                shift(template.markerArea(), scan.axis(), delta).contains(block.bounds()));
    }

    public static List<CategoryMarker> displayItems(CategoryScanDefinition scan,
            CategoryBindingDefinition template, int delta, List<CategoryMarker> markers) {
        var attachment = scan.attachmentSlots().get(template.id());
        if (attachment == null) return markers;
        var cell = shift(attachment, scan.axis(), delta);
        var attached = markers.stream().filter(marker -> marker.position().equals(cell)).toList();
        return attached.isEmpty() ? markers : attached;
    }

    public static boolean matchesMarker(CategoryScanDefinition scan,
            CategoryBindingDefinition template,
            int delta, CategoryMarker marker, BlockPosition anchor) {
        if (!shift(template.markerArea(), scan.axis(), delta).contains(marker.position())) return false;
        var selected = scan.markerAnchors().get(template.id());
        if (selected == null || scan.attachmentSlots().containsKey(template.id())) return true;
        var slot = shift(template.storageArea(), scan.axis(), delta).contains(anchor)
                ? marker.position() : anchor;
        if (selected.stream().anyMatch(p -> shift(p, scan.axis(), delta).equals(slot))) return true;
        if (!marker.position().equals(anchor)) return false;
        // Preserve conflicts between two independent blocks in one declared region, while keeping
        // markers assigned to an adjacent group's logical slot out of this group's alternatives.
        return scan.markerAnchors().values().stream().flatMap(List::stream)
                .noneMatch(other -> shift(other, scan.axis(), delta).equals(anchor));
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
