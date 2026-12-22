package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Read-only ordering of independent visits. Callers choose each priority group. */
public final class WarehouseRoute {
    private static final double DEFAULT_CHECK_DETOUR = 2.0;

    private WarehouseRoute() {}

    // Half-block units keep the exact centre of even-width standing areas.
    private static BlockPosition stand(ContainerTarget target) {
        var area = target.standingArea();
        if (area == null) {
            var p = target.position();
            return new BlockPosition(2 * p.x(), 2 * p.y(), 2 * p.z());
        }
        return new BlockPosition(area.minX() + area.maxX(), 2 * area.minY(),
                area.minZ() + area.maxZ());
    }

    public static <T> List<T> order(TaskExecutionContext context, List<T> visits,
            Function<T, ContainerTarget> target) {
        if (visits.size() < 2) return List.copyOf(visits);
        return order(origin(context, target.apply(visits.getFirst())), visits, target);
    }

    private static BlockPosition origin(TaskExecutionContext context, ContainerTarget fallback) {
        var scan = context.pickupScan();
        if (scan != null && scan != PickupScan.UNAVAILABLE) {
            try {
                var player = scan.playerPosition();
                if (player != null) {
                    return new BlockPosition(2 * (int) Math.floor(player.x),
                            2 * (int) Math.floor(player.y), 2 * (int) Math.floor(player.z));
                }
            } catch (IllegalStateException unavailable) {
                // A container-only observation provider may have no player position.
            }
        }
        return stand(fallback);
    }

    private static <T> List<T> order(BlockPosition start, List<T> visits,
            Function<T, ContainerTarget> target) {
        var stations = new LinkedHashMap<BlockPosition, List<T>>();
        for (var visit : visits) {
            stations.computeIfAbsent(stand(target.apply(visit)), k -> new ArrayList<>()).add(visit);
        }
        var planner = new GlobalRoutePlanner();
        int index = 0;
        for (var point : stations.keySet()) {
            planner.put(new GlobalRoutePlanner.Work(Integer.toString(index++), point,
                    GlobalRoutePlanner.Timing.DIRECT, 0, Set.of()));
        }
        var ordered = new ArrayList<T>(visits.size());
        for (var stop : planner.plan(start, 0).stops()) {
            ordered.addAll(stations.get(stop.stand()));
        }
        return List.copyOf(ordered);
    }

    private static BlockPosition station(ContainerTarget target) {
        var feet = target.standingArea();
        if (feet == null) return target.position();
        return new BlockPosition((int) Math.floorDiv((long) feet.minX() + feet.maxX(), 2),
                feet.minY(), (int) Math.floorDiv((long) feet.minZ() + feet.maxZ(), 2));
    }

    /** Order required visits and include optional checks within the shared detour budget. */
    public static List<ContainerTarget> withChecks(TaskExecutionContext context,
            List<ContainerTarget> selected, List<ContainerTarget> checks) {
        return withChecks(context, selected, checks, DEFAULT_CHECK_DETOUR);
    }

    /** Order required visits and include optional checks without moving or opening containers. */
    public static List<ContainerTarget> withChecks(TaskExecutionContext context, List<ContainerTarget> selected,
            List<ContainerTarget> checks, double detour) {
        if (selected.isEmpty()) return List.of();
        var start = station(selected.getFirst());
        try {
            var player = context.pickupScan().playerPosition();
            if (player != null) start = new BlockPosition((int) Math.floor(player.x),
                    (int) Math.floor(player.y), (int) Math.floor(player.z));
        } catch (IllegalStateException unavailable) {
            // Scan-only ports have no live player position.
        }
        return GlobalRoutePlanner.withChecks(start, selected, checks, WarehouseRoute::station, detour);
    }

    private enum Priority { RELEASED, FITS, PARTIAL, UNKNOWN, FULL }

    /** Stable within a priority group. Even a previously full chest remains a fallback. */
    public static List<ContainerTarget> bySpace(List<ContainerTarget> route, int count,
            java.util.function.ToIntFunction<ContainerTarget> available, Set<ContainerTarget> released) {
        var priority = new LinkedHashMap<ContainerTarget, Priority>();
        for (var chest : route) {
            int space = available.applyAsInt(chest);
            priority.put(chest, space < 0 ? Priority.UNKNOWN : space == 0 ? Priority.FULL
                    : space < count ? Priority.PARTIAL : released.contains(chest) ? Priority.RELEASED : Priority.FITS);
        }
        return route.stream().sorted(java.util.Comparator.comparing(priority::get)).toList();
    }

    static List<ContainerTarget> withdrawals(TaskExecutionContext context,
            List<WarehouseModule.Candidate> candidates) {
        if (candidates.size() < 2) return candidates.stream().map(WarehouseModule.Candidate::target).toList();
        var stocked = new ArrayList<ContainerTarget>();
        var verify = new ArrayList<ContainerTarget>();
        var unknown = new ArrayList<ContainerTarget>();
        var empty = new ArrayList<ContainerTarget>();
        for (var candidate : candidates) {
            var count = candidate.recordedCount();
            var advice = context.workspace().warehouse().advice(candidate.target());
            var group = count.isEmpty() ? unknown : count.getAsInt() > 0
                    ? (advice.checkBeforeRelying() ? verify : stocked) : empty;
            group.add(candidate.target());
        }
        var result = new ArrayList<ContainerTarget>();
        for (var group : List.of(stocked, verify, unknown, empty)) {
            if (group.isEmpty()) continue;
            var start = result.isEmpty() ? origin(context, group.getFirst()) : stand(result.getLast());
            result.addAll(order(start, group, Function.identity()));
        }
        return List.copyOf(result);
    }
}
