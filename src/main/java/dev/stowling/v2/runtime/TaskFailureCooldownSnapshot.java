package dev.stowling.v2.runtime;

import java.time.Instant;
import java.util.UUID;

public record TaskFailureCooldownSnapshot(UUID taskId, String taskName, int consecutiveFailures,
        long cooldownSeconds, long remainingSeconds, Instant until, String lastReason) {}
