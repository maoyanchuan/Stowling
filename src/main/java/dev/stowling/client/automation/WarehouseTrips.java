package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.backpack.BackpackModule;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner;
import dev.stowling.v2.runtime.modules.TransportPlanner;
import dev.stowling.v2.runtime.modules.TransportPlanner.Action;
import dev.stowling.v2.runtime.modules.TransportPlanner.Cargo;
import java.util.*;

/** Transport view of confirmed stock. Only the offered action can own a receipt. */
final class WarehouseTrips {
    private final TransportPlanner transport = GlobalRoutePlanner.transport(List.of());
    private final Map<String, Cargo> previous = new LinkedHashMap<>();
    private Action offered;
    private List<Action> preview = List.of();

    // Coalesce stock from this physical opening, including a later planned return.
    // The caller clips additional lines to actual main capacity and recovery space.
    Map<String, Integer> pickupBatch() {
        var batch = new LinkedHashMap<String, Integer>();
        for (var action : preview) {
            if (action.kind() == TransportPlanner.Kind.LOAD && action.stand().equals(offered.stand()))
                batch.putIfAbsent(action.id(), action.count());
        }
        return batch;
    }

    static BlockPosition stand(ContainerTarget target) {
        var area = target.standingArea();
        if (area == null) return target.position();
        return new BlockPosition((int) Math.floorDiv((long) area.minX() + area.maxX(), 2), area.minY(),
                (int) Math.floorDiv((long) area.minZ() + area.maxZ(), 2));
    }

    // Hide ineligible work (e.g. boxes awaiting unpacking) without losing trip and retry history.
    Action next(BlockPosition here, BackpackModule.Contents pack, Collection<Cargo> available) {
        return next(here, pack, available, Map.of());
    }

    Action next(BlockPosition here, BackpackModule.Contents pack, Collection<Cargo> available,
            Map<String, TransportPlanner.Handling> handling) {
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
        preview = handling.isEmpty()
                ? transport.plan(here, pack.cargoFreeSlots(), pack.freeSlots()).actions()
                : transport.plan(here, new TransportPlanner.Space(pack.cargoFreeSlots(),
                        pack.hotbarFreeSlots()), handling).actions();
        offered = preview.isEmpty() ? null : preview.getFirst();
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

    // Compare pending checks with all direct stops in the current preview. A
    // check cannot release a slot or receive credit for a shipment.
    ContainerTarget nextCheck(BlockPosition here, Set<String> deferred, List<ContainerTarget> checks) {
        if (checks.isEmpty()) return null;
        var direct = previous.values().stream().filter(c -> c.carried() > 0 && c.supply() == null
                && !deferred.contains(c.id())).map(Cargo::destination).distinct().toList();
        return firstBefore(here, checks, direct);
    }

    // A source may have multiple different boxes for the same material. Pick one visit,
    // then wait for the actual box and remaining capacity before requesting another.
    static ContainerTarget first(BlockPosition here, Collection<ContainerTarget> choices) {
        if (choices.size() <= 1) return choices.stream().findFirst().orElse(null);
        return firstBefore(here, new ArrayList<>(choices), List.of());
    }

    static ContainerTarget firstBefore(BlockPosition here, List<ContainerTarget> targets,
            List<BlockPosition> deliveries) {
        var planner = new GlobalRoutePlanner();
        for (var point : deliveries) {
            planner.put(new GlobalRoutePlanner.Work("deliver/" + point, point,
                    GlobalRoutePlanner.Timing.DIRECT, -1, Set.of()));
        }
        for (int i = 0; i < targets.size(); i++) {
            planner.put(new GlobalRoutePlanner.Work(Integer.toString(i), stand(targets.get(i)),
                    GlobalRoutePlanner.Timing.DIRECT, 0, Set.of()));
        }
        var id = planner.plan(here, 0).stops().getFirst().work().getFirst().id();
        return id.startsWith("deliver/") ? null : targets.get(Integer.parseInt(id));
    }
}
