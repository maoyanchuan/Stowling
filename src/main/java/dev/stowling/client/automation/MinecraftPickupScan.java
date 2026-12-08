package dev.stowling.client.automation;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.runtime.modules.PickupScan;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.phys.Vec3;

public final class MinecraftPickupScan implements PickupScan {
    private static final WorldScanModule.Targets ITEMS =
            new WorldScanModule.Targets(Set.of(), Set.of("minecraft:item"), false);
    private static final WorldScanModule.Targets CONTAINERS = containerTypes();
    private final Minecraft minecraft;
    private final WorldScanModule scanner;

    public MinecraftPickupScan(Minecraft minecraft) {
        this.minecraft = minecraft;
        scanner = new WorldScanModule(minecraft);
    }

    private static WorldScanModule.Targets containerTypes() {
        var types = new HashSet<>(Set.of("minecraft:chest", "minecraft:trapped_chest", "minecraft:barrel",
                "minecraft:hopper", "minecraft:shulker_box"));
        for (var color : DyeColor.values()) types.add("minecraft:" + color.getName() + "_shulker_box");
        return new WorldScanModule.Targets(types, Set.of(), false);
    }

    private String dimension(String configured) {
        return configured != null || minecraft.level == null ? configured
                : minecraft.level.dimension().identifier().toString();
    }

    public WorldScanResult drops(CoordinatePoint point, int radius) {
        return scanner.scan(dimension(point.dimension()), new BlockPosition(point.x(), point.y(), point.z()),
                radius, ITEMS).join();
    }

    public WorldScanResult containers(RegionDefinition region, String dimension) {
        return scanner.scan(dimension(dimension), new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ()), CONTAINERS).join();
    }

    public Vec3 playerPosition() {
        return minecraft.player.position();
    }
}
