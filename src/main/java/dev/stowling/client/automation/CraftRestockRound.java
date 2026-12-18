package dev.stowling.client.automation;

import dev.stowling.v2.model.CraftRestockConfig;
import dev.stowling.v2.model.CraftRestockResult;
import dev.stowling.v2.runtime.TaskFlowExecutor;
import dev.stowling.v2.runtime.modules.GoalExecution;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

final class CraftRestockRound extends GoalExecution.Pausable
        implements TaskModuleExecutor.FoodPausable, TaskFlowExecutor.SiteCheck {
    private final WarehouseReplenishment execution;

    CraftRestockRound(UUID runId, CraftRestockConfig config, RestockWork game, Consumer<CraftRestockResult> save) {
        this(runId, config, game, save, () -> System.nanoTime() / 1_000_000L);
    }

    CraftRestockRound(UUID runId, CraftRestockConfig config, RestockWork game, Consumer<CraftRestockResult> save,
            LongSupplier elapsedMillis) {
        this(new WarehouseReplenishment(runId, new WarehouseReplenishment.Policy(config.maxBoxes(),
                config.totalBoxes(), config.continuous(), config.boxStages(), config.refreshMinutes()),
                game, save, elapsedMillis));
    }

    private CraftRestockRound(WarehouseReplenishment execution) {
        super(execution);
        this.execution = execution;
    }

    public void requestFoodPause() { execution.requestFoodPause(); }
    public boolean pausedForFood() { return execution.pausedForFood(); }
    public boolean needsSiteCheck() { return execution.needsSiteCheck(); }
}
