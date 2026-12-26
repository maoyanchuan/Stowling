package dev.stowling.v2.runtime;

import com.stowling.modules.scheduler.SchedulerState;
import com.stowling.modules.scheduler.SchedulerSubmissionResult;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskTriggerDefinition;
import java.util.OptionalInt;
import java.util.UUID;

public interface TaskSchedulerPort {
    SchedulerSubmissionResult submit(AppConfig config, TaskDefinition task, TaskRunSnapshot run);

    void cancel(UUID runId);

    SchedulerState advance();

    default OptionalInt playerFoodLevel() {
        return OptionalInt.empty();
    }
    default boolean hasDroppedItems(AppConfig config, TaskTriggerDefinition trigger) {
        return false;
    }
}

