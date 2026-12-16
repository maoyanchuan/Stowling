package dev.stowling.client.interaction;

import dev.stowling.Stowling;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.WorldObservation;
import dev.stowling.automation.WorldObserver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.navigation.NavigationService;
import dev.stowling.navigation.NavigationService.Motion;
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
    private static final int MAX_SETTLE_POLLS = 40;
    private static final int MAX_CORRECTIONS = 2;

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
    private int settling;
    private int corrections;
    private boolean stopRequested;
    private AreaBounds standingArea;
    private boolean avoidPickups = true;
    private boolean classificationStanding;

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
        return beginNear(target, radius, null, false, false);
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
        boolean reachable = atInteractionPosition(target, standingArea, avoidPickups,
                classificationStanding);
        boolean inRange = reachable && navigationService.motion() == Motion.STOPPED;
        TaskTrace.event("DECISION", "navigation.interaction", "target=" + target
                + "; standingArea=" + standingArea + "; avoidPickups=" + avoidPickups
                + "; tightApproach=" + (standingArea == null)
                + "; inRange=" + inRange + "; active=" + active
                + "; action=" + (inRange ? "arrive" : reachable ? "settle" : "start-path"));
        if (inRange) {
            return arrive();
        }
        this.avoidPickups = avoidPickups;
        return beginNear(target, null, standingArea, classificationStanding, reachable);
    }

    private NavigationStatus beginNear(BlockPosition target, Integer radius, AreaBounds area,
            boolean classificationStanding, boolean alreadyInRange) {
        Objects.requireNonNull(target, "target");
        nearNavigation = true;
        standingArea = area;
        this.classificationStanding = classificationStanding && area != null;
        nearPathRetries = 0;
        nearRadius = radius;
        retryDelayTicks = 0;
        rejectedStances.clear();
        prepareNavigation();
        if (alreadyInRange) {
            return waitForStop(target);
        }
        return navigateNear(target, radius);
    }

    private NavigationStatus navigateNear(BlockPosition target, Integer radius) {
        if (nearRadius == null) {
            if (classificationStanding) {
                if (!navigationService.navigateToStandingRange(target, standingArea,
                        rejectedStances, avoidPickups)) return failNavigation(target, "没有可用的指定站位");
                return NavigationStatus.NAVIGATING;
            }
            if (standingArea == null || corrections == 0) {
                navigationService.interactionFeet().ifPresent(rejectedStances::add);
            }
            boolean started = standingArea == null && nearPathRetries == 0
                    ? navigationService.navigateToTightInteractionRange(target, standingArea,
                            rejectedStances, avoidPickups)
                    : navigationService.navigateToInteractionRange(target, standingArea,
                            rejectedStances, avoidPickups);
            if (!started) {
                return failNavigation(target, "找不到可交互的落脚点");
            }
        } else {
            navigationService.navigateToNear(target, radius == null ? nearRadius : radius);
        }
        return NavigationStatus.NAVIGATING;
    }

    private void prepareNavigation() {
        horizontalNavigation = false;
        active = true;
        settling = 0;
        corrections = 0;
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
            TaskTrace.event("CAUSE", "navigation.world", "目标=" + target + "，已连接=" + world.connected()
                    + "，存活=" + world.alive() + "，玩家位置=" + world.playerPosition());
            if (active) cancel();
            return NavigationStatus.FAILED;
        }
        BlockPosition current = world.playerPosition().orElseThrow();
        double deltaX = current.x() - target.x();
        double deltaY = horizontalNavigation ? 0 : current.y() - target.y();
        double deltaZ = current.z() - target.z();
        double distanceSquared = deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ;
        int targetRadius = radius == null ? coordinateRadius : radius;
        if (!active) {
            TaskTrace.event("CAUSE", "navigation.inactive", "寻路已停止，玩家=" + current + "，目标=" + target);
            return NavigationStatus.FAILED;
        }
        boolean reached = nearNavigation
                ? atInteractionPosition(target, standingArea, avoidPickups, classificationStanding)
                : distanceSquared <= arrivalDistanceSquared(targetRadius);
        Motion motion = navigationService.motion();
        if (motion == Motion.STOPPED) {
            if (reached) {
                return arrive();
            }
            if (settling > 0) {
                return realign(target, targetRadius);
            }
        } else if (settling > 0 || (reached && motion == Motion.MOVING)) {
            return waitForStop(target);
        }
        if (retryDelayTicks > 0) {
            retryDelayTicks--;
            if (retryDelayTicks == 0) {
                return navigateNear(target, radius);
            }
            return NavigationStatus.NAVIGATING;
        }
        var update = navigationService.refreshRoute();
        if (update == NavigationService.RouteUpdate.FAILED) {
            return failNavigation(target, "路线刷新或脱困失败");
        }
        if (update == NavigationService.RouteUpdate.RESTARTED) {
            pathObserved = false;
            missingPathTicks = 0;
            return NavigationStatus.NAVIGATING;
        }
        if (navigationService.isNavigatingOrCalculating()) {
            pathObserved = true;
            missingPathTicks = 0;
            return NavigationStatus.NAVIGATING;
        }
        // Path completion can precede landing or the end of a slide.
        if (motion != Motion.STOPPED && (reached || pathObserved)) {
            return waitForStop(target);
        }
        missingPathTicks++;
        if (pathObserved || missingPathTicks >= PATH_STARTUP_GRACE_TICKS) {
            return retryNearOrFail(target, current);
        }
        return NavigationStatus.NAVIGATING;
    }

    private NavigationStatus waitForStop(BlockPosition target) {
        if (settling++ == 0) {
            navigationService.cancel();
            TaskTrace.event("DECISION", "navigation.settle", "等待落地站稳，目标=" + target);
        }
        if (settling > MAX_SETTLE_POLLS) {
            return failNavigation(target, "未能落地站稳");
        }
        return NavigationStatus.NAVIGATING;
    }

    private NavigationStatus realign(BlockPosition target, int radius) {
        if (++corrections > MAX_CORRECTIONS) {
            return failNavigation(target, "停稳后仍未到位");
        }
        TaskTrace.event("DECISION", "navigation.realign", "停稳后重新靠近，目标=" + target
                + "，次数=" + corrections);
        settling = 0;
        retryDelayTicks = 0;
        pathObserved = false;
        missingPathTicks = 0;
        if (nearNavigation) {
            return navigateNear(target, nearRadius);
        }
        if (horizontalNavigation) {
            navigationService.navigateToHorizontal(target);
        } else if (radius == 0) {
            navigationService.navigateTo(target);
        } else {
            navigationService.navigateToWithinRadius(target, radius);
        }
        return NavigationStatus.NAVIGATING;
    }

    private NavigationStatus arrive() {
        boolean stopPath = active
                && (settling == 0 || navigationService.isNavigatingOrCalculating());
        TaskTrace.event("DECISION", "navigation.arrive", "active=" + active
                + "; cancelIssued=" + stopPath);
        active = false;
        settling = 0;
        if (stopPath) {
            navigationService.cancel();
        }
        nearNavigation = false;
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
        return navigationService.motion() == Motion.STOPPED
                && navigationService.isWithinInteractionRange(target);
    }

    @Override
    public boolean isWithinInteractionRange(BlockPosition target, AreaBounds area) {
        return isWithinInteractionRange(target, area, true);
    }

    @Override
    public boolean isWithinInteractionRange(BlockPosition target, AreaBounds area,
            boolean avoidPickups) {
        return isWithinInteractionRange(target, area, avoidPickups, false);
    }

    private boolean atInteractionPosition(BlockPosition target, AreaBounds area,
            boolean avoidPickups, boolean classificationStanding) {
        if (classificationStanding && area != null) {
            return navigationService.isWithinStandingRange(area)
                    && navigationService.isWithinInteractionRange(target, avoidPickups);
        }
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
        return navigationService.motion() == Motion.STOPPED
                && atInteractionPosition(target, area, avoidPickups, classificationStanding);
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
        settling = 0;
        missingPathTicks = 0;
        nearNavigation = false;
        standingArea = null;
        classificationStanding = false;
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
            TaskTrace.event("DECISION", "navigation.retry", (pathObserved ? "路线中断" : "寻路启动超时")
                    + "，重试=" + nearPathRetries + "/" + NEAR_PATH_RETRIES + "，玩家=" + current + "，目标=" + target);
            Stowling.LOGGER.warn(
                    "Near navigation failed; retrying {} of {} from {} to {}",
                    nearPathRetries,
                    NEAR_PATH_RETRIES,
                    current,
                    target
            );
            pathObserved = false;
            missingPathTicks = 0;
            retryDelayTicks = NEAR_RETRY_DELAY_TICKS;
            return NavigationStatus.NAVIGATING;
        }
        return failNavigation(target, pathObserved ? "路线中断，尚未到位" : "等待寻路启动超时");
    }

    private NavigationStatus failNavigation(BlockPosition target, String reason) {
        TaskTrace.event("CAUSE", "navigation.failed", reason + "，目标=" + target + "，指定站位=" + standingArea
                + "，已重试=" + nearPathRetries + "，已排除站位=" + rejectedStances.size(), 0, false);
        active = false;
        nearNavigation = false;
        nearPathRetries = 0;
        retryDelayTicks = 0;
        navigationService.cancel();
        return NavigationStatus.FAILED;
    }
}
