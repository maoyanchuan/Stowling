package dev.stowling.v2.control;

import dev.stowling.v2.model.TaskCleanupPolicy;

import dev.stowling.v2.model.TaskInterruptionMode;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskSchedule;
import java.util.List;
import java.util.UUID;

public record TaskUpdateRequest(
        String revision,
        String name,
        TaskPriority priority,
        boolean repeatWhenIdle,
        List<TaskStepRequest> steps,
        TaskInterruptionMode interruptionMode,
        String interruptionTaskRef,
        boolean defaultInterruptionFlow,
        boolean requeueAfterInterruption,
        UUID folderId,
        TaskCleanupPolicy cleanupPolicy,
        TaskSchedule schedule,
        boolean errorSkipEnabled,
        boolean failureCooldownEnabled
) {
    public TaskUpdateRequest(String revision, String name, TaskPriority priority,
            boolean repeatWhenIdle, List<TaskStepRequest> steps,
            TaskInterruptionMode interruptionMode, String interruptionTaskRef,
            boolean defaultInterruptionFlow, boolean requeueAfterInterruption, UUID folderId,
            TaskCleanupPolicy cleanupPolicy, TaskSchedule schedule) {
        this(revision, name, priority, repeatWhenIdle, steps, interruptionMode,
                interruptionTaskRef, defaultInterruptionFlow, requeueAfterInterruption, folderId,
                cleanupPolicy, schedule, false, false);
    }

    public TaskUpdateRequest(String revision, String name, TaskPriority priority,
            boolean repeatWhenIdle, List<TaskStepRequest> steps,
            TaskInterruptionMode interruptionMode, String interruptionTaskRef,
            boolean defaultInterruptionFlow, boolean requeueAfterInterruption, UUID folderId,
            TaskCleanupPolicy cleanupPolicy) {
        this(revision, name, priority, repeatWhenIdle, steps, interruptionMode,
                interruptionTaskRef, defaultInterruptionFlow, requeueAfterInterruption, folderId,
                cleanupPolicy, null, false, false);
    }

    public TaskUpdateRequest(
            String revision,
            String name,
            TaskPriority priority,
            boolean repeatWhenIdle,
            List<TaskStepRequest> steps,
            TaskInterruptionMode interruptionMode,
            String interruptionTaskRef,
            boolean defaultInterruptionFlow,
            boolean requeueAfterInterruption,
            UUID folderId
    ) {
        this(revision, name, priority, repeatWhenIdle, steps, interruptionMode,
                interruptionTaskRef, defaultInterruptionFlow, requeueAfterInterruption,
                folderId, null);
    }

    public TaskUpdateRequest {
        steps = List.copyOf(steps);
    }

    public TaskUpdateRequest(
            String revision,
            String name,
            TaskPriority priority,
            boolean repeatWhenIdle,
            List<TaskStepRequest> steps
    ) {
        this(
                revision,
                name,
                priority,
                repeatWhenIdle,
                steps,
                TaskInterruptionMode.DEFAULT,
                null,
                false,
                false,
                null
        );
    }

    public TaskUpdateRequest(
            String revision,
            String name,
            TaskPriority priority,
            boolean repeatWhenIdle,
            List<TaskStepRequest> steps,
            TaskInterruptionMode interruptionMode,
            String interruptionTaskRef,
            boolean defaultInterruptionFlow,
            boolean requeueAfterInterruption
    ) {
        this(
                revision,
                name,
                priority,
                repeatWhenIdle,
                steps,
                interruptionMode,
                interruptionTaskRef,
                defaultInterruptionFlow,
                requeueAfterInterruption,
                null
        );
    }

    public TaskUpdateRequest(
            String revision,
            String name,
            List<TaskStepRequest> steps
    ) {
        this(revision, name, TaskPriority.NORMAL, false, steps);
    }
}
