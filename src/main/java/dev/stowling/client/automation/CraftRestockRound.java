package dev.stowling.client.automation;

import dev.stowling.v2.model.CraftRestockConfig;
import dev.stowling.v2.model.CraftRestockResult;
import dev.stowling.v2.runtime.TaskFlowExecutor;
import dev.stowling.v2.runtime.modules.GoalExecution;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import java.util.UUID;
import java.util.function.Consumer;

final class CraftRestockRound extends GoalExecution.Pausable
        implements TaskModuleExecutor.FoodPausable, TaskFlowExecutor.SiteCheck {
    private final WarehouseReplenishment execution;

    CraftRestockRound(UUID runId, CraftRestockConfig config, RestockWork game, Consumer<CraftRestockResult> save) {
        this(new WarehouseReplenishment(runId, new WarehouseReplenishment.Policy(config.maxBoxes(),
                config.totalBoxes(), config.continuous(), config.boxStages(), config.refreshOnStart()),
                game, save));
    }

    private CraftRestockRound(WarehouseReplenishment execution) {
        super(execution);
        this.execution = execution;
    }

    public void requestFoodPause() { execution.requestFoodPause(); }
    public boolean pausedForFood() { return execution.pausedForFood(); }
    public boolean needsSiteCheck() { return execution.needsSiteCheck(); }
}
