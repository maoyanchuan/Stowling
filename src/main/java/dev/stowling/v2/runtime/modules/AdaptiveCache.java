package dev.stowling.v2.runtime.modules;

import com.google.gson.Gson;
import dev.stowling.domain.BlockPosition;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Evidence from complete reads, never an inventory authority. One instance per world scope. */
public final class AdaptiveCache {
    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static final long DAY = 24 * HOUR;
    private static final Gson JSON = new Gson();
    private static final java.util.concurrent.ScheduledExecutorService IO =
            Executors.newSingleThreadScheduledExecutor(r -> {
                var thread = new Thread(r, "Stowling refresh history");
                thread.setDaemon(true);
                return thread;
            });

    public record Advice(boolean known, boolean due, boolean frequent, boolean uncertain,
            long nextCheck, double hourlyLoss) {
        public boolean checkBeforeRelying() {
            return uncertain || due && known;
        }
    }

    // Both rates are per hour. The prior is used only while there is little evidence.
    private static final double PRIOR_CHANGES = 0.28;
    private static final double MIN_CONFIDENCE = 0.80;
    private static final double RISK_LIMIT = -Math.log(MIN_CONFIDENCE);

    // Gson gives the additional fields zero values for records from earlier versions.
    private record Entry(BlockPosition position, long checked, long sampled, double heat,
            int quiet, int[] hours, Map<String, Integer> expected, Map<String, Double> loss,
            boolean uncertain, double exposure, double changes, long matches, long comparisons) {}

    private static final class Activity {
        double changes;
        double exposure;
        long sampled;

        void add(long now, Entry entry, int sign) {
            double weight = decay(now, sampled);
            double contribution = sign * decay(now, entry.sampled);
            changes = changes * weight + contribution * entry.changes;
            exposure = exposure * weight + contribution * entry.exposure;
            sampled = now;
        }
    }

    private final Map<String, Activity> groups = new HashMap<>();
    private Function<BlockPosition, String> groupOf = ignored -> null;
    private final Clock clock;
    private final Path file;
    private final Map<BlockPosition, Entry> entries = new HashMap<>();
    private boolean scheduled;

    public AdaptiveCache() {
        this(Clock.systemDefaultZone(), null);
    }

    public AdaptiveCache(Clock clock, Path file) {
        this.clock = clock;
        this.file = file;
        if (file == null || !Files.isRegularFile(file)) return;
        try (var reader = Files.newBufferedReader(file)) {
            var saved = JSON.fromJson(reader, Entry[].class);
            if (saved == null) return;
            for (var e : saved) {
                if (e != null && e.position != null && e.hours != null && e.hours.length == 24
                        && e.expected != null && e.loss != null && e.checked > clock.millis() - 30 * DAY) {
                    entries.put(e.position, e);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            entries.clear();
        }
    }

    /** Rebuild only when warehouse membership changes. Do not pool unrelated unassigned bins. */
    synchronized void groupBy(Function<BlockPosition, String> resolver) {
        groupOf = resolver;
        groups.clear();
        long now = clock.millis();
        for (var e : entries.values()) {
            var group = resolver.apply(e.position);
            if (group != null) groups.computeIfAbsent(group, k -> new Activity()).add(now, e, 1);
        }
    }

    private static double decay(long now, long sampled) {
        return Math.pow(0.5, Math.max(0, now - sampled) / (3.0 * DAY));
    }

    // Exclude this bin from the warehouse prior. Each additional observed hour shifts
    // weight toward the bin's own rate. A long gap contains at most one observed change.
    private double changeRate(Entry e, long now, double weight) {
        var area = groups.get(groupOf.apply(e.position));
        double prior = PRIOR_CHANGES;
        if (area != null) {
            double scale = decay(now, area.sampled);
            double changes = Math.max(0, area.changes * scale - e.changes * weight);
            double hours = Math.max(0, area.exposure * scale - e.exposure * weight);
            prior = (PRIOR_CHANGES + changes) / (1 + hours);
        }
        return (prior + e.changes * weight) / (1 + e.exposure * weight);
    }

    public synchronized Advice advice(BlockPosition pos, String item, boolean quietArea) {
        long now = clock.millis();
        var e = entries.get(pos);
        if (e == null) return new Advice(false, true, false, false, now, 0);
        double weight = decay(now, e.sampled);
        double loss = e.loss.getOrDefault(item, 0.0) * weight;
        double rate = changeRate(e, now, weight);
        boolean hot = e.heat * weight >= 0.48 || rate > 1;
        if (quietArea && !hot) rate *= 0.5;
        rate *= 1 + 0.15 * e.hours[hour(now)] * weight;
        rate *= 1 + e.heat * weight;
        rate /= 1 + Math.log1p(e.quiet) * weight;
        if (loss > 0 && e.expected.getOrDefault(item, 0) <= loss) rate *= 2;
        // P(no external change over t hours) = exp(-rate * t).
        long interval = Math.max(1L, Math.round(HOUR * RISK_LIMIT / rate));
        boolean due = e.uncertain || e.checked > now || now - e.checked >= interval;
        return new Advice(true, due, hot, e.uncertain, due ? now : e.checked + interval, loss);
    }

    private int hour(long time) {
        return Instant.ofEpochMilli(time).atZone(clock.getZone()).getHour();
    }

    /** Robot transfers replace the baseline but are never independent comparisons. */
    public synchronized void record(BlockPosition pos, Map<String, Integer> counts, boolean inspection) {
        long now = clock.millis();
        var old = entries.get(pos);
        Entry next;
        if (old == null || now < old.checked) {
            next = new Entry(pos, now, now, 0, 0, new int[24], Map.copyOf(counts),
                    Map.of(), false, 0, 0, 0, 0);
        } else {
            boolean changed = !old.expected.equals(counts);
            long elapsed = now - old.checked;
            // An immediate duplicate read is not evidence of a quiet warehouse.
            boolean sample = inspection && !old.uncertain && (changed || elapsed >= MINUTE);
            double weight = sample ? decay(now, old.sampled) : 1;
            double heat = old.heat;
            int quiet = old.quiet;
            int[] hours = old.hours;
            var loss = new HashMap<>(old.loss);
            double exposure = old.exposure;
            double changes = old.changes;
            if (sample) {
                heat = heat * weight * 0.7 + (changed ? 0.3 : 0);
                quiet = changed ? 0 : Math.min(100, quiet + 1);
                hours = hours.clone();
                loss.replaceAll((key, value) -> value * weight * 0.7);
                loss.values().removeIf(value -> value < 0.01);
                int h = hour(now);
                double observedHours = Math.max(MINUTE, elapsed) / (double) HOUR;
                exposure = exposure * weight + observedHours;
                changes = changes * weight + (changed ? 1 : 0);
                if (changed) {
                    hours[h] = Math.min(8, hours[h] + 1);
                    old.expected.forEach((id, before) -> {
                        int taken = before - counts.getOrDefault(id, 0);
                        if (taken > 0) loss.merge(id, taken * 0.3 / observedHours, Double::sum);
                    });
                } else hours[h] = Math.max(0, hours[h] - 1);
            }
            next = new Entry(pos, now, sample ? now : old.sampled, heat, quiet, hours,
                    Map.copyOf(counts), Map.copyOf(loss), false, exposure, changes,
                    old.matches + (sample && !changed ? 1 : 0), old.comparisons + (sample ? 1 : 0));
        }
        var group = groupOf.apply(pos);
        if (group != null) {
            var activity = groups.computeIfAbsent(group, k -> new Activity());
            if (old != null) activity.add(now, old, -1);
            activity.add(now, next, 1);
        }
        entries.put(pos, next);
        schedule();
    }

    public synchronized void invalidate(BlockPosition pos) {
        var e = entries.get(pos);
        if (e == null || e.uncertain) return;
        entries.put(pos, new Entry(pos, e.checked, e.sampled, e.heat, e.quiet, e.hours,
                e.expected, e.loss, true, e.exposure, e.changes, e.matches, e.comparisons));
        schedule();
    }

    record Accuracy(long matches, long comparisons) {}

    synchronized Accuracy accuracy(BlockPosition position) {
        var e = entries.get(position);
        return e == null ? new Accuracy(0, 0) : new Accuracy(e.matches, e.comparisons);
    }

    private void schedule() {
        if (file == null || scheduled) return;
        scheduled = true;
        IO.schedule(this::save, 3, TimeUnit.SECONDS);
    }

    void save() {
        List<Entry> copy;
        synchronized (this) {
            scheduled = false;
            copy = List.copyOf(entries.values());
        }
        try {
            Files.createDirectories(file.getParent());
            var tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (var out = Files.newBufferedWriter(tmp)) {
                JSON.toJson(copy, out);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            System.getLogger("Stowling").log(System.Logger.Level.WARNING,
                    "无法保存自适应缓存记录，继续使用本次会话记录", ex);
        }
    }
}
