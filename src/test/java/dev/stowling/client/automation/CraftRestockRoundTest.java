package dev.stowling.client.automation;

import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CraftRestockRoundTest {
    @Test void forwardsOnlyTheGenericExecutionLifecycle() {
        var execution = new FinishedExecution();
        var round = new CraftRestockRound(execution);
        assertEquals(TaskModuleState.SUCCEEDED, round.tick().state());
        assertEquals(1, execution.ticks);
        assertFalse(round.needsSiteCheck());
    }

    private static final class FinishedExecution implements TaskModuleExecutor.FoodPausable {
        int ticks;
        public TaskModuleResult start() { return tick(); }
        public TaskModuleResult tick() { ticks++; return TaskModuleResult.succeeded("done"); }
        public void requestFoodPause() {}
        public boolean pausedForFood() { return false; }
        public void resumeAfterFood() {}
        public void cancel() {}
        public boolean safeToStop() { return true; }
    }
}
