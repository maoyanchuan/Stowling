package dev.stowling.v2.runtime;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record TaskAnomalyRecord(
        UUID id,
        UUID taskId,
        String taskName,
        UUID runId,
        String location,
        String dimension,
        String reason,
        Instant occurredAt,
        String severity,
        int occurrences
) {
    public TaskAnomalyRecord(UUID id, UUID taskId, String taskName, UUID runId, String location,
            String dimension, String reason, Instant occurredAt) {
        this(id, taskId, taskName, runId, location, dimension, reason, occurredAt, "WARNING", 1);
    }

    public TaskAnomalyRecord {
        id = Objects.requireNonNull(id, "id");
        taskName = taskName == null || taskName.isBlank() ? "任务" : taskName.trim();
        location = location == null ? "" : location.trim();
        dimension = dimension == null ? "" : dimension.trim();
        reason = reason == null || reason.isBlank() ? "未知异常" : reason.trim();
        occurredAt = Objects.requireNonNull(occurredAt, "occurredAt");
    }
}
