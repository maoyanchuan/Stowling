package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import java.util.Map;

/** Test storage exposing only the counted, single-container request. */
interface CountedWithdrawalTestPort extends StorageAutomationPort {
    @Override
    default TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target, Map<String, Integer> items) {
        throw new AssertionError("unexpected deposit");
    }

    @Override
    default TaskModuleExecutor cleanup(TaskExecutionContext context) {
        throw new AssertionError("unexpected cleanup");
    }
}
