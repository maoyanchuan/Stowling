package dev.stowling.navigation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import baritone.api.utils.BetterBlockPos;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class StairWalkTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void walksFromEachGlassLandingOntoTheNextQuartzStair() {
        var state = Blocks.QUARTZ_STAIRS.defaultBlockState()
                .setValue(StairBlock.FACING, Direction.EAST);
        for (int i = 0; i < 4; i++) {
            var from = new BetterBlockPos(2 * i + 1, i + 1, 2);
            var dest = new BetterBlockPos(2 * i + 2, i + 2, 2);
            assertTrue(StairWalk.canWalkUp(from, dest.below(), i + 1, state));
            assertTrue(StairWalk.canWalkUp(from, dest.below(), i + 1.5, state));
            assertTrue(StairWalk.canWalkUp(from, dest.below(), i + 2, state));
        }
    }

    @Test
    void onlySuppressesAnAdjacentAscentInTheStairDirection() {
        var from = new BlockPos(-2, -10, 3);
        for (var direction : Direction.Plane.HORIZONTAL) {
            var state = Blocks.OAK_STAIRS.defaultBlockState()
                    .setValue(StairBlock.FACING, direction);
            var stair = from.relative(direction);
            assertTrue(StairWalk.canWalkUp(from, stair, -10, state));
            assertFalse(StairWalk.canWalkUp(from, stair, -10.5, state));
            assertFalse(StairWalk.canWalkUp(from, stair.above(), -9, state));
            assertFalse(StairWalk.canWalkUp(from, stair.relative(direction), -10, state));
            var back = from.relative(direction.getOpposite());
            var side = from.relative(direction.getClockWise());
            assertFalse(StairWalk.canWalkUp(from, back, -10, state));
            assertFalse(StairWalk.canWalkUp(from, side, -10, state));
        }
    }

    @Test
    void leavesJumpsAloneForFullBlocksUpsideDownAndCornerStairs() {
        var from = new BlockPos(0, 64, 0);
        var state = Blocks.QUARTZ_STAIRS.defaultBlockState()
                .setValue(StairBlock.FACING, Direction.EAST);
        assertFalse(StairWalk.canWalkUp(from, from.east(), 64,
                Blocks.CHISELED_QUARTZ_BLOCK.defaultBlockState()));
        assertFalse(StairWalk.canWalkUp(from, from.east(), 64,
                state.setValue(StairBlock.HALF, Half.TOP)));
        assertFalse(StairWalk.canWalkUp(from, from.east(), 64,
                state.setValue(StairBlock.SHAPE, StairsShape.INNER_LEFT)));
    }
}
