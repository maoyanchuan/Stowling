package dev.stowling.v2.runtime;

import dev.stowling.v2.runtime.TaskDiagnosticLog.Event;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;

/** The watchdog never calls back into the game, task manager or synchronized diagnostic log. */
final class TaskStallMonitor implements AutoCloseable {
    private static final int KEEP = 3;
    private static final int MAX_BYTES = 24_000;
    private static final long THRESHOLD = TimeUnit.SECONDS.toNanos(10);
    private static final long FOLLOW_UP = TimeUnit.SECONDS.toNanos(5);
    private final Path directory;
    private final String version;
    private final Clock clock;
    private final LongSupplier nanos;
    private final ScheduledExecutorService worker;
    private final AtomicReferenceArray<Trace> recent = new AtomicReferenceArray<>(24);
    private volatile Pulse pulse;
    private volatile String warning = "";

    private record Trace(Event event, String task) {}
    private record Pulse(Thread client, long time) {}
    private record Capture(Pulse pulse, Path file, String first, long elapsed, boolean complete) {}
    private Capture saved;

    TaskStallMonitor(Path directory, String version, Clock clock) {
        this(directory, version, clock, System::nanoTime);
        worker.scheduleWithFixedDelay(this::check, 1, 1, TimeUnit.SECONDS);
    }

    TaskStallMonitor(Path directory, String version, Clock clock, LongSupplier nanos) {
        this.directory = directory;
        this.version = version;
        this.clock = clock;
        this.nanos = nanos;
        worker = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("stowling-stall-monitor").factory());
    }

    void heartbeat(boolean playing) {
        if (playing) {
            pulse = new Pulse(Thread.currentThread(), nanos.getAsLong());
        } else if (pulse != null) {
            pulse = null;
            for (int i = 0; i < recent.length(); i++) recent.set(i, null);
        }
    }

    void record(Event event, String task) {
        if (pulse != null && !event.operation().equals("QUEUED")) {
            recent.set(Math.floorMod(event.sequence(), recent.length()), new Trace(event, task));
        }
    }

    void check() {
        try {
            Pulse current = pulse;
            if (current == null || !current.client.isAlive()) return;
            long elapsed = nanos.getAsLong() - current.time;
            boolean again = saved != null && saved.pulse == current;
            if (elapsed < THRESHOLD || again && (saved.complete || elapsed - saved.elapsed < FOLLOW_UP)) {
                return;
            }
            var now = clock.instant();
            var text = new StringBuilder(again ? saved.first : "Stowling " + version + " · 疑似卡死\n");
            text.append(now).append("  游戏主线程连续 ")
                    .append(TimeUnit.NANOSECONDS.toSeconds(elapsed)).append(" 秒未更新\n");
            if (!again) appendEvents(text);
            appendThreads(text, current.client);
            if (pulse != current) return;
            var file = again ? saved.file : directory.resolve("stall-" + now.toEpochMilli() + ".txt");
            String report = bounded(text.toString(), again ? MAX_BYTES : 15_000);
            write(file, report);
            saved = new Capture(current, file, report, elapsed, again);
            warning = "";
            prune();
        } catch (IOException | RuntimeException error) {
            warning = "部分卡死现场保存或清理失败，请检查磁盘可用空间和写入权限。\n";
        }
    }

    private void appendEvents(StringBuilder text) {
        var traces = new java.util.ArrayList<Trace>();
        for (int i = 0; i < recent.length(); i++) {
            Trace entry = recent.get(i);
            if (entry != null) traces.add(entry);
        }
        traces.sort(Comparator.comparingLong(t -> t.event.sequence()));
        if (traces.isEmpty()) {
            text.append("本次进入世界后尚无任务记录。\n");
            return;
        }
        var last = traces.getLast();
        text.append("最后记录的任务  ").append(last.task).append("  ")
                .append(last.event.runId()).append("\n最近操作（由新到旧）\n");
        for (var trace : traces.reversed()) {
            var row = trace.event;
            if (!row.runId().equals(last.event.runId())) continue;
            text.append(row.time()).append(' ').append(row.phase()).append(' ').append(row.step())
                    .append(' ').append(row.module()).append(' ').append(row.operation()).append(' ')
                    .append(row.details(), 0, Math.min(200, row.details().length())).append('\n');
            if (text.length() >= 2600) break;
        }
    }

    private static void appendThreads(StringBuilder text, Thread client) {
        text.append("游戏主线程及相关等待情况\n");
        try {
            var bean = ManagementFactory.getThreadMXBean();
            var seen = new HashSet<Long>();
            long id = client.threadId();
            while (id > 0 && seen.add(id) && seen.size() <= 5) {
                ThreadInfo thread = bean.getThreadInfo(id, seen.size() == 1 ? 80 : 24);
                if (thread == null) break;
                appendThread(text, thread);
                id = thread.getLockOwnerId();
            }
            for (var info : bean.getThreadInfo(bean.getAllThreadIds())) {
                if (info != null && info.getThreadName().startsWith("stowling-v2-control-")
                        && seen.add(info.getThreadId())) {
                    var web = bean.getThreadInfo(info.getThreadId(), 12);
                    if (web != null && java.util.Arrays.stream(web.getStackTrace())
                            .anyMatch(frame -> frame.getClassName().startsWith("dev.stowling."))) {
                        appendThread(text, web);
                    }
                }
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Some game runtimes omit java.management.
            text.append(client.getName()).append("  ").append(client.getState()).append('\n');
            for (var frame : client.getStackTrace()) text.append("  at ").append(frame).append('\n');
        }
    }

    private static void appendThread(StringBuilder text, ThreadInfo thread) {
        text.append(thread.getThreadName()).append(" #").append(thread.getThreadId())
                .append(' ').append(thread.getThreadState());
        if (thread.getLockName() != null) text.append(" 等待 ").append(thread.getLockName());
        if (thread.getLockOwnerId() > 0) text.append(" 持有者 #").append(thread.getLockOwnerId());
        text.append('\n');
        for (var frame : thread.getStackTrace()) text.append("  at ").append(frame).append('\n');
    }

    private static String bounded(String report, int limit) {
        byte[] bytes = report.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= limit) return report;
        int end = limit - 40;
        while (end > 0 && bytes[end - 1] != '\n') end--;
        return new String(bytes, 0, end, StandardCharsets.UTF_8) + "（已截短）\n";
    }

    private void write(Path file, String text) throws IOException {
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "stall-", ".tmp");
        try {
            Files.writeString(temp, text);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private List<Path> reports() throws IOException {
        if (!Files.isDirectory(directory)) return List.of();
        try (var stream = Files.list(directory)) {
            return stream.filter(p -> p.getFileName().toString().matches("stall-[0-9]{13}\\.txt"))
                    .filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.reverseOrder()).toList();
        }
    }

    private boolean expired(Path file) {
        long time = Long.parseLong(file.getFileName().toString().substring(6, 19));
        return time <= clock.millis() - Duration.ofDays(1).toMillis();
    }

    void prune() throws IOException {
        int count = 0;
        for (var path : reports()) {
            if (expired(path) || ++count > KEEP) Files.deleteIfExists(path);
        }
    }

    int include(Map<String, String> files, StringBuilder summary) {
        summary.append(warning);
        int count = 0;
        try {
            for (var path : reports()) {
                if (count >= KEEP) break;
                if (expired(path)) continue;
                String text;
                try {
                    if (Files.size(path) > MAX_BYTES) continue;
                    text = Files.readString(path);
                } catch (IOException damaged) {
                    summary.append("一份卡死记录无法读取。\n");
                    continue;
                }
                String name = "卡死现场-" + (++count) + ".txt";
                files.put(name, text);
                summary.append("[").append(name).append("] ")
                        .append(text.lines().skip(1).findFirst().orElse("疑似卡死")).append('\n');
            }
        } catch (IOException | RuntimeException error) {
            summary.append("部分卡死记录无法读取。\n");
        }
        return count * MAX_BYTES;
    }

    @Override
    public void close() {
        pulse = null;
        worker.shutdownNow();
    }
}
