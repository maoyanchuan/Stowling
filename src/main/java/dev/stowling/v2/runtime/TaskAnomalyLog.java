package dev.stowling.v2.runtime;

import dev.stowling.domain.BlockPosition;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/** Bounded in-memory anomaly feed displayed on the status overview page. */
public final class TaskAnomalyLog {
    public static final int CAPACITY = 100;

    private final Deque<TaskAnomalyRecord> records = new ArrayDeque<>();

    public synchronized TaskAnomalyRecord record(
            UUID taskId,
            String taskName,
            UUID runId,
            BlockPosition position,
            String dimension,
            String stage,
            String reason,
            Instant occurredAt
    ) {
        return record(taskId, taskName, runId, position, dimension, stage, reason, occurredAt, "WARNING");
    }

    public synchronized TaskAnomalyRecord record(UUID taskId, String taskName, UUID runId,
            BlockPosition position, String dimension, String stage, String reason, Instant occurredAt,
            String severity) {
        return record(taskId, taskName, runId, position, dimension, stage, reason, occurredAt, severity, true);
    }

    public synchronized TaskAnomalyRecord record(UUID taskId, String taskName, UUID runId,
            BlockPosition position, String dimension, String stage, String reason, Instant occurredAt,
            String severity, boolean foldOccurrences) {
        String location = position != null
                ? position.x() + ", " + position.y() + ", " + position.z()
                : stage == null || stage.isBlank() ? "任务执行" : stage.trim();
        String normalizedReason = reason == null || reason.isBlank() ? "未知异常" : reason.trim();
        UUID id = UUID.randomUUID();
        int occurrences = 1;
        if (foldOccurrences) {
            var iterator = records.iterator();
            while (iterator.hasNext()) {
                var previous = iterator.next();
                if (java.util.Objects.equals(previous.taskId(), taskId) && previous.location().equals(location)
                        && previous.reason().equals(normalizedReason) && previous.severity().equals(severity)) {
                    id = previous.id();
                    occurrences = previous.occurrences() + 1;
                    iterator.remove();
                    break;
                }
            }
        }
        var entry = new TaskAnomalyRecord(id, taskId, taskName, runId, location, dimension,
                normalizedReason, occurredAt == null ? Instant.now() : occurredAt, severity, occurrences);
        records.addFirst(entry);
        while (records.size() > CAPACITY) {
            records.removeLast();
        }
        return entry;
    }

    public synchronized List<TaskAnomalyRecord> list() {
        return List.copyOf(new ArrayList<>(records));
    }

    public synchronized boolean remove(UUID id) {
        if (id == null) return false;
        return records.removeIf(entry -> id.equals(entry.id()));
    }

    public synchronized void clear() {
        records.clear();
    }
}
