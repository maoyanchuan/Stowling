package dev.stowling.v2.runtime;

import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.DroppedItemObserverPort;
import dev.stowling.automation.FoodConsumptionPort;
import dev.stowling.automation.FoodStatus;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.PickupReceipt;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.model.TaskTriggerType;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

final class TaskTriggerManager {
    private static final int DEFAULT_RADIUS = 16;

    interface Host {
        TaskRunSnapshot start(
                TaskDefinition task,
                TaskPriority priority,
                AppConfig config
        );

        boolean taskPending(UUID taskId);

        default boolean failureCooldownEnabled(UUID taskId) {
            return false;
        }

        default boolean errorSkipEnabled(UUID taskId) {
            return false;
        }

        default Optional<TaskFailureCooldownSnapshot> failureCooldown(UUID taskId) {
            return Optional.empty();
        }

        default void recordTriggerAnomaly(UUID taskId, String taskName, String triggerName, String reason) {}


        default boolean canRunScheduledTasks() {
            return false;
        }

        default boolean hasProtectedFood(String itemId) {
            return false;
        }

        default boolean hasCollectedInput(UUID taskId) {
            return false;
        }

        default boolean isRecoveryDrop(DroppedItem item) {
            return false;
        }
    }

    private final DroppedItemObserverPort droppedItems;
    private final FoodConsumptionPort foodConsumption;
    private final NavigationPort navigation;
    private final Host host;
    private final Clock clock;
    private final Map<UUID, TriggerRuntime> triggers = new LinkedHashMap<>();
    private final Map<UUID, UUID> collectionTriggers = new LinkedHashMap<>();
    private long ticks;

    TaskTriggerManager(
            DroppedItemObserverPort droppedItems,
            FoodConsumptionPort foodConsumption,
            NavigationPort navigation,
            Host host
    ) {
        this(droppedItems, foodConsumption, navigation, host, Clock.systemUTC());
    }

    TaskTriggerManager(DroppedItemObserverPort droppedItems, FoodConsumptionPort foodConsumption,
            NavigationPort navigation, Host host, Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.droppedItems = Objects.requireNonNull(
                droppedItems,
                "droppedItems"
        );
        this.foodConsumption = Objects.requireNonNull(
                foodConsumption,
                "foodConsumption"
        );
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.host = Objects.requireNonNull(host, "host");
    }

    void refresh(AppConfig config) {
        Objects.requireNonNull(config, "config");
        collectionTriggers.clear();
        config.autoClassifyTasks().stream()
                .filter(task -> task.enabled() && task.collectionEnabled())
                .forEach(task -> collectionTriggers.put(task.collectionTriggerId(), task.id()));
        Map<UUID, CoordinatePoint> coordinates = new LinkedHashMap<>();
        for (CoordinatePoint point : config.coordinates()) {
            coordinates.put(point.id(), point);
        }
        Map<UUID, TaskDefinition> tasks = new LinkedHashMap<>();
        for (TaskDefinition task : config.tasks()) {
            tasks.put(task.id(), task);
        }
        Map<UUID, RegionDefinition> regions = new LinkedHashMap<>();
        for (RegionDefinition region : config.regions()) {
            regions.put(region.id(), region);
        }
        Map<UUID, TriggerConfiguration> next = new LinkedHashMap<>();
        for (TaskTriggerDefinition trigger : config.triggers()) {
            if (!trigger.enabled()) {
                continue;
            }
            TaskDefinition target = tasks.get(trigger.targetTaskId());
            if (target == null) {
                continue;
            }
            CoordinatePoint coordinate = trigger.coordinateId() == null
                    ? null
                    : coordinates.get(trigger.coordinateId());
            RegionDefinition cacheRegion = trigger.cacheRegionId() == null
                    ? null
                    : regions.get(trigger.cacheRegionId());
            next.put(trigger.id(), new TriggerConfiguration(
                    trigger,
                    target,
                    coordinate,
                    cacheRegion,
                    config
            ));
        }
        triggers.keySet().removeIf(id -> !next.containsKey(id));
        for (Map.Entry<UUID, TriggerConfiguration> entry : next.entrySet()) {
            TriggerRuntime existing = triggers.get(entry.getKey());
            TriggerConfiguration replacement = entry.getValue();
            if (existing == null
                    || !existing.configuration.trigger.equals(
                    replacement.trigger
            )) {
                triggers.put(
                        entry.getKey(),
                        new TriggerRuntime(replacement, ticks, clock.instant())
                );
            } else {
                existing.configuration = replacement;
            }
        }
    }

    Set<UUID> collectionTasks() {
        return Set.copyOf(collectionTriggers.values());
    }

    UUID collectionOwner(PickupReceipt receipt) {
        if (collectionTriggers.isEmpty() || host.isRecoveryDrop(receipt.drop())) return null;
        TriggerConfiguration owner = null;
        for (UUID triggerId : collectionTriggers.keySet()) {
            TriggerRuntime runtime = triggers.get(triggerId);
            if (runtime == null) continue;
            TriggerConfiguration candidate = runtime.configuration;
            TaskTriggerDefinition trigger = candidate.trigger;
            CoordinatePoint point = candidate.coordinate;
            if (trigger.type() != TaskTriggerType.DROPPED_ITEMS || point == null
                    || point.dimension() != null && !point.dimension().equals(receipt.dimension())
                    || !trigger.matches(receipt.itemId())
                    || !receipt.within(point.x() + 0.5, point.y() + 0.5, point.z() + 0.5,
                            pickupRadius(candidate))) continue;
            if (owner == null || trigger.priority().preempts(owner.trigger.priority())) {
                owner = candidate;
            }
        }
        return owner == null ? null : owner.target.id();
    }

    private int pickupRadius(TriggerConfiguration config) {
        if (config.trigger.radius() != null) return config.trigger.radius();
        if (config.coordinate.radius() != null) return config.coordinate.radius();
        return collectionTriggers.containsKey(config.trigger.id())
                ? dev.stowling.v2.model.AutoClassifyDefinition.DEFAULT_PICKUP_RADIUS
                : DEFAULT_RADIUS;
    }

    void tick() {
        ticks++;
        Instant now = clock.instant();
        for (TriggerRuntime trigger : triggers.values()) {
            UUID targetId = trigger.configuration.target.id();
            if (trigger.state != TaskTriggerState.ERROR
                    || !host.errorSkipEnabled(targetId)) {
                trigger.lastReportedError = null;
            }
            if (trigger.failureBlocked) {
                if (blockForFailure(trigger)) continue;
                trigger.failureBlocked = false;
                trigger.state = TaskTriggerState.IDLE;
                trigger.message = idleMessage(trigger.configuration.trigger);
                trigger.nextCheckTick = ticks;
            }
            if (trigger.nextAt == null) {
                synchronize(trigger);
            }
        }
        for (TriggerRuntime trigger : triggers.values()) {
            if (trigger.nextAt != null) {
                evaluateSchedule(trigger, now);
                continue;
            }
            if (trigger.configuration.trigger.type()
                    == TaskTriggerType.CACHE_UPDATED) {
                dispatchCacheEvent(trigger);
                continue;
            }
            if ((trigger.state != TaskTriggerState.IDLE
                    && trigger.state != TaskTriggerState.ERROR)
                    || ticks < trigger.nextCheckTick) {
                continue;
            }
            evaluate(trigger);
        }
    }

    void cacheUpdated(UUID regionId) {
        for (TriggerRuntime runtime : triggers.values()) {
            TaskTriggerDefinition trigger = runtime.configuration.trigger;
            if (trigger.type() != TaskTriggerType.CACHE_UPDATED
                    || !regionId.equals(trigger.cacheRegionId())) {
                continue;
            }
            long readyAt = ticks + trigger.intervalTicks();
            if (!runtime.cacheEventPending
                    || readyAt > runtime.cacheEventReadyAtTick) {
                runtime.cacheEventReadyAtTick = readyAt;
            }
            runtime.cacheEventPending = true;
            if (!runtime.waitingForRun
                    && runtime.state != TaskTriggerState.COOLDOWN) {
                runtime.state = TaskTriggerState.IDLE;
                runtime.message = "缓存区域“"
                        + runtime.configuration.cacheRegion.name()
                        + "”有新物品，等待防抖后创建分类任务";
            }
        }
    }

    List<TaskTriggerSnapshot> snapshots() {
        List<TaskTriggerSnapshot> result = new ArrayList<>();
        for (TriggerRuntime runtime : triggers.values()) {
            TriggerConfiguration config = runtime.configuration;
            result.add(new TaskTriggerSnapshot(
                    config.trigger.id(),
                    runtime.nextAt == null ? config.trigger.name() : config.target.name(),
                    config.trigger.type(),
                    config.target.id(),
                    config.target.name(),
                    config.trigger.priority(),
                    runtime.state,
                    runtime.message,
                    runtime.nextAt
            ));
        }
        result.sort(Comparator.comparing(TaskTriggerSnapshot::triggerName));
        return List.copyOf(result);
    }

    private void setError(TriggerRuntime runtime, String reason) {
        var config = runtime.configuration;
        if (host.errorSkipEnabled(config.target.id())
                && (runtime.state != TaskTriggerState.ERROR
                        || !reason.equals(runtime.lastReportedError))) {
            host.recordTriggerAnomaly(config.target.id(), config.target.name(), config.trigger.name(), reason);
            runtime.lastReportedError = reason;
        }
        runtime.state = TaskTriggerState.ERROR;
        runtime.message = reason;
    }

    private boolean blockForFailure(TriggerRuntime runtime) {
        UUID targetId = runtime.configuration.target.id();
        if (!host.failureCooldownEnabled(targetId)) return false;
        var failure = host.failureCooldown(targetId);
        if (failure.isEmpty()) return false;
        var cooldown = failure.get();
        runtime.failureBlocked = true;
        runtime.waitingForRun = false;
        runtime.state = TaskTriggerState.COOLDOWN;
        runtime.message = "报错冷却中（剩余 " + cooldown.remainingSeconds() + " 秒，连续失败 "
                + cooldown.consecutiveFailures() + " 次）";
        return true;
    }

    private void evaluateSchedule(TriggerRuntime runtime, Instant now) {
        boolean online = host.canRunScheduledTasks();
        boolean onlineAtPreviousTick = runtime.onlineAtPreviousTick;
        runtime.onlineAtPreviousTick = online;
        UUID targetId = runtime.configuration.target.id();
        if (runtime.waitingForRun && !host.taskPending(targetId) && !blockForFailure(runtime)) {
            runtime.waitingForRun = false;
            runtime.state = TaskTriggerState.IDLE;
            runtime.message = "等待下次定时刷新";
        }
        if (now.isBefore(runtime.nextAt)) {
            return;
        }
        Instant due = runtime.nextAt;
        TaskTriggerDefinition trigger = runtime.configuration.trigger;
        runtime.nextAt = trigger.schedule().nextAfter(now);
        if (blockForFailure(runtime)) return;
        if (host.taskPending(targetId)) {
            runtime.message = "本次已跳过 · 任务正在排队或执行";
            return;
        }
        if (!online || !onlineAtPreviousTick || now.isAfter(due.plusSeconds(5))) {
            runtime.state = TaskTriggerState.IDLE;
            runtime.message = "已跳过错过的触发时间";
            return;
        }
        try {
            host.start(runtime.configuration.target, trigger.priority(),
                    runtime.configuration.config);
            runtime.waitingForRun = true;
            runtime.state = TaskTriggerState.RUNNING;
            runtime.message = "定时触发 · 已加入后台队列";
        } catch (RuntimeException exception) {
            setError(runtime, safeMessage(exception));
        }
    }

    private void synchronize(TriggerRuntime runtime) {
        if (runtime.configuration.trigger.type()
                == TaskTriggerType.CACHE_UPDATED) {
            synchronizeCacheEvent(runtime);
            return;
        }
        if (!runtime.waitingForRun) {
            if (runtime.state == TaskTriggerState.COOLDOWN
                    && ticks >= runtime.cooldownUntilTick) {
                runtime.state = TaskTriggerState.IDLE;
                runtime.nextCheckTick = ticks;
                runtime.message = idleMessage(runtime.configuration.trigger);
            }
            return;
        }
        if (blockForFailure(runtime)) return;
        if (host.taskPending(runtime.configuration.target.id())) {
            runtime.state = TaskTriggerState.RUNNING;
            runtime.message = "目标任务正在排队或执行";
            return;
        }
        runtime.waitingForRun = false;
        startCooldown(runtime);
    }

    private void synchronizeCacheEvent(TriggerRuntime runtime) {
        if (runtime.waitingForRun) {
            if (blockForFailure(runtime)) return;
            if (host.taskPending(runtime.configuration.target.id())) {
                runtime.state = TaskTriggerState.RUNNING;
                runtime.message = "分类任务正在排队或执行";
                return;
            }
            runtime.waitingForRun = false;
            startCooldown(runtime);
            return;
        }
        if (runtime.state == TaskTriggerState.COOLDOWN
                && ticks >= runtime.cooldownUntilTick) {
            runtime.state = TaskTriggerState.IDLE;
            runtime.message = runtime.cacheEventPending
                    ? "缓存已更新，等待防抖后创建分类任务"
                    : idleMessage(runtime.configuration.trigger);
        } else if (runtime.state != TaskTriggerState.COOLDOWN
                && runtime.cacheEventPending) {
            runtime.message = "缓存已更新，等待防抖后创建分类任务";
        }
    }

    private void dispatchCacheEvent(TriggerRuntime runtime) {
        if (!runtime.cacheEventPending
                || runtime.waitingForRun
                || ticks < runtime.cacheEventReadyAtTick) {
            return;
        }
        if (runtime.state == TaskTriggerState.COOLDOWN
                && ticks < runtime.cooldownUntilTick) {
            return;
        }
        TaskTriggerDefinition trigger = runtime.configuration.trigger;
        try {
            if (runtime.failureBlocked || blockForFailure(runtime)) return;
            if (host.taskPending(runtime.configuration.target.id())) {
                runtime.waitingForRun = true;
                runtime.state = TaskTriggerState.RUNNING;
                runtime.message = "缓存有新变化，等待当前分类任务完成";
                return;
            }
            host.start(
                    runtime.configuration.target,
                    trigger.priority(),
                    runtime.configuration.config
            );
            runtime.cacheEventPending = false;
            runtime.waitingForRun = true;
            runtime.state = TaskTriggerState.RUNNING;
            runtime.message = "缓存有新物品，已加入"
                    + priorityLabel(trigger.priority())
                    + "分类任务";
        } catch (RuntimeException exception) {
            setError(runtime, safeMessage(exception));
        }
    }

    private void evaluate(TriggerRuntime runtime) {
        TaskTriggerDefinition trigger = runtime.configuration.trigger;
        runtime.nextCheckTick = ticks + trigger.intervalTicks();
        try {
            ConditionResult condition = switch (trigger.type()) {
                case DROPPED_ITEMS -> droppedItemCondition(runtime);
                case FOOD_LEVEL_AT_OR_BELOW -> foodLevelCondition(runtime);
                case CACHE_UPDATED, SCHEDULED -> ConditionResult.miss();
            };
            if (condition.outcome() == ConditionOutcome.ERROR) {
                setError(runtime, condition.message());
                return;
            }
            if (condition.outcome() != ConditionOutcome.HIT) {
                runtime.state = condition.outcome() == ConditionOutcome.WAITING
                        && !host.errorSkipEnabled(trigger.targetTaskId())
                        ? TaskTriggerState.ERROR : TaskTriggerState.IDLE;
                runtime.message = condition.message() == null ? idleMessage(trigger) : condition.message();
                return;
            }
            if (blockForFailure(runtime)) return;
            host.start(
                    runtime.configuration.target,
                    trigger.priority(),
                    runtime.configuration.config
            );
            runtime.waitingForRun = true;
            runtime.state = TaskTriggerState.RUNNING;
            runtime.message = "条件命中，已加入"
                    + priorityLabel(trigger.priority())
                    + "任务“"
                    + runtime.configuration.target.name()
                    + "”";
        } catch (RuntimeException exception) {
            setError(runtime, safeMessage(exception));
        }
    }

    private ConditionResult droppedItemCondition(TriggerRuntime runtime) {
        TaskTriggerDefinition trigger = runtime.configuration.trigger;
        CoordinatePoint coordinate = runtime.configuration.coordinate;
        if (coordinate == null) {
            return ConditionResult.error("触发坐标不存在");
        }
        if (coordinate.dimension() != null
                && !navigation.isInDimension(coordinate.dimension())) {
            return ConditionResult.waiting("等待进入坐标所在维度");
        }
        BlockPosition center = new BlockPosition(
                coordinate.x(),
                coordinate.y(),
                coordinate.z()
        );
        if (collectionTriggers.containsKey(trigger.id())
                && host.hasCollectedInput(trigger.targetTaskId())) return ConditionResult.hit();
        int radius = pickupRadius(runtime.configuration);
        List<DroppedItem> matches = droppedItems.observe(center, radius)
                .stream()
                .filter(item -> !host.isRecoveryDrop(item))
                .filter(item -> trigger.matches(item.itemId()))
                .toList();
        return matches.isEmpty()
                ? ConditionResult.miss()
                : ConditionResult.hit();
    }

    private ConditionResult foodLevelCondition(TriggerRuntime runtime) {
        TaskTriggerDefinition trigger = runtime.configuration.trigger;
        FoodStatus food = foodConsumption.observe();
        if (!food.connected()) {
            return ConditionResult.waiting("无法读取当前饱食度");
        }
        if (food.foodLevel() > trigger.foodLevelThreshold()) {
            return ConditionResult.miss();
        }
        if (trigger.requiredProtectedFood() != null
                && !host.hasProtectedFood(trigger.requiredProtectedFood())) {
            return ConditionResult.waiting("等待背包保留食物 " + trigger.requiredProtectedFood());
        }
        return ConditionResult.hit();
    }

    private void startCooldown(TriggerRuntime runtime) {
        int cooldown = runtime.configuration.trigger.cooldownTicks();
        runtime.cooldownUntilTick = ticks + cooldown;
        runtime.nextCheckTick = runtime.cooldownUntilTick;
        runtime.state = cooldown == 0
                ? TaskTriggerState.IDLE
                : TaskTriggerState.COOLDOWN;
        runtime.message = cooldown == 0
                ? idleMessage(runtime.configuration.trigger)
                : "任务结束后冷却 "
                        + String.format("%.1f", cooldown / 20.0)
                        + " 秒";
    }

    private static String idleMessage(TaskTriggerDefinition trigger) {
        if (trigger.type() == TaskTriggerType.SCHEDULED) {
            return "等待下次定时刷新";
        }
        if (trigger.type() == TaskTriggerType.CACHE_UPDATED) {
            return "空闲 · 等待缓存区域收到物品";
        }
        if (trigger.type() == TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW) {
            return "空闲 · 等待饱食度不高于 "
                    + trigger.foodLevelThreshold();
        }
        String filter = trigger.itemFilter() == null
                ? "全部物品"
                : trigger.itemFilter();
        return "空闲 · 等待掉落物：" + filter;
    }

    private static String priorityLabel(TaskPriority priority) {
        return switch (priority) {
            case BACKGROUND -> "后台";
            case NORMAL -> "普通";
            case URGENT -> "紧急";
        };
    }

    private static String safeMessage(RuntimeException exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }

    private enum ConditionOutcome { HIT, MISS, WAITING, ERROR }

    private record ConditionResult(ConditionOutcome outcome, String message) {
        private static ConditionResult hit() {
            return new ConditionResult(ConditionOutcome.HIT, null);
        }

        private static ConditionResult miss() {
            return new ConditionResult(ConditionOutcome.MISS, null);
        }

        private static ConditionResult waiting(String message) {
            return new ConditionResult(ConditionOutcome.WAITING, message);
        }

        private static ConditionResult error(String message) {
            return new ConditionResult(ConditionOutcome.ERROR, message);
        }
    }

    private static final class TriggerConfiguration {
        private final TaskTriggerDefinition trigger;
        private final TaskDefinition target;
        private final CoordinatePoint coordinate;
        private final RegionDefinition cacheRegion;
        private final AppConfig config;

        private TriggerConfiguration(
                TaskTriggerDefinition trigger,
                TaskDefinition target,
                CoordinatePoint coordinate,
                RegionDefinition cacheRegion,
                AppConfig config
        ) {
            this.trigger = trigger;
            this.target = target;
            this.coordinate = coordinate;
            this.cacheRegion = cacheRegion;
            this.config = config;
        }
    }

    private static final class TriggerRuntime {
        private TriggerConfiguration configuration;
        private TaskTriggerState state = TaskTriggerState.IDLE;
        private String message;
        private String lastReportedError;
        private boolean failureBlocked;
        private boolean waitingForRun;
        private boolean cacheEventPending;
        private long nextCheckTick;
        private long cooldownUntilTick;
        private long cacheEventReadyAtTick;
        private Instant nextAt;
        private boolean onlineAtPreviousTick;

        private TriggerRuntime(
                TriggerConfiguration configuration,
                long currentTick,
                Instant now
        ) {
            this.configuration = configuration;
            this.nextCheckTick = currentTick;
            if (configuration.trigger.schedule() != null) {
                nextAt = configuration.trigger.schedule().nextAfter(now);
            }
            this.message = idleMessage(configuration.trigger);
        }
    }
}
