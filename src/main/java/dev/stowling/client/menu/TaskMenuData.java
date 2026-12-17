package dev.stowling.client.menu;

import dev.stowling.v2.control.RevisionRequest;
import dev.stowling.v2.control.RunListResponse;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.model.AutoClassifyDefinition.Kind;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.model.TaskTriggerType;
import dev.stowling.v2.runtime.TaskDiagnosticLog;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.runtime.TaskRunState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class TaskMenuData {
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter
            .ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private TaskMenuData() {}

    enum Page {
        INDEX, TASKS, TRIGGERS, HISTORY, LOG, ANOMALIES;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    enum Action {
        RUN, CANCEL, FORCE_STOP, EAT, CLASSIFY, SCHEDULE, DISMISS, RETRY, SKIP_INTERRUPTION
    }

    record Command(Action action, UUID id, String revision, boolean enable, String label) {
        boolean closesMenu() {
            return switch (action) {
                case RUN, RETRY -> true;
                case CLASSIFY, SCHEDULE -> enable && "run".equals(label);
                case CANCEL, FORCE_STOP, EAT, DISMISS, SKIP_INTERRUPTION -> false;
            };
        }

        void execute(V2ControlService controls) {
            var request = new RevisionRequest(revision);
            switch (action) {
                case RUN -> controls.runTask(id);
                case CANCEL -> controls.cancelRun(id);
                case FORCE_STOP -> controls.forceStopRun(id);
                case RETRY -> controls.retryInterruption(id);
                case SKIP_INTERRUPTION -> controls.skipInterruption(id);
                case EAT -> controls.setAutoEatListening(id, request, enable);
                case CLASSIFY -> {
                    if (enable) {
                        controls.startAutoClassifyTask(id, request);
                    } else {
                        controls.stopAutoClassifyTask(id, request);
                    }
                }
                case SCHEDULE -> controls.setRefreshTaskRunning(id, request, enable);
                case DISMISS -> controls.clearTaskAnomaly(id);
            }
        }
    }

    record Row(String name, String state, String message, Instant time,
            Command command, UUID runId) {
        Row(String name, String state, String message, Instant time, Command command) {
            this(name, state, message, time, command, null);
        }

        boolean matches(String query) {
            return (name + " " + message).toLowerCase(Locale.ROOT)
                    .contains(query.strip().toLowerCase(Locale.ROOT));
        }
    }

    record OverviewSummary(String state, String configNotice, TaskRunSnapshot activeRun,
            int activeCount, int queuedCount, int anomalyCount, int triggerCount,
            int historyCount, int logCount, UUID latestRunId) {}

    record RunDetail(TaskRunSnapshot run, TaskDiagnosticLog.Batch diagnostics) {}

    static OverviewSummary summarize(V2ControlService controls) {
        var status = controls.status();
        var runList = controls.taskRuns();
        var anomalies = controls.taskAnomalies().items();
        var pending = pending(runList);
        TaskRunSnapshot activeRun = null;
        int queuedCount = 0;
        for (var run : pending.values()) {
            if (activeRun == null && runningState(run.state())) {
                activeRun = run;
            } else if (run.state() == TaskRunState.QUEUED) {
                queuedCount++;
            }
        }
        UUID latestRunId = null;
        if (activeRun != null) {
            latestRunId = activeRun.runId();
        } else if (!runList.runs().isEmpty()) {
            latestRunId = runList.runs().getFirst().runId();
        }
        return new OverviewSummary(
                status.state(),
                status.configurationNotice(),
                activeRun,
                pending.size(),
                queuedCount,
                anomalies.size(),
                runList.triggers().size(),
                runList.runs().size(),
                runList.activity().size(),
                latestRunId);
    }

    static RunDetail readRunDetail(V2ControlService controls, UUID runId) {
        var run = findRun(controls, runId);
        var diagnostics = controls.taskDiagnostics(runId);
        return new RunDetail(run, diagnostics);
    }

    static TaskRunSnapshot findRun(V2ControlService controls, UUID runId) {
        if (runId == null) {
            return null;
        }
        var data = controls.taskRuns();
        for (var run : data.queue()) {
            if (runId.equals(run.runId())) {
                return run;
            }
        }
        for (var run : data.runs()) {
            if (runId.equals(run.runId())) {
                return run;
            }
        }
        return null;
    }

    static Path exportRunLog(V2ControlService controls, UUID runId, Path directory)
            throws IOException {
        var detail = readRunDetail(controls, runId);
        var text = formatRunDiagnostics(detail.run(), detail.diagnostics(), runId);
        Files.createDirectories(directory);
        String shortId = runId.toString().substring(0, 8);
        String name = "stowling-run-" + shortId + "-" + FILE_TIME.format(Instant.now()) + ".txt";
        var target = directory.resolve(name);
        Files.writeString(target, text, StandardCharsets.UTF_8);
        return target;
    }

    static Path exportDiagnosticArchive(V2ControlService controls, Path directory)
            throws IOException {
        var download = controls.diagnosticDownload();
        Files.createDirectories(directory);
        String name = "stowling-diagnostics-" + FILE_TIME.format(Instant.now()) + ".zip";
        var target = directory.resolve(name);
        Files.write(target, download.bytes());
        return target;
    }

    static String formatRunDiagnostics(TaskRunSnapshot run,
            TaskDiagnosticLog.Batch batch, UUID runId) {
        var out = new StringBuilder();
        out.append("Run ID: ").append(runId).append('\n');
        if (run != null) {
            out.append("Task: ").append(run.taskName()).append('\n');
            out.append("State: ").append(run.state()).append('\n');
            out.append("Priority: ").append(run.priority()).append('\n');
            out.append("Steps: ").append(run.completedSteps()).append('/')
                    .append(run.totalSteps()).append('\n');
            if (run.startedAt() != null) {
                out.append("Started: ").append(LOG_TIME.format(run.startedAt())).append('\n');
            }
            if (run.updatedAt() != null) {
                out.append("Updated: ").append(LOG_TIME.format(run.updatedAt())).append('\n');
            }
            if (run.message() != null && !run.message().isBlank()) {
                out.append("Message: ").append(run.message()).append('\n');
            }
            if (!run.storageToVerify().isEmpty()) {
                out.append("Storage To Verify:\n");
                for (var entry : run.storageToVerify().entrySet()) {
                    out.append("  - ").append(entry.getKey()).append(": ")
                            .append(entry.getValue()).append('\n');
                }
            }
        }
        out.append('\n');
        var events = batch == null ? List.<TaskDiagnosticLog.Event>of() : batch.events();
        out.append("Diagnostic Events (").append(events.size()).append("):\n");
        for (var event : events) {
            out.append(formatDiagnosticEvent(event)).append('\n');
        }
        return out.toString();
    }

    static String formatDiagnosticEvent(TaskDiagnosticLog.Event event) {
        var line = new StringBuilder();
        if (event.time() != null) {
            line.append(LOG_TIME.format(event.time())).append("  ");
        }
        line.append('[').append(nonBlank(event.phase(), "-"));
        if (event.step() != null && !event.step().isBlank()) {
            line.append('/').append(event.step());
        }
        line.append("] ");
        if (event.module() != null && !event.module().isBlank()) {
            line.append(event.module()).append(' ');
        }
        line.append(nonBlank(event.operation(), nonBlank(event.kind(), "-")));
        if (event.details() != null && !event.details().isBlank()) {
            line.append(" - ").append(event.details());
        }
        if (event.elapsedMillis() > 0) {
            line.append(" (").append(event.elapsedMillis()).append("ms)");
        }
        if (event.repeated() > 1) {
            line.append(" x").append(event.repeated());
        }
        return line.toString();
    }

    static List<Row> read(V2ControlService controls, Page page) {
        return switch (page) {
            case ANOMALIES -> controls.taskAnomalies().items().stream().map(item -> new Row(
                    item.taskName(), item.severity(), item.location() + " " + item.dimension()
                            + " " + item.reason() + " ×" + item.occurrences(), item.occurredAt(),
                    new Command(Action.DISMISS, item.id(), null, false, "dismiss"),
                    item.runId())).toList();
            case TASKS -> tasks(controls, pending(controls.taskRuns()));
            case INDEX -> pending(controls.taskRuns()).values().stream()
                    .map(TaskMenuData::run).toList();
            case HISTORY -> controls.taskRuns().runs().stream().map(TaskMenuData::run).toList();
            case TRIGGERS -> controls.taskRuns().triggers().stream().map(t -> new Row(
                    t.targetTaskName(), t.state().name(), t.type() == TaskTriggerType.SCHEDULED
                            ? t.message() : t.triggerName() + " " + t.message(), t.nextAt(),
                    null, null)).toList();
            case LOG -> controls.taskRuns().activity().reversed().stream().map(e -> new Row(
                    e.taskName(), e.kind().name(), e.message(), e.time(), null, e.runId()))
                    .toList();
        };
    }

    private static Map<UUID, TaskRunSnapshot> pending(RunListResponse data) {
        var result = new LinkedHashMap<UUID, TaskRunSnapshot>();
        var queued = new HashSet<UUID>();
        for (var run : data.queue()) {
            queued.add(run.runId());
        }
        for (var run : data.runs()) {
            if (!queued.contains(run.runId()) && active(run)) {
                result.putIfAbsent(run.taskId(), run);
            }
        }
        for (var run : data.queue()) {
            result.put(run.taskId(), run);
        }
        return result;
    }

    private static boolean runningState(TaskRunState state) {
        return switch (state) {
            case RUNNING, WAITING, INTERRUPTING, INTERRUPTION_FAILED -> true;
            default -> false;
        };
    }

    private static boolean active(TaskRunSnapshot run) {
        return switch (run.state()) {
            case QUEUED, RUNNING, WAITING, INTERRUPTING, INTERRUPTION_FAILED -> true;
            default -> false;
        };
    }

    private static Row run(TaskRunSnapshot run) {
        Command command = switch (run.state()) {
            case RUNNING, QUEUED, WAITING ->
                    new Command(Action.CANCEL, run.runId(), null, false, "cancel");
            case INTERRUPTION_FAILED -> run.storageToVerify().isEmpty()
                    ? new Command(Action.RETRY, run.runId(), null, true, "retry") : null;
            default -> null;
        };
        String steps = run.totalSteps() > 0
                ? run.completedSteps() + "/" + run.totalSteps() + "  " : "";
        String verifyNote = run.state() == TaskRunState.INTERRUPTION_FAILED
                && !run.storageToVerify().isEmpty() ? "[需核对库存] " : "";
        return new Row(run.taskName(), run.state().name(),
                verifyNote + steps + nonBlank(run.message(), ""),
                run.updatedAt(), command, run.runId());
    }

    private static List<Row> tasks(V2ControlService controls, Map<UUID, TaskRunSnapshot> pending) {
        var result = new ArrayList<Row>();
        var special = new HashSet<UUID>();
        var food = controls.autoEatTasks();
        for (var task : food.items()) {
            special.add(task.id());
            result.add(toggle(task.id(), task.settings().name(), Action.EAT, food.revision(),
                    task.settings().enabled(), pending.get(task.id()), true));
        }
        var sorting = controls.autoClassifyTasks();
        for (var task : sorting.items()) {
            special.add(task.id());
            boolean listener = task.kind() != Kind.CLASSIFICATION;
            result.add(toggle(task.id(), task.name(), Action.CLASSIFY, sorting.revision(),
                    listener && task.enabled(), pending.get(task.id()), listener));
        }
        var saved = controls.tasks();
        for (var task : saved.tasks()) {
            if (special.contains(task.id())) {
                continue;
            }
            var run = pending.get(task.id());
            if (TaskTriggerDefinition.supportsSchedule(task)) {
                result.add(toggle(task.id(), task.name(), Action.SCHEDULE, saved.revision(),
                        saved.enabledSchedules().contains(task.id()), run,
                        saved.schedules().containsKey(task.id())));
            } else if (run != null) {
                result.add(run(run));
            } else {
                result.add(new Row(task.name(), "READY", "", null,
                        new Command(Action.RUN, task.id(), null, true, "run"), null));
            }
        }
        return List.copyOf(result);
    }

    private static Row toggle(UUID id, String name, Action action, String revision,
            boolean enabled, TaskRunSnapshot run, boolean listener) {
        if (run != null && (run.state() == TaskRunState.INTERRUPTING
                || run.state() == TaskRunState.INTERRUPTION_FAILED)) {
            return run(run);
        }
        boolean start = !enabled && run == null;
        String label = listener ? (start ? "enable" : "disable") : (start ? "run" : "cancel");
        String state = enabled ? (action == Action.SCHEDULE ? "SCHEDULED" : "LISTENING")
                : listener ? "OFF" : "READY";
        return new Row(name, run == null ? state : run.state().name(),
                run == null ? "" : nonBlank(run.message(), ""), null,
                new Command(action, id, revision, start, label),
                run == null ? null : run.runId());
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
