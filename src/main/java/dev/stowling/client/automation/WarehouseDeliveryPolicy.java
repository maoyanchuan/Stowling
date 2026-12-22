package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.runtime.modules.CacheLocations;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.List;
import java.util.Objects;

/** Frozen caller constraints. A fixed range needs neither markers nor sample chests. */
record WarehouseDeliveryPolicy(List<ContainerTarget> fixedTargets, List<Target> overflowTargets,
        Target unmatched, boolean includeUnlocked, Priority priority, LocalFallback localFallback, Pause pause, Labels labels,
        WarehouseModule.RangeDeposit range) {
    WarehouseDeliveryPolicy(List<ContainerTarget> fixedTargets, List<Target> overflowTargets,
            Target unmatched, boolean includeUnlocked, Priority priority, LocalFallback localFallback, Pause pause, Labels labels) {
        this(fixedTargets, overflowTargets, unmatched, includeUnlocked, priority, localFallback, pause, labels, null);
    }

    boolean refillExisting() { return range == null || range.refillExisting(); }

    record Target(ResourceReference ref, RegionStorageMode forcedMode) {
        Target(ResourceReference ref) {
            this(ref, null);
        }

        Target {
            Objects.requireNonNull(ref);
        }

        RegionStorageMode modeFor(CacheLocations.Location location) {
            return forcedMode != null ? forcedMode : location.effectiveStorageMode().orElse(RegionStorageMode.NORMAL);
        }
    }

    enum Priority { MATCHED_FIRST, ROUTE_COST }
    enum LocalFallback { BEFORE_SHARED, AFTER_SHARED, DISABLED }
    record Pause(ResourceReference destination, boolean stageOnStop, boolean reuseIfUnchanged) {}
    record Labels(String operation, String source, String delivered, String unmatched) {}

    WarehouseDeliveryPolicy {
        fixedTargets = ContainerTarget.distinct(fixedTargets);
        overflowTargets = List.copyOf(overflowTargets);
        Objects.requireNonNull(priority);
        Objects.requireNonNull(localFallback);
        Objects.requireNonNull(pause);
        Objects.requireNonNull(labels);
    }

    WarehouseDeliveryPolicy returnToSource() {
        return new WarehouseDeliveryPolicy(fixedTargets, overflowTargets, unmatched, includeUnlocked, priority,
                localFallback, new Pause(null, false, pause.reuseIfUnchanged()), labels, range);
    }

    boolean preferMatched() { return priority == Priority.MATCHED_FIRST; }

    /** The same ordered range drives route costs, batching, retries and actual deposits. */
    List<Target> fallbacks(WarehouseCatalog.Route path) {
        if (path.localOverflow() == null || localFallback == LocalFallback.DISABLED) return overflowTargets;
        var targets = new java.util.ArrayList<>(overflowTargets);
        var local = new Target(path.localOverflow());
        if (localFallback == LocalFallback.BEFORE_SHARED) targets.addFirst(local);
        else targets.addLast(local);
        return List.copyOf(targets);
    }
}
