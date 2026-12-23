package dev.stowling.client.automation;

import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CraftRestockFoodPauseTest {
    @Test void foodPauseIsForwardedWithoutChangingTheWarehousePlan() {
        var execution = new PausableExecution();
        var round = new CraftRestockRound(execution);
        round.requestFoodPause();
        assertTrue(round.pausedForFood());
        round.resumeAfterFood();
        assertFalse(round.pausedForFood());
        assertEquals(0, execution.ticks);
    }

    private static final class PausableExecution implements TaskModuleExecutor.FoodPausable {
        boolean paused;
        int ticks;
        public TaskModuleResult start() { return tick(); }
        public TaskModuleResult tick() { ticks++; return TaskModuleResult.waiting("paused"); }
        public void requestFoodPause() { paused = true; }
        public boolean pausedForFood() { return paused; }
        public void resumeAfterFood() { paused = false; }
        public void cancel() {}
    }
}
