package dev.stowling.v2.control;

import dev.stowling.v2.runtime.TaskAnomalyRecord;
import java.util.List;

public record TaskAnomalyListResponse(List<TaskAnomalyRecord> items) {
    public TaskAnomalyListResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
