package dev.stowling.v2.runtime;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.stowling.v2.runtime.TaskDiagnosticLog.Event;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Only the short incident window is written to disk. No I/O under the game log lock. */
public final class TaskDiagnosticArchive implements AutoCloseable {
    private static final int KEEP = 10;
    private static final int BEFORE = 60;
    private static final int AFTER = 15;
    private static final int LIMIT = 500_000;
    private static final String SUMMARY = "异常汇总.txt";
    private static final String SCENE = "异常现场.tsv";
    private static final String SETTINGS = "异常任务配置.json";
    private static final String HEADER = "序号\t时间\t运行ID\t阶段\t步骤\t模块\t类型\t接口/操作\t耗时毫秒\t合并次数\t详情\n";
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    private final Path directory;
    private final String version;
    private final Clock clock;
    final TaskStallMonitor stalls;
    private final Map<Long, Window> pending = new LinkedHashMap<>();
    private final ScheduledThreadPoolExecutor writer =
            new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon()
                    .name("stowling-diagnostics").factory());
    private volatile String warning = "";

    public record Download(String version, byte[] bytes) {}

    private record Window(Event cause, TaskDiagnosticContext context, List<Event> events,
            boolean rotated) {
        Window snapshot() {
            return new Window(cause, context, List.copyOf(events), rotated);
        }
    }

    TaskDiagnosticArchive(Path directory, String version, Clock clock) {
        this.directory = directory;
        this.version = version;
        this.clock = clock;
        stalls = new TaskStallMonitor(directory, version, clock);
        writer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        writer.execute(this::prune);
        writer.scheduleWithFixedDelay(this::prune, 1, 1, TimeUnit.HOURS);
    }

    private static boolean incident(Event event) {
        return switch (event.kind()) {
            case "ERROR", "ANOMALY", "TIMEOUT" -> true;
            case "INVENTORY" -> event.operation().equals("inventory.missing");
            case "STATE" -> event.operation().equals("FAILED")
                    || event.operation().equals("INTERRUPTION_FAILED");
            case "RETURN" -> event.details().contains(" state=FAILED")
                    || event.details().contains(" state=TIMEOUT");
            case "WARN" -> event.details().contains("超时") || event.details().contains("失败");
            default -> false;
        };
    }

    // Several reports of one failure (port, module, task) share a single incident window.
    synchronized void observe(Event event, Deque<Event> history, TaskDiagnosticContext context,
            boolean rotated) {
        UUID id = event.runId();
        if (id == null) return;
        stalls.record(event, context == null ? "" : context.run().taskName());
        boolean secondary = false;
        for (Window window : pending.values()) {
            if (id.equals(window.cause.runId()) && !event.time().isAfter(window.cause.time().plusSeconds(AFTER))) {
                window.events.add(event);
                // A task's final state repeats the underlying error. Independent errors
                // in the same task (including a failed cleanup) need their own scene.
                secondary |= event.kind().equals("STATE")
                        || (event.operation().startsWith("module.") && event.step().equals(window.cause.step())
                        && event.time().isBefore(window.cause.time().plusMillis(250)));
            }
        }
        if (secondary || !incident(event)) return;
        Instant since = event.time().minusSeconds(BEFORE);
        var rows = new ArrayList<Event>();
        for (var row : history) {
            if (id.equals(row.runId()) && !row.time().isBefore(since)) rows.add(row);
        }
        var opened = new Window(event, context, rows, rotated && history.getFirst().time().isAfter(since));
        long key = event.sequence();
        pending.put(key, opened);
        if (pending.size() > KEEP) pending.remove(pending.keySet().iterator().next());
        writer.schedule(() -> save(key), AFTER, TimeUnit.SECONDS);
    }

    private void save(long key) {
        Window copy;
        synchronized (this) {
            if (!pending.containsKey(key)) return;
            copy = pending.get(key).snapshot();
        }
        try {
            var files = new LinkedHashMap<String, String>();
            byte[] data = scene(copy, clock.instant(), files);
            Files.createDirectories(directory);
            Path path = directory.resolve(filename(copy));
            Path temp = Files.createTempFile(directory, "saving-", ".tmp");
            try {
                Files.write(temp, data);
                Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
            prune();
        } catch (IOException | RuntimeException error) {
            warning = "本地异常记录写入失败，部分现场可能缺失。\n";
        } finally {
            synchronized (this) {
                pending.remove(key);
            }
        }
    }

    private static String filename(Window window) {
        return "incident-" + window.cause.time().toEpochMilli() + "-" + window.cause.runId()
                + "-" + "%020d".formatted(window.cause.sequence()) + ".zip";
    }

    private List<Path> archives() throws IOException {
        if (!Files.isDirectory(directory)) return List.of();
        try (var stream = Files.list(directory)) {
            return stream.filter(p -> p.getFileName().toString().matches(
                    "incident-[0-9]{13}-[0-9a-f-]{36}(-[0-9]{20})?\\.zip"))
                    .sorted(Comparator.reverseOrder()).toList();
        }
    }

    private boolean expired(Path path) {
        long timestamp = Long.parseLong(path.getFileName().toString().substring(9, 22));
        return timestamp <= clock.millis() - Duration.ofDays(1).toMillis();
    }

    private void prune() {
        try {
            stalls.prune();
            int count = 0;
            for (Path path : archives()) {
                if (expired(path) || ++count > KEEP) Files.deleteIfExists(path);
            }
        } catch (IOException | RuntimeException error) {
            warning = "部分旧异常记录清理失败。\n";
        }
    }

    @Override
    public void close() {
        stalls.close();
        synchronized (this) {
            for (long key : pending.keySet()) writer.execute(() -> save(key));
        }
        writer.shutdown();
        try {
            if (!writer.awaitTermination(2, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException interrupted) {
            writer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static String config(TaskDiagnosticContext context) {
        if (context == null) return "{\"说明\":\"未保留任务配置\"}";
        var fields = new LinkedHashMap<String, Object>();
        fields.put("version", context.versions().get("stowling"));
        fields.put("runId", context.run().runId());
        fields.put("taskName", context.run().taskName());
        fields.put("queuedAt", context.run().startedAt().toString());
        fields.put("startedAt", context.capturedAt().toString());
        fields.put("lockedSlots", context.lockedSlots());
        fields.put("task", context.task().lastRestockResult() == null
                ? context.task() : context.task().withRestockResult(null));
        fields.put("taskSettings", context.taskSettings());
        String json = JSON.toJson(fields);
        if (json.getBytes(StandardCharsets.UTF_8).length <= 48_000) return json;
        fields.remove("task");
        fields.remove("taskSettings");
        fields.put("说明", "配置过大，已省略详细步骤");
        return JSON.toJson(fields);
    }

    private static String line(Event e) {
        return e.sequence() + "\t" + e.time() + "\t" + e.runId() + "\t" + e.phase() + "\t"
                + e.step() + "\t" + e.module() + "\t" + e.kind() + "\t" + e.operation() + "\t"
                + e.elapsedMillis() + "\t" + e.repeated() + "\t"
                + e.details().replace('\n', ' ').replace('\r', ' ').replace('\t', ' ') + "\n";
    }

    private static byte[] scene(Window window, Instant now, Map<String, String> files) throws IOException {
        Event cause = window.cause;
        String title = cause.time() + "  " + (window.context == null ? "" : window.context.run().taskName())
                + "  " + cause.runId() + "  " + cause.module() + "  " + cause.operation()
                + "  " + cause.details().substring(0, Math.min(500, cause.details().length())) + "\n";
        var highlights = window.events.stream().filter(e -> e.kind().equals("CAUSE")
                || e.kind().equals("OUTCOME") || e.kind().equals("RESULT") && e.sequence() > cause.sequence())
                .toList();
        for (var e : highlights.reversed().stream().limit(4).toList().reversed()) {
            title += "  " + e.operation() + "  " + e.details().substring(0, Math.min(240, e.details().length())) + "\n";
        }
        if (window.rotated) title += "部分前序记录已轮换。\n";
        if (now.isBefore(cause.time().plusSeconds(AFTER))) title += "异常后不足 15 秒，仅含已记录的操作。\n";
        files.put(SETTINGS, config(window.context));
        return fit(files, SCENE, window.events, cause, title, 340_000);
    }

    // Keep the trigger and its neighbours, or the newest rows for the general timeline.
    private static byte[] fit(Map<String, String> files, String name, List<Event> rows,
            Event cause, String title, int limit) throws IOException {
        int original = rows.size();
        int count = original;
        boolean compact = false;
        for (;;) {
            int center = cause == null ? rows.size() : rows.indexOf(cause);
            int start = Math.clamp(center - count / 2, 0, rows.size() - count);
            var selected = rows.subList(start, start + count);
            // Bound scratch space even when large rows compress very well.
            if (selected.stream().mapToLong(row -> row.details().length() + 200).sum() <= 1_500_000) {
                var text = new StringBuilder(HEADER);
                for (var row : selected) text.append(line(row));
                files.put(name, text.toString());
                files.put(SUMMARY, title + (count == original ? ""
                        : name + " 受大小限制，保留 " + count + " / " + original + " 条。\n"));
                byte[] bytes = zip(files);
                if (bytes.length <= limit) return bytes;
            }
            if (!compact && count > 1) {
                compact = true;
                Event last = rows.getLast();
                rows = rows.stream().filter(row -> row == cause || row == last
                        || important(row.kind(), row.operation()) || incident(row)
                        || row.repeated() == 0 && !row.operation().startsWith("navigation.")).toList();
                count = rows.size();
                continue;
            }
            if (count <= 1) throw new IOException("诊断报告超过大小限制");
            int keep = count / 2;
            // Never centre a cut on the error alone. The diagnosis can precede
            // the failure and the receipt can arrive at the end of cleanup.
            rows = trim(rows, cause, keep);
            count = rows.size();
        }
    }

    private static boolean important(String kind, String operation) {
        return switch (kind) {
            case "ERROR", "TIMEOUT", "ANOMALY", "CAUSE", "OUTCOME", "RESULT", "WARN", "STOP" -> true;
            default -> operation.equals("storage.confirm") || operation.equals("FAILED")
                    || kind.equals("DECISION") && !operation.startsWith("navigation.");
        };
    }

    private static List<Event> trim(List<Event> rows, Event cause, int keep) {
        var selected = new java.util.HashSet<Long>();
        if (cause != null) selected.add(cause.sequence());
        if (selected.size() < keep) selected.add(rows.getLast().sequence());
        for (var row : rows.reversed()) {
            if (selected.size() >= keep) break;
            if (row.kind().equals("CAUSE") || row.kind().equals("OUTCOME")) selected.add(row.sequence());
        }
        for (boolean priority : List.of(true, false)) {
            for (var row : rows.reversed()) {
                if (selected.size() >= keep) break;
                if (!priority || important(row.kind(), row.operation())) selected.add(row.sequence());
            }
        }
        return rows.stream().filter(e -> selected.contains(e.sequence())).toList();
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (var file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static String read(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        int max = name.equals(SCENE) ? 5_000_000 : name.equals(SETTINGS) ? 48_000 : 10_000;
        if (entry == null || entry.getSize() < 0 || entry.getSize() > max) throw new IOException("异常记录损坏");
        try (var input = zip.getInputStream(entry)) {
            return new String(input.readNBytes((int) entry.getSize()), StandardCharsets.UTF_8);
        }
    }

    // Give all incidents a share of the download. Old archives use the same TSV format.
    private record Report(String title, String scene, String settings) {}

    private static String includeReports(Map<String, String> files, List<Report> reports,
            int totalBudget) throws IOException {
        StringBuilder index = new StringBuilder();
        int number = 0;
        for (var report : reports) {
            String prefix = ++number == 1 ? "" : "异常-" + number + "/";
            String scene = report.scene();
            String settings = report.settings();
            index.append("[").append(prefix).append(SCENE).append("] ").append(report.title());
            int budget = totalBudget / reports.size();
            if (zip(Map.of(SCENE, scene, SETTINGS, settings)).length > budget) {
                if (zip(Map.of(SETTINGS, settings)).length > budget / 3) {
                    settings = "{\"说明\":\"配置过大，导出时已省略\"}";
                }
                var lines = scene.lines().skip(1).toList();
                var priority = new ArrayList<Integer>();
                var other = new ArrayList<Integer>();
                var decisions = new ArrayList<Integer>();
                String time = report.title().split(" ", 2)[0];
                for (int i = lines.size() - 1; i >= 0; i--) {
                    String[] row = lines.get(i).split("\t", 11);
                    if (row.length < 11) continue;
                    if (row[1].equals(time) && !row[6].equals("CALL")) priority.addFirst(i);
                    else if (row[6].equals("CAUSE") || row[6].equals("OUTCOME") || i == lines.size() - 1) priority.add(i);
                    else if (important(row[6], row[7])) decisions.add(i);
                    else other.add(i);
                }
                priority.addAll(decisions);
                priority.addAll(other);
                int count = priority.size();
                do {
                    count = Math.max(1, count / 2);
                    var text = new StringBuilder(HEADER);
                    priority.stream().limit(count).sorted().forEach(i -> text.append(lines.get(i)).append('\n'));
                    scene = text.toString();
                } while (count > 1 && zip(Map.of(SCENE, scene, SETTINGS, settings)).length > budget);
                index.append("  受大小限制，保留 ").append(count).append(" / ").append(lines.size()).append(" 条。\n");
            }
            files.put(prefix + SCENE, scene);
            files.put(prefix + SETTINGS, settings);
        }
        return index.toString();
    }

    private String history(Map<String, String> files) throws IOException {
        List<Window> active;
        synchronized (this) {
            active = pending.values().stream().map(Window::snapshot).toList();
        }
        StringBuilder summary = new StringBuilder(warning);
        int reserved = stalls.include(files, summary);
        var reports = new ArrayList<Report>();
        try {
            for (Window window : active.reversed()) {
                var report = new LinkedHashMap<String, String>();
                scene(window, clock.instant(), report);
                if (!window.cause.time().isAfter(clock.instant().minus(Duration.ofDays(1)))) continue;
                reports.add(new Report(report.get(SUMMARY), report.get(SCENE), report.get(SETTINGS)));
            }
            for (Path path : archives()) {
                if (reports.size() >= KEEP) break;
                if (expired(path) || active.stream().anyMatch(w ->
                        filename(w).equals(path.getFileName().toString()))) continue;
                try (var zip = new ZipFile(path.toFile())) {
                    String entry = read(zip, SUMMARY);
                    reports.add(new Report(entry, read(zip, SCENE), read(zip, SETTINGS)));
                } catch (IOException error) {
                    summary.append("一份本地异常记录无法读取。\n");
                }
            }
        } catch (IOException | RuntimeException error) {
            summary.append("部分异常记录无法读取。\n");
        }
        summary.append(includeReports(files, reports, 340_000 - reserved));
        if (reports.isEmpty()) summary.append("最近 24 小时内没有可用的普通异常记录。\n");
        return summary.toString();
    }

    static Download download(TaskDiagnosticArchive archive, List<Event> recent,
            TaskDiagnosticContext context) throws IOException {
        var files = new LinkedHashMap<String, String>();
        String version = archive == null ? "unknown" : archive.version;
        String title = "Stowling " + version + " · 最近 24 小时最多 10 次异常，每次独立附现场（异常前 60 秒、后 15 秒）。\n"
                + "事件记录包含本次游戏最近 1000 条任务事件。时间为 UTC。\n\n"
                + (archive == null ? "未启用本地异常保存。\n" : archive.history(files));
        if (context != null) {
            var run = context.run();
            StringBuilder summary = new StringBuilder(run.taskName()).append("  ").append(run.runId())
                    .append("\n入队时间  ").append(run.startedAt())
                    .append("\n开始执行  ").append(context.capturedAt()).append("\n");
            recent.stream().filter(row -> run.runId().equals(row.runId()) && row.kind().equals("STATE"))
                    .reduce((first, last) -> last).ifPresent(row -> summary.append("最近状态  ")
                            .append(row.time()).append("  ").append(row.details()));
            files.put("任务摘要.txt", summary.toString());
        }
        files.put("启动配置.json", config(context));
        return new Download(version, fit(files, "事件记录.tsv", recent, null, title, LIMIT));
    }
}
