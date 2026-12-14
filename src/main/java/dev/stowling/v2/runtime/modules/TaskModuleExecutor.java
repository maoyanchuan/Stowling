package dev.stowling.v2.runtime.modules;

public interface TaskModuleExecutor {
    /** Implementations return WAITING only after all work for this turn has settled. */
    interface Yieldable extends TaskModuleExecutor {
        void requestYield(boolean immediate);
        boolean yielded();
        void resumeTurn();
        default void resumeAfterFood() { resumeTurn(); }
        default int delayTicks() { return 0; }
        default boolean restartOnResume() { return false; }
    }

    interface FoodPausable extends Yieldable {
        default void requestYield(boolean immediate) { requestFoodPause(); }
        default boolean yielded() { return pausedForFood(); }
        default void resumeTurn() { resumeAfterFood(); }
        void requestFoodPause();
        boolean pausedForFood();
        void resumeAfterFood();
    }

    TaskModuleResult start();

    TaskModuleResult tick();

    void cancel();

    default void requestStop() {
        cancel();
    }

    default boolean safeToStop() {
        return true;
    }
}
