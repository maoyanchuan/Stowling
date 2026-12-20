package dev.stowling.v2.runtime;

import dev.stowling.v2.control.SyncVersionTracker.Domain;
import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.PickupReceipt;
import dev.stowling.schedule.StopOutcome;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.AutoClassifyTaskFactory;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.ClassificationRouting;
import dev.stowling.v2.model.TaskCleanupRouting;
import dev.stowling.v2.model.TaskInteractionCompiler;
import dev.stowling.v2.model.TaskInterruptionMode;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskCleanupPolicy.YieldMode;
import dev.stowling.v2.runtime.modules.TaskModuleIds;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskAreaSelection;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import dev.stowling.v2.runtime.TaskActivityLog.Kind;
import dev.stowling.v2.scan.CategoryScanDefinition;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

public final class TaskRunManager {
    private static final int MAX_CLEANUP_RETRIES = 2;
    private static final int CLEANUP_RETRY_TICKS = 40;

    private enum QueueTier { FOOD, MANUAL, AUTOMATIC }

    private BiFunction<UUID, CategoryZoneDefinition, CategoryZoneDefinition> markerRefresh;

    public synchronized void configureMarkerRefresh(
            BiFunction<UUID, CategoryZoneDefinition, CategoryZoneDefinition> refresh) {
        markerRefresh = Objects.requireNonNull(refresh);
    }

    private final SyncVersionTracker sync = new SyncVersionTracker();
    private final TaskActivityLog activity = new TaskActivityLog(() -> sync.changed(Domain.RUNTIME));
    private final MaterialHistory materialHistory = new MaterialHistory();

    public MaterialHistory materialHistory() { return materialHistory; }

    private final TaskDiagnosticLog diagnostics = new TaskDiagnosticLog(TaskDiagnosticLog.CAPACITY,
            Clock.systemUTC(), () -> sync.changed(Domain.DIAGNOSTICS));

    public SyncVersionTracker syncVersions() {
        return sync;
    }

    private void updateActivity() {
        sync.setActive(inventoryBusy());
    }
    private final TaskAnomalyLog anomalies = new TaskAnomalyLog(() -> sync.changed(Domain.ANOMALIES),
            entry -> {
                activity.warning(entry);
                diagnostics.append(entry.runId(), "TASK", "", "RUN", "ANOMALY",
                        entry.severity(), entry.taskName() + " · " + entry.location() + " · "
                                + entry.reason(), 0, false);
            });
    private Map<String, String> diagnosticVersions = Map.of("stowling", "unknown",
            "java", System.getProperty("java.version"));
    private java.util.function.Supplier<dev.stowling.v2.model.StorageAutomationSettings>
            diagnosticStorageSettings = () -> null;

    public synchronized void configureDiagnostics(Map<String, String> versions,
            java.util.function.Supplier<dev.stowling.v2.model.StorageAutomationSettings> settings) {
        diagnosticVersions = Map.copyOf(versions);
        diagnosticStorageSettings = Objects.requireNonNull(settings);
    }

    public TaskDiagnosticLog diagnostics() {
        return diagnostics;
    }

    public List<TaskAnomalyRecord> anomalies() {
        return anomalies.list();
    }

    public boolean clearAnomaly(UUID id) {
        return anomalies.remove(id);
    }

    public void clearAllAnomalies() {
        anomalies.clear();
    }
    private static final int HISTORY_LIMIT = 50;
    private static final int BACKGROUND_REPEAT_DELAY_TICKS = 100;

    private final NavigationPort navigation;
    private final TaskModuleRuntimeRegistry registry;
    private final TaskTriggerManager triggers;
    private final Clock clock;
    private final List<PendingCompletion> pendingCompletions = new ArrayList<>();
    private final Deque<TaskRunSnapshot> history = new ArrayDeque<>();
    private final List<QueuedRun> queue = new ArrayList<>();
    private Map<UUID, TaskDefinition> knownTasks = Map.of();
    private Map<UUID, CategoryZoneDefinition> knownCategoryZones = Map.of();
    private List<TaskTriggerDefinition> knownTriggers = List.of();
    private ActiveRun active;
    private ActiveRun foodPausedRun;
    private long nextSequence;
    private long ticks;
    private AppConfig inventoryConfig;
    private long nextInventoryRecoveryTick;
    private final Set<UUID> pendingInventoryClassification = new LinkedHashSet<>();

    public TaskRunManager(NavigationPort navigation) {
        this(navigation, TaskModuleRuntimeRegistry.unavailablePorts(navigation));
    }

    public TaskRunManager(
            NavigationPort navigation,
            TaskModuleRuntimeRegistry registry
    ) {
        this(navigation, registry, dev.stowling.automation.WorldObservation::disconnected);
    }

    public TaskRunManager(NavigationPort navigation, TaskModuleRuntimeRegistry registry,
            java.util.function.Supplier<dev.stowling.automation.WorldObservation> world) {
        this(navigation, registry, world, Clock.systemUTC());
    }

    TaskRunManager(NavigationPort navigation, TaskModuleRuntimeRegistry registry,
            java.util.function.Supplier<dev.stowling.automation.WorldObservation> world,
            Clock clock) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.clock = Objects.requireNonNull(clock, "clock");
        registry.inventory().onChange(() -> sync.changed(Domain.BACKPACK));
        this.triggers = new TaskTriggerManager(
                registry.droppedItems(),
                registry.foodConsumption(),
                navigation,
                new TaskTriggerManager.Host() {
                    @Override
                    public TaskRunSnapshot start(
                            TaskDefinition task,
                            TaskTriggerDefinition trigger,
                            AppConfig config
                    ) {
                        QueueTier tier = QueueTier.AUTOMATIC;
                        return startFromConfig(task, config, trigger.priority(), false, tier);
                    }

                    @Override
                    public boolean taskPending(UUID taskId) {
                        return isTaskPending(taskId);
                    }

                    @Override
                    public boolean canRunScheduledTasks() {
                        var observation = world.get();
                        return observation.connected() && observation.alive();
                    }

                    @Override
                    public boolean hasProtectedFood(String itemId) {
                        return !registry.inventory().availableProtectedFoodKeys(itemId).isEmpty();
                    }

                    @Override
                    public boolean hasCollectedInput(UUID taskId) {
                        return registry.inventory().hasCollectedInput(taskId);
                    }

                    @Override
                    public dev.stowling.v2.runtime.modules.PickupScan pickupScan() {
                        return registry.pickupScan();
                    }

                    @Override
                    public boolean isRecoveryDrop(dev.stowling.automation.DroppedItem item) {
                        return registry.storageAutomation().isRecoveryDrop(item);
                    }
                }, clock
        );
        triggers.onChange(() -> sync.changed(Domain.RUNTIME));
    }

    public synchronized TaskRunSnapshot start(
            TaskDefinition task,
            List<CoordinatePoint> coordinates
    ) {
        return start(task, coordinates, List.of());
    }

    public synchronized TaskRunSnapshot start(
            TaskDefinition task,
            List<CoordinatePoint> coordinates,
            List<RegionDefinition> regions
    ) {
        return start(task, coordinates, regions, List.of());
    }

    public synchronized TaskRunSnapshot start(
            TaskDefinition task,
            List<CoordinatePoint> coordinates,
            List<RegionDefinition> regions,
            List<CategoryZoneDefinition> categoryZones
    ) {
        return start(task, coordinates, regions, categoryZones, null);
    }

    public synchronized TaskRunSnapshot start(
            TaskDefinition task,
            List<CoordinatePoint> coordinates,
            List<RegionDefinition> regions,
            List<CategoryZoneDefinition> categoryZones,
            TaskPriority priorityOverride
    ) {
        return enqueueStart(
                task,
                coordinates,
                regions,
                categoryZones,
                AppConfig.empty(),
                knownTasks,
                knownTriggers,
                List.of(),
                priorityOverride,
                true,
                QueueTier.MANUAL
        );
    }

    public synchronized TaskRunSnapshot start(
            TaskDefinition task,
            AppConfig config,
            TaskPriority priorityOverride
    ) {
        return startFromConfig(task, config, priorityOverride, true, QueueTier.MANUAL);
    }

    public synchronized TaskRunSnapshot startOnce(TaskDefinition task, AppConfig config) {
        return startFromConfig(task, config, null, false, QueueTier.MANUAL);
    }

    private TaskRunSnapshot startFromConfig(
            TaskDefinition task,
            AppConfig config,
            TaskPriority priorityOverride,
            boolean allowRepeat,
            QueueTier tier
    ) {
        Objects.requireNonNull(config, "config");
        return enqueueStart(
                task,
                config.coordinates(),
                config.regions(),
                config.categoryZones(),
                config,
                indexTasks(config.tasks()),
                config.triggers(),
                config.autoClassifyTasks(),
                priorityOverride,
                allowRepeat,
                tier
        );
    }

    private TaskRunSnapshot enqueueStart(
            TaskDefinition task,
            List<CoordinatePoint> coordinates,
            List<RegionDefinition> regions,
            List<CategoryZoneDefinition> categoryZones,
            AppConfig directory,
            Map<UUID, TaskDefinition> tasks,
            List<TaskTriggerDefinition> triggerDefinitions,
            List<AutoClassifyDefinition> taskSettings,
            TaskPriority priorityOverride,
            boolean allowRepeat,
            QueueTier tier
    ) {
        PreparedRun prepared = prepare(
                task,
                coordinates,
                regions,
                categoryZones,
                directory,
                tasks,
                triggerDefinitions,
                taskSettings,
                priorityOverride,
                allowRepeat
        );
        if (foodPausedRun != null && foodPausedRun.prepared.task.id().equals(task.id())) {
            return foodPausedRun.snapshot;
        }
        if (active != null && active.prepared.task.id().equals(task.id())) {
            return active.snapshot;
        }
        for (QueuedRun existing : queue) {
            if (existing.prepared.task.id().equals(task.id())) {
                return existing.snapshot;
            }
        }
        QueuedRun queued = newQueuedRun(prepared, tier, ticks, "排队等待");
        queue.add(queued);
        retain(queued.snapshot);
        if (active == null && tier == QueueTier.MANUAL) {
            TaskRunSnapshot started = startNextQueued();
            return started != null
                    && started.runId().equals(queued.snapshot.runId())
                    ? started
                    : queued.snapshot;
        }
        requestPreemptionIfNeeded(queued);
        return queued.snapshot;
    }

    public synchronized void tick() {
        ticks++;
        for (var queued : queue) {
            if (queued.readyAtTick == ticks) {
                sync.changed(Domain.RUNTIME);
                break;
            }
        }
        createDueCompletionTasks();
        if (foodPausedRun != null && foodPausedRun.userCancelRequested && foodPausedRun.prepared.task.isCraftRestock()) {
            // This round has already returned all loans. Its final tick only saves the result.
            var paused = foodPausedRun;
            paused.flow.requestStop();
            var result = paused.flow.tickWhileStopping();
            if (result.state() != TaskModuleState.RUNNING && result.state() != TaskModuleState.WAITING) {
                paused.unconfirmedStorage = result.unconfirmed();
                finishRun(paused, result.state() == TaskModuleState.FAILED
                        ? TaskRunState.FAILED : TaskRunState.CANCELLED, result.message());
            }
        }
        boolean inventoryAvailable = registry.inventory().observe().isPresent();
        if (inventoryAvailable && active == null && foodPausedRun == null) {
            registry.inventory().reconcileUnassignedItems();
        }
        triggers.tick();
        if (inventoryAvailable) {
            queueInventoryClassification();
            recoverUnassignedInventory();
        }
        if (active == null) {
            startNextQueued();
        }
        if (active == null) {
            return;
        }
        if (active.forceStopRequested) {
            tickForceStopping();
        } else if (!active.interruptionFailed) {
            if (active.stopRequested) {
                tickInterrupting();
            } else {
                tickFlow();
            }
        }
        if (active == null) {
            startNextQueued();
        }
    }

    public synchronized void cancel(UUID runId) {
        if (foodPausedRun != null
                && foodPausedRun.snapshot.runId().equals(runId)) {
            foodPausedRun.userCancelRequested = true;
            updateFoodPausedSnapshot(foodPausedRun.prepared.task.isCraftRestock()
                    ? "正在结束已暂停的补货" : "已取消，等待进食结束后收尾");
            return;
        }
        if (active != null && active.snapshot.runId().equals(runId)) {
            if (active.forceStopRequested) {
                return;
            }
            if (active.interruptionFailed) {
                throw new IllegalStateException(
                        "中断收尾失败，请重试或显式跳过"
                );
            }
            active.userCancelRequested = true;
            if (active.stopRequested) {
                active.terminalState = TaskRunState.CANCELLED;
                active.terminalMessage = cancellationMessage(active.prepared, false);
                update(
                        active.interruptionRunning
                                ? TaskRunState.INTERRUPTING
                                : TaskRunState.INTERRUPTING,
                        active.interruptionRunning
                                ? "正在完成中断收尾后取消"
                                : "正在取消任务"
                );
                return;
            }
            startTermination(TaskRunState.CANCELLED, cancellationMessage(active.prepared, false));
            return;
        }
        for (QueuedRun queued : List.copyOf(queue)) {
            if (!queued.snapshot.runId().equals(runId)) {
                continue;
            }
            queue.remove(queued);
            if (queued.suspended != null) {
                var paused = queued.suspended;
                paused.userCancelRequested = true;
                if (paused.prepared.task.isCraftRestock()) {
                    // A suspended round has no outstanding operations. Save its partial results.
                    paused.flow.requestStop();
                    var result = paused.flow.tickWhileStopping();
                    finishRun(paused, result.state() == TaskModuleState.FAILED
                            ? TaskRunState.FAILED : TaskRunState.CANCELLED, result.message());
                } else {
                    finishRun(paused, TaskRunState.CANCELLED, "已取消等待恢复的任务");
                }
                return;
            }
            var cancelled = snapshot(queued, TaskRunState.CANCELLED, 0,
                    cancellationMessage(queued.prepared, true), Instant.now());
            activity.record(cancelled, Kind.RESULT, cancelled.message(), cancelled.updatedAt());
            replaceRetained(cancelled);
            return;
        }
        throw new TaskRunNotFoundException();
    }

    private static String cancellationMessage(PreparedRun run, boolean queued) {
        if (ContainerCacheRefresh.isManualRefresh(run.steps)) return "已取消，已刷新 0 个容器";
        if (AutoClassifyDefinition.isPickupRound(run.steps) || !queued && AutoEatOptions.isRound(run.steps)) {
            return "已取消";
        }
        return queued ? "排队任务已取消" : "任务已取消";
    }

    public synchronized void cancelTask(UUID taskId) {
        if (foodPausedRun != null
                && foodPausedRun.prepared.task.id().equals(taskId)) {
            cancel(foodPausedRun.snapshot.runId());
        }
        if (active != null && active.prepared.task.id().equals(taskId)
                && !active.interruptionFailed) {
            cancel(active.snapshot.runId());
        }
        for (QueuedRun queued : List.copyOf(queue)) {
            if (queued.prepared.task.id().equals(taskId)) {
                cancel(queued.snapshot.runId());
            }
        }
    }

    public synchronized void forceStop(UUID runId) {
        if (foodPausedRun != null
                && foodPausedRun.snapshot.runId().equals(runId)) {
            if (foodPausedRun.prepared.task.isCraftRestock()) {
                cancel(runId);
                return;
            }
            foodPausedRun.forceStopRequested = true;
            foodPausedRun.userCancelRequested = true;
            updateFoodPausedSnapshot("等待进食结束后强制停止");
            return;
        }
        if (active == null || !active.snapshot.runId().equals(runId)) {
            throw new TaskRunNotFoundException();
        }
        if (active.foodPauseRunId != null && active.prepared.task.isCraftRestock() && !active.interruptionFailed) {
            cancel(runId);
            return;
        }
        if (active.forceStopRequested) {
            return;
        }
        active.forceStopRequested = true;
        active.userCancelRequested = true;
        active.stopRequested = true;
        active.navigationStopRequested = false;
        active.interruptionRunning = false;
        active.interruptionFailed = false;
        active.terminalState = TaskRunState.CANCELLED;
        active.terminalMessage = "任务已强制停止";
        active.interruptionFailureMessage = "强制停止未完成";
        update(TaskRunState.INTERRUPTING, "正在强制停止任务");
    }

    public synchronized void retryInterruption(UUID runId) {
        retryInterruption(runId, Map.of());
    }

    public synchronized void retryInterruption(UUID runId, Map<String, Integer> restoredStorage) {
        if (active == null || !active.snapshot.runId().equals(runId)) {
            throw new TaskRunNotFoundException();
        }
        if (!active.interruptionFailed) {
            throw new IllegalStateException("当前运行没有失败的收尾流程");
        }
        if (active.prepared.interruptionTask == null && !requiresGlobalCleanup()
                && !active.stopFailurePending && active.unconfirmedStorage.isEmpty()) {
            throw new IllegalStateException("当前运行没有可重试的收尾流程");
        }
        if (!active.unconfirmedStorage.equals(restoredStorage)) {
            throw new IllegalStateException("请先核对并还原未确认的存取数量 " + active.unconfirmedStorage);
        }
        if (!active.unconfirmedStorage.isEmpty() && AutoEatOptions.isRound(active.prepared.steps)
                && !active.stopFailurePending) {
            active.unconfirmedStorage = Map.of();
            active.terminalMessage += "；已人工核对补给";
            finishTerminated();
            return;
        }
        active.interruptionFailed = false;
        active.cleanupRetries = 0;
        active.unconfirmedStorage = Map.of();
        active.stopRequested = true;
        active.interruptionRunning = false;
        active.interruptionRecovery = true;
        active.retryAfterRecovery = true;
        active.navigationStopConfirmed = false;
        active.navigationStopRequested = false;
        if (active.interruptionFlow != null) {
            active.interruptionFlow.requestStop();
        }
        update(
                TaskRunState.INTERRUPTING,
                "正在安全停止旧收尾动作并重新确认导航"
        );
    }

    public synchronized void skipInterruption(UUID runId) {
        if (active == null || !active.snapshot.runId().equals(runId)) {
            throw new TaskRunNotFoundException();
        }
        if (!active.interruptionFailed) {
            throw new IllegalStateException("当前运行没有失败的收尾流程");
        }
        if (!active.unconfirmedStorage.isEmpty()) {
            throw new IllegalStateException("仍有未确认数量，请核对后重试收尾");
        }
        if (active.flow != null && !active.flow.safeToStop()) {
            throw new IllegalStateException("仍有在途动作，不能跳过中断收尾");
        }
        if (active.interruptionFlow != null
                && !active.interruptionFlow.safeToStop()) {
            throw new IllegalStateException("收尾动作仍在途，不能跳过");
        }
        if (!active.navigationStopConfirmed) {
            throw new IllegalStateException("导航停止尚未确认，不能跳过中断收尾");
        }
        if (active.workspace.hasManagedItems()) {
            throw new IllegalStateException(
                    "仍有受管物品，不能跳过中断收尾"
            );
        }
        if (hasPendingTemporaryResources()) {
            throw new IllegalStateException("仍有临时潜影盒或暂存物，不能跳过中断收尾");
        }
        finishRun(
                TaskRunState.FAILED,
                "用户显式跳过失败的中断收尾，无受管物品残留"
        );
    }

    public synchronized Optional<TaskRunSnapshot> status() {
        if (active != null) {
            return Optional.of(active.snapshot);
        }
        if (foodPausedRun != null) {
            return Optional.of(foodPausedRun.snapshot);
        }
        return queue.stream()
                .sorted(queueOrder())
                .findFirst()
                .map(run -> snapshot(
                        run,
                        TaskRunState.QUEUED,
                        0,
                        run.readyAtTick <= ticks
                                ? "排队等待"
                                : "等待后台任务冷却",
                        run.snapshot.updatedAt()
                ));
    }

    public synchronized List<TaskRunSnapshot> runs() {
        return List.copyOf(history);
    }

    public synchronized List<TaskActivityLog.Entry> activity() {
        return activity.entries();
    }

    public synchronized void clearFinishedRuns() {
        activity.clear();
        Set<UUID> finished = new LinkedHashSet<>();
        var iterator = history.iterator();
        while (iterator.hasNext()) {
            var run = iterator.next();
            boolean terminal = switch (run.state()) {
                case SUCCEEDED, FAILED, SKIPPED, PREEMPTED, CANCELLED -> true;
                case QUEUED, RUNNING, WAITING, INTERRUPTING, INTERRUPTION_FAILED -> false;
            };
            if (terminal) {
                finished.add(run.runId());
                iterator.remove();
            }
        }
        if (!finished.isEmpty()) sync.changed(Domain.RUNTIME);
        diagnostics.removeRuns(finished);
    }

    public synchronized List<TaskRunSnapshot> queued() {
        List<TaskRunSnapshot> pending = new ArrayList<>(queue.stream()
                .sorted(queueOrder())
                .map(run -> snapshot(
                        run,
                        TaskRunState.QUEUED,
                        0,
                        run.readyAtTick <= ticks
                                ? "排队等待"
                                : "等待后台任务冷却",
                        run.snapshot.updatedAt()
                ))
                .toList());
        if (foodPausedRun != null) pending.add(foodPausedRun.snapshot);
        return List.copyOf(pending);
    }

    public synchronized Optional<TaskRunSnapshot> pendingTask(UUID taskId) {
        if (foodPausedRun != null
                && foodPausedRun.prepared.task.id().equals(taskId)) {
            return Optional.of(foodPausedRun.snapshot);
        }
        if (active != null && active.prepared.task.id().equals(taskId)) {
            return Optional.of(active.snapshot);
        }
        return queue.stream().filter(run -> run.prepared.task.id().equals(taskId))
                .map(run -> run.snapshot).findFirst();
    }

    public synchronized boolean hasPendingTask(UUID taskId) {
        return isTaskPending(taskId);
    }

    public synchronized void refreshTriggers(AppConfig config) {
        boolean wasClassifiable = classificationAvailable();
        inventoryConfig = config;
        if (wasClassifiable != classificationAvailable()) sync.changed(Domain.BACKPACK);
        knownCategoryZones = indexCategoryZones(config.categoryZones());
        knownTriggers = List.copyOf(config.triggers());
        knownTasks = indexKnownTasks(config.tasks(), knownTriggers);
        triggers.refresh(config);
        registry.inventory().retainCollectionTasks(triggers.collectionTasks());
    }

    public synchronized void receivedPickup(PickupReceipt receipt) {
        if (registry.storageAutomation().receivedPickup(receipt)) return;
        UUID task;
        if (active != null && AutoClassifyDefinition.isPickupRound(active.prepared.steps)) {
            var prepared = active.prepared;
            var parameters = prepared.steps.getFirst().parameters();
            var area = ResourceReference.parse(parameters.get(ConfigValidator.AREA_REF));
            var radius = parameters.get(ConfigValidator.PICKUP_RADIUS);
            task = triggers.collectionOwner(receipt, prepared.task.id(), prepared.coordinates.get(area.uuid()),
                    radius == null ? null : Integer.valueOf(radius));
            if (prepared.task.id().equals(task)) {
                active.workspace.receivedPickup(receipt.entityId());
            }
        } else {
            task = triggers.collectionOwner(receipt);
        }
        if (task != null) registry.inventory().recordPickup(task, receipt.itemId(), receipt.count());
    }

    private void recoverUnassignedInventory() {
        if (active != null || foodPausedRun != null
                || !queue.isEmpty() || inventoryConfig == null
                || ticks < nextInventoryRecoveryTick
                || !registry.inventory().needsRecovery()) {
            return;
        }
        boolean classify = registry.inventory().hasClassificationRequests()
                && classificationAvailable();
        if (!classify && !registry.inventory().hasAbandonedAccounts()) return;
        nextInventoryRecoveryTick = ticks + BACKGROUND_REPEAT_DELAY_TICKS;
        for (AutoClassifyDefinition definition
                : inventoryConfig.autoClassifyTasks()) {
            if (definition.enabled() && definition.kind() != AutoClassifyDefinition.Kind.PICKUP
                    && (definition.classificationEnabled()
                            || definition.collectionEnabled() && !classify)) {
                TaskDefinition task = knownTasks.get(definition.id());
                if (task != null) {
                    List<TaskStep> steps = new ArrayList<>(List.of(
                            dev.stowling.v2.model.TaskFlowTemplates.returnManagedItems(
                                    definition.cacheLocationRef())));
                    if (definition.classificationEnabled()) {
                        steps.add(TaskStep.createTask(UUID.randomUUID(), Map.of(
                                "taskRef", "task:" + definition.classificationTaskId(),
                                "priority", TaskPriority.BACKGROUND.name())));
                    }
                    TaskDefinition recovery = new TaskDefinition(task.id(), task.name(),
                            TaskPriority.BACKGROUND, false, steps, task.interruptionMode(),
                            task.interruptionTaskRef(), false, false, task.folderId(),
                            task.cleanupPolicy());
                    startFromConfig(recovery, inventoryConfig, TaskPriority.BACKGROUND, false, QueueTier.AUTOMATIC);
                    return;
                }
            }
        }
    }

    private void queueInventoryClassification() {
        if (inventoryConfig == null) {
            return;
        }
        for (UUID taskId : Set.copyOf(pendingInventoryClassification)) {
            boolean enabled = inventoryConfig.autoClassifyTasks().stream().anyMatch(definition ->
                    definition.enabled() && definition.classificationEnabled()
                            && definition.classificationTaskId().equals(taskId)
            );
            if (enabled && !isTaskPending(taskId)) {
                TaskDefinition task = knownTasks.get(taskId);
                if (task != null) {
                    startFromConfig(task, inventoryConfig, TaskPriority.BACKGROUND, false, QueueTier.AUTOMATIC);
                }
            }
            pendingInventoryClassification.remove(taskId);
        }
    }

    public synchronized List<TaskTriggerSnapshot> triggerStatuses() {
        return triggers.snapshots();
    }

    public synchronized boolean busy() {
        return active != null;
    }

    private boolean inventoryBusy() {
        return active != null || !queue.isEmpty();
    }

    public synchronized dev.stowling.v2.control.PlayerInventoryResponse playerInventory() {
        var observer = registry.droppedItems();
        return registry.inventory().view(inventoryBusy(),
                classificationAvailable(), observer.playerItemNames(),
                observer.playerInventorySlots());
    }

    public String playerItemIcon(String model) {
        return registry.droppedItems().playerItemIcon(model);
    }

    private boolean classificationAvailable() {
        return inventoryConfig != null
                && inventoryConfig.autoClassifyTasks().stream().anyMatch(definition ->
                        definition.enabled() && definition.classificationEnabled());
    }

    public synchronized dev.stowling.v2.control.PlayerInventoryResponse setPlayerInventoryLocked(
            String revision, int slotIndex, boolean locked) {
        if (inventoryBusy()) {
            throw new IllegalStateException("请等待任务和收尾结束后调整栏位锁定");
        }
        registry.inventory().setLocked(revision, slotIndex, locked);
        nextInventoryRecoveryTick = ticks;
        return playerInventory();
    }

    public synchronized void cancelAll() {
        if (foodPausedRun != null) {
            cancel(foodPausedRun.snapshot.runId());
        }
        for (QueuedRun queued : List.copyOf(queue)) {
            cancel(queued.runId);
        }
        queue.clear();
        updateActivity();
        if (active == null || active.interruptionFailed) {
            return;
        }
        cancel(active.snapshot.runId());
    }

    private void tickFlow() {
        try {
            TaskFlowExecutor currentFlow = flow();
            if (currentFlow.pausedAtSafeNode()) {
                pauseAtBoundary();
                return;
            }
            boolean special = nextMeal().isPresent();
            boolean waiting = active.turnStarted && queue.stream().anyMatch(q -> q.readyAtTick <= ticks);
            boolean yielding = (special || waiting) && supportsYield(active.prepared);
            if (yielding) {
                currentFlow.requestYield(special && active.prepared.task.isCraftRestock()
                        || (special || queue.stream().anyMatch(q -> q.sequence >= active.turnSequence && q.readyAtTick <= ticks))
                        && ContainerCacheRefresh.isManualRefresh(active.prepared.steps)
                        && active.prepared.task.cleanupPolicy().yieldMode() != YieldMode.STAGE);
            } else if (active.foodPauseRunId != null && !special) {
                active.foodPauseRunId = null;
                currentFlow.resumeFromPause();
            }
            active.turnStarted = true;
            TaskModuleResult result = currentFlow.tick();
            syncCompletedSteps();
            if (active.stopRequested) {
                return;
            }
            if (currentFlow.pausedAtSafeNode()) {
                pauseAtBoundary();
                return;
            }
            if (result.state() == TaskModuleState.FAILED
                    && (finishesWithoutStorage(active.prepared) || cargoRound(active.prepared)
                            || MaterialRequirements.isCollectionTask(active.prepared.steps))) {
                active.unconfirmedStorage = result.unconfirmed();
                startTermination(TaskRunState.FAILED, result.message());
                if (currentFlow.safeToStop()) tickInterrupting();
                return;
            }
            if (yielding && (result.state() == TaskModuleState.FAILED || result.state() == TaskModuleState.SUCCEEDED)
                    && (!result.unconfirmed().isEmpty() || hasUnsettledCargo())) {
                active.unconfirmedStorage = result.unconfirmed();
                startTermination(TaskRunState.FAILED, result.message());
                markInterruptionFailed("让位前请核对存取数量、背包和临时盒", true);
                return;
            }
            if (result.state() == TaskModuleState.SUCCEEDED && (AutoEatOptions.isRound(active.prepared.steps)
                    || ContainerCacheRefresh.isManualRefresh(active.prepared.steps) || cargoRound(active.prepared))) {
                finishRun(TaskRunState.SUCCEEDED, result.message());
                return;
            }
            switch (result.state()) {
                case RUNNING, WAITING -> update(
                        result.state() == TaskModuleState.WAITING
                                ? TaskRunState.WAITING
                                : TaskRunState.RUNNING,
                        active.foodPauseRunId == null ? result.message()
                                : "等待安全节点进食：" + result.message()
                );
                case SKIPPED -> startTermination(TaskRunState.SKIPPED, result.message());
                case FAILED -> {
                    active.unconfirmedStorage = result.unconfirmed();
                    if (active.prepared.interruptionTask == null && !requiresGlobalCleanup()) {
                        finishRun(
                                TaskRunState.FAILED,
                                withManagedWarning(result.message())
                        );
                    } else {
                        startTermination(
                                TaskRunState.FAILED,
                                result.message()
                        );
                    }
                }
                case SUCCEEDED -> {
                    boolean materialTask = MaterialRequirements.isCollectionTask(active.prepared.steps);
                    String summary = materialTask ? result.message() : "任务已完成";
                    if (requiresGlobalCleanup() && (active.workspace.hasManagedItems()
                            || hasPendingTemporaryResources())) {
                        startTermination(TaskRunState.SUCCEEDED, materialTask ? summary : "任务完成，正在全局收尾");
                    } else {
                        finishRun(
                                TaskRunState.SUCCEEDED,
                                active.workspace.hasManagedItems()
                                        ? summary + "，但仍有受管物品"
                                        : summary
                        );
                    }
                }
            }
        } catch (RuntimeException exception) {
            syncCompletedSteps();
            String message = "流程执行失败: " + safeMessage(exception);
            if (active.prepared.interruptionTask == null && !requiresGlobalCleanup()) {
                finishRun(
                        TaskRunState.FAILED,
                        withManagedWarning(message)
                );
            } else {
                startTermination(TaskRunState.FAILED, message);
            }
        }
    }

    private static boolean cargoRound(PreparedRun run) {
        return AutoClassifyDefinition.isPickupRound(run.steps)
                || AutoClassifyDefinition.isClassificationRound(run.steps)
                || TaskDefinition.isZoneOrganization(run.steps) || run.task.isCraftRestock();
    }

    private boolean settlingCargo() {
        return cargoRound(active.prepared) || MaterialRequirements.isCollectionTask(active.prepared.steps)
                && (active.terminalState == TaskRunState.FAILED || !active.unconfirmedStorage.isEmpty());
    }

    private static boolean finishesWithoutStorage(PreparedRun run) {
        return AutoEatOptions.isRound(run.steps) || ContainerCacheRefresh.isManualRefresh(run.steps)
                || run.steps.size() == 1 && TaskModuleIds.MOVE_TO_COORDINATE.equals(run.steps.getFirst().moduleId());
    }

    private void startTermination(TaskRunState state, String message) {
        if (active.stopRequested) {
            return;
        }
        active.userCancelRequested = active.userCancelRequested
                || state == TaskRunState.CANCELLED;
        active.terminalState = state;
        active.terminalMessage = message;
        active.stopRequested = true;
        active.foodPauseRunId = null;
        active.navigationStopConfirmed = false;
        if (active.flow != null) {
            active.completedSteps = active.flow.completedTopLevelSteps();
            active.flow.requestStop();
        }
        update(
                TaskRunState.INTERRUPTING,
                state == TaskRunState.PREEMPTED
                        ? message
                        : "正在停止当前动作并准备收尾"
        );
    }

    private void tickForceStopping() {
        // Module cancellation and navigation must run on the Minecraft client thread.
        cancelForForceStop(active.flow);
        cancelForForceStop(active.interruptionFlow);
        active.flow = null;
        active.interruptionFlow = null;

        StopOutcome outcome = requestOrPollNavigationStop();
        if (outcome == StopOutcome.PENDING) {
            active.navigationStopRequested = true;
            update(TaskRunState.INTERRUPTING, "正在强制停止任务，等待导航停止");
            return;
        }
        active.navigationStopRequested = false;
        active.navigationStopConfirmed = outcome == StopOutcome.CLEAN;
        if (!active.navigationStopConfirmed) {
            active.forceStopRequested = false;
            markInterruptionFailed("强制停止未完成：导航停止状态未知", true);
            return;
        }

        var account = active.workspace.inventoryAccount();
        UUID recoveryOwner = active.workspace.currentRecoveryOwner();
        if (!recoveryOwner.equals(account.ownerId())) {
            registry.storageAutomation().releaseTemporaryResources(recoveryOwner);
            var child = registry.inventory().account(recoveryOwner);
            registry.inventory().transferManaged(child, account);
            registry.inventory().closeAccount(child);
        }
        registry.storageAutomation().releaseTemporaryResources(account.ownerId());
        if (active.workspace.hasManagedItems() && registry.inventory().observe().isPresent()) {
            registry.inventory().reconcileMissingItems(account);
        }
        finishTerminated();
    }

    private void cancelForForceStop(TaskFlowExecutor executor) {
        if (executor != null) {
            try {
                executor.cancel();
            } catch (RuntimeException exception) {
                active.stopWarning = "取消当前动作失败: " + safeMessage(exception);
            }
        }
    }

    private StopOutcome requestOrPollNavigationStop() {
        try {
            return active.navigationStopRequested
                    ? navigation.pollStop()
                    : navigation.requestStop();
        } catch (RuntimeException exception) {
            active.stopWarning = "停止导航失败: " + safeMessage(exception);
            return StopOutcome.UNSAFE;
        }
    }

    private void tickInterrupting() {
        if (active.retryAtTick != 0) {
            if (ticks < active.retryAtTick) return;
            active.retryAtTick = 0;
            beginInterruption();
            return;
        }
        if (active.interruptionRecovery) {
            tickInterruptionRecovery();
            return;
        }
        if (active.interruptionRunning) {
            tickInterruptionFlow();
            return;
        }
        if (active.flow != null && !active.flow.safeToStop()) {
            try {
                TaskModuleResult result = active.flow.tickWhileStopping();
                if (result.state() == TaskModuleState.RUNNING
                        || result.state() == TaskModuleState.WAITING) {
                    update(TaskRunState.INTERRUPTING, result.message());
                    return;
                }
                if ((AutoClassifyDefinition.isClassificationRound(active.prepared.steps)
                    || TaskDefinition.isZoneOrganization(active.prepared.steps)
                    || ContainerCacheRefresh.isManualRefresh(active.prepared.steps)
                    || active.prepared.task.isCraftRestock())
                        && active.terminalState == TaskRunState.CANCELLED && result.state() == TaskModuleState.SUCCEEDED) {
                    active.terminalMessage = result.message();
                } else if (result.state() == TaskModuleState.FAILED) {
                    active.stopWarning = result.message();
                    active.unconfirmedStorage = result.unconfirmed();
                }
            } catch (RuntimeException exception) {
                active.stopWarning = "停止当前动作失败: "
                        + safeMessage(exception);
            }
        }
        if (active.flow != null && !active.flow.safeToStop()) {
            update(TaskRunState.INTERRUPTING, "等待在途操作确认");
            return;
        }
        if (AutoEatOptions.isRound(active.prepared.steps)) {
            if (active.flow != null) active.flow.cancel();
            if (!active.unconfirmedStorage.isEmpty()) {
                markInterruptionFailed("请核对食物补给 " + active.unconfirmedStorage, false);
            } else {
                finishTerminated();
            }
            return;
        }
        if (active.prepared.task.isCraftRestock() && active.navigationStopRequested) {
            var outcome = requestOrPollNavigationStop();
            if (outcome == StopOutcome.PENDING) {
                update(TaskRunState.INTERRUPTING, "等待补货寻路停稳");
                return;
            }
            active.navigationStopRequested = false;
            if (outcome == StopOutcome.UNSAFE) {
                markInterruptionFailed("无法确认补货寻路已停止", true);
                return;
            }
        }
        if (settlingCargo()) {
            if (active.flow != null && active.flow.needsSiteCheck()) {
                markInterruptionFailed("请先核对工位、光标和临时盒，确认安全后重试收尾", true);
                return;
            }
            if (!active.unconfirmedStorage.isEmpty()) {
                markInterruptionFailed("请先核对存取数量 " + active.unconfirmedStorage, true);
                return;
            }
            if (!active.workspace.hasManagedItems() && !hasPendingTemporaryResources()) {
                if (active.flow != null) active.flow.cancel();
                finishTerminated();
                return;
            }
        }
        if (ContainerCacheRefresh.isManualRefresh(active.prepared.steps)
                && active.terminalState != TaskRunState.FAILED) {
            String message = active.terminalMessage;
            if (!active.stopWarning.isBlank()) message += "；" + active.stopWarning;
            finishRun(active.terminalState, message);
            return;
        }
        StopOutcome outcome = requestOrPollNavigationStop();
        if (outcome == StopOutcome.PENDING) {
            active.navigationStopRequested = true;
            update(TaskRunState.INTERRUPTING, "正在停止导航");
            return;
        }
        if (outcome == StopOutcome.UNSAFE) {
            markInterruptionFailed(
                    "导航停止状态未知，已保留执行槽位",
                    true
            );
            return;
        }
        active.navigationStopConfirmed = true;
        if (active.flow != null) {
            active.flow.cancel();
            active.flow = null;
        }
        beginInterruption();
    }

    private boolean hasPendingTemporaryResources() {
        UUID owner = active.workspace.inventoryAccount().ownerId();
        UUID recoveryOwner = active.workspace.currentRecoveryOwner();
        return registry.storageAutomation().hasTemporaryResources(owner)
                || !owner.equals(recoveryOwner) && registry.storageAutomation().hasTemporaryResources(recoveryOwner);
    }

    private boolean requiresGlobalCleanup() {
        return registry.storageAutomation().cleanupEnabled()
                || active != null && active.prepared.task.cleanupPolicy().destinationRef() != null
                || active != null && active.prepared.task.cleanupPolicy().resumeMode()
                        == dev.stowling.v2.model.TaskResumeMode.CONTINUE
                || active != null && hasPendingTemporaryResources();
    }

    private void beginInterruption() {
        if (!active.unconfirmedStorage.isEmpty()) {
            markInterruptionFailed("仍有未确认的存取数量 " + active.unconfirmedStorage + "，请核对后再办理收尾", false);
            return;
        }
        if ((settlingCargo() || active.terminalState == TaskRunState.FAILED && finishesWithoutStorage(active.prepared))
                && !active.workspace.hasManagedItems() && !hasPendingTemporaryResources()) {
            finishTerminated();
            return;
        }
        if (active.workspace.retainsPickupCargoOnFailure()
                && !hasPendingTemporaryResources()) {
            finishTerminated();
            return;
        }
        if (requiresGlobalCleanup()) {
            registry.inventory().observe();
            // Only pickup and classification may intentionally unload unrelated unlocked stacks.
            if (MaterialRequirements.isCollectionTask(active.prepared.steps)
                    || TaskDefinition.isZoneOrganization(active.prepared.steps) || active.prepared.task.isCraftRestock()) {
                registry.inventory().reconcileUnassignedItems();
            }
            if (!hasPendingTemporaryResources()) {
                registry.inventory().claimForCleanup(active.workspace.inventoryAccount());
            }
        }
        TaskDefinition cleanup = active.prepared.interruptionTask;
        active.globalCleanup = requiresGlobalCleanup();
        if (active.globalCleanup) {
            cleanup = new TaskDefinition(UUID.randomUUID(), "全局物品收尾",
                    List.of(TaskStep.action(UUID.randomUUID(), "GLOBAL_INVENTORY_CLEANUP",
                            TaskCleanupRouting.fromSteps(active.prepared.steps).parameters())));
        }
        if (cleanup == null && settlingCargo() && active.workspace.hasManagedItems()) {
            if (registry.inventory().observe().isPresent())
                registry.inventory().reconcileMissingItems(active.workspace.inventoryAccount());
            if (active.workspace.hasManagedItems()) {
                markInterruptionFailed("没有可用的收尾位置，请手动归还后重试 " + active.workspace.managedItems(), true);
                return;
            }
        }
        if (cleanup == null || !active.workspace.hasManagedItems()
                && !hasPendingTemporaryResources()) {
            finishTerminated();
            return;
        }
        active.navigationStopRequested = false;
        active.navigationStopConfirmed = false;
        try {
            active.interruptionFlow = newFlow(active, cleanup, false);
            active.interruptionRunning = true;
            update(TaskRunState.INTERRUPTING, "正在执行中断收尾");
        } catch (RuntimeException exception) {
            failInterruption("无法启动中断收尾: " + safeMessage(exception));
        }
    }

    private void tickInterruptionFlow() {
        try {
            TaskModuleResult result = active.interruptionFlow.tick();
            switch (result.state()) {
                case RUNNING, WAITING -> update(
                        TaskRunState.INTERRUPTING,
                        result.message()
                );
                case FAILED -> {
                    rememberCleanupReceipt(result);
                    active.retryableCleanup = active.globalCleanup && retryableCleanup(result);
                    failInterruption("中断收尾失败: " + result.message());
                }
                case SUCCEEDED, SKIPPED -> {
                    if (result.state() == TaskModuleState.SKIPPED
                            && active.terminalState == TaskRunState.SUCCEEDED) {
                        active.terminalState = TaskRunState.SKIPPED;
                        active.terminalMessage = result.message();
                    }
                    if (active.workspace.hasManagedItems()) {
                        failInterruption(
                                "中断收尾结束但仍有 "
                                        + active.workspace.managedItemCount()
                                        + " 个受管物品"
                        );
                    } else if (hasPendingTemporaryResources()) {
                        failInterruption("中断收尾结束但仍有临时潜影盒或暂存物待处理");
                    } else {
                        if (active.terminalState == TaskRunState.FAILED) {
                            active.terminalMessage = "报错时：" + active.terminalMessage + "；余货和临时盒已收尾";
                            if (MaterialRequirements.isCollectionTask(active.prepared.steps)) {
                                var progress = active.workspace.progress();
                                var delivered = new LinkedHashMap<String, Integer>();
                                MaterialBatch.of(progress).byPosition(progress).values().forEach(items ->
                                        items.forEach((key, count) -> delivered.merge(key, count, Math::addExact)));
                                active.terminalMessage += "；收尾后累计交付 " + delivered;
                            }
                        }
                        finishTerminated();
                    }
                }
            }
        } catch (RuntimeException exception) {
            failInterruption(
                    "中断收尾异常: " + safeMessage(exception)
            );
        }
    }

    // Storage can report exhausted destinations as a plain failure after settling every visit.
    // Never replay a custom flow, an ambiguous receipt, or an arbitrary exception.
    private static boolean retryableCleanup(TaskModuleResult result) {
        return result.unconfirmed().isEmpty() && (result.unreachableTarget() != null
                || result.message().contains("储存操作失败：任务指定存放位置未能接收剩余")
                || result.message().contains("无法读取真实背包，收尾核对已停止"));
    }

    private void rememberCleanupReceipt(TaskModuleResult result) {
        if (!result.unconfirmed().isEmpty()) {
            active.unconfirmedStorage = result.unconfirmed();
        }
    }

    private void failInterruption(String message) {
        active.interruptionRunning = false;
        active.interruptionRecovery = true;
        active.retryAfterRecovery = false;
        active.stopFailurePending = false;
        active.interruptionFailureMessage = message;
        active.stopRequested = true;
        active.navigationStopRequested = false;
        active.navigationStopConfirmed = false;
        if (active.interruptionFlow != null) {
            active.interruptionFlow.requestStop();
        }
        update(TaskRunState.INTERRUPTING, "正在安全停止中断收尾动作");
    }

    private void markInterruptionFailed(
            String message,
            boolean stopFailure
    ) {
        active.interruptionRunning = false;
        active.interruptionRecovery = false;
        active.interruptionFailed = true;
        active.retryableCleanup = false;
        active.stopFailurePending = stopFailure;
        String warning = active.stopWarning == null || active.stopWarning.isBlank()
                ? ""
                : "；" + active.stopWarning;
        String cause = (active.terminalState == TaskRunState.FAILED
                || active.terminalState == TaskRunState.PREEMPTED)
                && active.terminalMessage != null && !active.terminalMessage.isBlank()
                ? "；原任务停止原因：" + active.terminalMessage : "";
        update(TaskRunState.INTERRUPTION_FAILED, message + cause + warning);
        activity.record(active.snapshot, Kind.RESULT, active.snapshot.message(), active.snapshot.updatedAt());
        active.workspace.recordAnomaly(null, "中断收尾", message + cause + warning);
    }

    private void tickInterruptionRecovery() {
        if (active.interruptionFlow != null
                && !active.interruptionFlow.safeToStop()) {
            try {
                TaskModuleResult result = active.interruptionFlow
                        .tickWhileStopping();
                if (result.state() == TaskModuleState.RUNNING
                        || result.state() == TaskModuleState.WAITING) {
                    update(TaskRunState.INTERRUPTING, result.message());
                    return;
                }
                if (result.state() == TaskModuleState.FAILED) {
                    rememberCleanupReceipt(result);
                    active.interruptionFailureMessage = result.message();
                }
            } catch (RuntimeException exception) {
                active.interruptionFailureMessage =
                        "停止中断收尾动作失败: " + safeMessage(exception);
            }
        }
        if (active.interruptionFlow != null
                && !active.interruptionFlow.safeToStop()) {
            update(TaskRunState.INTERRUPTING, "等待收尾动作确认");
            return;
        }
        StopOutcome outcome = requestOrPollNavigationStop();
        if (outcome == StopOutcome.PENDING) {
            active.navigationStopRequested = true;
            update(TaskRunState.INTERRUPTING, "正在重新确认导航停止");
            return;
        }
        if (outcome == StopOutcome.UNSAFE) {
            markInterruptionFailed(
                    active.interruptionFailureMessage
                            + "；导航停止状态未知",
                    true
            );
            return;
        }
        active.navigationStopConfirmed = true;
        active.interruptionRecovery = false;
        active.navigationStopRequested = false;
        active.stopFailurePending = false;
        if (active.interruptionFlow != null) {
            active.interruptionFlow.cancel();
        }
        if (active.retryableCleanup && active.unconfirmedStorage.isEmpty()
                && active.cleanupRetries < MAX_CLEANUP_RETRIES) {
            active.retryableCleanup = false;
            active.interruptionFlow = null;
            active.retryAtTick = ticks + CLEANUP_RETRY_TICKS;
            update(TaskRunState.INTERRUPTING, active.interruptionFailureMessage
                    + "；稍后重试收尾 " + (++active.cleanupRetries) + "/" + MAX_CLEANUP_RETRIES);
            return;
        }
        if (active.retryAfterRecovery) {
            active.retryAfterRecovery = false;
            active.interruptionFailureMessage = "";
            active.interruptionRunning = false;
            beginInterruption();
            return;
        }
        markInterruptionFailed(
                active.interruptionFailureMessage,
                false
        );
    }

    private void finishTerminated() {
        String message = withManagedWarning(active.terminalMessage);
        if (active.stopWarning != null && !active.stopWarning.isBlank()) {
            message += "；" + active.stopWarning;
        }
        finishRun(active.terminalState, message);
    }

    private String withManagedWarning(String message) {
        if (active == null || !active.workspace.hasManagedItems()) {
            return message;
        }
        return message + "；未执行清理，仍有 "
                + active.workspace.managedItemCount()
                + " 个受管物品";
    }

    private void finishRun(TaskRunState state, String message) {
        finishRun(active, state, message);
    }

    private void finishRun(ActiveRun run, TaskRunState state, String message) {
        diagnostics.append(run.snapshot.runId(), "TASK", "", "RUN", "STATE", state.name(),
                message + "; managed=" + run.workspace.managedItems(), 0, false);
        if (state == TaskRunState.FAILED) {
            run.workspace.recordAnomaly(null, "任务执行", message);
        }
        publishWorkspaceEvents(run.workspace);
        PreparedRun completed = run.prepared;
        Continuation continuation = completed.task.cleanupPolicy().resumeMode()
                == dev.stowling.v2.model.TaskResumeMode.CONTINUE
                ? new Continuation(run.workspace, run.completedSteps) : null;
        boolean hadManagedItems = run.workspace.hasManagedItems();
        TaskRunSnapshot old = run.snapshot;
        int completedSteps = state == TaskRunState.SUCCEEDED
                ? old.totalSteps()
                : run.completedSteps;
        TaskRunSnapshot finished = new TaskRunSnapshot(
                old.runId(),
                old.taskId(),
                old.taskName(),
                old.priority(),
                old.repeating(),
                state,
                completedSteps,
                old.totalSteps(),
                message,
                old.startedAt(),
                Instant.now(),
                AutoClassifyDefinition.isPickupRound(completed.steps) || AutoClassifyDefinition.isClassificationRound(completed.steps)
                        || MaterialRequirements.isCollectionTask(completed.steps)
                        || TaskDefinition.isZoneOrganization(completed.steps)
                        || completed.task.isCraftRestock()
                        ? run.unconfirmedStorage : Map.of()
        );
        if (MaterialRequirements.isCollectionTask(completed.steps)) {
            materialHistory.record(run.workspace.progress(), finished, completed.steps.getFirst().parameters());
        }
        String result = message;
        if (state == TaskRunState.SUCCEEDED && "任务已完成".equals(message) && run.flow != null
                && run.flow.singleActionResult() != null && !run.flow.singleActionResult().isBlank()) {
            result = run.flow.singleActionResult();
        }
        activity.record(finished, Kind.RESULT, result, finished.updatedAt());
        replaceRetained(finished);
        registry.inventory().closeAccount(run.workspace.inventoryAccount());
        if (run == foodPausedRun) foodPausedRun = null;
        else if (active == run) active = null;
        updateActivity();
        if (state == TaskRunState.SUCCEEDED && !hadManagedItems) {
            for (CompletionTask followUp : run.completionTasks) {
                if (followUp.delaySeconds() == 0) {
                    createIndependentTask(run, followUp.ref(), followUp.priority());
                } else {
                    pendingCompletions.add(new PendingCompletion(completed, followUp,
                            clock.instant().plusSeconds(followUp.delaySeconds())));
                }
            }
        }
        if ((state == TaskRunState.SUCCEEDED || state == TaskRunState.SKIPPED)
                && completed.repeating
                && !hadManagedItems) {
            enqueuePrepared(
                    completed,
                    QueueTier.AUTOMATIC,
                    BACKGROUND_REPEAT_DELAY_TICKS,
                    "等待后台任务冷却",
                    null
            );
        }
        if (state == TaskRunState.PREEMPTED
                && !hadManagedItems
                && completed.task.requeueAfterInterruption()) {
            enqueuePrepared(
                    completed,
                    run.tier,
                    0,
                    continuation == null ? "被中断，等待重新运行"
                            : "已保留交付进度，等待恢复当前阶段",
                    continuation
            );
        }
    }

    private TaskFlowExecutor flow() {
        if (active.flow == null) {
            refreshClassificationTargets(active);
            active.flow = newFlow(active, active.prepared.task, true);
            if (active.foodPauseRunId != null) active.flow.requestPauseAtSafeNode();
        }
        return active.flow;
    }

    private void refreshClassificationTargets(ActiveRun run) {
        var prepared = run.prepared;
        if (!prepared.savedClassificationFlow || markerRefresh == null) return;
        var latest = inventoryConfig == null ? prepared.categoryZones : knownCategoryZones;
        Map<UUID, CategoryZoneDefinition> effective = null;
        for (var area : run.areas.classificationZones(prepared.taskSettings)) {
            var id = area.uuid();
            var zone = latest.get(id);
            if (zone == null || zone.scan() == null
                    || !CategoryScanDefinition.BEFORE_TASK.equals(zone.scan().markerRefreshMode())) continue;
            var updated = markerRefresh.apply(run.snapshot.runId(), zone);
            if (!updated.equals(prepared.categoryZones.get(id))) {
                if (effective == null) effective = new LinkedHashMap<>(prepared.categoryZones);
                effective.put(id, updated);
            }
        }
        if (effective != null) run.context = executionContext(prepared, run.workspace, effective);
    }

    private void syncCompletedSteps() {
        if (active != null && active.flow != null) {
            active.completedSteps = active.flow.completedTopLevelSteps();
        }
    }

    private TaskFlowExecutor newFlow(
            ActiveRun run,
            TaskDefinition task,
            boolean allowTaskCreation
    ) {
        Objects.requireNonNull(task, "task");
        return new TaskFlowExecutor(
                task.steps(),
                run.context,
                new TaskFlowExecutor.Host() {
                    @Override
                    public void milestone(String message) {
                        activity.record(run.snapshot, Kind.STAGE, message, clock.instant());
                    }

                    @Override
                    public TaskModuleExecutor createAction(TaskStep step) {
                        var settings = run.prepared.taskSettings;
                        if (AutoClassifyDefinition.CLASSIFICATION_MODULE.equals(step.moduleId())
                                && settings != null && settings.kind() == AutoClassifyDefinition.Kind.CLASSIFICATION) {
                            var parameters = new java.util.LinkedHashMap<>(step.parameters());
                            parameters.putAll(ClassificationRouting.resolve(settings, run.context.regions()).parameters());
                            step = TaskStep.action(step.id(), step.moduleId(), parameters);
                        }
                        return registry.create(run.areas.resolve(step), run.context);
                    }

                    @Override
                    public void createTask(
                            String taskRef,
                            TaskPriority priority
                    ) {
                        createIndependentTask(run, taskRef, priority);
                    }

                    @Override
                    public void createAfterSuccess(String taskRef, TaskPriority priority,
                            int delaySeconds) {
                        run.completionTasks.add(new CompletionTask(taskRef, priority, delaySeconds));
                    }
                },
                allowTaskCreation,
                allowTaskCreation ? run.startStep : 0
        );
    }

    private void createIndependentTask(
            ActiveRun run,
            String taskRef,
            TaskPriority priority
    ) {
        createIndependentTask(run.prepared, taskRef, priority);
    }

    private void createDueCompletionTasks() {
        var iterator = pendingCompletions.iterator();
        while (iterator.hasNext()) {
            PendingCompletion pending = iterator.next();
            if (clock.instant().isBefore(pending.readyAt())) continue;
            iterator.remove();
            createIndependentTask(pending.source(), pending.task().ref(), pending.task().priority());
        }
    }

    private void createIndependentTask(
            PreparedRun source,
            String taskRef,
            TaskPriority priority
    ) {
        ResourceReference reference = ResourceReference.parse(taskRef);
        if (reference.type() != ResourceType.TASK) {
            throw new IllegalArgumentException("taskRef must reference a task");
        }
        AppConfig directory = inventoryConfig == null ? source.directory : inventoryConfig;
        var tasks = inventoryConfig == null ? source.tasks : indexTasks(directory.tasks());
        TaskDefinition task = tasks.get(reference.uuid());
        if (task == null) {
            // A previously selected successor can be removed during the countdown.
            if (source.tasks.containsKey(reference.uuid())) return;
            throw new IllegalArgumentException(
                    "task does not exist: " + reference
            );
        }
        if (isTaskPending(task.id())) {
            return;
        }
        PreparedRun prepared = prepare(
                task,
                inventoryConfig == null ? List.copyOf(source.coordinates.values()) : directory.coordinates(),
                inventoryConfig == null ? List.copyOf(source.regions.values()) : directory.regions(),
                inventoryConfig == null ? List.copyOf(source.categoryZones.values()) : directory.categoryZones(),
                directory,
                tasks,
                inventoryConfig == null ? source.triggers : directory.triggers(),
                directory.autoClassifyTasks(),
                priority,
                false
        );
        QueueTier tier = QueueTier.AUTOMATIC;
        QueuedRun created = newQueuedRun(prepared, tier, ticks, "由任务创建，排队等待");
        queue.add(created);
        retain(created.snapshot);
        requestPreemptionIfNeeded(created);
    }

    private void requestPreemptionIfNeeded(QueuedRun queued) {
        if (active == null || active.userCancelRequested) {
            return;
        }
        if (active.interruptionRunning || active.interruptionFailed) {
            return;
        }
        if (queued.tier != QueueTier.FOOD || isAutomaticEating(active.prepared)
                || AutoClassifyDefinition.isPickupRound(active.prepared.steps)
                || active.prepared.steps.size() == 1 && TaskModuleIds.MOVE_TO_COORDINATE.equals(active.prepared.steps.getFirst().moduleId())
                || active.prepared.task.cleanupPolicy().yieldMode() == YieldMode.NEVER) {
            return;
        }
        if (!active.stopRequested && foodPausedRun == null
                && supportsYield(active.prepared)) {
            active.foodPauseRunId = nextMeal().orElseThrow().runId;
            if (active.flow != null) active.flow.requestPauseAtSafeNode();
            update(TaskRunState.WAITING, "等待安全节点进食");
            return;
        }
        active.preemptedByRunId = queued.snapshot.runId();
        String message = "被“" + queued.prepared.task.name()
                + "”中断，正在安全停止";
        if (!active.stopRequested) {
            startTermination(TaskRunState.PREEMPTED, message);
        }
    }

    private static boolean supportsYield(PreparedRun run) {
        if (run.task.cleanupPolicy().yieldMode() == YieldMode.NEVER) return false;
        return run.task.isCraftRestock() || MaterialRequirements.isCollectionTask(run.steps)
                || ContainerCacheRefresh.isManualRefresh(run.steps)
                || AutoClassifyDefinition.isClassificationRound(run.steps) || run.taskSettings != null
                && run.taskSettings.kind() == AutoClassifyDefinition.Kind.CLASSIFICATION
                && run.taskSettings.classificationTaskId().equals(run.task.id());
    }

    private static boolean isAutomaticEating(PreparedRun run) {
        return AutoEatOptions.isRound(run.steps) || run.steps.size() == 1
                && ConfigValidator.EAT_FOOD.equals(run.steps.getFirst().moduleId())
                && (run.task.autoEatOptions() != null || run.triggers.stream().anyMatch(trigger ->
                        trigger.targetTaskId().equals(run.task.id())
                        && trigger.type()
                                == dev.stowling.v2.model.TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW));
    }

    private boolean hasUnsettledCargo() {
        return hasPendingTemporaryResources() || active.workspace.hasManagedItems()
                && (MaterialRequirements.isCollectionTask(active.prepared.steps)
                || AutoClassifyDefinition.isClassificationRound(active.prepared.steps)
                || active.prepared.task.isCraftRestock());
    }

    private void pauseAtBoundary() {
        if (hasUnsettledCargo()) {
            startTermination(TaskRunState.FAILED, "让位前仍有货物或临时盒");
            markInterruptionFailed("请核对背包和临时盒后重试收尾", true);
            return;
        }
        StopOutcome outcome = requestOrPollNavigationStop();
        if (outcome == StopOutcome.PENDING) {
            active.navigationStopRequested = true;
            update(TaskRunState.WAITING, "正在让位，等待角色停稳");
            return;
        }
        if (outcome == StopOutcome.UNSAFE) {
            startTermination(TaskRunState.FAILED, "让位时无法确认角色停止");
            markInterruptionFailed("导航停止状态未知，已保留执行槽位", true);
            return;
        }
        int delay = active.flow.delayTicks();
        active.foodPauseRunId = null;
        if (delay > 0 || nextMeal().isEmpty()) {
            String reason = delay > 0 ? "等待交付箱腾空，到时复查" : "已完成当前阶段，排队等待继续";
            update(TaskRunState.QUEUED, reason);
            activity.record(active.snapshot, Kind.PAUSE, reason, active.snapshot.updatedAt());
            var pending = new QueuedRun(active.snapshot.runId(), active.prepared, active.tier,
                    active.snapshot.startedAt(), nextSequence++, ticks + delay, reason);
            pending.suspended = active;
            queue.add(pending);
            active = null;
            updateActivity();
            return;
        }
        update(TaskRunState.WAITING, active.prepared.task.name() + "已暂停，正在进食");
        activity.record(active.snapshot, Kind.PAUSE, "已暂停，正在进食", active.snapshot.updatedAt());
        foodPausedRun = active;
        active = null;
        updateActivity();
    }

    private void updateFoodPausedSnapshot(String message) {
        TaskRunSnapshot old = foodPausedRun.snapshot;
        if (!old.message().equals(message)) {
            diagnostics.append(old.runId(), "TASK", "", "RUN", "STATE", "WAITING", message, 0, false);
        }
        foodPausedRun.snapshot = new TaskRunSnapshot(old.runId(), old.taskId(),
                old.taskName(), old.priority(), old.repeating(), TaskRunState.WAITING,
                old.completedSteps(), old.totalSteps(), message, old.startedAt(), clock.instant());
        replaceRetained(foodPausedRun.snapshot);
    }

    private PreparedRun prepare(
            TaskDefinition task,
            List<CoordinatePoint> coordinates,
            List<RegionDefinition> regions,
            List<CategoryZoneDefinition> categoryZones,
            AppConfig directory,
            Map<UUID, TaskDefinition> tasks,
            List<TaskTriggerDefinition> triggerDefinitions,
            List<AutoClassifyDefinition> taskSettings,
            TaskPriority priorityOverride,
            boolean allowRepeat
    ) {
        Objects.requireNonNull(task, "task");
        Map<UUID, CoordinatePoint> frozenCoordinates = indexCoordinates(
                coordinates
        );
        Map<UUID, RegionDefinition> frozenRegions = indexRegions(regions);
        Map<UUID, CategoryZoneDefinition> frozenCategoryZones =
                indexCategoryZones(categoryZones);
        AutoClassifyDefinition owner = taskSettings.stream()
                .filter(definition -> definition.id().equals(task.id())
                        || definition.classificationTaskId().equals(task.id())
                        || definition.interruptionTaskId().equals(task.id()))
                .findFirst().orElse(null);
        Map<UUID, TaskDefinition> frozenTasks = Map.copyOf(tasks);
        // Inline intake and scheduled classification use the same frozen destinations.
        if (owner != null && owner.kind() == AutoClassifyDefinition.Kind.COMBINED
                && tasks.containsKey(owner.classificationTaskId())) {
            var runnable = new LinkedHashMap<>(tasks);
            runnable.computeIfPresent(owner.classificationTaskId(),
                    (id, saved) -> AutoClassifyTaskFactory.runnable(saved, owner, frozenRegions));
            frozenTasks = Map.copyOf(runnable);
        }
        List<TaskTriggerDefinition> frozenTriggers = List.copyOf(
                triggerDefinitions
        );
        TaskDefinition compiledTask = TaskInteractionCompiler.compileForRun(
                AutoClassifyTaskFactory.runnable(task, owner, frozenRegions),
                frozenTriggers, frozenRegions, frozenCategoryZones
        );
        TaskPriority priority = priorityOverride == null
                ? compiledTask.priority()
                : priorityOverride;
        boolean repeating = allowRepeat
                && priority == TaskPriority.BACKGROUND
                && compiledTask.repeatWhenIdle();
        TaskDefinition interruptionTask = interruptionTask(compiledTask, frozenTasks);
        if (interruptionTask != null) {
            interruptionTask = TaskInteractionCompiler.compileForRun(interruptionTask, frozenTriggers,
                    frozenRegions, frozenCategoryZones);
        }
        return new PreparedRun(
                compiledTask,
                List.copyOf(compiledTask.steps()),
                frozenCoordinates,
                frozenRegions,
                frozenCategoryZones,
                directory,
                indexWarehouses(directory),
                frozenTasks,
                frozenTriggers,
                priority,
                repeating,
                interruptionTask,
                owner,
                owner != null && owner.classificationTaskId().equals(task.id())
                        && (task.equals(tasks.get(task.id())) || task == knownTasks.get(task.id()))
        );
    }

    private static TaskDefinition interruptionTask(
            TaskDefinition task,
            Map<UUID, TaskDefinition> tasks
    ) {
        TaskInterruptionMode mode = task.interruptionMode();
        if (mode == TaskInterruptionMode.NONE) {
            return null;
        }
        if (mode == TaskInterruptionMode.CUSTOM) {
            ResourceReference reference = ResourceReference.parse(
                    task.interruptionTaskRef()
            );
            TaskDefinition cleanup = tasks.get(reference.uuid());
            if (cleanup == null) {
                throw new IllegalArgumentException(
                        "interruption task does not exist: " + reference
                );
            }
            return cleanup;
        }
        List<TaskDefinition> defaults = tasks.values().stream()
                .filter(TaskDefinition::defaultInterruptionFlow)
                .toList();
        if (defaults.size() > 1) {
            throw new IllegalArgumentException(
                    "only one default interruption flow is allowed"
            );
        }
        return defaults.isEmpty() ? null : defaults.getFirst();
    }

    private TaskRunSnapshot startQueued(QueuedRun queued) {
        registry.inventory().reconcileUnassignedItems();
        queue.remove(queued);
        if (queued.suspended != null) {
            active = queued.suspended;
            active.navigationStopConfirmed = false;
            active.navigationStopRequested = false;
            active.turnSequence = nextSequence;
            active.turnStarted = false;
            active.flow.resumeFromPause();
            update(TaskRunState.RUNNING, "轮到本任务，继续执行");
            activity.record(active.snapshot, Kind.RESUME, "已恢复执行", active.snapshot.updatedAt());
            updateActivity();
            return active.snapshot;
        }
        TaskRunSnapshot running = snapshot(
                queued,
                TaskRunState.RUNNING,
                queued.continuation == null ? 0 : queued.continuation.startStep,
                "正在运行",
                Instant.now()
        );
        TaskRunWorkspace workspace = queued.continuation == null ? new TaskRunWorkspace(
                registry.inventory().account(running.runId())) : queued.continuation.workspace;
        if (triggers.collectionTasks().contains(queued.prepared.task.id())) {
            workspace.inventoryAccount().usePickupReceipts(queued.prepared.task.id());
        }
        UUID taskId = queued.prepared.task.id();
        workspace.inventoryAccount().setAcceptsClassification(inventoryConfig != null
                && inventoryConfig.autoClassifyTasks().stream().anyMatch(definition ->
                        definition.enabled() && definition.classificationEnabled()
                                && (definition.classificationTaskId().equals(taskId)
                                || definition.id().equals(taskId))));
        if (inventoryConfig != null) {
            inventoryConfig.autoClassifyTasks().stream().filter(definition ->
                    definition.kind() == AutoClassifyDefinition.Kind.COMBINED
                            && definition.classificationTaskId().equals(taskId)).findFirst().ifPresent(
                            definition -> workspace.inventoryAccount()
                                    .setRecoveryInputTask(definition.id()));
        }
        workspace.configureCleanup(queued.prepared.task.cleanupPolicy());
        if (MaterialRequirements.isCollectionTask(queued.prepared.steps)) materialHistory.start(workspace.progress());
        workspace.setDiagnostics(diagnostics);
        workspace.onCacheChange(() -> sync.changed(Domain.WAREHOUSE));
        PreparedRun prepared = queued.prepared;
        // Queued and repeating tasks use the current folder contents only at the start of a new round.
        if (queued.continuation == null && inventoryConfig != null && prepared.directory != inventoryConfig
                && prepared.steps.stream().flatMap(step -> TaskAreaSelection.references(step).stream())
                        .anyMatch(ref -> ref.type() == dev.stowling.v2.model.ResourceType.FOLDER)) {
            prepared = prepared.withDirectory(inventoryConfig);
        }
        workspace.configureClassificationTask(prepared.taskSettings != null
                && prepared.taskSettings.kind() == AutoClassifyDefinition.Kind.CLASSIFICATION,
                prepared.taskSettings != null && prepared.taskSettings.packingRecoveryStandBeforePlaceEnabled());
        workspace.configureAnomalies(anomalies, running.taskId(), running.taskName(),
                running.runId(), "", clock);
        diagnostics.captureContext(running.runId(), new TaskDiagnosticContext(clock.instant(),
                diagnosticVersions, running, prepared.task, prepared.interruptionTask,
                prepared.taskSettings, diagnosticStorageSettings.get(),
                registry.inventory().lockedSlots(), prepared.triggers,
                List.copyOf(prepared.coordinates.values()), List.copyOf(prepared.regions.values()),
                List.copyOf(prepared.categoryZones.values()),
                List.copyOf(prepared.warehouses.values())));
        diagnostics.append(running.runId(), "TASK", "", "RUN", "STATE", "RUNNING",
                running.taskName() + "；排队 " + java.time.Duration.between(running.startedAt(),
                        running.updatedAt()).toMillis() + " 毫秒" + queued.initialWait
                        + "；priority=" + running.priority()
                        + "; resumeStep=" + running.completedSteps(),
                0, false);
        if (queued.continuation != null) workspace.invalidateCacheInventory();
        active = new ActiveRun(
                running,
                prepared,
                queued.tier,
                workspace,
                executionContext(prepared, workspace, prepared.categoryZones)
        );
        active.turnSequence = nextSequence;
        active.startStep = queued.continuation == null ? 0 : queued.continuation.startStep;
        active.completedSteps = active.startStep;
        if (!isAutomaticEating(prepared)) {
            boolean resumed = queued.continuation != null;
            activity.record(running, resumed ? Kind.RESUME : Kind.START,
                    resumed ? "已恢复执行" : "开始执行", running.updatedAt());
        }
        replaceRetained(running);
        return running;
    }

    private Optional<QueuedRun> nextMeal() {
        return queue.stream().filter(run -> run.tier == QueueTier.FOOD && run.readyAtTick <= ticks)
                .min(queueOrder());
    }

    private TaskRunSnapshot startNextQueued() {
        if (active != null) {
            return null;
        }
        if (foodPausedRun != null) {
            QueuedRun meal = foodPausedRun.userCancelRequested ? null : nextMeal().orElse(null);
            if (meal != null) return startQueued(meal);
            if (!foodPausedRun.userCancelRequested
                    && !ContainerCacheRefresh.isManualRefresh(foodPausedRun.prepared.steps)
                    && registry.inventory().observe().isEmpty()) {
                updateFoodPausedSnapshot("进食已结束，等待背包可用后恢复" + foodPausedRun.prepared.task.name());
                return null;
            }
            active = foodPausedRun;
            foodPausedRun = null;
            active.foodPauseRunId = null;
            active.navigationStopRequested = false;
            active.navigationStopConfirmed = false;
            active.turnSequence = nextSequence;
            active.turnStarted = false;
            active.flow.resumeFromPause(true);
            if (active.userCancelRequested) {
                startTermination(TaskRunState.CANCELLED, "任务已取消");
            } else {
                update(TaskRunState.RUNNING, "进食已结束，从安全节点恢复" + active.prepared.task.name());
                activity.record(active.snapshot, Kind.RESUME, "进食结束，已恢复执行", active.snapshot.updatedAt());
                queue.stream().filter(run -> run.readyAtTick <= ticks).min(queueOrder())
                        .ifPresent(this::requestPreemptionIfNeeded);
            }
            return active.snapshot;
        }
        QueuedRun next = queue.stream()
                .filter(run -> run.readyAtTick <= ticks)
                .min(queueOrder())
                .orElse(null);
        if (next == null || next.suspended != null && !ContainerCacheRefresh.isManualRefresh(next.prepared.steps)
                && registry.inventory().observe().isEmpty()) return null;
        return startQueued(next);
    }

    private void enqueuePrepared(PreparedRun prepared, QueueTier tier, int delayTicks,
            String message, Continuation continuation) {
        if (isTaskPending(prepared.task.id())) return;
        QueuedRun queued = newQueuedRun(
                prepared,
                tier,
                ticks + delayTicks,
                message
        );
        queued.continuation = continuation;
        queue.add(queued);
        retain(snapshot(
                queued,
                TaskRunState.QUEUED,
                0,
                message,
                Instant.now()
        ));
    }

    private QueuedRun newQueuedRun(
            PreparedRun prepared,
            QueueTier tier,
            long readyAtTick,
            String message
    ) {
        Instant now = Instant.now();
        var queued = new QueuedRun(
                UUID.randomUUID(),
                prepared,
                isAutomaticEating(prepared) && (prepared.task.autoEatOptions() == null
                        || prepared.task.autoEatOptions().special()) ? QueueTier.FOOD : tier,
                now,
                nextSequence++,
                readyAtTick,
                message
        );
        if (active != null) {
            queued.initialWait = "；入队时正在执行 " + active.snapshot.taskName()
                    + "（" + active.snapshot.runId() + "）" + active.snapshot.message();
        }
        diagnostics.append(queued.runId, "TASK", "", "RUN", "STATE", "QUEUED",
                queued.snapshot.taskName() + " · " + message + queued.initialWait, 0, false);
        return queued;
    }

    private TaskExecutionContext executionContext(
            PreparedRun prepared,
            TaskRunWorkspace workspace,
            Map<UUID, CategoryZoneDefinition> categoryZones
    ) {
        workspace.configureTasks(prepared.tasks);
        return new TaskExecutionContext(
                navigation,
                registry.droppedItems(),
                registry.containerRegions(),
                registry.containerTransfers(),
                registry.containerWithdrawals(),
                registry.containerInspections(),
                registry.categoryMarkerCache(),
                registry.foodConsumption(),
                registry.categoryZones(),
                prepared.coordinates,
                prepared.regions,
                categoryZones,
                workspace,
                registry.inventory(),
                registry.storageAutomation(),
                prepared.warehouses,
                workspace.shulkerPolicy(), registry.pickupScan(), registry.crafting()
        );
    }

    private void update(TaskRunState state, String message) {
        update(state, active.completedSteps, message);
    }

    private void update(
            TaskRunState state,
            int completedSteps,
            String message
    ) {
        TaskRunSnapshot old = active.snapshot;
        if (old.state() != state || old.completedSteps() != completedSteps
                || !old.message().equals(message)) {
            diagnostics.append(old.runId(), "TASK", "", "RUN", "STATE", state.name(), message,
                    0, true);
        }
        active.snapshot = new TaskRunSnapshot(
                old.runId(),
                old.taskId(),
                old.taskName(),
                old.priority(),
                old.repeating(),
                state,
                completedSteps,
                old.totalSteps(),
                message,
                old.startedAt(),
                Instant.now(),
                state == TaskRunState.INTERRUPTION_FAILED ? active.unconfirmedStorage : Map.of()
        );
        replaceRetained(active.snapshot);
    }

    private void publishWorkspaceEvents(TaskRunWorkspace workspace) {
        Map<UUID, Integer> updates = workspace.consumeCacheUpdates();
        for (Map.Entry<UUID, Integer> update : updates.entrySet()) {
            triggers.cacheUpdated(update.getKey());
            if (inventoryConfig != null) {
                for (AutoClassifyDefinition definition : inventoryConfig.autoClassifyTasks()) {
                    if (definition.enabled() && definition.classificationEnabled()
                            && ResourceReference.parse(definition.cacheLocationRef()).uuid().equals(update.getKey())) {
                        pendingInventoryClassification.add(definition.classificationTaskId());
                    }
                }
            }
        }
    }

    private boolean isTaskPending(UUID taskId) {
        if (foodPausedRun != null
                && foodPausedRun.prepared.task.id().equals(taskId)) {
            return true;
        }
        if (active != null && active.prepared.task.id().equals(taskId)) {
            return true;
        }
        return queue.stream().anyMatch(
                run -> run.prepared.task.id().equals(taskId)
        );
    }

    private static Comparator<QueuedRun> queueOrder() {
        return Comparator
                .comparing((QueuedRun run) -> run.tier != QueueTier.FOOD)
                .thenComparingLong(run -> run.sequence);
    }

    private static TaskRunSnapshot snapshot(
            QueuedRun queued,
            TaskRunState state,
            int completedSteps,
            String message,
            Instant updatedAt
    ) {
        if (queued.suspended != null && state == TaskRunState.QUEUED) return queued.suspended.snapshot;
        if (queued.continuation != null) {
            completedSteps = Math.max(completedSteps, queued.continuation.startStep);
        }
        return new TaskRunSnapshot(
                queued.snapshot.runId(),
                queued.prepared.task.id(),
                queued.prepared.task.name(),
                queued.prepared.priority,
                queued.prepared.repeating,
                state,
                completedSteps,
                queued.prepared.steps.size(),
                message,
                queued.snapshot.startedAt(),
                updatedAt
        );
    }

    private void retain(TaskRunSnapshot snapshot) {
        updateActivity();
        sync.changed(Domain.RUNTIME);
        history.addFirst(snapshot);
        trimHistory();
    }

    private void replaceRetained(TaskRunSnapshot snapshot) {
        List<TaskRunSnapshot> values = new ArrayList<>(history);
        for (int index = 0; index < values.size(); index++) {
            if (values.get(index).runId().equals(snapshot.runId())) {
                var old = values.get(index);
                if (old.state() != snapshot.state() || old.completedSteps() != snapshot.completedSteps()
                        || !old.message().equals(snapshot.message())
                        || !old.storageToVerify().equals(snapshot.storageToVerify())) {
                    sync.changed(Domain.RUNTIME);
                }
                updateActivity();
                values.set(index, snapshot);
                history.clear();
                history.addAll(values);
                return;
            }
        }
        retain(snapshot);
    }

    private void trimHistory() {
        while (history.size() > HISTORY_LIMIT) {
            history.removeLast();
        }
    }

    private static Map<UUID, CoordinatePoint> indexCoordinates(
            List<CoordinatePoint> coordinates
    ) {
        Map<UUID, CoordinatePoint> result = new LinkedHashMap<>();
        for (CoordinatePoint point : coordinates) {
            result.put(point.id(), point);
        }
        return result;
    }

    private static Map<UUID, RegionDefinition> indexRegions(
            List<RegionDefinition> regions
    ) {
        Map<UUID, RegionDefinition> result = new LinkedHashMap<>();
        for (RegionDefinition region : regions) {
            result.put(region.id(), region);
        }
        return result;
    }

    private static Map<UUID, CategoryZoneDefinition> indexCategoryZones(
            List<CategoryZoneDefinition> categoryZones
    ) {
        Map<UUID, CategoryZoneDefinition> result = new LinkedHashMap<>();
        for (CategoryZoneDefinition zone : categoryZones) {
            result.put(zone.id(), zone);
        }
        return result;
    }

    private static Map<UUID, TaskDefinition> indexKnownTasks(
            List<TaskDefinition> tasks,
            List<TaskTriggerDefinition> triggers
    ) {
        List<TaskDefinition> compiledTasks = new ArrayList<>();
        for (TaskDefinition task : tasks) {
            try {
                compiledTasks.add(TaskInteractionCompiler.compile(task, triggers));
            } catch (TaskInteractionCompiler.DetectorNotBoundException exception) {
                compiledTasks.add(task);
            }
        }
        return indexTasks(compiledTasks);
    }

    private static Map<UUID, TaskDefinition> indexTasks(
            List<TaskDefinition> tasks
    ) {
        Map<UUID, TaskDefinition> result = new LinkedHashMap<>();
        for (TaskDefinition task : tasks) {
            if (result.putIfAbsent(task.id(), task) != null) {
                throw new IllegalArgumentException("duplicate task id");
            }
        }
        return Map.copyOf(result);
    }

    private static String safeMessage(RuntimeException exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }

    private static Map<UUID, CoordinateCatalog.Warehouse> indexWarehouses(AppConfig config) {
        return config.coordinateCatalog().warehouses().stream().collect(
                java.util.stream.Collectors.toUnmodifiableMap(CoordinateCatalog.Warehouse::id, warehouse -> warehouse));
    }

    private record PreparedRun(
            TaskDefinition task,
            List<TaskStep> steps,
            Map<UUID, CoordinatePoint> coordinates,
            Map<UUID, RegionDefinition> regions,
            Map<UUID, CategoryZoneDefinition> categoryZones,
            AppConfig directory,
            Map<UUID, CoordinateCatalog.Warehouse> warehouses,
            Map<UUID, TaskDefinition> tasks,
            List<TaskTriggerDefinition> triggers,
            TaskPriority priority,
            boolean repeating,
            TaskDefinition interruptionTask,
            AutoClassifyDefinition taskSettings,
            boolean savedClassificationFlow
    ) {
        PreparedRun withDirectory(AppConfig config) {
            return new PreparedRun(task, steps, indexCoordinates(config.coordinates()), indexRegions(config.regions()),
                    indexCategoryZones(config.categoryZones()), config, indexWarehouses(config),
                    tasks, triggers, priority, repeating, interruptionTask, taskSettings, savedClassificationFlow);
        }
    }

    private static final class QueuedRun {
        private String initialWait = "";
        private ActiveRun suspended;
        private Continuation continuation;
        private final UUID runId;
        private final PreparedRun prepared;
        private QueueTier tier;
        private long sequence;
        private long readyAtTick;
        private final TaskRunSnapshot snapshot;

        private QueuedRun(
                UUID runId,
                PreparedRun prepared,
                QueueTier tier,
                Instant requestedAt,
                long sequence,
                long readyAtTick,
                String message
        ) {
            this.runId = runId;
            this.prepared = prepared;
            this.tier = tier;
            this.sequence = sequence;
            this.readyAtTick = readyAtTick;
            this.snapshot = new TaskRunSnapshot(
                    runId,
                    prepared.task.id(),
                    prepared.task.name(),
                    prepared.priority,
                    prepared.repeating,
                    TaskRunState.QUEUED,
                    0,
                    prepared.steps.size(),
                    message,
                    requestedAt,
                    requestedAt
            );
        }
    }

    private static final class ActiveRun {
        private final TaskAreaSelection areas;
        private final QueueTier tier;
        private long turnSequence;
        private boolean turnStarted;
        private UUID foodPauseRunId;
        private int startStep;
        private TaskRunSnapshot snapshot;
        private final PreparedRun prepared;
        private final TaskRunWorkspace workspace;
        private TaskExecutionContext context;
        private TaskFlowExecutor flow;
        private TaskFlowExecutor interruptionFlow;
        private TaskRunState terminalState = TaskRunState.CANCELLED;
        private String terminalMessage = "任务已取消";
        private String stopWarning = "";
        private UUID preemptedByRunId;
        private boolean stopRequested;
        private boolean userCancelRequested;
        private boolean forceStopRequested;
        private boolean interruptionRunning;
        private boolean interruptionRecovery;
        private boolean retryAfterRecovery;
        private boolean globalCleanup;
        private boolean retryableCleanup;
        private int cleanupRetries;
        private long retryAtTick;
        private boolean stopFailurePending;
        private boolean interruptionFailed;
        private Map<String, Integer> unconfirmedStorage = Map.of();
        private String interruptionFailureMessage = "";
        private boolean navigationStopRequested;
        private boolean navigationStopConfirmed;
        private int completedSteps;
        private final Set<CompletionTask> completionTasks = new LinkedHashSet<>();

        private ActiveRun(
                TaskRunSnapshot snapshot,
                PreparedRun prepared,
                QueueTier tier,
                TaskRunWorkspace workspace,
                TaskExecutionContext context
        ) {
            this.snapshot = snapshot;
            this.prepared = prepared;
            this.tier = tier;
            this.workspace = workspace;
            this.context = context;
            this.areas = new TaskAreaSelection(prepared.directory);
        }
    }

    private record CompletionTask(String ref, TaskPriority priority, int delaySeconds) {
    }

    private record PendingCompletion(PreparedRun source, CompletionTask task, Instant readyAt) {
    }

    private record Continuation(TaskRunWorkspace workspace, int startStep) {
    }
}
