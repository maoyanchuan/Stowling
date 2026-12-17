package dev.stowling.client.menu;

import dev.stowling.v2.control.RevisionRequest;
import dev.stowling.v2.control.RunListResponse;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.model.AutoClassifyDefinition.Kind;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.model.TaskTriggerType;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.runtime.TaskRunState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class TaskMenuData {
    enum Page {
        INDEX, TASKS, TRIGGERS, HISTORY, LOG, ANOMALIES;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    enum Action {
        RUN, CANCEL, EAT, CLASSIFY, SCHEDULE, DISMISS, RETRY
    }

    record Command(Action action, UUID id, String revision, boolean enable, String label) {
        void execute(V2ControlService controls) {
            var request = new RevisionRequest(revision);
            switch (action) {
                case RUN -> controls.runTask(id);
                case CANCEL -> controls.cancelRun(id);
                case RETRY -> controls.retryInterruption(id);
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

    record Row(String name, String state, String message, Instant time, Command command) {
        boolean matches(String query) {
            return (name + " " + message).toLowerCase(Locale.ROOT)
                    .contains(query.strip().toLowerCase(Locale.ROOT));
        }
    }

    static List<Row> read(V2ControlService controls, Page page) {
        return switch (page) {
            case ANOMALIES -> controls.taskAnomalies().items().stream().map(item -> new Row(
                    item.taskName(), item.severity(), item.location() + " " + item.dimension()
                            + " " + item.reason() + " ×" + item.occurrences(), item.occurredAt(),
                    new Command(Action.DISMISS, item.id(), null, false, "dismiss"))).toList();
            case TASKS -> tasks(controls, pending(controls.taskRuns()));
            case INDEX -> pending(controls.taskRuns()).values().stream()
                    .map(TaskMenuData::run).toList();
            case HISTORY -> controls.taskRuns().runs().stream().map(TaskMenuData::run).toList();
            case TRIGGERS -> controls.taskRuns().triggers().stream().map(t -> new Row(
                    t.targetTaskName(), t.state().name(), t.type() == TaskTriggerType.SCHEDULED
                            ? t.message() : t.triggerName() + " " + t.message(), t.nextAt(), null))
                    .toList();
            case LOG -> controls.taskRuns().activity().reversed().stream().map(e -> new Row(
                    e.taskName(), e.kind().name(), e.message(), e.time(), null)).toList();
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
        return new Row(run.taskName(), run.state().name(), steps + run.message(),
                run.updatedAt(), command);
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
                        new Command(Action.RUN, task.id(), null, true, "run")));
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
                run == null ? "" : run.message(), null,
                new Command(action, id, revision, start, label));
    }
}
