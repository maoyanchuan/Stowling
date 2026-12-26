package dev.stowling.client.modules;

import com.stowling.modules.cache.ContainerKey;
import com.stowling.modules.cache.ContainerSnapshot;
import com.stowling.modules.container.ContainerState;
import com.stowling.modules.container.ContainerStatus;
import com.stowling.modules.inventory.InventoryController;
import com.stowling.modules.inventory.InventoryResult;
import com.stowling.modules.inventory.InventorySlot;
import com.stowling.modules.movement.MovementState;
import com.stowling.modules.movement.MovementStatus;
import com.stowling.modules.scheduler.InterruptCause;
import com.stowling.modules.scheduler.PreemptionMode;
import com.stowling.modules.scheduler.SchedulerServices;
import com.stowling.modules.scheduler.SchedulerTask;
import com.stowling.modules.scheduler.SchedulerTaskContext;
import com.stowling.modules.scheduler.SchedulerTaskFactory;
import com.stowling.modules.scheduler.SchedulerTaskRequest;
import com.stowling.modules.scheduler.TaskPriority;
import com.stowling.modules.scheduler.TaskProgress;
import com.stowling.modules.scheduler.TaskResource;
import com.stowling.modules.scheduler.TaskStep;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

public final class AutoEatSchedulerTask implements SchedulerTask {
    public static final String TYPE = "auto_eat";
    public static final String ACTOR = "auto_eat";
    private static final int BITE_TIMEOUT_TICKS = 100;
    private static final int RETRY_USE_INTERVAL = 5;
    private static final Set<TaskResource> RESOURCES = Set.of(
            TaskResource.INVENTORY, TaskResource.MOVEMENT,
            TaskResource.CONTAINER, TaskResource.WAREHOUSE);

    private record RefillTarget(BlockPos position, Identifier dimension, ContainerKey ledgerKey) {}

    private enum Phase {
        CHECKING,
        REFILL_MOVE,
        REFILL_WITHDRAW,
        EATING,
        DONE
    }

    private final String id;
    private final TaskPriority priority;
    private final OptionalLong deadlineTick;
    private final AutoEatParameters parameters;
    private final AutoEatAccess access;
    private final Clock clock;

    private Phase phase = Phase.CHECKING;
    private List<RefillTarget> refillTargets = List.of();
    private int refillIndex;
    private int refilledCount;
    private boolean movementStarted;
    private boolean containerStarted;
    private Set<Integer> pendingWithdrawSlots = Set.of();

    private int eatenCount;
    private int previousSelected = -1;
    private int swappedFrom = -1;
    private int swappedHotbar = -1;
    private int activeHotbar = -1;
    private boolean eating;
    private boolean wasUsing;
    private int biteStartCount;
    private int biteStartFoodLevel;
    private int biteTicks;

    public AutoEatSchedulerTask(SchedulerTaskRequest request, Minecraft minecraft,
            SchedulerServices services, BackpackBridge backpack) {
        this(request, new AutoEatAccess.Shared(minecraft, services, backpack), Clock.systemUTC());
    }

    AutoEatSchedulerTask(SchedulerTaskRequest request, AutoEatAccess access, Clock clock) {
        Objects.requireNonNull(request, "request");
        if (!(request.parameters() instanceof AutoEatParameters value)) {
            throw new IllegalArgumentException("自动进食任务参数类型不正确");
        }
        this.id = request.id();
        this.priority = request.priority();
        this.deadlineTick = request.deadlineTick();
        this.parameters = value;
        this.access = Objects.requireNonNull(access, "access");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public static SchedulerTaskFactory factory(Minecraft minecraft, SchedulerServices services,
            BackpackBridge backpack) {
        return new SchedulerTaskFactory() {
            @Override
            public String type() {
                return TYPE;
            }

            @Override
            public SchedulerTask create(SchedulerTaskRequest request, SchedulerServices ignored) {
                return new AutoEatSchedulerTask(request, minecraft, services, backpack);
            }
        };
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public TaskPriority priority() {
        return priority;
    }

    @Override
    public Set<TaskResource> resources() {
        return RESOURCES;
    }

    @Override
    public OptionalLong deadlineTick() {
        return deadlineTick;
    }

    @Override
    public PreemptionMode preemptionMode() {
        return parameters.preemptionMode();
    }

    @Override
    public boolean canInterrupt(SchedulerTaskContext context, InterruptCause cause) {
        return false;
    }

    @Override
    public TaskProgress progress() {
        return switch (phase) {
            case CHECKING -> new TaskProgress("准备进食", 0, 1, null);
            case REFILL_MOVE -> new TaskProgress("前往补给食物",
                    Math.min(refillIndex, refillTargets.size()),
                    Math.max(1, refillTargets.size()), null);
            case REFILL_WITHDRAW -> new TaskProgress("拿取补给食物",
                    Math.min(refilledCount, parameters.refillCount()),
                    parameters.refillCount(), null);
            case EATING -> parameters.stopWhenFull()
                    ? new TaskProgress("正在进食", eatenCount, -1,
                            eatenCount > 0 ? "已进食 " + eatenCount + " 个" : null)
                    : new TaskProgress("正在进食", Math.min(eatenCount, 1), 1, null);
            case DONE -> new TaskProgress("进食完成", eatenCount, Math.max(1, eatenCount), null);
        };
    }

    @Override
    public TaskStep tick(SchedulerTaskContext context) {
        if (!access.canRunMeal()) {
            cleanupAll();
            phase = Phase.DONE;
            return TaskStep.success("当前游戏模式无需进食");
        }
        return switch (phase) {
            case CHECKING -> tickChecking();
            case REFILL_MOVE -> tickRefillMove();
            case REFILL_WITHDRAW -> tickRefillWithdraw();
            case EATING -> tickEating();
            case DONE -> TaskStep.success("进食已完成");
        };
    }

    @Override
    public void cancel(SchedulerTaskContext context) {
        cleanupAll();
        phase = Phase.DONE;
    }

    private TaskStep tickChecking() {
        if (access.foodLevel() >= 20 && !access.canEatMore()) {
            phase = Phase.DONE;
            return TaskStep.success("当前已饱腹，无需进食");
        }
        if (findLockedFood() != null) {
            phase = Phase.EATING;
            return TaskStep.running();
        }
        if (!parameters.autoRefill()) {
            phase = Phase.DONE;
            return TaskStep.failed("背包中没有已锁定的目标食物（未开启自动补给），已自动关闭监听");
        }
        refillTargets = buildRefillTargets();
        if (refillTargets.isEmpty()) {
            phase = Phase.DONE;
            return TaskStep.failed("指定食物来源中暂无目标食物，请先刷新缓存或补充库存，已自动关闭监听");
        }
        refillIndex = 0;
        phase = Phase.REFILL_MOVE;
        return TaskStep.running();
    }

    private List<RefillTarget> buildRefillTargets() {
        var result = new ArrayList<RefillTarget>();
        var seen = new LinkedHashSet<BlockPos>();
        if (parameters.dimension() != null) {
            for (BlockPos pos : parameters.directContainers()) {
                if (seen.add(pos)) {
                    ContainerKey key = access.registeredContainerAt(parameters.dimension(), pos);
                    result.add(new RefillTarget(pos, parameters.dimension(), key));
                }
            }
        }
        if (parameters.refillScope() != null) {
            var stock = access.stockContainers(parameters.refillScope(),
                    parameters.foodItemId(), clock.instant());
            for (ContainerKey key : stock) {
                if (parameters.dimension() == null
                        || parameters.dimension().equals(key.dimension())) {
                    if (seen.add(key.position())) {
                        result.add(new RefillTarget(key.position(), key.dimension(), key));
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    private TaskStep tickRefillMove() {
        if (refillIndex >= refillTargets.size()) {
            return finishRefillPhase();
        }
        RefillTarget target = refillTargets.get(refillIndex);
        MovementState state = access.moveTo(target.position(), target.dimension(), !movementStarted);
        movementStarted = state.status() == MovementStatus.IN_PROGRESS;
        if (movementStarted) {
            return TaskStep.running();
        }
        if (state.status() != MovementStatus.SUCCESS) {
            refillIndex++;
            return TaskStep.running();
        }
        phase = Phase.REFILL_WITHDRAW;
        containerStarted = false;
        return TaskStep.running();
    }

    private TaskStep tickRefillWithdraw() {
        if (refillIndex >= refillTargets.size()) {
            return finishRefillPhase();
        }
        RefillTarget target = refillTargets.get(refillIndex);
        int remaining = Math.max(0, parameters.refillCount() - refilledCount);
        if (remaining == 0) {
            return finishRefillPhase();
        }
        if (!containerStarted) {
            Set<Integer> freeWork = freeWorkSlots();
            if (freeWork.isEmpty()) {
                if (refilledCount > 0 || findLockedFood() != null) {
                    phase = Phase.EATING;
                    return TaskStep.running();
                }
                phase = Phase.DONE;
                return TaskStep.failed("背包工作区已满，无法补给食物，已自动关闭监听");
            }
            pendingWithdrawSlots = freeWork;
        }
        ContainerState state = access.withdrawFood(target.position(), target.dimension(),
                pendingWithdrawSlots, parameters.foodItemId(), remaining, !containerStarted);
        containerStarted = state.status() == ContainerStatus.OPENING
                || state.status() == ContainerStatus.RUNNING;
        if (containerStarted) {
            return TaskStep.running();
        }
        if (!state.slots().isEmpty() && target.ledgerKey() != null) {
            try {
                access.observe(target.ledgerKey(), new ContainerSnapshot(state.slots()),
                        clock.instant());
            } catch (RuntimeException ignored) {
                // Keep meal progress even if ledger timestamp rejects stale sync.
            }
        }
        int lockedNow = lockNewlyReceivedFood(pendingWithdrawSlots);
        refilledCount += lockedNow;
        pendingWithdrawSlots = Set.of();
        refillIndex++;
        if (refilledCount >= parameters.refillCount()) {
            return finishRefillPhase();
        }
        phase = refillIndex >= refillTargets.size() ? Phase.EATING : Phase.REFILL_MOVE;
        if (phase == Phase.EATING) {
            return finishRefillPhase();
        }
        return TaskStep.running();
    }

    private TaskStep finishRefillPhase() {
        if (findLockedFood() != null) {
            phase = Phase.EATING;
            return TaskStep.running();
        }
        phase = Phase.DONE;
        return TaskStep.failed("指定食物来源中没有可取出的目标食物，已自动关闭监听");
    }

    private int lockNewlyReceivedFood(Set<Integer> candidateSlots) {
        int added = 0;
        for (int index : candidateSlots) {
            InventorySlot slot = access.slot(index);
            if (!slot.isEmpty() && parameters.foodItemId().equals(slot.itemId())) {
                if (access.lockForAutoEat(index)) {
                    added += slot.count();
                }
            }
        }
        return added;
    }

    private TaskStep tickEating() {
        if (access.hasOpenScreen()) {
            cleanupEating();
            phase = Phase.DONE;
            return eatenCount > 0
                    ? TaskStep.partial("界面已打开，暂停继续进食（已进食 " + eatenCount + " 个）")
                    : TaskStep.failed("当前有界面打开，无法进食");
        }
        if (!eating) {
            return beginNextBite();
        }
        if (!access.canUseSelected()) {
            cleanupEating();
            phase = Phase.DONE;
            return eatenCount > 0
                    ? TaskStep.partial("食物权限已变更，已进食 " + eatenCount + " 个")
                    : TaskStep.failed("主手食物权限已变更，停止进食");
        }
        InventorySlot currentSlot = access.slot(activeHotbar);
        int currentFood = access.foodLevel();
        boolean usingNow = access.isPlayerUsingItem();
        if (usingNow) {
            wasUsing = true;
        }
        boolean itemConsumed = currentSlot.isEmpty()
                || !parameters.foodItemId().equals(currentSlot.itemId())
                || currentSlot.count() < biteStartCount;
        boolean hungerGained = currentFood > biteStartFoodLevel && wasUsing && !usingNow;
        if (itemConsumed || hungerGained) {
            eatenCount++;
            if (!parameters.stopWhenFull()) {
                cleanupEating();
                phase = Phase.DONE;
                return TaskStep.success("已进食 1 个，当前饱食度 " + currentFood + "/20");
            }
            if (currentFood >= 20 || !access.canEatMore()) {
                cleanupEating();
                phase = Phase.DONE;
                return TaskStep.success("已吃饱（共进食 " + eatenCount + " 个，饱食度 "
                        + currentFood + "/20）");
            }
            if (!currentSlot.isEmpty()
                    && currentSlot.locked()
                    && currentSlot.allowedActors().contains(ACTOR)
                    && parameters.foodItemId().equals(currentSlot.itemId())) {
                biteStartCount = currentSlot.count();
                biteStartFoodLevel = currentFood;
                biteTicks = 0;
                wasUsing = false;
                access.startUsingMainHand();
                access.setUseKeyDown(true);
                return TaskStep.running();
            }
            releaseTemporarySwap();
            eating = false;
            return beginNextBite();
        }
        biteTicks++;
        if (biteTicks > BITE_TIMEOUT_TICKS) {
            cleanupEating();
            phase = Phase.DONE;
            return eatenCount > 0
                    ? TaskStep.partial("进食超时（已进食 " + eatenCount + " 个，饱食度 "
                            + currentFood + "/20）")
                    : TaskStep.failed("进食超时，请检查当前状态或网络同步");
        }
        if (!usingNow && biteTicks % RETRY_USE_INTERVAL == 0) {
            access.startUsingMainHand();
        }
        access.setUseKeyDown(true);
        return TaskStep.running();
    }

    private TaskStep beginNextBite() {
        int currentFood = access.foodLevel();
        if (currentFood >= 20 && !access.canEatMore()) {
            cleanupEating();
            phase = Phase.DONE;
            return TaskStep.success(eatenCount > 0
                    ? "已吃饱（共进食 " + eatenCount + " 个，饱食度 " + currentFood + "/20）"
                    : "当前已饱腹，无需进食");
        }
        InventorySlot food = findLockedFood();
        if (food == null) {
            cleanupEating();
            phase = Phase.DONE;
            return eatenCount > 0
                    ? TaskStep.partial("已进食 " + eatenCount + " 个，已锁定食物已耗尽，当前饱食度 "
                            + currentFood + "/20")
                    : TaskStep.failed("背包中没有已锁定的目标食物");
        }
        if (previousSelected < 0) {
            previousSelected = access.selectedSlot();
        }
        if (food.index() < InventoryController.HOTBAR_SIZE) {
            if (access.selectHotbar(food.index()) != InventoryResult.SUCCESS) {
                cleanupEating();
                phase = Phase.DONE;
                return TaskStep.failed("无法选中已锁定的食物");
            }
            activeHotbar = food.index();
        } else {
            int hotbar = findAvailableHotbar();
            if (hotbar < 0) {
                cleanupEating();
                phase = Phase.DONE;
                return TaskStep.failed("快捷栏没有可用空位，无法装备食物");
            }
            if (access.equip(food.index(), hotbar) != InventoryResult.SUCCESS) {
                cleanupEating();
                phase = Phase.DONE;
                return TaskStep.failed("无法将已锁定食物装备到快捷栏");
            }
            swappedFrom = food.index();
            swappedHotbar = hotbar;
            activeHotbar = hotbar;
        }
        InventorySlot equipped = access.slot(activeHotbar);
        biteStartCount = equipped.count();
        biteStartFoodLevel = currentFood;
        biteTicks = 0;
        wasUsing = false;
        eating = true;
        access.beginFoodUseGuard();
        if (!access.startUsingMainHand()) {
            cleanupEating();
            phase = Phase.DONE;
            return TaskStep.failed("当前无法发起进食动作");
        }
        access.setUseKeyDown(true);
        return TaskStep.running();
    }

    private InventorySlot findLockedFood() {
        return access.slots().stream()
                .filter(slot -> !slot.isEmpty()
                        && slot.locked()
                        && slot.allowedActors().contains(ACTOR)
                        && parameters.foodItemId().equals(slot.itemId()))
                .sorted((first, second) -> Integer.compare(first.index(), second.index()))
                .findFirst()
                .orElse(null);
    }

    private int findAvailableHotbar() {
        for (int index = 0; index < InventoryController.HOTBAR_SIZE; index++) {
            if (access.slot(index).isEmpty()) {
                return index;
            }
        }
        for (int index = 0; index < InventoryController.HOTBAR_SIZE; index++) {
            if (access.canUse(index)) {
                return index;
            }
        }
        return -1;
    }

    private Set<Integer> freeWorkSlots() {
        var result = new LinkedHashSet<Integer>();
        for (int index : access.workSlots()) {
            if (access.slot(index).isEmpty()) {
                result.add(index);
            }
        }
        return java.util.Collections.unmodifiableSet(result);
    }

    private void releaseTemporarySwap() {
        access.setUseKeyDown(false);
        access.endFoodUseGuard();
        if (swappedFrom >= 0 && swappedHotbar >= 0) {
            access.swap(swappedFrom, swappedHotbar);
            swappedFrom = -1;
            swappedHotbar = -1;
        }
        activeHotbar = -1;
    }

    private void cleanupEating() {
        releaseTemporarySwap();
        if (previousSelected >= 0) {
            access.restoreSelectedSlot(previousSelected);
            previousSelected = -1;
        }
        eating = false;
        wasUsing = false;
        biteTicks = 0;
    }

    private void cleanupAll() {
        cleanupEating();
        if (movementStarted) {
            access.cancelMove();
            movementStarted = false;
        }
        if (containerStarted) {
            access.cancelContainer();
            containerStarted = false;
        }
        pendingWithdrawSlots = Set.of();
    }
}
