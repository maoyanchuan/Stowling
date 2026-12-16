package dev.stowling.navigation;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.Goal;
import baritone.api.utils.input.Input;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Only adjust the last few steps of a path that actually ends at our goal. */
final class ArrivalWalk {
    private ArrivalWalk() {}

    static boolean slowDown(IBaritone baritone, Goal goal) {
        var current = baritone.getPathingBehavior().getCurrent();
        var player = baritone.getPlayerContext().player();
        if (current == null || player == null || !player.onGround() || player.isInLiquid()) {
            return false;
        }
        var path = current.getPath();
        int index = current.getPosition();
        var steps = path.movements();
        if (index < 0 || index >= steps.size() || steps.size() - index > 4
                || !nearEnd(player.position(), player.getDeltaMovement(), path.getDest())
                || !goal.isInGoal(path.getDest())) {
            return false;
        }
        // A running jump may need the preceding steps for the run-up.
        for (int i = index; i < steps.size(); i++) {
            var step = steps.get(i);
            if (needsRunUp(step.getSrc(), step.getDest())) {
                return false;
            }
        }
        var keys = baritone.getInputOverrideHandler();
        keys.setInputForceState(Input.SPRINT, false);
        player.setSprinting(false);
        var step = steps.get(index);
        var dest = step.getDest();
        if (keys.isInputForcedDown(Input.JUMP)
                && flatStep(step.getSrc(), dest, player.getY(), player.maxUpStep())) {
            var level = player.level();
            var floor = dest.below();
            if (!level.getBlockState(floor).getCollisionShape(level, floor).isEmpty()
                    && level.getBlockState(dest).getCollisionShape(level, dest).isEmpty()
                    && level.getBlockState(dest.above()).getCollisionShape(level,
                            dest.above()).isEmpty()) {
                keys.setInputForceState(Input.JUMP, false);
            }
        }
        return true;
    }

    static boolean nearEnd(Vec3 position, Vec3 velocity, BlockPos end) {
        double dx = end.getX() + 0.5 - position.x;
        double dz = end.getZ() + 0.5 - position.z;
        double distance = Math.min(3.5, 1.5 + 5 * velocity.horizontalDistance());
        return dx * dx + dz * dz <= distance * distance;
    }

    static boolean needsRunUp(BlockPos from, BlockPos to) {
        return Math.abs(from.getX() - to.getX()) > 1 || Math.abs(from.getZ() - to.getZ()) > 1;
    }

    static boolean flatStep(BlockPos from, BlockPos to, double feetY, double maxStep) {
        return from.getY() == to.getY() && from.distManhattan(to) == 1
                && feetY + maxStep >= to.getY() && feetY <= to.getY() + maxStep;
    }
}
