package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import java.util.function.Supplier;

/** A warehouse visit owns the approach, then hands control to one in-place operation. */
public final class WarehouseVisit implements TaskModuleExecutor {
    private final ContainerTarget target;
    private final ContainerApproach approach;
    private final Supplier<TaskModuleExecutor> open;
    private TaskModuleExecutor interaction;
    private TaskModuleResult terminal;

    public WarehouseVisit(NavigationPort navigation, ContainerTarget target,
            Supplier<TaskModuleExecutor> open) {
        this.target = target;
        this.approach = ContainerApproach.explicit(navigation, target, false);
        this.open = open;
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        TaskModuleResult result;
        if (interaction != null) {
            result = interaction.tick();
        } else {
            var status = approach.tick();
            if (status == NavigationStatus.NAVIGATING) return TaskModuleResult.running("正在前往仓库容器");
            if (status == NavigationStatus.FAILED) return terminal = TaskModuleResult.unreachable(target.position());
            interaction = open.get();
            result = interaction.start();
        }
        if (result.state() != TaskModuleState.RUNNING && result.state() != TaskModuleState.WAITING) {
            terminal = result;
        }
        return result;
    }

    @Override
    public void requestStop() {
        if (terminal != null) return;
        if (interaction != null) interaction.requestStop();
        else stopApproach();
    }

    @Override
    public boolean safeToStop() {
        return terminal != null || interaction == null || interaction.safeToStop();
    }

    @Override
    public void cancel() {
        if (terminal != null) return;
        if (interaction != null) interaction.cancel();
        else stopApproach();
    }

    public boolean interactionStarted() {
        return interaction != null;
    }

    public static TaskModuleExecutor declined(String reason) {
        return new TaskModuleExecutor() {
            public TaskModuleResult start() { return tick(); }
            public TaskModuleResult tick() { return TaskModuleResult.failed(reason); }
            public void cancel() {}
        };
    }

    private void stopApproach() {
        approach.cancel();
        terminal = TaskModuleResult.failed("已在开箱前停止");
    }
}
