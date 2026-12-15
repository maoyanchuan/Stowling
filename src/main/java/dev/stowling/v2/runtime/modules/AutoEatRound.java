package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.FoodConsumptionResult;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskStep;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** One hunger-triggered meal, with at most one refill from a chest or classification zone. */
final class AutoEatRound implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final String food;
    private final int threshold;
    private final ResourceReference source;
    private final int refillLimit;
    private boolean refilled;
    private boolean ate;
    private boolean eating;
    private boolean stopped;
    private ContainerTarget target;
    private ContainerApproach approach;
    private int requested;
    private TaskModuleExecutor withdrawal;
    private CountedWithdrawal.Receipt receipt;
    private String refillNote = "";

    AutoEatRound(TaskExecutionContext context, TaskStep step) {
        this.context = context;
        var parameters = step.parameters();
        food = parameters.get(ConfigValidator.FOOD_ITEM_ID);
        threshold = Integer.parseInt(parameters.get(ConfigValidator.FOOD_LEVEL_THRESHOLD));
        String targetRef = parameters.get(ConfigValidator.TARGET_REF);
        source = targetRef == null ? null : ResourceReference.parse(targetRef);
        refillLimit = Integer.parseInt(parameters.getOrDefault(ConfigValidator.REFILL_COUNT,
                Integer.toString(AutoEatOptions.DEFAULT_REFILL_COUNT)));
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (withdrawal != null) return settle(withdrawal.tick());
        if (stopped) {
            if (approach != null) {
                approach.cancel();
                approach = null;
            }
            return TaskModuleResult.succeeded("已取消");
        }
        if (approach != null) return move();
        if (eating) return bite(context.foodConsumption().pollEating());

        var inventory = context.inventory();
        inventory.observe();
        var contents = inventory.backpackContents().orElse(null);
        if (contents == null) return TaskModuleResult.failed("背包不可用");
        var status = context.foodConsumption().observe();
        if (!status.connected()) return TaskModuleResult.failed("无法读取当前饱食度");
        if (status.foodLevel() > threshold) return satisfied();

        var locked = contents.protectedItems().keySet().stream()
                .filter(key -> food.equals(ItemIdentity.base(key))).collect(Collectors.toSet());
        if (!locked.isEmpty()) return bite(context.foodConsumption().startEating(food, locked));
        if (contents.unlockedItems().keySet().stream().anyMatch(key -> food.equals(ItemIdentity.base(key)))) {
            return bite(context.foodConsumption().startEating(food));
        }
        if (refilled) {
            return TaskModuleResult.failed("已补给并进食，但饱食度仍未超过阈值" + refillNote);
        }
        if (source == null) {
            return TaskModuleResult.failed(ate ? "背包中目标食物已吃完，饱食度仍未超过阈值" : "背包中没有目标食物");
        }
        int stackSize = context.foodConsumption().maxStackSize(food);
        if (source.type() == ResourceType.CATEGORY_ZONE) {
            if (!context.foodConsumption().isFood(food)) return TaskModuleResult.failed("请选择可食用的物品");
            requested = Math.min(refillLimit, contents.cargoRemainingCapacity(food, stackSize));
            if (requested == 0) return TaskModuleResult.failed("主背包空间不足，分类区补给需要主背包空位");
            try {
                withdrawal = context.storageAutomation().warehouseManagement(context)
                        .forUse(WarehouseModule.ItemUse.MATERIAL)
                        .withdraw(source, Set.of(), List.of(new WarehouseModule.Item(food, requested, stackSize)));
            } catch (IllegalArgumentException | IllegalStateException error) {
                return TaskModuleResult.failed("无法从分类区补给：" + error.getMessage());
            }
            return settle(withdrawal.start());
        }
        if (!context.coordinates().containsKey(source.uuid())) return TaskModuleResult.failed("食物箱坐标不存在");
        requested = Math.min(refillLimit, contents.remainingCapacity(food, stackSize));
        if (requested == 0) return TaskModuleResult.failed("背包空间不足");
        target = ResourceReferenceSupport.coordinateContainer(context, source, "食物箱");
        approach = ContainerApproach.explicit(context.navigation(), target, false);
        return move();
    }

    private TaskModuleResult satisfied() {
        return TaskModuleResult.succeeded(refilled ? "已补给并进食" + refillNote : "已进食");
    }

    private TaskModuleResult bite(FoodConsumptionResult result) {
        eating = result.state() == ContainerTransferState.PENDING;
        if (eating) return TaskModuleResult.waiting(result.message());
        if (result.state() == ContainerTransferState.FAILED) {
            context.foodConsumption().cancelEating();
            return TaskModuleResult.failed(result.message());
        }
        ate = true;
        var status = context.foodConsumption().observe();
        if (!status.connected()) return TaskModuleResult.failed("无法读取当前饱食度");
        return status.foodLevel() > threshold ? satisfied() : TaskModuleResult.running("已吃一份，继续检查背包");
    }

    private TaskModuleResult move() {
        return switch (approach.tick()) {
            case NAVIGATING -> TaskModuleResult.running("正在前往食物箱");
            case FAILED -> {
                approach.cancel();
                approach = null;
                yield TaskModuleResult.failed("无法到达食物箱");
            }
            case ARRIVED -> {
                approach = null;
                withdrawal = context.storageAutomation().withdrawUpTo(context, target,
                        new CountedWithdrawal(food, requested, true, true, WithdrawalPlacement.HOTBAR_FIRST),
                        value -> receipt = value);
                yield settle(withdrawal.start());
            }
        };
    }

    private TaskModuleResult settle(TaskModuleResult outcome) {
        if (outcome.state() == TaskModuleState.WAITING || outcome.state() == TaskModuleState.RUNNING) return outcome;
        var completed = withdrawal;
        withdrawal = null;
        if (completed instanceof WarehouseModule.Transfer transfer) {
            return settleZone(transfer.quantities(), outcome);
        }
        if (receipt == null) return TaskModuleResult.unconfirmed("食物箱取出回执未确认：" + outcome.message(),
                outcome.unconfirmed().isEmpty() ? Map.of(food, requested) : outcome.unconfirmed());
        if (!receipt.items().isEmpty()) {
            var inventory = context.inventory();
            inventory.observe();
            if (inventory.backpackContents().isEmpty())
                return TaskModuleResult.unconfirmed("背包不可用，无法锁定补给", Map.of(food, requested));
            receipt.inventorySlots().forEach(this::lock);
            refilled = true;
        }
        if (!receipt.unconfirmed().isEmpty()) return TaskModuleResult.unconfirmed("食物箱补给未确认", receipt.unconfirmed());
        if (!outcome.unconfirmed().isEmpty()) return outcome;
        if (stopped) return TaskModuleResult.succeeded("已取消");
        if (receipt.items().isEmpty()) return TaskModuleResult.failed(outcome.message());
        var notes = new ArrayList<String>();
        if (receipt.remaining() > 0) {
            if (outcome.message().contains("用尽") || outcome.message().contains("箱已空")) notes.add("食物箱已空");
            else notes.add("少取 " + receipt.remaining() + " 个");
        }
        if (!notes.isEmpty()) refillNote = "（" + String.join("，", notes) + "）";
        return TaskModuleResult.running("已补给，正在检查饱食度");
    }

    private void lock(int slot) {
        var inventory = context.inventory();
        var revision = inventory.view(false, false, Map.of()).revision();
        inventory.setLocked(revision, slot, true, "自动进食");
    }

    private TaskModuleResult settleZone(WarehouseModule.Quantities amounts, TaskModuleResult result) {
        int received = amounts.confirmed().getOrDefault(food, 0);
        if (received > 0) {
            var inventory = context.inventory();
            var observed = inventory.observe();
            if (observed.isEmpty() || inventory.backpackContents().isEmpty()) {
                return TaskModuleResult.unconfirmed("背包不可用，无法锁定补给", Map.of(food, requested));
            }
            // No target food was carried when this refill started. Match the exact keys
            // recorded by the warehouse and never claim unrelated or unconfirmed stacks.
            var acquired = context.workspace().managedItems();
            var slots = new ArrayList<Integer>();
            var found = new HashMap<String, Integer>();
            for (var slot : observed.get().snapshot().slots()) {
                if (slot.count() > 0 && food.equals(ItemIdentity.base(slot.key())) && acquired.containsKey(slot.key())) {
                    slots.add(slot.index());
                    found.merge(slot.key(), slot.count(), Integer::sum);
                }
            }
            if (found.values().stream().mapToInt(Integer::intValue).sum() != received
                    || !acquired.entrySet().containsAll(found.entrySet())) {
                return TaskModuleResult.unconfirmed("分类区补给数量与背包不符，请核对食物", Map.of(food, requested));
            }
            slots.forEach(this::lock);
            // Protected supplies are no longer warehouse cargo awaiting cleanup.
            found.forEach(context.workspace()::consumeManaged);
            refilled = true;
        }
        if (!amounts.unconfirmed().isEmpty()) {
            return TaskModuleResult.unconfirmed("分类区补给未确认，请核对", amounts.unconfirmed());
        }
        if (stopped) return TaskModuleResult.succeeded("已取消");
        if (received == 0) return TaskModuleResult.failed("分类区未取到目标食物。" + result.message());
        int missing = amounts.remaining().getOrDefault(food, 0);
        if (result.state() == TaskModuleState.FAILED && missing == 0) return result;
        if (missing > 0) refillNote = "（分类区少取 " + missing + " 个）";
        return TaskModuleResult.running("已从分类区补给，正在检查饱食度");
    }

    @Override
    public void requestStop() {
        stopped = true;
        if (withdrawal != null) withdrawal.requestStop();
        if (eating) {
            context.foodConsumption().cancelEating();
            eating = false;
        }
    }

    @Override
    public boolean safeToStop() {
        return withdrawal == null && !eating && approach == null;
    }

    @Override
    public void cancel() {
        requestStop();
        if (approach != null) approach.cancel();
        if (withdrawal != null) withdrawal.cancel();
    }
}
