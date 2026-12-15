package dev.stowling.v2.runtime;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;

/** The task rail keeps business events independently of run snapshots and diagnostic rotation. */
public final class TaskActivityLog {
    public enum Kind { START, STAGE, PAUSE, RESUME, WARNING, RESULT }
    public record Entry(long id, UUID runId, String taskName, Instant time, Kind kind,
            TaskRunState state, String message, UUID anomalyId) {}

    private static final int LIMIT = 300;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private final Runnable changed;
    private long sequence;

    TaskActivityLog(Runnable changed) {
        this.changed = changed;
    }

    synchronized void record(TaskRunSnapshot run, Kind kind, String message, Instant time) {
        append(new Entry(++sequence, run.runId(), run.taskName(), time, kind,
                run.state(), brief(message), null));
    }

    synchronized void warning(TaskAnomalyRecord warning) {
        if (warning.runId() == null) return;
        // The run's own failure already has a result or interruption event.
        if ("任务执行".equals(warning.location()) || "中断收尾".equals(warning.location())) return;
        entries.removeIf(row -> warning.id().equals(row.anomalyId()) && warning.runId().equals(row.runId()));
        // Detailed anomaly records belong to the overview. The task rail only needs a short notice.
        String reason = warning.reason();
        String notice = switch (warning.severity()) {
            case "DANGER" -> "请检查潜影盒回收情况";
            default -> reason.contains("未核对来源箱") ? "有来源箱未能核对"
                    : reason.contains("无法到达") ? "有目标无法到达"
                    : reason.contains("已满") ? "有容器已满"
                    : "本次操作需要核对";
        };
        append(new Entry(++sequence, warning.runId(), warning.taskName(), warning.occurredAt(),
                Kind.WARNING, TaskRunState.RUNNING, notice, warning.id()));
    }

    private static String brief(String message) {
        return message.length() > 512 ? message.substring(0, 512) + "…" : message;
    }

    private void append(Entry entry) {
        entries.addLast(entry);
        if (entries.size() > LIMIT) entries.removeFirst();
        changed.run();
    }

    synchronized List<Entry> entries() {
        return List.copyOf(entries);
    }

    synchronized void clear() {
        if (entries.isEmpty()) return;
        entries.clear();
        changed.run();
    }
}
