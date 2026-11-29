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
        String location = position != null
                ? position.x() + ", " + position.y() + ", " + position.z()
                : stage == null || stage.isBlank() ? "任务执行" : stage.trim();
        TaskAnomalyRecord entry = new TaskAnomalyRecord(
                UUID.randomUUID(),
                taskId,
                taskName,
                runId,
                location,
                dimension,
                reason,
                occurredAt == null ? Instant.now() : occurredAt
        );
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
