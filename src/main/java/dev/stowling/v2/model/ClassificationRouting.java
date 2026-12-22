package dev.stowling.v2.model;

import com.google.gson.Gson;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Destinations frozen for one independent classification action. */
public record ClassificationRouting(List<Target> overflowTargets, Target unclassifiableTarget) {
    private static final String PARAMETER = "classificationRouting";
    private static final Gson JSON = new Gson();

    /** Only legacy settings force a mode. A null mode leaves each physical bin's policy intact. */
    public record Target(ResourceReference ref, RegionStorageMode mode) {}

    public ClassificationRouting {
        overflowTargets = List.copyOf(overflowTargets);
    }

    public static ClassificationRouting resolve(AutoClassifyDefinition definition, Map<UUID, RegionDefinition> ignoredRegions) {
        var policy = definition.resolvedRemainderPolicy();
        if (definition.kind() == AutoClassifyDefinition.Kind.COMBINED) {
            var overflow = new ArrayList<Target>();
            if (definition.overflowEnabled()) {
                overflow.add(target(definition.overflowDestinationRef(), definition.robotWarehouseMixedBoxes()
                        ? RegionStorageMode.BOX_MIXED : RegionStorageMode.BOX_PURE));
            }
            if (policy.overflowEnabled() && (!definition.overflowEnabled()
                    || !definition.overflowDestinationRef().equals(policy.overflowDestinationRef()))) {
                overflow.add(target(policy.overflowDestinationRef(), RegionStorageMode.NORMAL));
            }
            return new ClassificationRouting(overflow, policy.unclassifiableEnabled()
                    ? target(policy.unclassifiableDestinationRef(), RegionStorageMode.NORMAL) : null);
        }
        var overflow = policy.overflowDestinationRefs().stream()
                .map(ref -> target(ref, definition.legacyOverflowMode(ref))).toList();
        return new ClassificationRouting(overflow, target(policy.unclassifiableDestinationRef(),
                definition.legacyUnclassifiableMode()));
    }

    private static Target target(String value, RegionStorageMode explicitMode) {
        return value == null ? null : new Target(ResourceReference.parse(value), explicitMode);
    }

    public Map<String, String> parameters() {
        return Map.of(PARAMETER, JSON.toJson(this));
    }

    public static ClassificationRouting fromParameters(Map<String, String> parameters) {
        var encoded = parameters.get(PARAMETER);
        if (encoded != null) return JSON.fromJson(encoded, ClassificationRouting.class);

        // Standalone actions saved before task settings were split still carry the old keys.
        var old = TaskCleanupRouting.fromParameters(parameters);
        var overflow = new ArrayList<Target>();
        if (old.robotWarehouse() != null) {
            overflow.add(new Target(old.robotWarehouse(),
                    old.mixedBoxes() ? RegionStorageMode.BOX_MIXED : RegionStorageMode.BOX_PURE));
        }
        var shared = old.overflowDestination() == null ? null : new Target(old.overflowDestination(),
                old.overflowPackingEnabled() ? RegionStorageMode.BOX_MIXED : RegionStorageMode.NORMAL);
        if (shared != null && !shared.ref().equals(old.robotWarehouse())) overflow.add(shared);
        return new ClassificationRouting(overflow, shared);
    }
}
