package dev.stowling.navigation;

import baritone.api.IBaritone;
import baritone.api.utils.input.Input;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;

final class StairWalk {
    private StairWalk() {}

    static void suppressJump(IBaritone baritone) {
        var keys = baritone.getInputOverrideHandler();
        if (!keys.isInputForcedDown(Input.JUMP)) {
            return;
        }
        var current = baritone.getPathingBehavior().getCurrent();
        var player = baritone.getPlayerContext().player();
        if (current == null || player == null || !player.onGround() || player.isInLiquid()
                || player.maxUpStep() < 0.5F) {
            return;
        }
        var moves = current.getPath().movements();
        int index = current.getPosition();
        if (index < 0 || index >= moves.size()) {
            return;
        }
        var move = moves.get(index);
        var stair = move.getDest().below();
        if (canWalkUp(move.getSrc(), stair, player.getY(), player.level().getBlockState(stair))) {
            keys.setInputForceState(Input.JUMP, false);
        }
    }

    static boolean canWalkUp(BlockPos from, BlockPos stair, double feetY, BlockState state) {
        if (!(state.getBlock() instanceof StairBlock)
                || state.getValue(StairBlock.HALF) != Half.BOTTOM
                || state.getValue(StairBlock.SHAPE) != StairsShape.STRAIGHT) {
            return false;
        }
        // A lower starting surface can leave more than half a block to the first tread.
        return from.relative(state.getValue(StairBlock.FACING)).equals(stair)
                && feetY >= stair.getY() && feetY <= stair.getY() + 1;
    }
}
