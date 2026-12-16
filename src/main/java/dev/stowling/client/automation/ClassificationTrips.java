package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.backpack.BackpackModule;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner;
import dev.stowling.v2.runtime.modules.TransportPlanner;
import dev.stowling.v2.runtime.modules.TransportPlanner.Action;
import dev.stowling.v2.runtime.modules.TransportPlanner.Cargo;
import java.util.*;

/** Classification's view of confirmed stock. Only the offered action can own a receipt. */
final class ClassificationTrips {
    private final TransportPlanner transport = GlobalRoutePlanner.transport(List.of());
    private final Map<String, Cargo> previous = new LinkedHashMap<>();
    private Action offered;

    static BlockPosition stand(ContainerTarget target) {
        var area = target.standingArea();
        if (area == null) return target.position();
        return new BlockPosition((int) Math.floorDiv((long) area.minX() + area.maxX(), 2), area.minY(),
                (int) Math.floorDiv((long) area.minZ() + area.maxZ(), 2));
    }

    // Hide ineligible work (e.g. boxes awaiting unpacking) without losing trip and retry history.
    Action next(BlockPosition here, BackpackModule.Contents pack, Collection<Cargo> available) {
        var current = new LinkedHashMap<String, Cargo>();
        for (var item : available) current.put(item.id(), item);
        for (var old : previous.values()) {
            if (!current.containsKey(old.id())) {
                transport.update(new Cargo(old.id(), old.stackSize(), 0, Map.of(), old.destination(), null));
            }
        }
        previous.clear();
        previous.putAll(current);
        current.values().forEach(transport::update);
        var actions = transport.plan(here, pack.cargoFreeSlots(), pack.freeSlots()).actions();
        offered = actions.isEmpty() ? null : actions.getFirst();
        return offered;
    }

    void confirm(int count) {
        transport.report(offered, count > 0 ? GlobalRoutePlanner.Result.DONE
                : GlobalRoutePlanner.Result.NO_PROGRESS, count);
        offered = null;
    }

    void uncertain() {
        if (offered != null) transport.report(offered, GlobalRoutePlanner.Result.UNCONFIRMED, 0);
    }

    // A source may have multiple different boxes for the same material. Pick one visit,
    // then wait for the actual box and remaining capacity before requesting another.
    static ContainerTarget first(BlockPosition here, Collection<ContainerTarget> choices) {
        if (choices.size() <= 1) return choices.stream().findFirst().orElse(null);
        var planner = new GlobalRoutePlanner();
        var targets = new ArrayList<>(choices);
        for (int i = 0; i < targets.size(); i++) {
            planner.put(new GlobalRoutePlanner.Work(Integer.toString(i), stand(targets.get(i)),
                    GlobalRoutePlanner.Timing.DIRECT, 0, Set.of()));
        }
        var work = planner.plan(here, 0).stops().getFirst().work().getFirst();
        return targets.get(Integer.parseInt(work.id()));
    }
}
