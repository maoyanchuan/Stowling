package dev.stowling.v2.runtime;

import com.stowling.modules.scheduler.SchedulerTaskSnapshot;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.control.RunListResponse;
import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskSchedule;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.model.TaskTriggerType;
import dev.stowling.v2.runtime.TaskActivityLog.Kind;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class TaskRunCoordinator {
    private final TaskSchedulerPort scheduler;
    private final BooleanSupplier inWorld;
    private final Clock clock;
    private final SyncVersionTracker versions;
    private final ArrayDeque<Runnable> commands = new ArrayDeque<>();
    private final Map<UUID, TaskRunSnapshot> active = new LinkedHashMap<>();
    private final ArrayDeque<TaskRunSnapshot> history = new ArrayDeque<>();
    private final ArrayDeque<TaskActivityLog.Entry> activity = new ArrayDeque<>();
    private final Map<TaskTriggerDefinition, Instant> deadlines = new LinkedHashMap<>();
    private final Map<UUID, TaskDefinition> scheduled = new LinkedHashMap<>();
    private final Map<TaskTriggerDefinition, Instant> foodChecks = new LinkedHashMap<>();
    private final Map<UUID, TaskDefinition> foodTasks = new LinkedHashMap<>();
    private final Map<TaskTriggerDefinition, Instant> pickupChecks = new LinkedHashMap<>();
    private final Map<UUID, TaskDefinition> pickupTasks = new LinkedHashMap<>();
    private final Map<UUID, PendingFollowUp> pendingFollowUps = new LinkedHashMap<>();
    private final ArrayDeque<UUID> failedFoodTasks = new ArrayDeque<>();
    private final ArrayDeque<UUID> failedPickupTasks = new ArrayDeque<>();
    private volatile Consumer<UUID> onFoodTaskFailed = ignored -> { };
    private volatile Consumer<UUID> onPickupTaskFailed = ignored -> { };
    private AppConfig config = AppConfig.empty();
    private long sequence;

    private record PendingFollowUp(UUID targetTaskId, Instant triggerAt) {
    }

    public void setOnFoodTaskFailed(Consumer<UUID> listener) {
        this.onFoodTaskFailed = Objects.requireNonNull(listener, "listener");
    }

    public void setOnPickupTaskFailed(Consumer<UUID> listener) {
        this.onPickupTaskFailed = Objects.requireNonNull(listener, "listener");
    }

    public TaskRunCoordinator(TaskSchedulerPort scheduler, BooleanSupplier inWorld,
            Clock clock, SyncVersionTracker versions) {
        this.scheduler = scheduler;
        this.inWorld = inWorld;
        this.clock = clock;
        this.versions = versions;
    }

    public SyncVersionTracker versions() {
        return versions;
    }

    public Instant now() {
        return clock.instant();
    }

    public synchronized void configure(AppConfig updated) {
        config = updated;
        scheduled.clear();
        foodTasks.clear();
        pickupTasks.clear();
        for (var task : config.tasks()) {
            if (ContainerCacheRefresh.isManualTask(task)) {
                scheduled.put(task.id(), task);
            } else if (AutoEatOptions.isRound(task.steps())) {
                foodTasks.put(task.id(), task);
            } else if (AutoClassifyDefinition.isPickupTask(task)) {
                pickupTasks.put(task.id(), task);
            }
        }
        var previous = new LinkedHashMap<>(deadlines);
        var previousFood = new LinkedHashMap<>(foodChecks);
        var previousPickup = new LinkedHashMap<>(pickupChecks);
        deadlines.clear();
        foodChecks.clear();
        pickupChecks.clear();
        var current = now();
        for (var trigger : config.triggers()) {
            if (!trigger.enabled()) {
                continue;
            }
            if (trigger.schedule() != null && scheduled.containsKey(trigger.targetTaskId())) {
                var next = previous.get(trigger);
                deadlines.put(trigger, next == null ? nextAt(trigger.schedule(), current) : next);
            } else if (trigger.type() == TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW
                    && foodTasks.containsKey(trigger.targetTaskId())) {
                var next = previousFood.get(trigger);
                foodChecks.put(trigger, next == null ? current : next);
            } else if (trigger.type() == TaskTriggerType.DROPPED_ITEMS
                    && pickupTasks.containsKey(trigger.targetTaskId())) {
                var next = previousPickup.get(trigger);
                pickupChecks.put(trigger, next == null ? current : next);
            }
        }
        var enabledPickupIds = pickupChecks.keySet().stream()
                .map(TaskTriggerDefinition::targetTaskId)
                .collect(java.util.stream.Collectors.toSet());
        pendingFollowUps.keySet().removeIf(sourceId -> !pickupTasks.containsKey(sourceId)
                || !enabledPickupIds.contains(sourceId));
        if (!previous.equals(deadlines) || !previousFood.equals(foodChecks)
                || !previousPickup.equals(pickupChecks)) {
            changed();
        }
    }

    static Instant nextAt(TaskSchedule schedule, Instant now) {
        if (schedule.mode() == TaskSchedule.Mode.INTERVAL) {
            Long rawAnchor = schedule.anchorEpochSecond();
            long anchor = rawAnchor != null ? rawAnchor : now.getEpochSecond();
            long period = schedule.intervalMinutes() * 60L;
            long elapsed = Math.max(0, now.getEpochSecond() - anchor);
            return Instant.ofEpochSecond(anchor + (elapsed / period + 1) * period);
        }
        var zone = ZoneId.of(schedule.zoneId());
        var date = now.atZone(zone).toLocalDate();
        var time = LocalTime.parse(schedule.time());
        var next = date.atTime(time).atZone(zone).toInstant();
        return next.isAfter(now) ? next : date.plusDays(1).atTime(time).atZone(zone).toInstant();
    }

    public synchronized Instant nextAt(UUID taskId) {
        for (var entry : deadlines.entrySet()) {
            if (entry.getKey().targetTaskId().equals(taskId)) {
                return entry.getValue();
            }
        }
        return null;
    }

    public synchronized TaskRunSnapshot submit(AppConfig source, TaskDefinition task,
            TaskPriority priority) {
        if (!inWorld.getAsBoolean()) {
            throw new IllegalStateException("请先进入游戏世界后再启动任务");
        }
        var run = enqueue(task, priority == null ? task.priority() : priority);
        commands.add(() -> start(source, task, run));
        return run;
    }

    private TaskRunSnapshot enqueue(TaskDefinition task, TaskPriority priority) {
        var time = now();
        var run = new TaskRunSnapshot(UUID.randomUUID(), task.id(), task.name(), priority,
                task.repeatWhenIdle(), TaskRunState.QUEUED, 0, 0, "等待调度", time, time);
        active.put(run.runId(), run);
        log(run, Kind.START, run.message());
        changed();
        return run;
    }

    private void start(AppConfig source, TaskDefinition task, TaskRunSnapshot run) {
        var pending = active.get(run.runId());
        if (pending.state() == TaskRunState.INTERRUPTING) {
            update(pending, TaskRunState.CANCELLED, 0, 0, "已取消");
            return;
        }
        try {
            var result = scheduler.submit(source, task, run);
            if (!result.accepted()) {
                update(run, TaskRunState.FAILED, 0, 0,
                        Objects.requireNonNullElse(result.reason(), "调度器拒绝任务"));
            }
        } catch (RuntimeException failure) {
            update(run, TaskRunState.FAILED, 0, 0,
                    Objects.requireNonNullElse(failure.getMessage(), "提交任务失败"));
        }
    }

    public synchronized void cancelTask(UUID taskId) {
        pendingFollowUps.remove(taskId);
        for (var run : List.copyOf(active.values())) {
            if (run.taskId().equals(taskId)) {
                cancel(run.runId(), false);
            }
        }
    }

    public synchronized void cancel(UUID id, boolean force) {
        var run = active.get(id);
        if (run == null) {
            throw new TaskRunNotFoundException();
        }
        if (run.state() != TaskRunState.INTERRUPTING) {
            update(run, TaskRunState.INTERRUPTING, run.completedSteps(), run.totalSteps(),
                    force ? "正在强制停止" : "正在取消");
            commands.add(() -> stop(id, force ? "已强制停止" : "已取消"));
        }
    }

    private void stop(UUID id, String message) {
        var run = active.get(id);
        if (run == null) {
            return;
        }
        scheduler.cancel(id);
        update(run, TaskRunState.CANCELLED, run.completedSteps(), run.totalSteps(), message);
    }

    public synchronized void leaveWorld() {
        commands.clear();
        pendingFollowUps.clear();
        for (var id : List.copyOf(active.keySet())) {
            stop(id, "已离开游戏世界");
        }
    }

    public void tick() {
        List<UUID> disabledFoodTasks;
        List<UUID> disabledPickupTasks;
        synchronized (this) {
            while (!commands.isEmpty()) {
                commands.remove().run();
            }
            var time = now();
            for (var entry : deadlines.entrySet()) {
                if (!active.isEmpty()) {
                    break;
                }
                if (!entry.getValue().isAfter(time)) {
                    var trigger = entry.getKey();
                    var task = scheduled.get(trigger.targetTaskId());
                    entry.setValue(nextAt(trigger.schedule(), time));
                    start(config, task, enqueue(task, trigger.priority()));
                }
            }
            if (inWorld.getAsBoolean() && !foodChecks.isEmpty()) {
                var level = scheduler.playerFoodLevel();
                for (var entry : foodChecks.entrySet()) {
                    if (entry.getValue().isAfter(time)) {
                        continue;
                    }
                    var trigger = entry.getKey();
                    long intervalMillis = Math.max(1, trigger.intervalTicks()) * 50L;
                    entry.setValue(time.plusMillis(intervalMillis));
                    if (level.isEmpty() || trigger.foodLevelThreshold() == null
                            || level.getAsInt() > trigger.foodLevelThreshold()) {
                        continue;
                    }
                    var task = foodTasks.get(trigger.targetTaskId());
                    if (task != null && state(task.id()) == null) {
                        start(config, task, enqueue(task, trigger.priority()));
                    }
                }
            }
            if (inWorld.getAsBoolean() && !pickupChecks.isEmpty()) {
                for (var entry : pickupChecks.entrySet()) {
                    if (entry.getValue().isAfter(time)) {
                        continue;
                    }
                    var trigger = entry.getKey();
                    long intervalMillis = Math.max(1, trigger.intervalTicks()) * 50L;
                    entry.setValue(time.plusMillis(intervalMillis));
                    var task = pickupTasks.get(trigger.targetTaskId());
                    if (task == null || state(task.id()) != null) {
                        continue;
                    }
                    if (scheduler.hasDroppedItems(config, trigger)) {
                        pendingFollowUps.remove(task.id());
                        start(config, task, enqueue(task, trigger.priority()));
                    }
                }
            }
            if (inWorld.getAsBoolean() && !pendingFollowUps.isEmpty()) {
                var dueSources = new ArrayList<UUID>();
                for (var entry : pendingFollowUps.entrySet()) {
                    if (!entry.getValue().triggerAt().isAfter(time)) {
                        dueSources.add(entry.getKey());
                    }
                }
                for (UUID sourceId : dueSources) {
                    var followUp = pendingFollowUps.remove(sourceId);
                    if (followUp == null) {
                        continue;
                    }
                    var target = config.tasks().stream()
                            .filter(task -> task.id().equals(followUp.targetTaskId()))
                            .findFirst()
                            .orElse(null);
                    if (target != null && state(target.id()) == null) {
                        start(config, target, enqueue(target, target.priority()));
                    }
                }
            }
            var state = scheduler.advance();
            state.lastFinished().ifPresent(this::sync);
            state.current().ifPresent(this::sync);
            state.pending().forEach(this::sync);
            disabledFoodTasks = failedFoodTasks.isEmpty()
                    ? List.of() : new ArrayList<>(failedFoodTasks);
            failedFoodTasks.clear();
            disabledPickupTasks = failedPickupTasks.isEmpty()
                    ? List.of() : new ArrayList<>(failedPickupTasks);
            failedPickupTasks.clear();
        }
        for (UUID taskId : disabledFoodTasks) {
            onFoodTaskFailed.accept(taskId);
        }
        for (UUID taskId : disabledPickupTasks) {
            onPickupTaskFailed.accept(taskId);
        }
    }

    private void sync(SchedulerTaskSnapshot snapshot) {
        var run = active.get(UUID.fromString(snapshot.id()));
        if (run == null) {
            return;
        }
        var state = switch (snapshot.status()) {
            case QUEUED -> TaskRunState.QUEUED;
            case RUNNING -> TaskRunState.RUNNING;
            case PAUSED -> TaskRunState.WAITING;
            case SUCCESS, PARTIAL -> TaskRunState.SUCCEEDED;
            case FAILED, EXPIRED -> TaskRunState.FAILED;
            case CANCELLED -> TaskRunState.CANCELLED;
        };
        var progress = snapshot.progress();
        String message = progress.detail() == null ? progress.phase()
                : progress.phase() + " " + progress.detail();
        update(run, state, (int) Math.min(Integer.MAX_VALUE, progress.completed()),
                Math.clamp(progress.total(), 0, Integer.MAX_VALUE),
                Objects.requireNonNullElse(snapshot.reason(), message));
    }

    private void update(TaskRunSnapshot old, TaskRunState state, int done, int total,
            String message) {
        if (old.state() == state && old.completedSteps() == done && old.totalSteps() == total
                && old.message().equals(message)) {
            return;
        }
        var run = new TaskRunSnapshot(old.runId(), old.taskId(), old.taskName(), old.priority(),
                old.repeating(), state, done, total, message, old.startedAt(), now());
        if (state == TaskRunState.SUCCEEDED || state == TaskRunState.FAILED
                || state == TaskRunState.CANCELLED) {
            active.remove(run.runId());
            history.addFirst(run);
            if (history.size() > 50) {
                history.removeLast();
            }
            removeCurrentStage(run.runId());
            log(run, Kind.RESULT, message);
            if (state == TaskRunState.FAILED && foodTasks.containsKey(run.taskId())) {
                foodChecks.keySet().removeIf(trigger -> trigger.targetTaskId().equals(run.taskId()));
                failedFoodTasks.add(run.taskId());
            }
            if (pickupTasks.containsKey(run.taskId())) {
                if (state == TaskRunState.FAILED) {
                    pickupChecks.keySet().removeIf(trigger -> trigger.targetTaskId().equals(run.taskId()));
                    pendingFollowUps.remove(run.taskId());
                    failedPickupTasks.add(run.taskId());
                } else {
                    onPickupFinished(run, state);
                }
            }
        } else {
            active.put(run.runId(), run);
            if (state == TaskRunState.RUNNING) {
                if (old.state() == TaskRunState.WAITING) {
                    log(run, Kind.RESUME, "恢复运行");
                }
                removeCurrentStage(run.runId());
                log(run, Kind.STAGE, progressMessage(run));
            } else if (state != old.state()) {
                Kind kind = state == TaskRunState.WAITING || state == TaskRunState.QUEUED
                        ? Kind.PAUSE : Kind.WARNING;
                log(run, kind, message);
            }
        }
        changed();
    }

    private static String progressMessage(TaskRunSnapshot run) {
        int total = run.totalSteps();
        if (total <= 0) {
            return run.message();
        }
        int done = Math.clamp(run.completedSteps(), 0, total);
        int percent = (int) Math.round(done * 100.0 / total);
        return run.message() + " · " + done + " / " + total + "（" + percent + "%）";
    }

    private void removeCurrentStage(UUID runId) {
        // Only the latest event for this run can be a replaceable progress entry.
        var events = activity.descendingIterator();
        while (events.hasNext()) {
            var event = events.next();
            if (event.runId().equals(runId)) {
                if (event.kind() == Kind.STAGE) {
                    events.remove();
                }
                return;
            }
        }
    }

    private void log(TaskRunSnapshot run, Kind kind, String message) {
        activity.addLast(new TaskActivityLog.Entry(++sequence, run.runId(), run.taskName(),
                run.updatedAt(), kind, run.state(), message, null));
        if (activity.size() > 200) {
            activity.removeFirst();
        }
    }

    private void changed() {
        versions.setActive(!active.isEmpty());
        versions.changed(SyncVersionTracker.Domain.RUNTIME);
    }

    public synchronized TaskRunState state(UUID taskId) {
        return active.values().stream().filter(run -> run.taskId().equals(taskId))
                .map(TaskRunSnapshot::state).findFirst().orElse(null);
    }

    public synchronized String status() {
        return active.isEmpty() ? "IDLE" : "RUNNING";
    }

    public synchronized RunListResponse runs() {
        var runs = new ArrayList<>(active.values());
        runs.addAll(history);
        var queue = active.values().stream().filter(run -> run.state() == TaskRunState.QUEUED
                || run.state() == TaskRunState.WAITING).toList();
        var triggers = new ArrayList<TaskTriggerSnapshot>();
        deadlines.forEach((trigger, next) -> {
            var task = scheduled.get(trigger.targetTaskId());
            boolean busy = state(task.id()) != null;
            triggers.add(new TaskTriggerSnapshot(trigger.id(), trigger.name(), trigger.type(),
                    task.id(), task.name(), trigger.priority(),
                    busy ? TaskTriggerState.RUNNING : TaskTriggerState.IDLE,
                    busy ? "正在运行" : "等待定时触发", next));
        });
        foodChecks.forEach((trigger, next) -> {
            var task = foodTasks.get(trigger.targetTaskId());
            boolean busy = state(task.id()) != null;
            String detail = busy ? "正在进食"
                    : "监听中 · 饱食 ≤ " + trigger.foodLevelThreshold();
            triggers.add(new TaskTriggerSnapshot(trigger.id(), trigger.name(), trigger.type(),
                    task.id(), task.name(), trigger.priority(),
                    busy ? TaskTriggerState.RUNNING : TaskTriggerState.IDLE,
                    detail, next));
        });
        pickupChecks.forEach((trigger, next) -> {
            var task = pickupTasks.get(trigger.targetTaskId());
            boolean busy = state(task.id()) != null;
            int seconds = Math.max(1, trigger.intervalTicks() / 20);
            String detail = busy ? "正在拾取" : "监听中 · 每 " + seconds + " 秒检测";
            if (!busy && pendingFollowUps.containsKey(task.id())) {
                detail += " · 后续任务倒计时中";
            }
            triggers.add(new TaskTriggerSnapshot(trigger.id(), trigger.name(), trigger.type(),
                    task.id(), task.name(), trigger.priority(),
                    busy ? TaskTriggerState.RUNNING : TaskTriggerState.IDLE,
                    detail, next));
        });
        return new RunListResponse(runs, queue, triggers, List.copyOf(activity));
    }

    private void onPickupFinished(TaskRunSnapshot run, TaskRunState state) {
        var now = now();
        boolean allSkippedUnreachable = state == TaskRunState.SUCCEEDED
                && run.completedSteps() == 0 && run.totalSteps() > 0;
        long unreachableCooldownMillis = 15_000L;
        for (var entry : pickupChecks.entrySet()) {
            if (!entry.getKey().targetTaskId().equals(run.taskId())) {
                continue;
            }
            long configuredCooldownMillis = Math.max(0, entry.getKey().cooldownTicks()) * 50L;
            long delayMillis = allSkippedUnreachable
                    ? Math.max(unreachableCooldownMillis, configuredCooldownMillis)
                    : configuredCooldownMillis;
            if (delayMillis > 0) {
                Instant until = now.plusMillis(delayMillis);
                if (entry.getValue().isBefore(until)) {
                    entry.setValue(until);
                }
            }
        }
        if (state != TaskRunState.SUCCEEDED || allSkippedUnreachable) {
            pendingFollowUps.remove(run.taskId());
            return;
        }
        var task = pickupTasks.get(run.taskId());
        if (task == null || task.steps().isEmpty()) {
            return;
        }
        var params = task.steps().getFirst().parameters();
        String followUpRef = params.get(ConfigValidator.TASK_REF);
        if (followUpRef == null || followUpRef.isBlank()) {
            return;
        }
        UUID targetTaskId = ResourceReference.parse(followUpRef).uuid();
        int delaySeconds = 0;
        String rawDelay = params.get(ConfigValidator.CREATE_DELAY_SECONDS);
        if (rawDelay != null && !rawDelay.isBlank()) {
            delaySeconds = Math.max(0, Integer.parseInt(rawDelay));
        }
        pendingFollowUps.put(run.taskId(), new PendingFollowUp(targetTaskId, now.plusSeconds(delaySeconds)));
    }

    public synchronized RunListResponse clearHistory() {
        history.clear();
        activity.removeIf(event -> !active.containsKey(event.runId()));
        changed();
        return runs();
    }
}
