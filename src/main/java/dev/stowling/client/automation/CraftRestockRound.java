package dev.stowling.client.automation;

import dev.stowling.v2.model.CraftRestockConfig;
import dev.stowling.v2.model.CraftRestockResult;
import dev.stowling.v2.runtime.TaskFlowExecutor;
import dev.stowling.v2.runtime.modules.GoalExecution;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import java.util.UUID;
import java.util.function.Consumer;

/** Strict task entry. All warehouse decisions and result translation live in the client adapter. */
final class CraftRestockRound extends GoalExecution.Pausable
        implements TaskModuleExecutor.FoodPausable, TaskFlowExecutor.SiteCheck {
    private final TaskModuleExecutor.FoodPausable execution;

    CraftRestockRound(UUID runId, CraftRestockConfig config, MinecraftRestockWork game,
            Consumer<CraftRestockResult> save) {
        this(game.create(runId, config, save));
    }

    CraftRestockRound(TaskModuleExecutor.FoodPausable execution) {
        super(execution);
        this.execution = execution;
    }

    public void requestFoodPause() { execution.requestFoodPause(); }
    public boolean pausedForFood() { return execution.pausedForFood(); }
    public boolean needsSiteCheck() { return false; }
}
