package dev.stowling.client.interaction;

import dev.stowling.Stowling;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.WorldObservation;
import dev.stowling.automation.WorldObserver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.navigation.NavigationService;
import dev.stowling.schedule.StopOutcome;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.TaskTrace;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

public final class BaritoneAutomationNavigation implements NavigationPort {
    private static final int DEFAULT_COORDINATE_RADIUS = 0;
    private static final int PATH_STARTUP_GRACE_TICKS = 20;
    private static final int NEAR_PATH_RETRIES = 2;
    private static final int NEAR_RETRY_DELAY_TICKS = 20;

    private final NavigationService navigationService;
    private final WorldObserver worldObserver;
    private final Set<BlockPosition> rejectedStances = new HashSet<>();
    private boolean active;
    private boolean nearNavigation;
    private boolean horizontalNavigation;
    private boolean pathObserved;
    private int coordinateRadius = DEFAULT_COORDINATE_RADIUS;
    private int missingPathTicks;
    private int nearPathRetries;
    private Integer nearRadius;
    private int retryDelayTicks;
    private boolean stopRequested;
    private AreaBounds standingArea;
    private boolean avoidPickups = true;
    private boolean classificationStanding;
    private boolean tightApproach;

    public BaritoneAutomationNavigation(
            NavigationService navigationService,
            WorldObserver worldObserver
    ) {
        this.navigationService = Objects.requireNonNull(
                navigationService,
                "navigationService"
        );
        this.worldObserver = Objects.requireNonNull(worldObserver, "worldObserver");
    }

    @Override
    public NavigationStatus start(BlockPosition target) {
        Objects.requireNonNull(target, "target");
        coordinateRadius = DEFAULT_COORDINATE_RADIUS;
        nearNavigation = false;
        standingArea = null;
        classificationStanding = false;
        tightApproach = false;
        nearPathRetries = 0;
        retryDelayTicks = 0;
        prepareNavigation();
        navigationService.navigateTo(target);
        return NavigationStatus.NAVIGATING;
    }

    @Override
    public NavigationStatus startHorizontal(BlockPosition target) {
        Objects.requireNonNull(target, "target");
        coordinateRadius = DEFAULT_COORDINATE_RADIUS;
        nearNavigation = false;
        standingArea = null;
        classificationStanding = false;
        tightApproach = false;
        nearPathRetries = 0;
        retryDelayTicks = 0;
        prepareNavigation();
        horizontalNavigation = true;
        navigationService.navigateToHorizontal(target);
        return NavigationStatus.NAVIGATING;
    }

    @Override
    public NavigationStatus startWithinRadius(BlockPosition target, int radius) {
        Objects.requireNonNull(target, "target");
        if (radius < 0) {
            throw new IllegalArgumentException("radius must not be negative");
        }
        coordinateRadius = radius;
        nearNavigation = false;
        standingArea = null;
        classificationStanding = false;
        tightApproach = false;
        nearPathRetries = 0;
        retryDelayTicks = 0;
        prepareNavigation();
        navigationService.navigateToWithinRadius(target, radius);
        return NavigationStatus.NAVIGATING;
    }

    @Override
    public NavigationStatus startNear(BlockPosition target, int radius) {
        if (radius < 0) {
            throw new IllegalArgumentException("radius must not be negative");
        }
        avoidPickups = true;
        return beginNear(target, radius, null);
    }

    @Override
    public NavigationStatus startInteraction(BlockPosition target, AreaBounds standingArea) {
        return startInteraction(target, standingArea, true);
    }

    @Override
    public NavigationStatus startInteraction(BlockPosition target, AreaBounds standingArea,
            boolean avoidPickups) {
        return startInteraction(target, standingArea, avoidPickups, false);
    }

    @Override
    public NavigationStatus startInteraction(BlockPosition target, AreaBounds standingArea,
            boolean avoidPickups, boolean classificationStanding) {
        return startInteraction(target, standingArea, avoidPickups, classificationStanding, false);
    }

    @Override
    public NavigationStatus startInteraction(BlockPosition target, AreaBounds standingArea,
            boolean avoidPickups, boolean classificationStanding, boolean tightApproach) {
        boolean inRange = isWithinInteractionRange(target, standingArea, avoidPickups,
                classificationStanding);
        TaskTrace.event("DECISION", "navigation.interaction", "target=" + target
                + "; standingArea=" + standingArea + "; avoidPickups=" + avoidPickups
                + "; tightApproach=" + (tightApproach && standingArea == null
                        && !classificationStanding)
                + "; inRange=" + inRange + "; active=" + active
                + "; action=" + (inRange ? "arrive" : "start-path"));
        if (inRange) {
            return arrive();
        }
        this.avoidPickups = avoidPickups;
        return beginNear(target, null, standingArea, classificationStanding, tightApproach);
    }

    private NavigationStatus beginNear(BlockPosition target, Integer radius, AreaBounds area) {
        return beginNear(target, radius, area, false, false);
    }

    private NavigationStatus beginNear(BlockPosition target, Integer radius, AreaBounds area,
            boolean classificationStanding, boolean tightApproach) {
        Objects.requireNonNull(target, "target");
        nearNavigation = true;
        standingArea = area;
        this.classificationStanding = classificationStanding && area != null;
        this.tightApproach = tightApproach && area == null && !this.classificationStanding;
        nearPathRetries = 0;
        nearRadius = radius;
        retryDelayTicks = 0;
        rejectedStances.clear();
        prepareNavigation();
        return navigateNear(target, radius);
    }

    private NavigationStatus navigateNear(BlockPosition target, Integer radius) {
        if (nearRadius == null) {
            if (classificationStanding) {
                if (!navigationService.navigateToStandingRange(target, standingArea,
                        rejectedStances, avoidPickups)) return failNavigation();
                return NavigationStatus.NAVIGATING;
            }
            navigationService.interactionFeet().ifPresent(rejectedStances::add);
            boolean started = tightApproach && nearPathRetries == 0
                    ? navigationService.navigateToTightInteractionRange(target, standingArea,
                            rejectedStances, avoidPickups)
                    : navigationService.navigateToInteractionRange(target, standingArea,
                            rejectedStances, avoidPickups);
            if (!started) {
                return failNavigation();
            }
        } else {
            navigationService.navigateToNear(target, radius == null ? nearRadius : radius);
        }
        return NavigationStatus.NAVIGATING;
    }

    private void prepareNavigation() {
        horizontalNavigation = false;
        active = true;
        pathObserved = false;
        missingPathTicks = 0;
    }

    @Override
    public NavigationStatus status(BlockPosition target) {
        return status(target, null);
    }

    @Override
    public NavigationStatus status(BlockPosition target, Integer radius) {
        Objects.requireNonNull(target, "target");
        WorldObservation world = worldObserver.observeWorld();
        if (!world.connected() || !world.alive() || world.playerPosition().isEmpty()) {
            return NavigationStatus.FAILED;
        }
        if (nearNavigation
                && isWithinInteractionRange(target, standingArea, avoidPickups,
                        classificationStanding)) {
            return arrive();
        }
        BlockPosition current = world.playerPosition().orElseThrow();
        double deltaX = current.x() - target.x();
        double deltaY = horizontalNavigation ? 0 : current.y() - target.y();
        double deltaZ = current.z() - target.z();
        double distanceSquared = deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ;
        int targetRadius = radius == null ? coordinateRadius : radius;
        if (!nearNavigation && distanceSquared <= arrivalDistanceSquared(targetRadius)) {
            return arrive();
        }
        if (!active) {
            return NavigationStatus.FAILED;
        }
        if (retryDelayTicks > 0) {
            retryDelayTicks--;
            if (retryDelayTicks == 0) {
                return navigateNear(target, radius);
            }
            return NavigationStatus.NAVIGATING;
        }
        if (navigationService.isNavigatingOrCalculating()) {
            pathObserved = true;
            missingPathTicks = 0;
            return NavigationStatus.NAVIGATING;
        }
        missingPathTicks++;
        if (pathObserved || missingPathTicks >= PATH_STARTUP_GRACE_TICKS) {
            return retryNearOrFail(target, current);
        }
        return NavigationStatus.NAVIGATING;
    }

    private NavigationStatus arrive() {
        TaskTrace.event("DECISION", "navigation.arrive", "active=" + active
                + "; cancelIssued=" + active);
        if (active) {
            active = false;
            navigationService.cancel();
        }
        nearNavigation = false;
        tightApproach = false;
        nearPathRetries = 0;
        retryDelayTicks = 0;
        return NavigationStatus.ARRIVED;
    }

    @Override
    public boolean isInDimension(String dimension) {
        Objects.requireNonNull(dimension, "dimension");
        WorldObservation world = worldObserver.observeWorld();
        return world.connected() && dimension.equals(world.dimension());
    }

    @Override
    public boolean isWithinInteractionRange(BlockPosition target) {
        Objects.requireNonNull(target, "target");
        return navigationService.isWithinInteractionRange(target);
    }

    @Override
    public boolean isWithinInteractionRange(BlockPosition target, AreaBounds area) {
        return isWithinInteractionRange(target, area, true);
    }

    @Override
    public boolean isWithinInteractionRange(BlockPosition target, AreaBounds area,
            boolean avoidPickups) {
        if (area != null) {
            var position = worldObserver.observeWorld().playerPosition();
            boolean inside = position.filter(area::contains).isPresent();
            TaskTrace.event("DECISION", "navigation.standingArea", "player="
                    + position.orElse(null) + "; standingArea=" + area + "; inside=" + inside);
            if (!inside) return false;
        }
        return navigationService.isWithinInteractionRange(target, avoidPickups);
    }

    @Override
    public boolean isWithinInteractionRange(BlockPosition target, AreaBounds area,
            boolean avoidPickups, boolean classificationStanding) {
        if (!classificationStanding || area == null) {
            return isWithinInteractionRange(target, area, avoidPickups);
        }
        return navigationService.isWithinStandingRange(area)
                && navigationService.isWithinInteractionRange(target, avoidPickups);
    }

    private static double arrivalDistanceSquared(int radius) {
        return (double) radius * radius;
    }

    @Override
    public void cancel() {
        if (active || navigationService.isNavigatingOrCalculating()) {
            active = false;
            navigationService.cancel();
        }
        pathObserved = false;
        missingPathTicks = 0;
        nearNavigation = false;
        standingArea = null;
        classificationStanding = false;
        tightApproach = false;
        nearPathRetries = 0;
        retryDelayTicks = 0;
    }

    @Override
    public StopOutcome requestStop() {
        stopRequested = true;
        cancel();
        return pollStop();
    }

    @Override
    public StopOutcome pollStop() {
        if (!stopRequested) {
            return StopOutcome.CLEAN;
        }
        if (navigationService.isNavigatingOrCalculating()) {
            return StopOutcome.PENDING;
        }
        stopRequested = false;
        return StopOutcome.CLEAN;
    }

    private NavigationStatus retryNearOrFail(BlockPosition target, BlockPosition current) {
        if (nearNavigation && nearPathRetries < NEAR_PATH_RETRIES) {
            nearPathRetries++;
            Stowling.LOGGER.warn(
                    "Near navigation failed; retrying {} of {} from {} to {}",
                    nearPathRetries,
                    NEAR_PATH_RETRIES,
                    current,
                    target
            );
            prepareNavigation();
            retryDelayTicks = NEAR_RETRY_DELAY_TICKS;
            return NavigationStatus.NAVIGATING;
        }
        return failNavigation();
    }

    private NavigationStatus failNavigation() {
        active = false;
        nearNavigation = false;
        tightApproach = false;
        nearPathRetries = 0;
        retryDelayTicks = 0;
        navigationService.cancel();
        return NavigationStatus.FAILED;
    }
}
