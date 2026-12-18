package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryRuleResult;
import dev.stowling.v2.category.UnstackableCategoryRule;
import dev.stowling.v2.model.ResourceReference;
import java.util.*;
import java.util.function.Function;

/** Ordered storage groups, scoped to the caller's permitted zones. No world access. */
final class WarehouseCatalog {
    record Route(int zoneIndex, List<ContainerTarget> targets, ResourceReference localOverflow, Route next) {
        List<List<ContainerTarget>> availableGroups(Set<BlockPosition> failed) {
            var groups = new ArrayList<List<ContainerTarget>>();
            for (var group = this; group != null; group = group.next()) {
                var available = group.targets().stream().filter(t -> !failed.contains(t.physicalPosition())).toList();
                if (!available.isEmpty()) groups.add(available);
            }
            return List.copyOf(groups);
        }
    }

    private final Route fixed;
    private final Map<UUID, CategoryRuleResult> zones;
    private final Function<UUID, ResourceReference> overflow;
    private final Map<String, Route> routes = new HashMap<>();

    WarehouseCatalog(Map<UUID, CategoryRuleResult> zones, Function<UUID, ResourceReference> overflow) {
        this.fixed = null;
        this.zones = new LinkedHashMap<>(zones);
        this.overflow = overflow;
    }

    WarehouseCatalog(List<ContainerTarget> targets) {
        fixed = new Route(0, ContainerTarget.distinct(targets), null, null);
        zones = Map.of();
        overflow = ignored -> null;
    }

    Route mixedBoxRoute() {
        return fixed != null ? fixed : new Route(zones.size(), List.of(), null, null);
    }

    Route route(String key, int stackLimit) {
        if (fixed != null) return fixed;
        return routes.computeIfAbsent(key, item -> resolve(item, stackLimit));
    }

    private Route resolve(String key, int stackLimit) {
        var matches = new ArrayList<Route>();
        var seen = new HashSet<BlockPosition>();
        int zoneIndex = 0;
        for (var zone : zones.entrySet()) {
            var categories = zone.getValue().categories();
            var targets = categories.get(ItemIdentity.exact(key));
            if (targets == null) targets = categories.get(ItemIdentity.category(key));
            boolean dedicated = false;
            if (targets == null && stackLimit == 1 && !ItemIdentity.isBox(key)) {
                targets = categories.get(UnstackableCategoryRule.familyCategory(key));
                if (targets == null) targets = categories.get(UnstackableCategoryRule.CATEGORY);
                dedicated = targets != null;
            }
            if (targets != null && !targets.isEmpty()) {
                var local = dedicated ? overflow.apply(zone.getKey()) : null;
                var unique = targets.stream().filter(t -> seen.add(t.physicalPosition())).toList();
                if (!unique.isEmpty()) matches.add(new Route(zoneIndex, unique, local, null));
            }
            zoneIndex++;
        }
        if (matches.isEmpty()) return new Route(zoneIndex, List.of(), null, null);
        Route next = null;
        for (var match : matches.reversed()) {
            next = new Route(match.zoneIndex(), match.targets(), matches.getFirst().localOverflow(), next);
        }
        return next;
    }
}
