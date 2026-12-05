package dev.stowling.automation;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.Collection;

/** A coordinate or interaction goal owned by one action and advanced on the client tick. */
public sealed interface MovementRequest permits CoordinateMovement, ContainerApproach {
    NavigationStatus tick();
    void cancel();

    static CoordinateMovement toCoordinate(NavigationPort navigation, BlockPosition position) {
        return CoordinateMovement.exact(navigation).at(position);
    }

    static MovementRequest toStandingCoordinate(NavigationPort navigation, BlockPosition feet,
            BlockPosition interactionTarget) {
        AreaBounds cell = new AreaBounds(feet.x(), feet.y(), feet.z(), feet.x(), feet.y(), feet.z());
        return toInteraction(navigation, java.util.List.of(interactionTarget), cell, true, false, true, false);
    }

    static ContainerApproach toInteraction(NavigationPort navigation, Collection<BlockPosition> entrances,
            AreaBounds standingArea, boolean avoidPickups, boolean reusePosition,
            boolean classificationStanding, boolean tightApproach) {
        return new ContainerApproach(navigation, standingArea, entrances, avoidPickups, reusePosition,
                classificationStanding, tightApproach);
    }
}
