package dev.stowling.client.automation;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** A detached observation. A failed scan never publishes a partial list. */
public record WorldScanResult(String error, List<BlockHit> blocks, List<EntityHit> entities) {
    public WorldScanResult {
        blocks = List.copyOf(blocks);
        entities = List.copyOf(entities);
    }

    public boolean succeeded() {
        return error.isEmpty();
    }

    static WorldScanResult failure(String reason) {
        return new WorldScanResult(reason, List.of(), List.of());
    }

    public record Item(String type, int count) {}

    /** Partner may be outside the selection. Display slots are the visible shelf slots. */
    public record BlockHit(String type, BlockPos position, BlockState state, BlockPos partner,
            Map<Integer, Item> displaySlots) {
        public BlockHit {
            displaySlots = Map.copyOf(displaySlots);
        }
    }

    /** Empty frames have a facing and attachment cell, and no item. */
    public record EntityHit(String type, UUID id, Vec3 position, BlockPos cell, Direction facing,
            BlockPos support, Item item) {}
}
