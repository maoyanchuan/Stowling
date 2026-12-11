package dev.stowling.navigation;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.phys.AABB;

/** Nearby support surfaces for the active movement request. Path workers only read an immutable snapshot. */
public final class ShulkerWalkSurface {
    private static volatile Set<BlockPos> supports = Set.of();

    private ShulkerWalkSurface() {}

    static Set<BlockPos> capture(LocalPlayer player) {
        if (player == null) return Set.of();
        var level = player.level();
        var center = player.blockPosition();
        var standing = player.getDimensions(Pose.STANDING);
        AABB takeoff = standing.makeBoundingBox(player.position());
        var result = new HashSet<BlockPos>();
        for (var pos : BlockPos.betweenClosed(center.offset(-3,-1,-3), center.offset(3,1,3))) {
            if (!level.hasChunkAt(pos)) continue;
            var state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof ShulkerBoxBlock)
                    || !(level.getBlockEntity(pos) instanceof ShulkerBoxBlockEntity box)) continue;
            var body = standing.makeBoundingBox(
                    pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5);
            boolean nextToPlayer = pos.getY() == center.getY()
                    && Math.abs(pos.getX() - center.getX()) + Math.abs(pos.getZ() - center.getZ()) == 1;
            if (canStand(box.isClosed(), Block.isShapeFullBlock(state.getCollisionShape(level,pos)),
                    body, nextToPlayer && player.onGround() ? takeoff : null, bounds -> level.noCollision(player, bounds))) {
                result.add(pos.immutable());
            }
        }
        return Set.copyOf(result);
    }

    static boolean canStand(boolean closed, boolean fullSupport, AABB body, AABB takeoff, Predicate<AABB> clear) {
        // The crest of a normal one-block jump rises about a quarter block above the landing.
        return closed && fullSupport && clear.test(body.expandTowards(0, 0.25, 0))
                && (takeoff == null || clear.test(takeoff.expandTowards(0, 1.25, 0)));
    }

    static void publish(Set<BlockPos> next) { supports = next; }

    public static boolean supports(int x, int y, int z) {
        var snapshot = supports;
        return !snapshot.isEmpty() && snapshot.contains(new BlockPos(x,y,z));
    }
}
