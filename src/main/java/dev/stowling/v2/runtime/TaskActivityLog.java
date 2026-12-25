package dev.stowling.v2.runtime;

import java.time.Instant;
import java.util.UUID;

/** The task rail keeps business events independently of run snapshots and diagnostic rotation. */
public final class TaskActivityLog {
    public enum Kind { START, STAGE, PAUSE, RESUME, WARNING, RESULT }
    public record Entry(long id, UUID runId, String taskName, Instant time, Kind kind,
            TaskRunState state, String message, UUID anomalyId) {}
}
