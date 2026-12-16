package dev.stowling.navigation;

import baritone.api.IBaritone;
import baritone.api.IBaritoneProvider;
import baritone.api.behavior.IPathingBehavior;
import baritone.api.event.events.SprintStateEvent;
import baritone.api.event.events.TickEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.pathing.goals.GoalComposite;
import dev.stowling.domain.BlockPosition;
import dev.stowling.automation.StandingRange;
import dev.stowling.client.automation.MinecraftPickupSafety;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.TaskTrace;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;

public final class BaritoneNavigationService implements NavigationService {
    private final IBaritoneProvider provider;
    private final RouteRecovery recovery = new RouteRecovery();
    private Goal activeGoal;
    private Set<BlockPos> surfaces = Set.of();

    public BaritoneNavigationService(IBaritoneProvider provider) {
        this.provider = Objects.requireNonNull(provider, "provider");
        var baritone = primaryBaritone();
        // Baritone has set this tick's movement keys, but the player hasn't consumed them yet.
        baritone.getGameEventHandler().registerEventListener(new AbstractGameEventListener() {
            private boolean walking;

            @Override
            public void onTick(TickEvent event) {
                walking = false;
                if (activeGoal != null && event.getType() == TickEvent.Type.IN
                        && baritone.getPathingBehavior().getGoal() == activeGoal) {
                    StairWalk.suppressJump(baritone);
                    walking = ArrivalWalk.slowDown(baritone, activeGoal);
                }
            }

            @Override
            public void onPlayerSprintState(SprintStateEvent event) {
                if (walking && activeGoal != null
                        && baritone.getPathingBehavior().getGoal() == activeGoal) {
                    event.setState(false);
                }
            }
        });
    }

    @Override
    public Motion motion() {
        var player = primaryBaritone().getPlayerContext().player();
        if (player == null || !player.onGround()) {
            return Motion.AIRBORNE;
        }
        var velocity = player.getDeltaMovement();
        return StandingRange.stopped(velocity.x, velocity.z) ? Motion.STOPPED : Motion.MOVING;
    }

    @Override
    public void navigateTo(BlockPosition target) {
        navigateToWithinRadius(target, 0);
    }

    @Override
    public void navigateToWithinRadius(BlockPosition target, int radius) {
        Objects.requireNonNull(target, "target");
        if (radius < 0) {
            throw new IllegalArgumentException("radius must not be negative");
        }
        startGoal(
                coordinateGoal(target, radius)
        );
    }

    @Override
    public void navigateToHorizontal(BlockPosition target) {
        startGoal(
                new GoalXZ(target.x(), target.z()));
    }

    @Override
    public void navigateToNear(BlockPosition target, int radius) {
        Objects.requireNonNull(target, "target");
        if (radius < 0) {
            throw new IllegalArgumentException("radius must not be negative");
        }
        startGoal(
                nearContainerGoal(target, nearGoalRadius(radius))
        );
    }

    @Override
    public boolean isWithinInteractionRange(BlockPosition target) {
        return isWithinInteractionRange(target, true);
    }

    @Override
    public boolean isWithinInteractionRange(BlockPosition target, boolean avoidPickups) {
        Objects.requireNonNull(target, "target");
        LocalPlayer player = primaryBaritone().getPlayerContext().player();
        boolean inRange = player != null && player.isWithinBlockInteractionRange(
                new BlockPos(target.x(), target.y(), target.z()),
                0.0D
        ) && (!avoidPickups || MinecraftPickupSafety.safe(player.getBoundingBox(),
                MinecraftPickupSafety.hazards(player, target)));
        if (TaskTrace.active()) {
            TaskTrace.event("DECISION", "navigation.reach", "target=" + target
                    + "; player=" + playerPosition(player) + "; reach="
                    + (player == null ? 0 : player.blockInteractionRange())
                    + "; avoidPickups=" + avoidPickups + "; inRange=" + inRange
                    + "; pathActive=" + isNavigatingOrCalculating());
        }
        return inRange;
    }

    @Override
    public boolean navigateToInteractionRange(BlockPosition target, AreaBounds standingArea,
            Set<BlockPosition> rejectedStances) {
        return navigateToInteractionRange(target, standingArea, rejectedStances, true);
    }

    @Override
    public boolean navigateToInteractionRange(BlockPosition target, AreaBounds standingArea,
            Set<BlockPosition> rejectedStances, boolean avoidPickups) {
        IBaritone baritone = primaryBaritone();
        LocalPlayer player = baritone.getPlayerContext().player();
        if (player == null) {
            return false;
        }
        Optional<Goal> goal;
        if (avoidPickups) {
            var hazards = MinecraftPickupSafety.hazards(player, target);
            goal = interactionGoal(target, standingArea, player.blockInteractionRange(),
                    player.getEyeHeight(), rejectedStances, feet -> MinecraftPickupSafety.safe(
                            MinecraftPickupSafety.bodyAt(player, feet), hazards));
        } else {
            goal = interactionGoal(target, standingArea, player.blockInteractionRange(),
                    player.getEyeHeight(), rejectedStances);
        }
        TaskTrace.event("DECISION", "navigation.path.start", "target=" + target
                + "; player=" + playerPosition(player) + "; standingArea=" + standingArea
                + "; avoidPickups=" + avoidPickups + "; goalAvailable=" + goal.isPresent()
                + "; rejectedStances=" + rejectedStances);
        goal.ifPresent(this::startGoal);
        return goal.isPresent();
    }

    @Override
    public boolean navigateToTightInteractionRange(BlockPosition target, AreaBounds standingArea,
            Set<BlockPosition> rejectedStances, boolean avoidPickups) {
        IBaritone baritone = primaryBaritone();
        LocalPlayer player = baritone.getPlayerContext().player();
        if (player == null) {
            return false;
        }
        Predicate<BlockPosition> safeStance;
        if (avoidPickups) {
            var hazards = MinecraftPickupSafety.hazards(player, target);
            safeStance = feet -> MinecraftPickupSafety.safe(
                    MinecraftPickupSafety.bodyAt(player, feet), hazards);
        } else {
            safeStance = feet -> true;
        }
        Optional<Goal> strictGoal = strictInteractionGoal(target, standingArea,
                player.blockInteractionRange(), player.getEyeHeight(), rejectedStances, safeStance);
        Optional<Goal> goal = strictGoal.isPresent() ? strictGoal
                : interactionGoal(target, standingArea, player.blockInteractionRange(),
                        player.getEyeHeight(), rejectedStances, safeStance);
        TaskTrace.event("DECISION", "navigation.path.start", "target=" + target
                + "; player=" + playerPosition(player) + "; standingArea=" + standingArea
                + "; avoidPickups=" + avoidPickups + "; tightApproach=true"
                + "; strictGoal=" + strictGoal.isPresent() + "; goalAvailable=" + goal.isPresent()
                + "; rejectedStances=" + rejectedStances);
        goal.ifPresent(this::startGoal);
        return goal.isPresent();
    }

    @Override
    public Optional<BlockPosition> interactionFeet() {
        var context = primaryBaritone().getPlayerContext();
        if (context.player() == null) {
            return Optional.empty();
        }
        BlockPos feet = context.playerFeet();
        return Optional.of(new BlockPosition(feet.getX(), feet.getY(), feet.getZ()));
    }

    @Override
    public boolean isWithinStandingRange(AreaBounds area) {
        LocalPlayer player = primaryBaritone().getPlayerContext().player();
        if (player == null) return false;
        boolean inside = StandingRange.contains(area, player.getX(), player.getY(), player.getZ());
        TaskTrace.event("DECISION", "navigation.standingRange", "standingArea=" + area
                + "; player=" + playerPosition(player) + "; grounded=" + player.onGround()
                + "; settled=" + (inside && motion() == Motion.STOPPED));
        return inside;
    }

    @Override
    public boolean navigateToStandingRange(BlockPosition target, AreaBounds area,
            Set<BlockPosition> rejectedStances, boolean avoidPickups) {
        IBaritone baritone = primaryBaritone();
        LocalPlayer player = baritone.getPlayerContext().player();
        if (player == null) return false;
        List<AABB> hazards = avoidPickups
                ? MinecraftPickupSafety.hazards(player, target) : List.of();
        Optional<Goal> goal = standingRangeGoal(target, area, player.blockInteractionRange(),
                player.getEyeHeight(), rejectedStances, feet -> !avoidPickups
                        || MinecraftPickupSafety.safe(MinecraftPickupSafety.bodyAt(player, feet),
                                hazards));
        TaskTrace.event("DECISION", "navigation.standingRange.path", "target=" + target
                + "; standingArea=" + area + "; goalAvailable=" + goal.isPresent());
        goal.ifPresent(this::startGoal);
        return goal.isPresent();
    }

    static Optional<Goal> standingRangeGoal(BlockPosition target, AreaBounds area, double reach,
            double eyeHeight, Set<BlockPosition> rejectedStances,
            Predicate<BlockPosition> safeStance) {
        long margin = (long) Math.ceil(reach + eyeHeight + 1);
        List<Goal> goals = new ArrayList<>();
        for (long x = Math.max(area.minX(), (long) target.x() - margin);
                x <= Math.min(area.maxX(), (long) target.x() + margin); x++) {
            for (long z = Math.max(area.minZ(), (long) target.z() - margin);
                    z <= Math.min(area.maxZ(), (long) target.z() + margin); z++) {
                double closestEyeY = Math.clamp(target.y() + 0.5,
                        StandingRange.minFeetY(area) + eyeHeight,
                        StandingRange.maxFeetY(area) + eyeHeight);
                if (!withinReach(target, x + 0.5, closestEyeY, z + 0.5, reach)) continue;
                // Baritone's integer feet may be in the support block for low surfaces.
                for (long y = Math.max((long) area.minY() - 1, (long) target.y() - margin);
                        y <= Math.min(area.maxY(), (long) target.y() + margin); y++) {
                    if (y < Integer.MIN_VALUE || y > Integer.MAX_VALUE) continue;
                    var feet = new BlockPosition((int) x, (int) y, (int) z);
                    if (!rejectedStances.contains(feet) && safeStance.test(feet)) {
                        goals.add(new GoalBlock(feet.x(), feet.y(), feet.z()));
                    }
                }
            }
        }
        return goals.isEmpty() ? Optional.empty()
                : Optional.of(new GoalComposite(goals.toArray(Goal[]::new)));
    }

    static Optional<Goal> interactionGoal(
            BlockPosition target,
            AreaBounds area,
            double reach,
            double eyeHeight,
            Set<BlockPosition> rejectedStances
    ) {
        return interactionGoal(target, area, reach, eyeHeight, rejectedStances, feet -> true);
    }

    static Optional<Goal> interactionGoal(
            BlockPosition target, AreaBounds area, double reach, double eyeHeight,
            Set<BlockPosition> rejectedStances, Predicate<BlockPosition> safeStance
    ) {
        if (area == null) {
            area = new AreaBounds(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
                    Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
        }
        long margin = (long) Math.ceil(reach + eyeHeight + 1);
        List<Goal> goals = new ArrayList<>();
        for (long x = Math.max(area.minX(), (long) target.x() - margin);
                x <= Math.min(area.maxX(), (long) target.x() + margin); x++) {
            for (long y = Math.max(area.minY(), (long) target.y() - margin);
                    y <= Math.min(area.maxY(), (long) target.y() + margin); y++) {
                for (long z = Math.max(area.minZ(), (long) target.z() - margin);
                        z <= Math.min(area.maxZ(), (long) target.z() + margin); z++) {
                    // Half-block support is possible on stairs; verify actual reach on arrival.
                    if (withinReach(target, x + 0.5, y + eyeHeight, z + 0.5, reach)
                            || withinReach(target, x + 0.5, y + eyeHeight + 0.5,
                                    z + 0.5, reach)) {
                        BlockPosition stance = new BlockPosition((int) x, (int) y, (int) z);
                        if (!rejectedStances.contains(stance) && safeStance.test(stance)) {
                            goals.add(new GoalBlock(stance.x(), stance.y(), stance.z()));
                        }
                    }
                }
            }
        }
        return goals.isEmpty() ? Optional.empty()
                : Optional.of(new GoalComposite(goals.toArray(Goal[]::new)));
    }

    static Optional<Goal> strictInteractionGoal(
            BlockPosition target, AreaBounds area, double reach, double eyeHeight,
            Set<BlockPosition> rejectedStances, Predicate<BlockPosition> safeStance
    ) {
        if (area == null) {
            area = new AreaBounds(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
                    Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
        }
        long margin = (long) Math.ceil(reach + eyeHeight + 1);
        List<Goal> goals = new ArrayList<>();
        for (long x = Math.max(area.minX(), (long) target.x() - margin);
                x <= Math.min(area.maxX(), (long) target.x() + margin); x++) {
            for (long y = Math.max(area.minY(), (long) target.y() - margin);
                    y <= Math.min(area.maxY(), (long) target.y() + margin); y++) {
                for (long z = Math.max(area.minZ(), (long) target.z() - margin);
                        z <= Math.min(area.maxZ(), (long) target.z() + margin); z++) {
                    if (withinFullBlockReach(target, x, y, z, eyeHeight, reach)) {
                        BlockPosition stance = new BlockPosition((int) x, (int) y, (int) z);
                        if (!rejectedStances.contains(stance) && safeStance.test(stance)) {
                            goals.add(new GoalBlock(stance.x(), stance.y(), stance.z()));
                        }
                    }
                }
            }
        }
        return goals.isEmpty() ? Optional.empty()
                : Optional.of(new GoalComposite(goals.toArray(Goal[]::new)));
    }

    private static boolean withinFullBlockReach(
            BlockPosition target, long x, long y, long z, double eyeHeight, double reach
    ) {
        double dx = Math.abs((double) x - target.x());
        double eyeY = y + eyeHeight;
        double dy = Math.max(Math.max(target.y() - eyeY, 0), eyeY - (target.y() + 1.0));
        double dz = Math.abs((double) z - target.z());
        return dx * dx + dy * dy + dz * dz < reach * reach;
    }

    private static boolean withinReach(
            BlockPosition target, double x, double y, double z, double reach
    ) {
        double dx = Math.max(Math.max(target.x() - x, 0), x - (target.x() + 1.0));
        double dy = Math.max(Math.max(target.y() - y, 0), y - (target.y() + 1.0));
        double dz = Math.max(Math.max(target.z() - z, 0), z - (target.z() + 1.0));
        return dx * dx + dy * dy + dz * dz < reach * reach;
    }

    @Override
    public int nearGoalRadius(int requestedRadius) {
        LocalPlayer player = primaryBaritone().getPlayerContext().player();
        return player == null
                ? requestedRadius
                : nearGoalRadius(requestedRadius, player.blockInteractionRange());
    }

    private void startGoal(Goal goal) {
        var baritone = primaryBaritone();
        recovery.reset();
        activeGoal = goal;
        surfaces = ShulkerWalkSurface.capture(baritone.getPlayerContext().player());
        ShulkerWalkSurface.publish(surfaces);
        baritone.getCustomGoalProcess().setGoalAndPath(goal);
    }

    @Override
    public RouteUpdate refreshRoute() {
        if (activeGoal == null) return RouteUpdate.UNCHANGED;
        var baritone = primaryBaritone();
        var player = baritone.getPlayerContext().player();
        if (player == null) return RouteUpdate.FAILED;
        var pathing = baritone.getPathingBehavior();
        var current = pathing.getCurrent();
        var action = recovery.update(player.tickCount, player.position(), current != null
                || pathing.isPathing(),
                player.onGround() || player.onClimbable() || player.isInWater(),
                () -> recoveryStep(player, recovery.previousStep()));
        if (action != RouteRecovery.Action.CONTINUE) {
            TaskTrace.event("DECISION", "navigation.recovery", "action=" + action
                    + "; attempt=" + recovery.attempts() + "; player=" + playerPosition(player)
                    + "; step=" + recovery.step());
            if (action == RouteRecovery.Action.FAIL) return RouteUpdate.FAILED;
        }
        var latest = ShulkerWalkSurface.capture(player);
        boolean reroute = action != RouteRecovery.Action.CONTINUE;
        if (!surfaces.equals(latest)) {
            var previous = surfaces;
            surfaces = latest;
            ShulkerWalkSurface.publish(latest);
            reroute |= current == null || current.getPath().positions().stream()
                    .skip(current.getPosition()).map(BlockPos::below)
                    .anyMatch(p -> previous.contains(p) && !latest.contains(p));
        }
        if (!reroute) return RouteUpdate.UNCHANGED;
        var step = recovery.step();
        pathing.cancelEverything();
        baritone.getCustomGoalProcess().setGoalAndPath(step == null
                ? activeGoal : new GoalBlock(step.x(), step.y(), step.z()));
        return RouteUpdate.RESTARTED;
    }

    private static Optional<BlockPosition> recoveryStep(LocalPlayer player, BlockPosition previous) {
        var level = player.level();
        var origin = player.blockPosition();
        var hazards = MinecraftPickupSafety.hazards(player,
                new BlockPosition(origin.getX(), origin.getY(), origin.getZ()));
        return selectStep(origin, player.getDirection(), player.onGround(), previous, feet -> {
            var pos = new BlockPos(feet.x(), feet.y(), feet.z());
            if (!level.hasChunkAt(pos) || !level.getBlockState(pos).isAir()
                    || !level.getBlockState(pos.above()).isAir()) {
                return false;
            }
            var floor = pos.below();
            var state = level.getBlockState(floor);
            if (!state.isFaceSturdy(level, floor, Direction.UP)
                    || state.is(Blocks.MAGMA_BLOCK) || !state.getFluidState().isEmpty()) {
                return false;
            }
            AABB body = MinecraftPickupSafety.bodyAt(player, feet);
            return level.noCollision(player, body) && MinecraftPickupSafety.safe(body, hazards);
        });
    }

    static Optional<BlockPosition> selectStep(BlockPos origin, Direction facing, boolean grounded,
            BlockPosition previous, Predicate<BlockPosition> safe) {
        // A poll can catch the player near the top of a jump. Look down for the landing.
        int depth = grounded ? 0 : 2;
        for (var direction : List.of(facing.getOpposite(), facing.getClockWise(),
                facing.getCounterClockWise())) {
            for (int dy = 0; dy <= depth; dy++) {
                var pos = origin.relative(direction).below(dy);
                var feet = new BlockPosition(pos.getX(), pos.getY(), pos.getZ());
                if (!feet.equals(previous) && safe.test(feet)) {
                    return Optional.of(feet);
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public void cancel() {
        recovery.reset();
        activeGoal = null;
        surfaces = Set.of();
        ShulkerWalkSurface.publish(surfaces);
        if (TaskTrace.active()) {
            TaskTrace.event("CALL", "navigation.cancelEverything", "player="
                    + playerPosition(primaryBaritone().getPlayerContext().player())
                    + "; pathActive=" + isNavigatingOrCalculating(), 0, false);
        }
        primaryBaritone().getPathingBehavior().cancelEverything();
        if (TaskTrace.active()) {
            TaskTrace.event("RETURN", "navigation.cancelEverything",
                    "pathActive=" + isNavigatingOrCalculating(), 0, false);
        }
    }

    private static String playerPosition(LocalPlayer player) {
        return player == null ? "unavailable"
                : "(" + player.getX() + "," + player.getY() + "," + player.getZ() + ")";
    }

    @Override
    public boolean isNavigatingOrCalculating() {
        IPathingBehavior pathing = primaryBaritone().getPathingBehavior();
        return pathing.isPathing()
                || pathing.hasPath()
                || pathing.getInProgress().isPresent();
    }

    private IBaritone primaryBaritone() {
        return provider.getPrimaryBaritone();
    }

    static Goal coordinateGoal(BlockPosition target, int radius) {
        Objects.requireNonNull(target, "target");
        if (radius < 0) {
            throw new IllegalArgumentException("radius must not be negative");
        }
        BlockPos targetPos = new BlockPos(
                target.x(),
                target.y(),
                target.z()
        );
        if (radius == 0) {
            return new GoalBlock(targetPos);
        }
        return new GoalNear(targetPos, radius);
    }

    static Goal nearContainerGoal(
            BlockPosition target,
            int radius
    ) {
        BlockPos targetPos = new BlockPos(
                target.x(),
                target.y(),
                target.z()
        );
        // GoalNear accepts any reachable block in the interaction radius.
        return new GoalNear(targetPos, radius);
    }

    static int nearGoalRadius(
            int requestedRadius,
            double interactionRange
    ) {
        int safeRadius = Math.max(
                1,
                (int) Math.floor(interactionRange)
        );
        return Math.max(1, Math.min(requestedRadius, safeRadius));
    }
}
