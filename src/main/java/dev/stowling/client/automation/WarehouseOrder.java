package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;

/** A checked order keeps protected destinations separate from currently writable ones. */
record WarehouseOrder(List<ResourceReference> sources, List<ContainerTarget> destinations,
        List<ContainerTarget> deliveryArea, boolean separate, Map<String, Integer> required,
        Map<String, Integer> existing, Map<String, Integer> remaining, boolean boxedDelivery,
        boolean singleMaterialBoxes) {
    ResourceReference source() { return sources.isEmpty() ? null : sources.getFirst(); }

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
