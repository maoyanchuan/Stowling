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

/** Evidence from complete reads, never an inventory authority. One instance per world scope. */
public final class SmartRefresh {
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

    private record Entry(BlockPosition position, long checked, long sampled, double heat,
            int quiet, int[] hours, Map<String, Integer> expected, Map<String, Double> loss,
            boolean uncertain) {}

    private final Clock clock;
    private final Path file;
    private final Map<BlockPosition, Entry> entries = new HashMap<>();
    private boolean scheduled;

    public SmartRefresh() {
        this(Clock.systemDefaultZone(), null);
    }

    public SmartRefresh(Clock clock, Path file) {
        this.clock = clock;
        this.file = file;
        if (file == null || !Files.isRegularFile(file)) return;
        try (var reader = Files.newBufferedReader(file)) {
            for (var e : JSON.fromJson(reader, Entry[].class)) {
                if (e != null && e.position != null && e.hours != null && e.hours.length == 24
                        && e.expected != null && e.loss != null && e.checked > clock.millis() - 30 * DAY) {
                    entries.put(e.position, e);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            entries.clear(); // Missing evidence means inspect again.
        }
    }

    public synchronized Advice advice(BlockPosition pos, String item, boolean quietArea) {
        long now = clock.millis();
        var e = entries.get(pos);
        if (e == null) return new Advice(false, true, false, false, now, 0);
        long age = Math.max(0, now - e.checked);
        double decay = Math.pow(0.5, Math.max(0, now - e.sampled) / (3.0 * DAY));
        double loss = e.loss.getOrDefault(item, 0.0) * decay;
        boolean hot = e.heat * decay >= 0.48;
        long interval = hot ? 10 * MINUTE : (30 * MINUTE) << Math.min(5, e.quiet);
        if (quietArea && !hot) interval *= 4;
        if (e.hours[hour(now)] >= 2) interval /= 2;
        if (loss > 0 && e.expected.getOrDefault(item, 0) <= loss) interval /= 2;
        interval = Math.clamp(interval, 5 * MINUTE, DAY);
        boolean due = e.uncertain || e.checked > now || age >= interval;
        return new Advice(true, due, hot, e.uncertain, due ? now : e.checked + interval, loss);
    }

    private int hour(long time) {
        return Instant.ofEpochMilli(time).atZone(clock.getZone()).getHour();
    }

    /** A final receipt resets the expected balance. Only a later independent read measures drift. */
    public synchronized void record(BlockPosition pos, Map<String, Integer> counts, boolean inspection) {
        long now = clock.millis();
        var old = entries.get(pos);
        if (old == null || now < old.checked) {
            entries.put(pos, new Entry(pos, now, now, 0, 0, new int[24], Map.copyOf(counts),
                    Map.of(), false));
        } else {
            boolean sample = inspection && !old.uncertain;
            boolean changed = sample && !old.expected.equals(counts);
            long elapsed = now - old.checked;
            double heat = old.heat;
            int quiet = old.quiet;
            var loss = new HashMap<>(old.loss);
            var hours = old.hours.clone();
            // Do not count repeated reads in the same operation as quiet periods.
            boolean measure = changed || sample && elapsed >= 5 * MINUTE;
            if (measure) {
                double weight = Math.pow(0.5, (now - old.sampled) / (3.0 * DAY));
                heat = heat * weight * 0.7 + (changed ? 0.3 : 0);
                quiet = changed ? 0 : Math.min(5, quiet + 1);
                loss.replaceAll((key, value) -> value * weight * 0.7);
                loss.values().removeIf(value -> value < 0.01);
                int h = hour(now);
                if (changed) {
                    hours[h] = Math.min(8, hours[h] + 1);
                    double scale = 0.3 * HOUR / Math.max(5 * MINUTE, elapsed);
                    old.expected.forEach((id, before) -> {
                        int taken = before - counts.getOrDefault(id, 0);
                        if (taken > 0) loss.merge(id, taken * scale, Double::sum);
                    });
                } else hours[h] = Math.max(0, hours[h] - 1);
            }
            entries.put(pos, new Entry(pos, now, measure ? now : old.sampled, heat, quiet,
                    hours, Map.copyOf(counts), Map.copyOf(loss), false));
        }
        schedule();
    }

    public synchronized void invalidate(BlockPosition pos) {
        var e = entries.get(pos);
        if (e == null || e.uncertain) return;
        entries.put(pos, new Entry(pos, e.checked, e.sampled, e.heat, e.quiet, e.hours,
                e.expected, e.loss, true));
        schedule();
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
                    "无法保存刷新记录，继续使用本次会话记录", ex);
        }
    }
}
