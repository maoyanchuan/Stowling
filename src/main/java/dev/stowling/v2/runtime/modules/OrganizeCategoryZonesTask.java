package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.client.automation.CategoryOrganizationCheck;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryStandingSubregions;
import dev.stowling.v2.model.CategoryStandingSubregions.Segment;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolve the storage range once. All movement, sorting and transfers belong to organize(). */
final class OrganizeCategoryZonesTask implements TaskModuleExecutor {
    private static final int SECTIONS_PER_TICK = 64;
    private static final int MERGED_BLOCK_LIMIT = 4096;
    private static final long SCAN_BUDGET_NANOS = 2_000_000L;

    private final TaskExecutionContext context;
    private final Map<String, String> parameters;
    private final List<ResourceReference> zones;
    private final List<AreaBounds> samples;
    private final ArrayDeque<Segment> sections = new ArrayDeque<>();
    private int retryIndividually;
    private final Map<BlockPosition, ContainerTarget> targets = new LinkedHashMap<>();
    private final List<ContainerTarget> checks = new ArrayList<>();
    private final List<ContainerTarget> selected = new ArrayList<>();
    private Iterator<ContainerTarget> remaining;
    private int unknown;
    private int normal;
    private String summary = "";
    private final Set<BlockPosition> reserved = new HashSet<>();
    private final List<String> issues = new ArrayList<>();
    private CategoryZoneDefinition zone;
    private int index;
    private boolean stopping;
    private TaskModuleExecutor organization;
    private TaskModuleResult terminal;

    OrganizeCategoryZonesTask(TaskExecutionContext context, TaskStep step) {
        this.context = context;
        parameters = step.parameters();
        zones = ContainerCacheRefresh.readTargets(parameters);
        // A sample in an overlapping zone must never become a storage or receiving chest.
        samples = context.categoryZones().values().stream()
                .filter(z -> z.scan() == null || context.navigation().isInDimension(z.scan().dimension()))
                .flatMap(z -> z.bindings().stream())
                .filter(b -> ContainerContentsCategoryRule.ID.equals(b.ruleId()))
                .map(b -> b.markerArea()).distinct().toList();
    }

    public TaskModuleResult start() {
        return tick();
    }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (organization != null) return report(organization.tick());
        if (stopping) return terminal = TaskModuleResult.succeeded("已停止整理分类区");
        if (sections.isEmpty() && index == zones.size()) return beginOrganization();
        long started = System.nanoTime();
        int budget = SECTIONS_PER_TICK;
        do {
            if (sections.isEmpty()) {
                if (index == zones.size()) break;
                var ref = zones.get(index++);
                zone = context.categoryZones().get(ref.uuid());
                if (zone == null) {
                    issues.add("分类区不存在 " + ref.encode());
                    return TaskModuleResult.running("跳过不存在的分类区");
                }
                sections.addAll(CategoryStandingSubregions.segments(zone, true));
            }
            budget -= sections.isEmpty() ? 1 : scanBatch(budget);
        } while (budget > 0 && System.nanoTime() - started < SCAN_BUDGET_NANOS);
        return TaskModuleResult.running("扫描分类区 " + index + "/" + zones.size() + "「" + zone.name()
                + "」，已找到 " + targets.size() + " 个箱子");
    }

    private boolean isStorage(ContainerTarget target) {
        return ContainerContentsCategoryRule.CONTAINER_TYPES.contains(target.type())
                && target.entrances().stream().noneMatch(p -> samples.stream().anyMatch(area -> area.contains(p)));
    }

    private static AreaBounds merge(AreaBounds a, AreaBounds b) {
        var area = new AreaBounds(Math.min(a.minX(), b.minX()), Math.min(a.minY(), b.minY()),
                Math.min(a.minZ(), b.minZ()), Math.max(a.maxX(), b.maxX()),
                Math.max(a.maxY(), b.maxY()), Math.max(a.maxZ(), b.maxZ()));
        long width = (long) area.maxX() - area.minX() + 1;
        long height = (long) area.maxY() - area.minY() + 1;
        long depth = (long) area.maxZ() - area.minZ() + 1;
        return width <= MERGED_BLOCK_LIMIT / height / depth ? area : null;
    }

    private int scanBatch(int budget) {
        var pending = sections.iterator();
        var binding = pending.next().binding();
        var area = binding.storageArea();
        int count = 1;
        while (retryIndividually == 0 && count < budget && pending.hasNext()) {
            var merged = merge(area, pending.next().binding().storageArea());
            if (merged == null) break;
            area = merged;
            count++;
        }
        var region = new RegionDefinition(binding.id(), zone.name(), area.firstX(), area.firstY(), area.firstZ(),
                area.secondX(), area.secondY(), area.secondZ());
        var result = context.pickupScan().containers(region, zone.scan() == null ? null : zone.scan().dimension());
        if (!result.succeeded() && count > 1) {
            // A gap between two valid sections may be unloaded. Retry the original bounds.
            retryIndividually = count;
            return 1;
        }
        if (retryIndividually > 0) retryIndividually--;
        if (!result.succeeded()) {
            sections.removeFirst();
            issues.add("「" + zone.name() + "」" + result.error());
            return 1;
        }
        var boxes = PickupScan.targets(result).stream().filter(this::isStorage).toList();
        for (int i = 0; i < count; i++) collect(sections.removeFirst(), boxes);
        return count;
    }

    private void collect(Segment segment, List<ContainerTarget> boxes) {
        var binding = segment.binding();
        var area = binding.storageArea();
        var policy = CategoryZoneOptions.classificationStoragePolicy(segment.options(), binding.storagePolicy(), true);
        for (var target : boxes) {
            if (!area.contains(target.position())) {
                if (target.partner() == null || !area.contains(target.partner())) continue;
                // Keep the entrance the original single-section scan would have returned.
                target = new ContainerTarget(target.partner(), target.type(), null, null, target.position());
            }
            targets.putIfAbsent(target.physicalPosition(),
                    target.withStandingArea(binding.standingArea(), policy).forClassificationStanding());
        }
    }

    private List<ContainerTarget> receivers(String key, String label) {
        String value = parameters.get(key);
        if (value == null) return List.of();
        var scan = CacheLocations.scan(context, ResourceReference.parse(value),
                ContainerContentsCategoryRule.CONTAINER_TYPES, 262144, true);
        if (!scan.succeeded()) {
            issues.add(label + "不可用，" + scan.message());
            return List.of();
        }
        var available = scan.containers().stream().filter(this::isStorage)
                .filter(t -> t.entrances().stream().noneMatch(reserved::contains)).toList();
        available.forEach(t -> reserved.addAll(t.entrances()));
        if (available.isEmpty()) issues.add(label + "没有独立可用的接收箱");
        return available;
    }

    private TaskModuleResult beginOrganization() {
        if (targets.isEmpty()) {
            return terminal = TaskModuleResult.failed("没有可整理的分类箱" + details());
        }
        if (Boolean.parseBoolean(parameters.get("cachedOnly"))) {
            if (remaining == null) remaining = targets.values().iterator();
            // Limit per-tick work on large warehouses, particularly those with many packed boxes.
            for (int i = 0; i < 32 && remaining.hasNext(); i++) {
                var target = remaining.next();
                switch (CategoryOrganizationCheck.inspect(context.workspace().warehouse(), target)) {
                    case UNKNOWN -> unknown++;
                    case NORMAL -> {
                        normal++;
                        var advice = context.workspace().warehouse().advice(target);
                        if (advice.checkBeforeRelying()) checks.add(target);
                    }
                    case NEEDS_WORK -> selected.add(target);
                }
            }
            if (remaining.hasNext()) {
                return TaskModuleResult.running("筛选仓库缓存 " + (unknown + normal + selected.size())
                        + "/" + targets.size() + "，异常 " + selected.size() + " 箱");
            }
            summary = "发现 " + targets.size() + " 箱，异常 " + selected.size() + " 箱，正常 " + normal
                    + " 箱，无可用缓存 " + unknown + " 箱，";
            if (selected.isEmpty()) {
                String reason = unknown > 0 ? "缺少明细的箱子已跳过，本轮未开箱，可先刷新缓存" : "本轮无需开箱";
                return terminal = issues.isEmpty() ? TaskModuleResult.succeeded(summary + reason)
                        : TaskModuleResult.failed(summary + reason + details());
            }
        } else {
            selected.addAll(targets.values());
        }
        dev.stowling.v2.runtime.TaskTrace.milestone("筛选完成，待整理 " + selected.size() + " 个箱子");
        // Even skipped storage boxes cannot be used to receive surplus or empty shells.
        targets.values().forEach(t -> reserved.addAll(t.entrances()));
        var empty = receivers("emptyBoxRef", "空盒仓库");
        var overflow = receivers("overflowRef", "溢出区");
        var start = station(selected.getFirst());
        try {
            var player = context.pickupScan().playerPosition();
            if (player != null) start = new BlockPosition((int) Math.floor(player.x),
                    (int) Math.floor(player.y), (int) Math.floor(player.z));
        } catch (IllegalStateException unavailable) {
            // A scan-only provider may not expose the player's position.
        }
        var ordered = GlobalRoutePlanner.withChecks(start, selected, checks,
                OrganizeCategoryZonesTask::station, 2.0);
        int extra = ordered.size() - selected.size();
        if (extra > 0) summary += "顺路核对 " + extra + " 箱，";
        organization = context.storageAutomation().organize(context, List.copyOf(ordered), overflow, empty);
        return report(organization.start());
    }

    private static BlockPosition station(ContainerTarget target) {
        var feet = target.standingArea();
        if (feet == null) return target.position();
        return new BlockPosition((int) Math.floorDiv((long) feet.minX() + feet.maxX(), 2),
                feet.minY(), (int) Math.floorDiv((long) feet.minZ() + feet.maxZ(), 2));
    }

    private String details() {
        return issues.isEmpty() ? "" : "，另有 " + issues.size() + " 项异常：" + String.join("，", issues);
    }

    private TaskModuleResult report(TaskModuleResult result) {
        if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) {
            String prefix = summary.isEmpty() ? "整理分类区，共 " + selected.size() + " 箱，" : summary;
            return new TaskModuleResult(result.state(), prefix + result.message());
        }
        if (issues.isEmpty() && summary.isEmpty()) return terminal = result;
        return terminal = new TaskModuleResult(issues.isEmpty() ? result.state() : TaskModuleState.FAILED,
                summary + result.message() + details(),
                result.unconfirmed(), result.unreachableTarget(), result.containerReceipt());
    }

    public void requestStop() {
        stopping = true;
        if (organization != null) organization.requestStop();
    }

    public void cancel() {
        requestStop();
    }

    public boolean safeToStop() {
        return organization == null || organization.safeToStop();
    }
}
