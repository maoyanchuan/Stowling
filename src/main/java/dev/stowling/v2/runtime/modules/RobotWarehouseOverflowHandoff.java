package dev.stowling.v2.runtime.modules;

import java.util.function.BooleanSupplier;

/** Forwards robot-warehouse lifecycle and preserves the warehouse result. */
final class RobotWarehouseOverflowHandoff implements TaskModuleExecutor {
    private final TaskModuleExecutor warehouse;
    private TaskModuleResult terminal;

    RobotWarehouseOverflowHandoff(TaskModuleExecutor warehouse,
            BooleanSupplier resourcesRecovered, boolean requireConfirmed) {
        this.warehouse = warehouse;
    }

    @Override
    public TaskModuleResult start() {
        return terminal == null ? accept(warehouse.start()) : terminal;
    }

    @Override
    public TaskModuleResult tick() {
        return terminal == null ? accept(warehouse.tick()) : terminal;
    }

    private TaskModuleResult accept(TaskModuleResult result) {
        if (result.state() == TaskModuleState.FAILED
                || result.state() == TaskModuleState.SUCCEEDED) {
            terminal = result;
        }
        return result;
    }

    @Override
    public void requestStop() {
        warehouse.requestStop();
    }

    @Override
    public boolean safeToStop() {
        return warehouse.safeToStop();
    }

    @Override
    public void cancel() {
        warehouse.cancel();
    }
}
