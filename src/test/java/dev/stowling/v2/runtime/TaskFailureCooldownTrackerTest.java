package dev.stowling.v2.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TaskFailureCooldownTrackerTest {
    @Test
    void expiredFailuresAdvanceIndependentlyUntilSuccessOrCancellation() {
        var tracker = new TaskFailureCooldownTracker();
        UUID task = UUID.randomUUID(), other = UUID.randomUUID();
        Instant now = Instant.EPOCH;
        int count = 0;
        for (long seconds : new long[]{60, 180, 300, 600, 1800, 3600, 3600}) {
            var entry = tracker.recordFailure(task, "A", "failure " + count, now);
            assertEquals(++count, entry.consecutiveFailures());
            assertEquals(seconds, entry.cooldownSeconds());
            now = now.plusSeconds(seconds);
            assertEquals(1, tracker.activeCooldown(task, now.minusNanos(1)).orElseThrow().remainingSeconds());
            assertTrue(tracker.activeSnapshots(now).isEmpty());
        }
        assertEquals(1, tracker.recordFailure(other, "B", "other", now).consecutiveFailures());
        tracker.recordSuccess(task);
        assertEquals(1, tracker.recordFailure(task, "A", "again", now).consecutiveFailures());
        tracker.clear(task);
        assertEquals(other, tracker.activeSnapshots(now).getFirst().taskId());
        assertEquals(1, tracker.recordFailure(task, "A", "again", now).consecutiveFailures());
        tracker.clearAll();
        assertTrue(tracker.activeSnapshots(now).isEmpty());
        assertEquals(1, tracker.recordFailure(other, "B", "again", now).consecutiveFailures());
    }

    @Test
    void repeatedAnomaliesRetainTheirIdAndMoveToTheFrontWithTheLatestRun() {
        var log = new TaskAnomalyLog();
        UUID task = UUID.randomUUID(), run = UUID.randomUUID();
        var first = log.record(task, "A", null, null, "", "阶段", "原因", Instant.EPOCH, "DANGER");
        log.record(task, "A", null, null, "", "阶段", "原因", Instant.EPOCH);
        var latest = log.record(task, "A", run, null, "", "阶段", "原因", Instant.MAX, "DANGER");
        assertEquals(2, log.list().size());
        assertEquals(first.id(), latest.id());
        assertEquals(run, latest.runId());
        assertEquals(Instant.MAX, latest.occurredAt());
        assertEquals(latest, log.list().getFirst());
        assertEquals(2, latest.occurrences());
        assertEquals("WARNING", log.list().getLast().severity());
    }
}
