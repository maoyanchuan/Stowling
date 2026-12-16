package dev.stowling.v2.runtime;

import dev.stowling.v2.model.CraftRestockResult;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Runtime-owned history survives browser refreshes and records events between monitor polls. */
public final class TaskDiagnosticLog {
    private final Runnable changed;

    public static final int CAPACITY = 20000;
    private static final java.util.regex.Pattern BEARER = java.util.regex.Pattern.compile(
            "(?i)Bearer\\s+[^\\s;,]+"
    );
    private static final java.util.regex.Pattern CREDENTIAL = java.util.regex.Pattern.compile(
            "(?i)((?:token|password|authorization|api[_-]?key)\\s*[:=]\\s*)[^\\s;,&]+"
    );
    private final String session = UUID.randomUUID().toString();
    private final Deque<Event> events = new ArrayDeque<>();
    private final Map<RepetitionKey, Repetition> repetitions = new LinkedHashMap<>();
    private final Map<UUID, TaskDiagnosticContext> contexts = new LinkedHashMap<>();
    private final Map<UUID, CraftRestockResult> restockResults = new LinkedHashMap<>();
    private final Clock clock;
    private final int capacity;
    private long sequence;
    private final java.util.LinkedHashSet<UUID> rotated = new java.util.LinkedHashSet<>();
    private volatile TaskDiagnosticArchive archive;

    public void clientTick(boolean playing) {
        var current = archive;
        if (current != null) current.stalls.heartbeat(playing);
    }

    public synchronized void enableArchive(java.nio.file.Path directory, String version) {
        archive = new TaskDiagnosticArchive(directory, version, clock);
    }

    public void closeArchive() {
        TaskDiagnosticArchive current;
        synchronized (this) {
            current = archive;
            archive = null;
        }
        if (current != null) current.close();
    }

    public TaskDiagnosticArchive.Download download() throws java.io.IOException {
        TaskDiagnosticArchive current;
        List<Event> recent;
        TaskDiagnosticContext context;
        synchronized (this) {
            current = archive;
            recent = events.stream().skip(Math.max(0, events.size() - 1000)).toList();
            context = recent.reversed().stream().map(row -> contexts.get(row.runId()))
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        }
        return TaskDiagnosticArchive.download(current, recent, context);
    }

    public TaskDiagnosticLog() {
        this(CAPACITY, Clock.systemUTC());
    }

    public TaskDiagnosticLog(int capacity, Clock clock) {
        this(capacity, clock, () -> {});
    }

    TaskDiagnosticLog(int capacity, Clock clock, Runnable changed) {
        this.changed = changed;
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        this.clock = java.util.Objects.requireNonNull(clock);
    }

    public synchronized void captureContext(UUID runId, TaskDiagnosticContext context) {
        if (contexts.putIfAbsent(runId, context) == null) changed.run();
        while (contexts.size() > 50) contexts.remove(contexts.keySet().iterator().next());
    }

    public synchronized void recordRestockResult(CraftRestockResult result) {
        restockResults.put(result.runId(), result);
        while (restockResults.size() > 50) restockResults.remove(restockResults.keySet().iterator().next());
        changed.run();
    }

    public synchronized void append(UUID runId, String phase, String step, String module,
            String kind, String operation, String details, long elapsedMillis, boolean repeatable) {
        Instant now = clock.instant();
        details = CREDENTIAL.matcher(BEARER.matcher(details).replaceAll("Bearer [redacted]"))
                .replaceAll("$1[redacted]");
        if (details.length() > 4000) details = details.substring(0, 4000) + "…";
        // Group alternating double-chest probes by target. Preserve the first position
        // each second and every change in reach, path and standing status.
        String signature = details;
        String target = "";
        if (repeatable && (operation.equals("navigation.reach") || operation.equals("navigation.standingRange"))) {
            int player = details.indexOf("; player=");
            int end = player < 0 ? -1 : details.indexOf(';', player + 2);
            if (end > player) {
                target = details.substring(0, player);
                signature = details.substring(end);
            }
        }
        var key = new RepetitionKey(runId, phase, step, module, kind, operation, target);
        Repetition prior = repetitions.get(key);
        int repeated = prior == null ? 0 : prior.repeated;
        if (repeatable && prior != null && prior.details.equals(signature)
                && now.toEpochMilli() - prior.time.toEpochMilli() < 1000) {
            prior.repeated++;
            return;
        }
        repetitions.put(key, new Repetition(signature, now));
        if (repetitions.size() > capacity) {
            repetitions.remove(repetitions.keySet().iterator().next());
        }
        var event = new Event(++sequence, now, runId, phase, step, module, kind, operation,
                details, Math.max(0, elapsedMillis), repeated);
        events.addLast(event);
        while (events.size() > capacity) {
            rotated.add(events.removeFirst().runId());
            if (rotated.size() > 100) rotated.removeFirst();
        }
        if (archive != null) archive.observe(event, events, contexts.get(runId), rotated.contains(runId));
        changed.run();
    }

    synchronized void removeRuns(Set<UUID> runIds) {
        rotated.removeAll(runIds);
        boolean removed = restockResults.keySet().removeAll(runIds);
        removed |= events.removeIf(event -> runIds.contains(event.runId()));
        if (contexts.keySet().removeAll(runIds) || removed) changed.run();
        repetitions.keySet().removeIf(key -> runIds.contains(key.runId()));
    }

    public synchronized Batch read(long after, int limit) {
        if (after < 0 || limit <= 0 || limit > CAPACITY) {
            throw new IllegalArgumentException("invalid diagnostic cursor or limit");
        }
        long first = events.isEmpty() ? sequence + 1 : events.getFirst().sequence();
        // A stale cursor from a previous runtime must not hide this runtime's records.
        long cursor = after > sequence ? 0 : after;
        List<Event> selected = events.stream().filter(event -> event.sequence() > cursor)
                .limit(limit).toList();
        long next = selected.isEmpty() ? sequence : selected.getLast().sequence();
        return new Batch(session, first, next, sequence, cursor < first - 1, selected);
    }

    public synchronized Batch readRun(UUID runId) {
        java.util.Objects.requireNonNull(runId, "runId");
        List<Event> selected = events.stream().filter(event -> runId.equals(event.runId())).toList();
        long first = selected.isEmpty() ? sequence + 1 : selected.getFirst().sequence();
        long last = selected.isEmpty() ? sequence : selected.getLast().sequence();
        boolean truncated = rotated.contains(runId);
        return new Batch(session, first, last, last, truncated, selected, contexts.get(runId), restockResults.get(runId));
    }

    public record Event(long sequence, Instant time, UUID runId, String phase, String step,
            String module, String kind, String operation, String details, long elapsedMillis,
            int repeated) {
    }

    public record Batch(String session, long firstAvailable, long nextSequence, long latestSequence,
            boolean truncated, List<Event> events, TaskDiagnosticContext context, CraftRestockResult restockResult) {
        public Batch(String session, long firstAvailable, long nextSequence, long latestSequence,
                boolean truncated, List<Event> events) {
            this(session, firstAvailable, nextSequence, latestSequence, truncated, events, null, null);
        }

        public Batch {
            events = List.copyOf(events);
        }
    }

    private record RepetitionKey(UUID runId, String phase, String step, String module, String kind, String operation, String target) {
    }

    private static final class Repetition {
        private final String details;
        private final Instant time;
        private int repeated;

        private Repetition(String details, Instant time) {
            this.details = details;
            this.time = time;
        }
    }
}
