package dev.stowling.automation;

import dev.stowling.domain.BlockPosition;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.ArrayList;
import java.util.Comparator;

/** Coordinate movement among the allowed feet positions for one placement or recovery. */
public final class CoordinateStandRoute {
    private static final int RECOVERY_RETRIES = 2;
    private static final int RETRY_DELAY_TICKS = 20;
    private final CoordinateMovement movement;
    private final Set<BlockPosition> rejected = new HashSet<>();
    private BlockPosition current;
    private int nextAttempt;

    public CoordinateStandRoute(NavigationPort navigation) {
        movement = CoordinateMovement.withinRadius(navigation, 0);
    }

    /** Caller already checked whether the placement can be performed from here. */
    public NavigationStatus approachPlacement(BlockPosition site, BlockPosition player, Predicate<BlockPosition> canStand) {
        if (current != null) {
            if (movement.tick(current) == NavigationStatus.NAVIGATING) return NavigationStatus.NAVIGATING;
            reject();
        }
        List<BlockPosition> candidates = placementStances(site).stream()
                .filter(feet -> !rejected.contains(feet) && canStand.test(feet))
                .sorted(Comparator.comparingDouble(feet -> squaredDistance(feet, player))).toList();
        for (BlockPosition feet : candidates) {
            current = feet;
            if (movement.tick(feet) != NavigationStatus.FAILED) return NavigationStatus.NAVIGATING;
            reject();
        }
        return NavigationStatus.FAILED;
    }

    public static List<BlockPosition> placementStances(BlockPosition site) {
        List<BlockPosition> stances = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                for (int dy = -1; dy <= 1; dy++) {
                    stances.add(site.offset(dx, dy, dz));
                }
            }
        }
        return stances;
    }

    private static double squaredDistance(BlockPosition first, BlockPosition second) {
        double x = (double) first.x() - second.x();
        double y = (double) first.y() - second.y();
        double z = (double) first.z() - second.z();
        return x * x + y * y + z * z;
    }

    public NavigationStatus trackRecovery(BlockPosition site, BlockPosition drop, BlockPosition player,
            Predicate<BlockPosition> canStand, int minY, int maxY, int tick) {
        List<BlockPosition> supported = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 0; dy++) {
                    BlockPosition feet = drop.offset(dx, dy, dz);
                    if (!rejected.contains(feet) && canStand.test(feet)) supported.add(feet);
                }
            }
        }
        BlockPosition next = ContainerRecoveryPathPlan.select(site, drop, player, supported, minY, maxY)
                .orElse(null);
        if (next == null) {
            cancel();
            return NavigationStatus.NAVIGATING;
        }
        if (tick < nextAttempt) return NavigationStatus.NAVIGATING;
        current = next;
        NavigationStatus status = movement.tick(next);
        if (status == NavigationStatus.FAILED && rejected.size() < RECOVERY_RETRIES) {
            reject();
            nextAttempt = tick + RETRY_DELAY_TICKS;
            return NavigationStatus.NAVIGATING;
        }
        return status;
    }

    private void reject() {
        rejected.add(current);
        cancel();
    }

    public void cancel() {
        movement.cancel();
        current = null;
    }
}
