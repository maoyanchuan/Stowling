package dev.stowling.client.automation;

import dev.stowling.automation.CoordinateStandRoute;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.TaskTrace;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;

/** One search scope per box. Movement can reject pairs without changing the permitted ranges. */
final class MinecraftShulkerSites {
    private static final WorldScanModule.Targets AIR = new WorldScanModule.Targets(
            Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air"), Set.of(), false);
    record Candidate(BlockPosition site, BlockPosition stand) {}
    record Selection(Candidate candidate, PlacementFailure failure) {
        SiteCheckResult availability() {
            return new SiteCheckResult(candidate == null ? Availability.UNAVAILABLE : Availability.AVAILABLE, failure);
        }
        static Selection exhausted(boolean hadSite) {
            return new Selection(null, hadSite ? PlacementFailure.NO_REACHABLE_STAND : PlacementFailure.NO_VALID_SITE);
        }
    }

    private final Minecraft minecraft;
    private final WorldScanModule scanner;
    private final PlacementConstraints constraints;
    private final Set<BlockPosition> excluded;
    private final List<AreaBounds> areas;

    MinecraftShulkerSites(Minecraft minecraft, PlacementConstraints constraints, Set<BlockPosition> occupied) {
        this.minecraft = minecraft;
        scanner = new WorldScanModule(minecraft);
        this.constraints = constraints;
        excluded = exclusions(constraints, occupied);
        BlockPos feet = minecraft.player.blockPosition();
        areas = searchAreas(feet.getX(), minecraft.player.getY(), feet.getZ(), constraints.area());
    }

    static List<AreaBounds> searchAreas(int x, double feetY, int z, AreaBounds allowedArea) {
        if (allowedArea != null) return List.of(allowedArea);
        var center = new BlockPosition(x, (int) Math.round(feetY), z);
        return List.of(PackingStandSearch.bounds(center, 2, 0),
                PackingStandSearch.bounds(center, 3, 1), PackingStandSearch.bounds(center, 4, 2));
    }

    static Set<BlockPosition> exclusions(PlacementConstraints constraints, Set<BlockPosition> occupied) {
        var result = new HashSet<>(occupied);
        result.addAll(constraints.forbiddenPositions());
        result.addAll(constraints.reservedStandPositions());
        return result;
    }

    Selection select(Set<Candidate> rejected) {
        return selectAreas(areas, area -> scanArea(area, rejected));
    }

    static Selection selectAreas(List<AreaBounds> areas, Function<AreaBounds, Selection> scan) {
        boolean placeable = false;
        boolean incomplete = false;
        for (var area : areas) {
            var selection = scan.apply(area);
            if (selection.candidate() != null) return selection;
            placeable |= selection.failure() == PlacementFailure.NO_REACHABLE_STAND;
            incomplete |= selection.failure() == PlacementFailure.WORLD_UNAVAILABLE;
        }
        return incomplete ? new Selection(null, PlacementFailure.WORLD_UNAVAILABLE) : Selection.exhausted(placeable);
    }

    static final class SiteCounts {
        private final java.util.Map<String, Integer> reasons = new java.util.LinkedHashMap<>();

        boolean accept(String reason) {
            if (reason == null) return true;
            reasons.merge(reason, 1, Integer::sum);
            return false;
        }

        String summary(int cells) {
            int excluded = reasons.values().stream().mapToInt(Integer::intValue).sum();
            return "本范围检查=" + cells + "，可用=" + (cells - excluded) + "，排除=" + reasons;
        }
    }

    private Selection scanArea(AreaBounds area, Set<Candidate> rejected) {
        if (((long)area.maxX() - area.minX() + 1) * ((long)area.maxY() - area.minY() + 1)
                * ((long)area.maxZ() - area.minZ() + 1) > 4096) {
            throw new IllegalArgumentException("单片打包区域最多包含 4096 个方块位置");
        }
        var scan = scanner.scan(constraints.dimensionId(), area, AIR).join();
        if (!scan.succeeded()) {
            TaskTrace.event("DECISION", "shulker.scan", area + " 扫描失败 " + scan.error());
            return new Selection(null, PlacementFailure.WORLD_UNAVAILABLE);
        }
        var hazards = constraints.avoidDroppedItems() ? MinecraftPickupSafety.hazards(minecraft.player,
                new AABB(area.minX(), area.minY(), area.minZ(), area.maxX() + 1., area.maxY() + 2.,
                        area.maxZ() + 1.).inflate(4)) : List.<AABB>of();
        int cells = (area.maxX() - area.minX() + 1) * (area.maxY() - area.minY() + 1)
                * (area.maxZ() - area.minZ() + 1);
        var counts = new SiteCounts();
        if (cells > scan.blocks().size()) counts.reasons.put("非空气", cells - scan.blocks().size());
        var result = selectRange(scan.blocks().stream().map(WorldScanResult.BlockHit::position)::iterator,
                site -> counts.accept(problem(site, hazards)), site -> {
                    var pairs = candidates(site, constraints,
                            () -> minecraft.player.isWithinBlockInteractionRange(pos(site).below(), 0)
                                    || CoordinateStandRoute.placementStances(site).stream().anyMatch(this::ordinaryStand),
                            stand -> standAllowed(site, stand, hazards));
                    if (pairs.isEmpty()) counts.accept("无相邻站位");
                    else if (!rejected.isEmpty() && pairs.stream().allMatch(rejected::contains)) counts.accept("站位均已尝试");
                    return pairs;
                }, rejected, order());
        TaskTrace.event(result.candidate() == null && area.equals(areas.getLast()) ? "CAUSE" : "DECISION",
                "shulker.scan", counts.summary(cells) + "，范围=" + area
                        + (result.candidate() == null ? "" : "，选中=" + result.candidate()), 0, false);
        return result;
    }

    static Selection selectRange(Iterable<BlockPos> positions, Predicate<BlockPosition> valid,
            Function<BlockPosition, List<Candidate>> candidates, Set<Candidate> rejected, Comparator<Candidate> order) {
        boolean placeable = false;
        Candidate best = null;
        for (var pos : positions) {
            var site = new BlockPosition(pos.getX(), pos.getY(), pos.getZ());
            if (!valid.test(site)) continue;
            placeable = true;
            for (var candidate : candidates.apply(site)) {
                if (!rejected.contains(candidate) && (best == null || order.compare(candidate, best) < 0)) {
                    best = candidate;
                }
            }
        }
        return best == null ? Selection.exhausted(placeable) : new Selection(best, null);
    }

    static List<Candidate> candidates(BlockPosition site, PlacementConstraints constraints, BooleanSupplier ordinaryReach,
            Predicate<BlockPosition> recoveryStand) {
        if (!constraints.standBeforePlace() && !constraints.requireSameLevelRecoveryStand()) {
            return ordinaryReach.getAsBoolean() ? List.of(new Candidate(site, null)) : List.of();
        }
        var candidates = new ArrayList<Candidate>();
        for (var direction : Direction.Plane.HORIZONTAL) {
            var stand = site.offset(direction.getStepX(), 0, direction.getStepZ());
            if (recoveryStand.test(stand)) candidates.add(new Candidate(site, stand));
        }
        return candidates;
    }

    private Comparator<Candidate> order() {
        Comparator<Candidate> byDistance = Comparator.comparingDouble(pair -> score(pair.site()));
        if (constraints.siteScoreOrder() == SiteScoreOrder.PLAYER_AND_ANCHOR) {
            byDistance = Comparator.comparing((Candidate pair) -> !atStand(pair)).thenComparing(byDistance);
        }
        return byDistance.thenComparingDouble(pair -> pair.stand() == null ? 0 : playerDistance(pair.stand()));
    }

    private boolean atStand(Candidate pair) {
        if (pair.stand() == null) return false;
        var player = minecraft.player;
        var velocity = player.getDeltaMovement();
        return dev.stowling.automation.StandingRange.settled(PackingStandSearch.bounds(pair.stand(), 0, 0),
                player.getX(), player.getY(), player.getZ(), player.onGround(), velocity.x, velocity.z);
    }

    boolean stillValid(Candidate candidate) {
        var hazards = constraints.avoidDroppedItems() ? MinecraftPickupSafety.hazards(minecraft.player, candidate.site())
                : List.<AABB>of();
        return problem(candidate.site(), hazards) == null && (candidate.stand() == null
                || standAllowed(candidate.site(), candidate.stand(), hazards));
    }

    private String problem(BlockPosition site, List<AABB> hazards) {
        if (excluded.contains(site) || excluded.contains(site.offset(0, 1, 0))) return "禁放或预留";
        String issue = MinecraftShulkerAction.siteProblem(minecraft, pos(site), constraints.avoidEntities());
        if (issue != null) return issue;
        return MinecraftPickupSafety.safePackingSite(site, hazards) ? null : "附近有掉落物";
    }

    private boolean ordinaryStand(BlockPosition stand) {
        var pos = pos(stand);
        var level = minecraft.level;
        return !excluded.contains(stand) && level.hasChunkAt(pos) && level.hasChunkAt(pos.below())
                && level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()
                && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()
                && level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP);
    }

    private boolean standAllowed(BlockPosition site, BlockPosition stand, List<AABB> hazards) {
        return !excluded.contains(stand) && MinecraftShulkerAction.canStandForRecovery(minecraft,
                MinecraftShulkerAction.miningArea(site), stand, hazards);
    }

    private static BlockPos pos(BlockPosition p) { return new BlockPos(p.x(), p.y(), p.z()); }
    private double playerDistance(BlockPosition p) {
        return minecraft.player.distanceToSqr(p.x() + .5, p.y(), p.z() + .5);
    }

    private double score(BlockPosition p) {
        var a = constraints.anchor();
        double dx = (double)p.x() - a.x(), dy = (double)p.y() - a.y(), dz = (double)p.z() - a.z();
        double distance = dx * dx + dy * dy + dz * dz;
        return constraints.siteScoreOrder() == SiteScoreOrder.NEAREST_ANCHOR ? distance : distance + playerDistance(p);
    }
}
