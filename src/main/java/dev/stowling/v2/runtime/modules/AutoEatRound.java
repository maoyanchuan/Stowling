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
import dev.stowling.v2.model.TaskStep;
import java.util.ArrayList;
import java.util.Map;
import java.util.stream.Collectors;

/** One hunger-triggered meal, with at most one visit to the configured chest. */
final class AutoEatRound implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final String food;
    private final int threshold;
    private final String coordinate;
    private final int refillLimit;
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
        coordinate = parameters.get(ConfigValidator.TARGET_REF);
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
        if (receipt != null) {
            return TaskModuleResult.failed("已补给并进食，但饱食度仍未超过阈值" + refillNote);
        }
        if (coordinate == null) {
            return TaskModuleResult.failed(ate ? "背包中目标食物已吃完，饱食度仍未超过阈值" : "背包中没有目标食物");
        }
        var ref = ResourceReference.parse(coordinate);
        if (!context.coordinates().containsKey(ref.uuid())) return TaskModuleResult.failed("食物箱坐标不存在");
        requested = Math.min(refillLimit, contents.remainingCapacity(food, context.foodConsumption().maxStackSize(food)));
        if (requested == 0) return TaskModuleResult.failed("背包空间不足");
        target = ResourceReferenceSupport.coordinateContainer(context, ref, "食物箱");
        approach = ContainerApproach.explicit(context.navigation(), target, false);
        return move();
    }

    private TaskModuleResult satisfied() {
        return TaskModuleResult.succeeded(receipt == null ? "已进食" : "已补给并进食" + refillNote);
    }

    private TaskModuleResult bite(FoodConsumptionResult result) {
        eating = result.state() == ContainerTransferState.PENDING;
        if (eating) return TaskModuleResult.waiting(result.message());
        if (result.state() == ContainerTransferState.FAILED) return TaskModuleResult.failed(result.message());
        ate = true;
        var status = context.foodConsumption().observe();
        if (!status.connected()) return TaskModuleResult.failed("无法读取当前饱食度");
        return status.foodLevel() > threshold ? satisfied() : TaskModuleResult.running("已吃一份，继续检查背包");
    }

    private TaskModuleResult move() {
        return switch (approach.tick()) {
            case NAVIGATING -> TaskModuleResult.running("正在前往食物箱");
            case FAILED -> TaskModuleResult.failed("无法到达食物箱");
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
        withdrawal = null;
        if (receipt == null) return TaskModuleResult.failed("食物箱取出回执未确认：" + outcome.message());
        if (!receipt.items().isEmpty()) {
            var inventory = context.inventory();
            inventory.observe();
            if (inventory.backpackContents().isEmpty()) return TaskModuleResult.failed("背包不可用，无法锁定补给");
            for (int slot : receipt.inventorySlots()) {
                var revision = inventory.view(false, false, Map.of()).revision();
                inventory.setLocked(revision, slot, true, "自动进食");
            }
        }
        if (stopped) return TaskModuleResult.succeeded("已取消");
        if (receipt.items().isEmpty()) return TaskModuleResult.failed(outcome.message());
        var notes = new ArrayList<String>();
        int unknown = receipt.unconfirmed().values().stream().mapToInt(Integer::intValue).sum();
        if (receipt.remaining() > unknown) {
            if (outcome.message().contains("用尽") || outcome.message().contains("箱已空")) notes.add("食物箱已空");
            else notes.add("少取 " + (receipt.remaining() - unknown) + " 个");
        }
        if (unknown > 0) notes.add("另有 " + unknown + " 个未确认");
        if (!notes.isEmpty()) refillNote = "（" + String.join("，", notes) + "）";
        return TaskModuleResult.running("已补给，正在检查饱食度");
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
