package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.DroppedItem;
import dev.stowling.client.automation.WorldScanResult;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Read-only observations shared by the listener and its pickup round. */
public interface PickupScan {
    PickupScan UNAVAILABLE = new PickupScan() {};

    default WorldScanResult drops(CoordinatePoint point, int radius) {
        return new WorldScanResult("扫描模块不可用", List.of(), List.of());
    }

    default WorldScanResult containers(RegionDefinition region, String dimension) {
        return new WorldScanResult("扫描模块不可用", List.of(), List.of());
    }

    default Vec3 playerPosition() {
        throw new IllegalStateException("无法读取角色位置");
    }

    static int radius(CoordinatePoint point, Integer override) {
        if (override != null) return override;
        return point.radius() == null ? AutoClassifyDefinition.DEFAULT_PICKUP_RADIUS : point.radius();
    }

    static List<WorldScanResult.EntityHit> items(WorldScanResult result, Predicate<DroppedItem> recovery) {
        return result.entities().stream().filter(hit -> "minecraft:item".equals(hit.type()) && hit.item() != null)
                .filter(hit -> !recovery.test(new DroppedItem(hit.id(), hit.item().type(), hit.item().count(),
                        position(hit.cell())))).toList();
    }

    static BlockPosition position(BlockPos cell) {
        return new BlockPosition(cell.getX(), cell.getY(), cell.getZ());
    }

    static List<ContainerTarget> targets(WorldScanResult scan) {
        return ContainerTarget.distinct(scan.blocks().stream().map(hit -> new ContainerTarget(position(hit.position()),
                hit.type(), null, null, hit.partner() == null ? null : position(hit.partner()))).toList());
    }
}
