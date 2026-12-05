package dev.stowling.automation;

import dev.stowling.domain.BlockPosition;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** One coordinate request. Updating the goal replaces the path and its retry budget. */
public final class CoordinateMovement implements MovementRequest {
    private enum Goal { EXACT, HORIZONTAL, RADIUS }

    private final NavigationPort navigation;
    private final Goal goal;
    private final int radius;
    private final int retryLimit;
    private final Duration retryDelay;
    private final Clock clock;
    private BlockPosition target;
    private boolean started;
    private Instant retryAt;
    private int retries;

    private CoordinateMovement(NavigationPort navigation, Goal goal, int radius,
            int retryLimit, Duration retryDelay, Clock clock) {
        this.navigation = navigation;
        this.goal = goal;
        this.radius = radius;
        this.retryLimit = retryLimit;
        this.retryDelay = retryDelay;
        this.clock = clock;
    }

    public static CoordinateMovement exact(NavigationPort navigation) {
        return tracking(navigation, 0, Duration.ZERO, Clock.systemUTC());
    }

    public static CoordinateMovement tracking(NavigationPort navigation, int retries,
            Duration delay, Clock clock) {
        return new CoordinateMovement(navigation, Goal.EXACT, 0, retries, delay, clock);
    }

    public static CoordinateMovement horizontal(NavigationPort navigation) {
        return new CoordinateMovement(navigation, Goal.HORIZONTAL, 0, 0, Duration.ZERO, Clock.systemUTC());
    }

    public static CoordinateMovement withinRadius(NavigationPort navigation, int radius) {
        return new CoordinateMovement(navigation, Goal.RADIUS, radius, 0, Duration.ZERO, Clock.systemUTC());
    }

    public NavigationStatus tick(BlockPosition next) {
        if (!next.equals(target)) {
            cancel();
            target = next;
        }
        return tick();
    }

    CoordinateMovement at(BlockPosition target) {
        this.target = target;
        return this;
    }

    @Override
    public NavigationStatus tick() {
        boolean start = !started;
        if (retryAt != null) {
            if (clock.instant().isBefore(retryAt)) return NavigationStatus.NAVIGATING;
            retryAt = null;
            start = true;
        }
        NavigationStatus status;
        if (start) {
            started = true;
            status = switch (goal) {
                case EXACT -> navigation.start(target);
                case HORIZONTAL -> navigation.startHorizontal(target);
                case RADIUS -> navigation.startWithinRadius(target, radius);
            };
        } else {
            status = goal == Goal.HORIZONTAL ? navigation.status(target) : navigation.status(target, radius);
        }
        if (status == NavigationStatus.FAILED && retries < retryLimit) {
            navigation.cancel();
            retries++;
            retryAt = clock.instant().plus(retryDelay);
            return NavigationStatus.NAVIGATING;
        }
        return status;
    }

    @Override
    public void cancel() {
        if (started) navigation.cancel();
        started = false;
        retries = 0;
        retryAt = null;
    }
}
