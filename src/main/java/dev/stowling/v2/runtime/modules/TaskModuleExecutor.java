package dev.stowling.v2.runtime.modules;

public interface TaskModuleExecutor {
    interface FoodPausable extends TaskModuleExecutor {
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
