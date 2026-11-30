package dev.stowling.v2.runtime;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

final class TaskFailureCooldownTracker {
    private static final long[] COOLDOWN_LADDER_SECONDS = {60, 180, 300, 600, 1800, 3600};
    private final Map<UUID, TaskFailureCooldownSnapshot> failures = new LinkedHashMap<>();

    TaskFailureCooldownSnapshot recordFailure(UUID taskId, String taskName, String reason, Instant now) {
        var previous = failures.get(taskId);
        int count = previous == null ? 1 : previous.consecutiveFailures() + 1;
        long seconds = COOLDOWN_LADDER_SECONDS[Math.min(count, COOLDOWN_LADDER_SECONDS.length) - 1];
        var entry = new TaskFailureCooldownSnapshot(taskId, taskName, count, seconds, seconds,
                now.plusSeconds(seconds), reason);
        failures.put(taskId, entry);
        return entry;
    }

    void clear(UUID taskId) {
        failures.remove(taskId);
    }

    void retainTasks(Set<UUID> enabled) {
        failures.keySet().retainAll(enabled);
    }

    void clearAll() {
        failures.clear();
    }

    Optional<TaskFailureCooldownSnapshot> activeCooldown(UUID taskId, Instant now) {
        var entry = failures.get(taskId);
        if (entry == null || !entry.until().isAfter(now)) return Optional.empty();
        var remaining = Duration.between(now, entry.until());
        long seconds = remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        return Optional.of(new TaskFailureCooldownSnapshot(taskId, entry.taskName(),
                entry.consecutiveFailures(), entry.cooldownSeconds(), seconds, entry.until(), entry.lastReason()));
    }

    List<TaskFailureCooldownSnapshot> activeSnapshots(Instant now) {
        return failures.keySet().stream().flatMap(id -> activeCooldown(id, now).stream()).toList();
    }
}
