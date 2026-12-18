package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** Split an allowed range once. A missing or rejected observation always requires a visit. */
public record WarehouseInspectionPlan<T>(Map<BlockPosition, T> reused, List<ContainerTarget> pending) {
    public static <T> WarehouseInspectionPlan<T> of(Collection<ContainerTarget> range,
            Function<ContainerTarget, Optional<T>> reusable) {
        var observations = new LinkedHashMap<BlockPosition, T>();
        var pending = new ArrayList<ContainerTarget>();
        for (var target : ContainerTarget.distinct(range)) {
            reusable.apply(target).ifPresentOrElse(read -> observations.put(target.physicalPosition(), read),
                    () -> pending.add(target));
        }
        return new WarehouseInspectionPlan<>(Collections.unmodifiableMap(observations), List.copyOf(pending));
    }
}
