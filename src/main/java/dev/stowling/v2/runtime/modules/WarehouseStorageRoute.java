package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ClassificationLayoutEntry;
import dev.stowling.automation.ClassificationRoutePlanner;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Selects the next physical destination among the task's eligible classification bindings. */
final class WarehouseStorageRoute {
    private final Set<BlockPosition> tried = new HashSet<>();
    private final List<ContainerTarget> storageRoute = new ArrayList<>();

    void clear() {
        tried.clear();
        storageRoute.clear();
    }

    Optional<ContainerTarget> next(List<ContainerTarget> eligible, List<ClassificationLayoutEntry> classificationLayout,
            Map<ContainerTarget, Set<String>> acceptedItemsByContainer, Set<String> items,
            Comparator<ContainerTarget> order, boolean classificationTask, ContainerTarget selectedContainer,
            ContainerTarget selectedStorageTarget, boolean routeFromCache, WarehouseStock stock) {
        var candidates = eligible.stream().filter(target -> !tried.contains(stock.position(target))).toList();
        Optional<ContainerTarget> next;
        if (!classificationLayout.isEmpty()) {
            next = ClassificationRoutePlanner.planLayout(classificationLayout, candidates,
                    acceptedItemsByContainer, items, order, classificationTask)
                    .stream().findFirst();
        } else if (routeFromCache && selectedContainer != null) {
            storageRoute.removeIf(target -> !candidates.contains(target));
            if (storageRoute.isEmpty()) {
                BlockPosition start = selectedStorageTarget == null
                        ? selectedContainer.position() : selectedStorageTarget.position();
                storageRoute.addAll(ClassificationRoutePlanner.plan(start,
                        selectedContainer.position(), candidates, acceptedItemsByContainer,
                        items, order, classificationTask));
            }
            next = storageRoute.isEmpty() ? Optional.empty()
                    : Optional.of(storageRoute.removeFirst());
        } else {
            next = candidates.stream().min(order);
        }
        next.ifPresent(target -> tried.add(stock.position(target)));
        return next;
    }
}
