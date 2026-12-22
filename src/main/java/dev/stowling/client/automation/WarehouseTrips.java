package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.backpack.BackpackModule;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TransportDispatch;
import dev.stowling.v2.runtime.modules.TransportPlanner;
import java.util.Collection;
import java.util.List;

/** Translate warehouse observations into route inputs. */
final class WarehouseTrips {
    private WarehouseTrips() {}

    static TransportPlanner.Space space(BackpackModule.Contents pack) {
        return new TransportPlanner.Space(pack.cargoFreeSlots(), pack.hotbarFreeSlots());
    }

    static BlockPosition stand(ContainerTarget target) {
        var area = target.standingArea();
        if (area == null) return target.position();
        return new BlockPosition((int) Math.floorDiv((long) area.minX() + area.maxX(), 2), area.minY(),
                (int) Math.floorDiv((long) area.minZ() + area.maxZ(), 2));
    }

    static ContainerTarget first(BlockPosition here, Collection<ContainerTarget> choices) {
        return TransportDispatch.firstBefore(here, List.copyOf(choices), WarehouseTrips::stand, List.of());
    }
}
