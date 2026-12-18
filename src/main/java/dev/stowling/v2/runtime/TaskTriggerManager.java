package dev.stowling.v2.runtime;

import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.runtime.modules.PickupScan;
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
import java.util.Set;
import java.util.UUID;

final class TaskTriggerManager {
    private static final int DEFAULT_RADIUS = 16;

    interface Host {
        TaskRunSnapshot start(
                TaskDefinition task,
                TaskTriggerDefinition trigger,
                AppConfig config
        );

        boolean taskPending(UUID taskId);

        default boolean canRunScheduledTasks() {
            return false;
        }

        default boolean hasProtectedFood(String itemId) {
            return false;
        }

        default boolean hasCollectedInput(UUID taskId) {
            return false;
        }

        default PickupScan pickupScan() {
            return PickupScan.UNAVAILABLE;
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
    private Runnable changed = () -> {};

    void onChange(Runnable listener) {
        changed = listener;
    }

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
        var before = snapshots();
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
            if (existing == null || (!existing.configuration.trigger.equals(replacement.trigger)
                    && !existing.tracksRunOf(replacement.trigger))) {
                triggers.put(
                        entry.getKey(),
                        new TriggerRuntime(replacement, ticks, clock.instant())
                );
            } else {
                if (!Objects.equals(existing.configuration.trigger.schedule(), replacement.trigger.schedule())) {
                    existing.nextAt = replacement.trigger.schedule().nextAfter(clock.instant());
                }
                existing.configuration = replacement;
            }
        }
        if (!before.equals(snapshots())) changed.run();
    }

    Set<UUID> collectionTasks() {
        return Set.copyOf(collectionTriggers.values());
    }

    UUID collectionOwner(PickupReceipt receipt) {
        return collectionTriggers.isEmpty() ? null : collectionOwner(receipt, null, null, null);
    }

    UUID collectionOwner(PickupReceipt receipt, UUID activePickupId, CoordinatePoint point, Integer radius) {
        if (host.isRecoveryDrop(receipt.drop())) return null;
        if (point != null && receiptInRange(receipt, point, PickupScan.radius(point, radius), true)) {
            return activePickupId;
        }
        TriggerConfiguration owner = null;
        for (UUID triggerId : collectionTriggers.keySet()) {
            TriggerRuntime runtime = triggers.get(triggerId);
            if (runtime == null) continue;
            TriggerConfiguration candidate = runtime.configuration;
            TaskTriggerDefinition trigger = candidate.trigger;
            // A newly saved detection area must not claim receipts for the current round.
            if (candidate.target.id().equals(activePickupId)) continue;
            if (trigger.type() != TaskTriggerType.DROPPED_ITEMS || candidate.coordinate == null
                    || !trigger.matches(receipt.itemId())
                    || !receiptInRange(receipt, candidate.coordinate, pickupRadius(candidate),
                            AutoClassifyDefinition.isPickupRound(candidate.target.steps()))) continue;
            if (owner == null || trigger.priority().preempts(owner.trigger.priority())) {
                owner = candidate;
            }
        }
        if (owner == null) return null;
        if (AutoClassifyDefinition.isPickupRound(owner.target.steps()) && !host.taskPending(owner.target.id())) {
            triggers.get(owner.trigger.id()).pickupReceiptPending = true;
        }
        return owner.target.id();
    }

    private int pickupRadius(TriggerConfiguration config) {
        if (AutoClassifyDefinition.isPickupRound(config.target.steps())) {
            return PickupScan.radius(config.coordinate, config.trigger.radius());
        }
        if (config.trigger.radius() != null) return config.trigger.radius();
        if (config.coordinate.radius() != null) return config.coordinate.radius();
        return collectionTriggers.containsKey(config.trigger.id())
                ? dev.stowling.v2.model.AutoClassifyDefinition.DEFAULT_PICKUP_RADIUS
                : DEFAULT_RADIUS;
    }

    private static boolean receiptInRange(PickupReceipt receipt, CoordinatePoint point, int radius, boolean pickup) {
        if (point.dimension() != null && !point.dimension().equals(receipt.dimension())) return false;
        if (radius == 0 && pickup) {
            return Math.floor(receipt.x()) == point.x() && Math.floor(receipt.y()) == point.y()
                    && Math.floor(receipt.z()) == point.z();
        }
        return receipt.within(point.x() + 0.5, point.y() + 0.5, point.z() + 0.5, radius);
    }

    void tick() {
        ticks++;
        Instant now = clock.instant();
        for (TriggerRuntime trigger : triggers.values()) {
            if (trigger.nextAt == null) {
                synchronize(trigger);
            }
        }
        for (TriggerRuntime trigger : triggers.values()) {
            if (trigger.nextAt != null) {
                evaluateSchedule(trigger, now);
            } else if (trigger.configuration.trigger.type() == TaskTriggerType.CACHE_UPDATED) {
                dispatchCacheEvent(trigger);
            } else if ((trigger.state == TaskTriggerState.IDLE || trigger.state == TaskTriggerState.ERROR)
                    && ticks >= trigger.nextCheckTick) {
                evaluate(trigger);
            }
            trigger.publishChanges(changed);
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
            runtime.publishChanges(changed);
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

    private void evaluateSchedule(TriggerRuntime runtime, Instant now) {
        boolean online = host.canRunScheduledTasks();
        boolean onlineAtPreviousTick = runtime.onlineAtPreviousTick;
        runtime.onlineAtPreviousTick = online;
        UUID targetId = runtime.configuration.target.id();
        if (runtime.waitingForRun && !host.taskPending(targetId)) {
            runtime.waitingForRun = false;
            runtime.state = TaskTriggerState.IDLE;
            runtime.message = "等待下次定时触发";
        }
        if (now.isBefore(runtime.nextAt)) {
            return;
        }
        Instant due = runtime.nextAt;
        TaskTriggerDefinition trigger = runtime.configuration.trigger;
        runtime.nextAt = trigger.schedule().nextAfter(now);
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
            host.start(runtime.configuration.target, trigger,
                    runtime.configuration.config);
            runtime.waitingForRun = true;
            runtime.state = TaskTriggerState.RUNNING;
            runtime.message = "定时触发 · 已加入队列";
        } catch (RuntimeException exception) {
            runtime.state = TaskTriggerState.ERROR;
            runtime.message = safeMessage(exception);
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
            if (host.taskPending(runtime.configuration.target.id())) {
                runtime.waitingForRun = true;
                runtime.state = TaskTriggerState.RUNNING;
                runtime.message = "缓存有新变化，等待当前分类任务完成";
                return;
            }
            host.start(
                    runtime.configuration.target,
                    trigger,
                    runtime.configuration.config
            );
            runtime.cacheEventPending = false;
            runtime.waitingForRun = true;
            runtime.state = TaskTriggerState.RUNNING;
            runtime.message = "缓存有新物品，分类任务已入队";
        } catch (RuntimeException exception) {
            runtime.state = TaskTriggerState.ERROR;
            runtime.message = safeMessage(exception);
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
            if (condition.error() != null) {
                runtime.state = TaskTriggerState.ERROR;
                runtime.message = condition.error();
                return;
            }
            if (!condition.matched()) {
                runtime.state = TaskTriggerState.IDLE;
                runtime.message = idleMessage(trigger);
                return;
            }
            host.start(
                    runtime.configuration.target,
                    trigger,
                    runtime.configuration.config
            );
            runtime.pickupReceiptPending = false;
            runtime.waitingForRun = true;
            runtime.state = TaskTriggerState.RUNNING;
            runtime.message = "条件命中，任务“" + runtime.configuration.target.name() + "”已入队";
        } catch (RuntimeException exception) {
            runtime.state = TaskTriggerState.ERROR;
            runtime.message = safeMessage(exception);
        }
    }

    private ConditionResult droppedItemCondition(TriggerRuntime runtime) {
        TaskTriggerDefinition trigger = runtime.configuration.trigger;
        CoordinatePoint coordinate = runtime.configuration.coordinate;
        if (coordinate == null) {
            return ConditionResult.error("触发坐标不存在");
        }
        if (AutoClassifyDefinition.isPickupRound(runtime.configuration.target.steps())) {
            var scan = host.pickupScan().drops(coordinate, pickupRadius(runtime.configuration));
            if (!scan.succeeded()) return ConditionResult.error(scan.error());
            return runtime.pickupReceiptPending || host.hasCollectedInput(trigger.targetTaskId())
                    || PickupScan.items(scan, host::isRecoveryDrop).stream().anyMatch(hit -> trigger.matches(hit.item().type()))
                    ? ConditionResult.hit() : ConditionResult.miss();
        }
        if (coordinate.dimension() != null
                && !navigation.isInDimension(coordinate.dimension())) {
            return ConditionResult.error("等待进入坐标所在维度");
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
        // Listeners can run before the player joins a world and between sessions.
        if (!food.connected() || food.foodLevel() > trigger.foodLevelThreshold()) {
            return ConditionResult.miss();
        }
        if (trigger.requiredProtectedFood() != null
                && !host.hasProtectedFood(trigger.requiredProtectedFood())) {
            return ConditionResult.error("等待背包保留食物 " + trigger.requiredProtectedFood());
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
            return "等待下次定时触发";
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

    private static String safeMessage(RuntimeException exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }

    private record ConditionResult(boolean matched, String error) {
        private static ConditionResult hit() {
            return new ConditionResult(true, null);
        }

        private static ConditionResult miss() {
            return new ConditionResult(false, null);
        }

        private static ConditionResult error(String message) {
            return new ConditionResult(false, message);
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
        private boolean waitingForRun;
        private boolean pickupReceiptPending;
        private boolean cacheEventPending;
        private long nextCheckTick;
        private long cooldownUntilTick;
        private long cacheEventReadyAtTick;
        private Instant nextAt;
        private boolean onlineAtPreviousTick;
        private TaskTriggerState publishedState;
        private String publishedMessage;
        private Instant publishedNextAt;

        private boolean tracksRunOf(TaskTriggerDefinition replacement) {
            return (waitingForRun || state == TaskTriggerState.COOLDOWN)
                    && configuration.trigger.type() == replacement.type()
                    && configuration.trigger.targetTaskId().equals(replacement.targetTaskId());
        }

        private void publishChanges(Runnable changed) {
            if (publishedState != state || !Objects.equals(publishedMessage, message)
                    || !Objects.equals(publishedNextAt, nextAt)) {
                publishedState = state;
                publishedMessage = message;
                publishedNextAt = nextAt;
                changed.run();
            }
        }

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
            publishedState = state;
            publishedMessage = message;
            publishedNextAt = nextAt;
        }
    }
}
