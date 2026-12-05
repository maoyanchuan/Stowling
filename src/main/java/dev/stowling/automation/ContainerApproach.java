package dev.stowling.automation;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;

public final class ContainerApproach implements MovementRequest {
    private final NavigationPort navigation;
    private final AreaBounds standingArea;
    private final Deque<BlockPosition> entrances;
    private final boolean multipleEntrances;
    private final boolean avoidPickups;
    private final boolean reusePosition;
    private final boolean classificationStanding;
    private final boolean tightApproach;
    private BlockPosition navigating;
    private BlockPosition reached;
    private ContainerTarget explicitTarget;

    public ContainerApproach(NavigationPort navigation, AreaBounds standingArea,
            Collection<BlockPosition> entrances) {
        this(navigation, standingArea, entrances, true);
    }

    public ContainerApproach(NavigationPort navigation, AreaBounds standingArea,
            Collection<BlockPosition> entrances, boolean avoidPickups) {
        this(navigation, standingArea, entrances, avoidPickups, false);
    }

    public ContainerApproach(NavigationPort navigation, AreaBounds standingArea,
            Collection<BlockPosition> entrances, boolean avoidPickups, boolean reusePosition) {
        this(navigation, standingArea, entrances, avoidPickups, reusePosition, false);
    }

    public ContainerApproach(NavigationPort navigation, AreaBounds standingArea,
            Collection<BlockPosition> entrances, boolean avoidPickups, boolean reusePosition,
            boolean classificationStanding) {
        this(navigation, standingArea, entrances, avoidPickups, reusePosition,
                classificationStanding, false);
    }

    public ContainerApproach(NavigationPort navigation, AreaBounds standingArea,
            Collection<BlockPosition> entrances, boolean avoidPickups, boolean reusePosition,
            boolean classificationStanding, boolean tightApproach) {
        this.navigation = navigation;
        this.standingArea = standingArea;
        this.entrances = new ArrayDeque<>(entrances);
        multipleEntrances = entrances.size() > 1;
        this.avoidPickups = avoidPickups;
        this.reusePosition = reusePosition;
        this.classificationStanding = classificationStanding && standingArea != null;
        this.tightApproach = tightApproach && standingArea == null;
    }

    public static boolean inPickupRange(NavigationPort navigation, ContainerTarget target) {
        return navigation.isWithinInteractionRange(target.position(), target.standingArea(), false);
    }

    public static ContainerApproach explicit(NavigationPort navigation, ContainerTarget target, boolean tightApproach) {
        ContainerApproach request = MovementRequest.toInteraction(navigation, target.entrances(),
                target.standingArea(), true, false, target.classificationStanding(), tightApproach);
        request.explicitTarget = target;
        return request;
    }

    /** Range shortcut used by the explicit navigation step, also after a failed approach. */
    private boolean arrivedAtSingleEntrance(ContainerTarget target) {
        if (target.partner() != null || !navigation.isWithinInteractionRange(target.position(),
                standingArea, avoidPickups, classificationStanding)) return false;
        cancel();
        reached = target.position();
        return true;
    }

    @Override
    public NavigationStatus tick() {
        reached = null;
        if (explicitTarget != null && arrivedAtSingleEntrance(explicitTarget)) return NavigationStatus.ARRIVED;
        NavigationStatus status = approach();
        if (status == NavigationStatus.FAILED && explicitTarget != null && arrivedAtSingleEntrance(explicitTarget)) {
            return NavigationStatus.ARRIVED;
        }
        return status;
    }

    private NavigationStatus approach() {
        if (reusePosition) {
            for (BlockPosition entrance : entrances) {
                if (navigation.isWithinInteractionRange(entrance, null, avoidPickups)) {
                    cancel();
                    reached = entrance;
                    return NavigationStatus.ARRIVED;
                }
            }
        }
        if (multipleEntrances) {
            for (BlockPosition entrance : entrances) {
                if (navigation.isWithinInteractionRange(entrance, standingArea, avoidPickups,
                        classificationStanding)) {
                    cancel();
                    reached = entrance;
                    return NavigationStatus.ARRIVED;
                }
            }
        }
        while (!entrances.isEmpty()) {
            BlockPosition entrance = entrances.getFirst();
            NavigationStatus status = navigating == null
                    ? navigation.startInteraction(entrance, standingArea, avoidPickups,
                            classificationStanding, tightApproach)
                    : navigation.status(entrance, null);
            if (status == NavigationStatus.NAVIGATING) {
                navigating = entrance;
                return status;
            }
            navigating = null;
            if (status == NavigationStatus.ARRIVED && (standingArea == null && !multipleEntrances
                    || navigation.isWithinInteractionRange(entrance, standingArea, avoidPickups,
                            classificationStanding))) {
                reached = entrance;
                return status;
            }
            entrances.removeFirst();
        }
        return NavigationStatus.FAILED;
    }

    public BlockPosition reached() {
        return reached;
    }

    public void cancel() {
        if (navigating != null) {
            navigation.cancel();
            navigating = null;
        }
    }
}
