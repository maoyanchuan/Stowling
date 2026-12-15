package dev.stowling.v2.runtime;

import dev.stowling.automation.FoodStatus;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.v2.model.TaskCondition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskStepKind;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleIds;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

public final class TaskFlowExecutor {
    private static final int DEFAULT_MAX_ITERATIONS = 1024;
    private static final int OPERATION_BUDGET = 64;

    /** Some failed work (e.g. a stack on the cursor) has no inventory quantity to verify. */
    public interface SiteCheck {
        boolean needsSiteCheck();
    }

    private boolean needsSiteCheck;

    synchronized boolean needsSiteCheck() {
        return needsSiteCheck;
    }

    public interface Host {
        TaskModuleExecutor createAction(TaskStep step);

        default void milestone(String message) {}

        void createTask(String taskRef, TaskPriority priority);

        default void createAfterSuccess(String taskRef, TaskPriority priority) {
            throw new IllegalStateException("当前流程不支持在成功结束后创建任务");
        }

        default void createAfterSuccess(String taskRef, TaskPriority priority, int delaySeconds) {
            if (delaySeconds != 0) {
                throw new IllegalStateException("当前流程不支持延迟创建任务");
            }
            createAfterSuccess(taskRef, priority);
        }
    }

    private final TaskExecutionContext context;
    private final Host host;
    private final boolean allowTaskCreation;
    private final Deque<Frame> frames = new ArrayDeque<>();
    private final int totalTopLevelSteps;
    private ActionState action;
    private boolean stopRequested;
    private boolean pauseRequested;
    private boolean immediate;
    private boolean pausedAtSafeNode;
    private int completedTopLevelSteps;
    private String singleActionResult;

    String singleActionResult() {
        return singleActionResult;
    }

    public TaskFlowExecutor(
            List<TaskStep> steps,
            TaskExecutionContext context,
            Host host,
            boolean allowTaskCreation
    ) {
        this(steps, context, host, allowTaskCreation, 0);
    }

    public TaskFlowExecutor(List<TaskStep> steps, TaskExecutionContext context, Host host,
            boolean allowTaskCreation, int startStep) {
        this.context = Objects.requireNonNull(context, "context");
        this.host = Objects.requireNonNull(host, "host");
        this.allowTaskCreation = allowTaskCreation;
        List<TaskStep> rootSteps = List.copyOf(
                Objects.requireNonNull(steps, "steps")
        );
        this.totalTopLevelSteps = rootSteps.size();
        if (startStep < 0 || startStep > rootSteps.size()) {
            throw new IllegalArgumentException("invalid resume step");
        }
        Frame root = Frame.root(rootSteps);
        root.index = startStep;
        frames.push(root);
        completedTopLevelSteps = startStep;
    }

    public synchronized TaskModuleResult tick() {
        if (stopRequested) {
            return tickWhileStopping();
        }
        try {
            return tickActiveFlow();
        } catch (RuntimeException exception) {
            return failureFor(exception);
        }
    }

    public synchronized TaskModuleResult tickWhileStopping() {
        stopRequested = true;
        try {
            return tickStoppingAction();
        } catch (RuntimeException exception) {
            TaskModuleResult failure = failureFor(exception);
            action = null;
            return failure;
        }
    }

    private TaskModuleResult tickActiveFlow() {
        int operations = 0;
        while (operations++ < OPERATION_BUDGET) {
            if (stopRequested) {
                return tickWhileStopping();
            }
            Frame frame = frames.peek();
            if (frame == null) {
                return TaskModuleResult.succeeded("流程已完成");
            }
            if (frame.isRepeat() && frame.index >= frame.steps.size()) {
                TaskModuleResult repeatResult = continueRepeat(frame);
                if (repeatResult != null) {
                    return repeatResult;
                }
                continue;
            }
            if (frame.index >= frame.steps.size()) {
                frames.pop();
                if (frame.isRoot()) {
                    return TaskModuleResult.succeeded("流程已完成");
                }
                completeControl(frame.parent);
                continue;
            }
            TaskStep step = frame.steps.get(frame.index);
            if (action == null && pauseRequested && safePauseNode(frame, step)) {
                pausedAtSafeNode = true;
                return TaskModuleResult.waiting("当前阶段已完成，可以让位");
            }
            TaskModuleResult result = switch (step.kind()) {
                case ACTION -> tickAction(frame, step);
                case IF -> enterConditional(frame, step);
                case REPEAT -> enterRepeat(frame, step);
                case CREATE_TASK -> createTask(frame, step);
            };
            if (result != null) {
                return result;
            }
        }
        return TaskModuleResult.running("流程推进中");
    }

    private TaskModuleResult tickStoppingAction() {
        if (action == null) {
            return TaskModuleResult.succeeded("流程已到安全停止点");
        }
        TaskModuleResult result = invokeAction();
        if (result.state() == TaskModuleState.RUNNING
                || result.state() == TaskModuleState.WAITING) {
            return result;
        }
        ActionState stopping = action;
        action = null;
        if (stopping.frame.isRoot() && (AutoClassifyDefinition.isPickupRound(stopping.frame.steps)
                || TaskDefinition.AUTO_CRAFT_RESTOCK.equals(stopping.step.moduleId()) && stopping.frame.steps.size() == 1
                || AutoClassifyDefinition.isClassificationRound(stopping.frame.steps)
                || TaskDefinition.isZoneOrganization(stopping.frame.steps)
                || ContainerCacheRefresh.isManualRefresh(stopping.frame.steps))) return result;
        return result.state() == TaskModuleState.FAILED
                ? failAt(stopping, result)
                : TaskModuleResult.succeeded("当前动作已确认，可安全停止");
    }

    public synchronized void requestStop() {
        pauseRequested = false;
        pausedAtSafeNode = false;
        stopRequested = true;
        if (action != null) {
            traced(action.frame, () -> {
                TaskTrace.event("STOP", "requestStop", "等待当前在途动作确认后停止", 0, false);
                action.executor.requestStop();
                return null;
            });
        }
    }

    public synchronized void requestPauseAtSafeNode() {
        requestYield(false);
    }

    public synchronized void requestYield(boolean immediate) {
        this.immediate = immediate;
        pauseRequested = true;
    }

    private TaskModuleExecutor.Yieldable yieldable() {
        return action != null && action.executor instanceof TaskModuleExecutor.Yieldable work ? work : null;
    }

    public synchronized int delayTicks() {
        var work = yieldable();
        return work == null ? 0 : work.delayTicks();
    }

    public synchronized boolean pausedAtSafeNode() {
        return pausedAtSafeNode;
    }

    public synchronized void resumeFromPause() {
        resumeFromPause(false);
    }

    synchronized void resumeFromPause(boolean afterFood) {
        var work = yieldable();
        if (work != null && work.yielded()) {
            if (work.restartOnResume()) action = null;
            else if (afterFood) work.resumeAfterFood();
            else work.resumeTurn();
        }
        pauseRequested = false;
        pausedAtSafeNode = false;
    }

    private boolean safePauseNode(Frame frame, TaskStep step) {
        // Resume through a fresh navigation action, never between arrival and transfer.
        boolean beforeNavigation = step.kind() == TaskStepKind.ACTION
                && TaskModuleIds.MOVE_TO_COORDINATE.equals(step.moduleId());
        boolean beforeVisit = switch (step.moduleId()) {
            case TaskModuleIds.READ_CONTAINER, TaskModuleIds.WITHDRAW_ITEMS,
                    TaskModuleIds.DEPOSIT_ITEMS_TO_CONTAINERS, TaskModuleIds.WITHDRAW_FOOD ->
                    frame.index == 0 || !TaskModuleIds.MOVE_TO_COORDINATE.equals(
                            frame.steps.get(frame.index - 1).moduleId());
            default -> false;
        };
        boolean beforeFirstModule = frame.isRoot() && frame.index == 0;
        return (beforeNavigation || beforeVisit || beforeFirstModule)
                && !context.storageAutomation().hasTemporaryResources(
                        context.workspace().inventoryAccount().ownerId());
    }

    public synchronized boolean safeToStop() {
        return action == null || traced(action.frame, () -> {
            boolean safe = action.executor.safeToStop();
            TaskTrace.event("WAIT", "stop.safeToStop", "safe=" + safe);
            return safe;
        });
    }

    public synchronized void cancel() {
        if (action != null) {
            traced(action.frame, () -> {
                TaskTrace.event("STOP", "cancel", "取消当前动作", 0, false);
                action.executor.cancel();
                return null;
            });
            action = null;
        }
    }

    public synchronized int completedTopLevelSteps() {
        return completedTopLevelSteps;
    }

    public synchronized int totalTopLevelSteps() {
        return totalTopLevelSteps;
    }

    private TaskModuleResult tickAction(Frame frame, TaskStep step) {
        if (action == null) {
            action = new ActionState(frame, step, traced(frame, () -> {
                TaskTrace.event("STEP", "begin", "开始执行模块", 0, false);
                return host.createAction(step);
            }));
        }
        var pausable = yieldable();
        if (pauseRequested && pausable != null) pausable.requestYield(immediate);
        TaskModuleResult result = invokeAction();
        pausedAtSafeNode = pausable != null && pausable.yielded() && result.state() == TaskModuleState.WAITING;
        if (result.state() == TaskModuleState.FAILED) {
            ActionState failed = action;
            action = null;
            return frame.isRoot() && (AutoEatOptions.isRound(frame.steps)
                    || TaskDefinition.AUTO_CRAFT_RESTOCK.equals(step.moduleId()) && frame.steps.size() == 1
                    || AutoClassifyDefinition.isClassificationRound(frame.steps)
                    || TaskDefinition.isZoneOrganization(frame.steps)
                    || ContainerCacheRefresh.isManualRefresh(frame.steps)
                    || AutoClassifyDefinition.isPickupRound(frame.steps)) ? result : failAt(failed, result);
        }
        if (result.state() == TaskModuleState.SKIPPED) {
            action = null;
            return result;
        }
        if (result.state() != TaskModuleState.SUCCEEDED) {
            return result;
        }
        if (frame.isRoot() && totalTopLevelSteps == 1) singleActionResult = result.message();
        action = null;
        completeStep(frame);
        if (ConfigValidator.DROPPED_ITEM_PICKUP.equals(step.moduleId())
                || frame.isRoot() && AutoClassifyDefinition.isClassificationRound(frame.steps)) {
            String next = step.parameters().get(ConfigValidator.TASK_REF);
            if (allowTaskCreation && next != null) {
                host.createAfterSuccess(next, null, integerParameter(step, ConfigValidator.CREATE_DELAY_SECONDS, 0));
            }
            if (frame.isRoot() && AutoClassifyDefinition.isPickupRound(frame.steps)) return result;
        }
        return frame.isRoot() && (AutoEatOptions.isRound(frame.steps)
                || TaskDefinition.AUTO_CRAFT_RESTOCK.equals(step.moduleId()) && frame.steps.size() == 1
                || AutoClassifyDefinition.isClassificationRound(frame.steps)
                || TaskDefinition.isZoneOrganization(frame.steps)
                || ContainerCacheRefresh.isManualRefresh(frame.steps)
                || MaterialRequirements.isCollectionTask(frame.steps)) ? result : null;
    }

    private TaskModuleResult startAction() {
        action.started = true;
        return action.executor.start();
    }

    private <T> T traced(Frame frame, java.util.function.Supplier<T> operation) {
        StepLocation location = frame.location();
        return TaskTrace.within(context.workspace().diagnostics(),
                context.workspace().inventoryAccount().ownerId(),
                allowTaskCreation ? "TASK" : "CLEANUP", location.path(), location.label(), host::milestone, operation);
    }

    private TaskModuleResult invokeAction() {
        return traced(action.frame, () -> {
            String method = action.started ? "tick" : "start";
            TaskTrace.event("CALL", "module." + method, "", 0, action.started);
            TaskModuleResult result = action.started ? action.executor.tick() : startAction();
            if (result.state() == TaskModuleState.FAILED && action.executor instanceof SiteCheck check) {
                needsSiteCheck = check.needsSiteCheck();
            }
            if (result.containerReceipt() != null) {
                context.workspace().recordContainerReceipt(result.containerReceipt());
            }
            long elapsed = (System.nanoTime() - action.beganAt) / 1_000_000;
            String kind = switch (result.state()) {
                case WAITING -> "WAIT";
                case FAILED -> "ERROR";
                default -> "RESULT";
            };
            TaskTrace.event(kind,
                    "module." + method, result.state() + ":" + result.message()
                            + "; collected=" + context.workspace().collectedItems()
                            + "; managed=" + context.workspace().managedItems(), elapsed, true);
            return result;
        });
    }

    private TaskModuleResult enterConditional(Frame frame, TaskStep step) {
        boolean matched = evaluate(step);
        List<TaskStep> branch = matched ? step.steps() : step.otherwise();
        if (branch.isEmpty()) {
            completeStep(frame);
            return null;
        }
        frames.push(Frame.branch(frame, step, branch));
        return null;
    }

    private TaskModuleResult enterRepeat(Frame frame, TaskStep step) {
        if (!evaluate(step)) {
            completeStep(frame);
            return null;
        }
        if (step.steps().isEmpty()) {
            return failAt(frame, "REPEAT 的流程体不能为空");
        }
        int maxIterations = integerParameter(
                step,
                TaskModuleIds.MAX_ITERATIONS,
                DEFAULT_MAX_ITERATIONS
        );
        if (maxIterations <= 0) {
            return failAt(frame, "maxIterations 必须为正数");
        }
        frames.push(Frame.repeat(frame, step, maxIterations));
        return null;
    }

    private TaskModuleResult continueRepeat(Frame frame) {
        if (!evaluate(frame.controlStep)) {
            frames.pop();
            completeControl(frame.parent);
            return null;
        }
        if (frame.iterations >= frame.maxIterations) {
            return failAt(
                    frame.location(),
                    "REPEAT 达到最大迭代次数 " + frame.maxIterations
            );
        }
        frame.iterations++;
        traced(frame, () -> {
            TaskTrace.event("LOOP", "repeat.next", "iteration=" + frame.iterations
                    + "; limit=" + frame.maxIterations, 0, false);
            return null;
        });
        frame.index = 0;
        return null;
    }

    private TaskModuleResult createTask(Frame frame, TaskStep step) {
        if (!allowTaskCreation) {
            return failAt(frame, "中断收尾流程不能创建新任务");
        }
        String taskRef = parameter(step, TaskModuleIds.TASK_REF);
        TaskPriority priority = null;
        String priorityValue = parameterOptional(
                step,
                TaskModuleIds.PRIORITY
        );
        if (priorityValue != null) {
            priority = TaskPriority.valueOf(priorityValue.toUpperCase());
        }
        if (Boolean.parseBoolean(parameterOptional(step, ConfigValidator.CREATE_AFTER_SUCCESS))) {
            int delaySeconds = integerParameter(step, ConfigValidator.CREATE_DELAY_SECONDS, 0);
            if (delaySeconds < 0
                    || delaySeconds > AutoClassifyDefinition.MAX_FOLLOW_UP_DELAY_SECONDS) {
                return failAt(frame, "创建任务倒计时需为 0 至 86400 秒");
            }
            host.createAfterSuccess(taskRef, priority, delaySeconds);
        } else {
            host.createTask(taskRef, priority);
        }
        completeStep(frame);
        return null;
    }

    private void completeStep(Frame frame) {
        frame.index++;
        if (frame.isRoot()) {
            completedTopLevelSteps++;
            if (allowTaskCreation && completedTopLevelSteps < totalTopLevelSteps) {
                host.milestone("已完成第 " + completedTopLevelSteps + "/" + totalTopLevelSteps + " 步");
            }
        }
    }

    private void completeControl(Frame parent) {
        if (parent != null) {
            completeStep(parent);
        }
    }

    private boolean evaluate(TaskStep step) {
        String value = parameter(step, TaskModuleIds.CONDITION);
        TaskCondition condition = TaskCondition.parse(value);
        boolean result = switch (condition) {
            case ALWAYS -> true;
            case FOOD_BELOW_THRESHOLD -> foodBelowThreshold(step);
            case HAS_PROTECTED_FOOD -> !context.inventory().availableProtectedFoodKeys(
                    parameter(step, TaskModuleIds.FOOD_ITEM_ID)).isEmpty();
            case HAS_CONTAINERS -> context.workspace().hasContainers();
            case HAS_CARRIED_ITEMS -> context.workspace().hasCarriedItems();
            case HAS_MANAGED_ITEMS -> hasSourceItems(step, "managed");
            case CACHE_HAS_MORE -> context.workspace().cacheHasMore();
            case HAS_MARKER_CONTAINERS -> context.workspace().hasMarkerContainers();
        };
        boolean negate = Boolean.parseBoolean(parameterOptional(
                step,
                TaskModuleIds.NEGATE
        ));
        traced(frames.peek(), () -> {
            TaskTrace.event("CONDITION", condition.name(), "raw=" + result + "; negate=" + negate
                    + "; result=" + (negate ? !result : result));
            return null;
        });
        return negate ? !result : result;
    }

    private boolean hasSourceItems(TaskStep step, String fallback) {
        String source = parameterOptional(step, TaskModuleIds.ITEM_SOURCE);
        String effective = source == null ? fallback : source;
        return switch (effective) {
            case "collected", "carried", "managed" ->
                    !context.workspace().itemsForSource(effective).isEmpty();
            default -> throw new IllegalArgumentException(
                    "unsupported condition itemSource: " + effective
            );
        };
    }

    private boolean foodBelowThreshold(TaskStep step) {
        FoodStatus food = context.foodConsumption().observe();
        if (!food.connected()) {
            throw new IllegalStateException("无法读取当前饱食度");
        }
        int threshold = integerParameter(
                step,
                TaskModuleIds.FOOD_LEVEL_THRESHOLD,
                -1
        );
        if (threshold < 0) {
            throw new IllegalArgumentException("缺少 foodLevelThreshold");
        }
        return food.foodLevel() < threshold;
    }

    private static String parameter(TaskStep step, String key) {
        String value = parameterOptional(step, key);
        if (value == null) {
            throw new IllegalArgumentException("missing task parameter: " + key);
        }
        return value;
    }

    private static String parameterOptional(TaskStep step, String key) {
        String value = step.parameters().get(key);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int integerParameter(
            TaskStep step,
            String key,
            int fallback
    ) {
        String value = parameterOptional(step, key);
        return value == null ? fallback : Integer.parseInt(value);
    }

    private TaskModuleResult failureFor(RuntimeException exception) {
        Frame frame = action == null ? frames.peek() : action.frame;
        if (frame != null) traced(frame, () -> {
            TaskTrace.event("ERROR", "module.exception", TaskTraceValues.describeFailure(exception),
                    0, false);
            return null;
        });
        StepLocation location = action == null
                ? currentLocation()
                : action.frame.location();
        return failAt(location, safeMessage(exception));
    }

    private StepLocation currentLocation() {
        Frame frame = frames.peek();
        return frame == null
                ? new StepLocation("?", "流程")
                : frame.location();
    }

    private static TaskModuleResult failAt(
            ActionState failedAction,
            TaskModuleResult result
    ) {
        var failure = failAt(failedAction.frame.location(), result.message());
        return new TaskModuleResult(failure.state(), failure.message(), result.unconfirmed(),
                result.unreachableTarget(), result.containerReceipt());
    }

    private static TaskModuleResult failAt(Frame frame, String message) {
        return failAt(frame.location(), message);
    }

    private static TaskModuleResult failAt(
            StepLocation location,
            String message
    ) {
        String detail = message == null || message.isBlank()
                ? "未知错误"
                : message;
        return TaskModuleResult.failed(location.describe() + "执行失败: " + detail);
    }

    private static String safeMessage(RuntimeException exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }

    private static String stepLabel(TaskStep step) {
        return step.moduleId().isBlank()
                ? step.kind().name()
                : step.moduleId();
    }

    private static final class ActionState {
        private final Frame frame;
        private final TaskStep step;
        private final TaskModuleExecutor executor;
        private boolean started;
        private final long beganAt = System.nanoTime();

        private ActionState(
                Frame frame,
                TaskStep step,
                TaskModuleExecutor executor
        ) {
            this.frame = frame;
            this.step = step;
            this.executor = executor;
        }
    }

    private static final class Frame {
        private final Frame parent;
        private final TaskStep controlStep;
        private final List<TaskStep> steps;
        private final boolean root;
        private final boolean repeat;
        private final int maxIterations;
        private int index;
        private int iterations;

        private Frame(
                Frame parent,
                TaskStep controlStep,
                List<TaskStep> steps,
                boolean root,
                boolean repeat,
                int maxIterations
        ) {
            this.parent = parent;
            this.controlStep = controlStep;
            this.steps = List.copyOf(steps);
            this.root = root;
            this.repeat = repeat;
            this.maxIterations = maxIterations;
            this.iterations = repeat ? 1 : 0;
        }

        private static Frame root(List<TaskStep> steps) {
            return new Frame(null, null, steps, true, false, 0);
        }

        private static Frame branch(
                Frame parent,
                TaskStep controlStep,
                List<TaskStep> steps
        ) {
            return new Frame(parent, controlStep, steps, false, false, 0);
        }

        private static Frame repeat(
                Frame parent,
                TaskStep controlStep,
                int maxIterations
        ) {
            return new Frame(
                    parent,
                    controlStep,
                    controlStep.steps(),
                    false,
                    true,
                    maxIterations
            );
        }

        private StepLocation location() {
            TaskStep step = index < steps.size()
                    ? steps.get(index)
                    : controlStep;
            return new StepLocation(
                    path(),
                    step == null ? "流程" : stepLabel(step)
            );
        }

        private String path() {
            if (controlStep == null) {
                int position = Math.min(index + 1, Math.max(steps.size(), 1));
                return Integer.toString(Math.max(position, 1));
            }
            String parentPath = parent == null ? "1" : parent.path();
            return index >= steps.size()
                    ? parentPath
                    : parentPath + "." + (index + 1);
        }

        private boolean isRoot() {
            return root;
        }

        private boolean isRepeat() {
            return repeat;
        }
    }

    private record StepLocation(String path, String label) {
        private String describe() {
            return "第 " + path + " 步（" + label + "）";
        }
    }
}
