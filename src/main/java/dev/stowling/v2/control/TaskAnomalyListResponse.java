package dev.stowling.v2.control;

import dev.stowling.v2.runtime.TaskAnomalyRecord;
import dev.stowling.v2.runtime.TaskFailureCooldownSnapshot;
import java.util.List;

public record TaskAnomalyListResponse(List<TaskAnomalyRecord> items,
        List<TaskFailureCooldownSnapshot> cooldowns) {
    public TaskAnomalyListResponse(List<TaskAnomalyRecord> items) {
        this(items, List.of());
    }

    public TaskAnomalyListResponse {
        cooldowns = List.copyOf(cooldowns);
        items = items == null ? List.of() : List.copyOf(items);
    }
}
