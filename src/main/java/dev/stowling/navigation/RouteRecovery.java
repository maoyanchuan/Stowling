package dev.stowling.navigation;

import dev.stowling.domain.BlockPosition;
import java.util.Optional;
import java.util.function.Supplier;
import net.minecraft.world.phys.Vec3;

/** One movement request, including any short detours. Polling rates vary between tasks. */
final class RouteRecovery {
    enum Action { CONTINUE, REPLAN, STEP, RESUME, FAIL }

    private static final int STALL_TICKS = 60;
    private static final int STEP_TICKS = 40;
    private static final int MAX_ATTEMPTS = 3;
    private Vec3 anchor;
    private Vec3 firstStall;
    private double low;
    private double high;
    private int since;
    private int attempts;
    private BlockPosition step;
    private BlockPosition previousStep;

    Action update(int tick, Vec3 position, boolean followingPath, boolean steadyFooting,
            Supplier<Optional<BlockPosition>> findStep) {
        if (step != null) {
            boolean reached = Math.floor(position.x) == step.x()
                    && Math.floor(position.z) == step.z() && Math.abs(position.y - step.y()) < 0.6;
            if (!reached && tick - since < STEP_TICKS && (followingPath || tick - since < 10)) {
                return Action.CONTINUE;
            }
            step = null;
            anchor = null;
            return Action.RESUME;
        }
        if (firstStall != null && (horizontalSquared(firstStall, position) >= 16
                || Math.abs(firstStall.y - position.y) >= 4)) {
            reset();
        }
        if (!followingPath) {
            anchor = null;
            return Action.CONTINUE;
        }
        if (anchor == null || tick < since || horizontalSquared(anchor, position) >= 2.25
                || position.y - low >= 3 || high - position.y >= 3) {
            anchor = position;
            low = high = position.y;
            since = tick;
            return Action.CONTINUE;
        }
        low = Math.min(low, position.y);
        high = Math.max(high, position.y);
        if (tick - since < STALL_TICKS) {
            return Action.CONTINUE;
        }
        // Keep a slow, steady climb or descent. A jump returning to its start is not progress.
        if (steadyFooting && Math.abs(position.y - anchor.y) > 0.5
                && high - low <= Math.abs(position.y - anchor.y) + 0.05) {
            anchor = position;
            low = high = position.y;
            since = tick;
            return Action.CONTINUE;
        }
        if (attempts >= MAX_ATTEMPTS) {
            return Action.FAIL;
        }
        anchor = null;
        since = tick;
        attempts++;
        if (attempts == 1) {
            firstStall = position;
            return Action.REPLAN;
        }
        step = findStep.get().orElse(null);
        if (step == null) {
            return Action.REPLAN;
        }
        previousStep = step;
        return Action.STEP;
    }

    private static double horizontalSquared(Vec3 a, Vec3 b) {
        double dx = a.x - b.x;
        double dz = a.z - b.z;
        return dx * dx + dz * dz;
    }

    BlockPosition step() {
        return step;
    }

    BlockPosition previousStep() {
        return previousStep;
    }

    int attempts() {
        return attempts;
    }

    void reset() {
        anchor = null;
        firstStall = null;
        attempts = 0;
        step = null;
        previousStep = null;
    }
}
