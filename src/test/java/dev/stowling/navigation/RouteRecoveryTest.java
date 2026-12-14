package dev.stowling.navigation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.stowling.domain.BlockPosition;
import dev.stowling.navigation.RouteRecovery.Action;
import java.util.Optional;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

class RouteRecoveryTest {
    private static final Vec3 START = new Vec3(63417.79, 198.5, 63533.7);
    private static final BlockPosition BACK = new BlockPosition(63416, 198, 63533);
    private final RouteRecovery route = new RouteRecovery();

    private Action poll(int tick, Vec3 pos) {
        return route.update(tick, pos, true, true, () -> Optional.of(BACK));
    }

    @Test
    void repeatedJumpsWithSparseStatusPollsReplanThenMoveAsideAndResume() {
        // Actual positions from the stuck ascent. The fourth poll is near a jump crest.
        assertEquals(Action.CONTINUE, poll(0, START));
        assertEquals(Action.CONTINUE, poll(20, new Vec3(63417.551, 198.545, 63533.523)));
        assertEquals(Action.CONTINUE, poll(41, new Vec3(63417.443, 199.942, 63533.481)));
        assertEquals(Action.REPLAN, route.update(62, new Vec3(63418.088, 200.459, 63533.510),
                true, false, Optional::empty));
        assertEquals(Action.CONTINUE, poll(63, START));
        assertEquals(Action.CONTINUE, poll(122, START));
        assertEquals(Action.STEP, poll(123, START));
        assertEquals(BACK, route.step());
        assertEquals(Action.CONTINUE, route.update(124, START, false, true, Optional::empty));
        assertEquals(Action.RESUME, poll(130, new Vec3(63416.5, 198, 63533.5)));
        assertNull(route.step());
        assertEquals(BACK, route.previousStep());
        assertEquals(Action.CONTINUE, poll(131, START));
        assertEquals(Action.STEP, poll(191, START));
        assertEquals(Action.RESUME, poll(231, START));
        assertEquals(Action.CONTINUE, poll(232, START));
        assertEquals(Action.FAIL, poll(292, START));
    }

    @Test
    void blockedStepsDoNotCauseEndlessRetriesOrCarryOverToNewRequests() {
        for (int i = 0; i < 4; i++) {
            assertEquals(Action.CONTINUE, poll(i * 61, START));
            assertEquals(i < 3 ? Action.REPLAN : Action.FAIL,
                    route.update(i * 61 + 60, START, true, true, Optional::empty));
            assertNull(route.step());
        }
        route.reset();
        assertEquals(Action.CONTINUE, poll(300, START));
        assertEquals(Action.REPLAN, poll(360, START));
        assertEquals(Action.CONTINUE, poll(361, START.add(4, 0, 0)));
        assertEquals(Action.REPLAN, poll(421, START.add(4, 0, 0)));
    }

    @Test
    void calculationClimbingSwimmingAndWalkingDoNotCountAsStalls() {
        for (int tick = 0; tick <= 240; tick++) {
            assertEquals(Action.CONTINUE,
                    route.update(tick, START, false, false, Optional::empty));
        }
        for (Vec3 velocity : new Vec3[] {new Vec3(0, 0.02, 0), new Vec3(0, -0.04, 0),
                new Vec3(0.1, 0, 0), new Vec3(0, 0.04, 0.05)}) {
            route.reset();
            for (int tick = 0; tick <= 240; tick++) {
                assertEquals(Action.CONTINUE, poll(tick, START.add(velocity.scale(tick))));
            }
        }
    }
}
