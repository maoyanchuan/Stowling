package dev.stowling.v2.runtime.modules;

import dev.stowling.domain.BlockPosition;
import java.util.Map;
import java.util.Objects;

public record TaskModuleResult(
        TaskModuleState state,
        String message,
        Map<String, Integer> unconfirmed,
        BlockPosition unreachableTarget,
        ContainerInteractionReceipt containerReceipt
) {
    public TaskModuleResult(TaskModuleState state, String message, Map<String, Integer> unconfirmed,
            BlockPosition unreachableTarget) {
        this(state, message, unconfirmed, unreachableTarget, null);
    }

    public TaskModuleResult(TaskModuleState state, String message, Map<String, Integer> unconfirmed) {
        this(state, message, unconfirmed, null);
    }

    public static TaskModuleResult unreachable(BlockPosition target) {
        return new TaskModuleResult(TaskModuleState.FAILED, "无法到达容器操作位置 " + target, Map.of(), target);
    }

    public TaskModuleResult(TaskModuleState state, String message) {
        this(state, message, Map.of());
    }

    public TaskModuleResult {
        state = Objects.requireNonNull(state, "state");
        message = Objects.requireNonNull(message, "message");
        unconfirmed = Map.copyOf(unconfirmed);
    }

    public static TaskModuleResult running(String message) {
        return new TaskModuleResult(TaskModuleState.RUNNING, message);
    }

    public static TaskModuleResult waiting(String message) {
        return new TaskModuleResult(TaskModuleState.WAITING, message);
    }

    public static TaskModuleResult succeeded(String message) {
        return new TaskModuleResult(TaskModuleState.SUCCEEDED, message);
    }

    public static TaskModuleResult failed(String message) {
        return new TaskModuleResult(TaskModuleState.FAILED, message);
    }

    public static TaskModuleResult unconfirmed(String reason, Map<String, Integer> items) {
        return new TaskModuleResult(TaskModuleState.FAILED, reason + "；在途数量未确认 " + items, items);
    }

    public static TaskModuleResult skipped(String message) {
        return new TaskModuleResult(TaskModuleState.SKIPPED, message);
    }
}
