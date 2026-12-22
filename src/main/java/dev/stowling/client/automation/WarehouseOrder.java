package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;

/** A checked order keeps protected destinations separate from currently writable ones. */
record WarehouseOrder(List<ResourceReference> sources, List<ContainerTarget> destinations,
        List<ContainerTarget> deliveryArea, boolean separate, Map<String, Integer> required,
        Map<String, Integer> existing, Map<String, Integer> remaining, ResourceReference destination,
        RegionStorageMode defaultMode, Optional<RegionStorageMode> regionMode) {
    ResourceReference source() { return sources.isEmpty() ? null : sources.getFirst(); }
    ResourceReference firstRegion() {
        return sources.stream().filter(ref -> ref.type() == ResourceType.REGION).findFirst().orElse(null);
    }
    boolean boxedDelivery() { return regionMode.orElse(defaultMode) != RegionStorageMode.NORMAL; }
    boolean singleMaterialBoxes() { return regionMode.orElse(defaultMode) == RegionStorageMode.BOX_PURE; }

    WarehouseModule.RangeDeposit delivery(TaskCleanupPolicy policy, Map<String, Integer> cargo,
            Set<BlockPosition> reserved, Map<BlockPosition, Map<String, Integer>> prior) {
        var supply = policy.emptyBoxWarehouse();
        var suppliers = supply == null ? policy.emptyBoxRefs().stream().map(ResourceReference::parse).toList()
                : supply.enabled() ? List.of(ResourceReference.parse(supply.warehouseRef()))
                : List.<ResourceReference>of();
        var excluded = new LinkedHashSet<>(reserved);
        var allowed = Set.copyOf(destinations);
        deliveryArea.stream().filter(target -> !allowed.contains(target))
                .forEach(target -> excluded.addAll(target.entrances()));
        var protectedBins = deliveryArea.stream().flatMap(target -> target.entrances().stream())
                .collect(java.util.stream.Collectors.toSet());
        boolean refill = !separate && regionMode.isPresent() && boxedDelivery();
        return new WarehouseModule.RangeDeposit(null, List.of(destination), suppliers, null, refill,
                defaultMode, false, false, cargo, excluded, protectedBins, separate, prior);
    }

    interface Preparation extends TaskModuleExecutor {
        boolean separate();
        boolean waitingForSpace();
        String waitMessage();
        WarehouseOrder result();
    }

    @FunctionalInterface
    interface RegionScan {
        CompletableFuture<WorldScanResult> scan(String dimension, AreaBounds area,
                WorldScanModule.Targets targets);
    }

    private static final WorldScanModule.Targets CONTAINERS =
            new WorldScanModule.Targets(TemporaryContainerResolver.TYPES, Set.of(), false);
    static CompletableFuture<WorldScanResult> scanRegion(RegionScan scanner, String dimension,
            RegionDefinition region) {
        var area = new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ());
        return scanner.scan(dimension, area, CONTAINERS);
    }

    static List<ContainerTarget> containers(WorldScanResult observed, Set<BlockPosition> excluded) {
        if (!observed.succeeded()) throw new IllegalStateException(observed.error());
        return ContainerTarget.distinct(observed.blocks().stream().map(hit ->
                new ContainerTarget(position(hit.position()), hit.type(), null, null,
                        hit.partner() == null ? null : position(hit.partner())))
                .filter(target -> target.entrances().stream().noneMatch(excluded::contains)).toList());
    }

    private static BlockPosition position(BlockPos p) {
        return new BlockPosition(p.getX(), p.getY(), p.getZ());
    }
}
