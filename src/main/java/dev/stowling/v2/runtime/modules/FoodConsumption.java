package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.FoodConsumptionResult;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** One hunger-triggered meal, with at most one refill from a chest or a warehouse range. */
final class FoodConsumption implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final String food;
    private final int threshold;
    private final List<ResourceReference> sources;
    private final String sourceName;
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

    record Request(String food, int threshold, List<ResourceReference> sources, int refillLimit, String lockOwner) {}
    private final String lockOwner;

    FoodConsumption(TaskExecutionContext context, Request request) {
        this.context = context;
        food = request.food();
        threshold = request.threshold();
        sources = List.copyOf(request.sources());
        sourceName = sources.size() == 1 ? switch (sources.getFirst().type()) {
            case CATEGORY_ZONE -> "分类区";
            case REGION -> "区域";
            default -> "仓库";
        } : "所选范围";
        refillLimit = request.refillLimit();
        lockOwner = request.lockOwner();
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
        if (sources.isEmpty()) {
            return TaskModuleResult.failed(ate ? "背包中目标食物已吃完，饱食度仍未超过阈值" : "背包中没有目标食物");
        }
        int stackSize = context.foodConsumption().maxStackSize(food);
        if (sources.size() != 1 || sources.getFirst().type() != ResourceType.COORDINATE) {
            if (!context.foodConsumption().isFood(food)) return TaskModuleResult.failed("请选择可食用的物品");
            requested = WarehouseProvision.quantity(contents, food, stackSize, refillLimit, WithdrawalPlacement.CARGO);
            if (requested == 0) return TaskModuleResult.failed("主背包空间不足，" + sourceName + "补给需要主背包空位");
            try {
                var warehouse = context.storageAutomation().warehouseManagement(context)
                        .forUse(WarehouseModule.ItemUse.MATERIAL);
                withdrawal = warehouse.withdraw(refillRange(warehouse),
                        List.of(new WarehouseModule.Item(food, requested, stackSize)));
            } catch (IllegalArgumentException | IllegalStateException error) {
                return TaskModuleResult.failed("无法从" + sourceName + "补给：" + error.getMessage());
            }
            return settle(withdrawal.start());
        }
        var source = sources.getFirst();
        if (!context.coordinates().containsKey(source.uuid())) return TaskModuleResult.failed("食物箱坐标不存在");
        requested = WarehouseProvision.quantity(contents, food, stackSize, refillLimit, WithdrawalPlacement.HOTBAR_FIRST);
        if (requested == 0) return TaskModuleResult.failed("背包空间不足");
        target = ResourceReferenceSupport.coordinateContainer(context, source, "食物箱");
        approach = ContainerApproach.explicit(context.navigation(), target, false);
        return move();
    }

    private List<ContainerTarget> refillRange(WarehouseModule warehouse) {
        var allowed = sources.stream().flatMap(ref -> warehouse.sources(ref, Set.of()).stream()).toList();
        if (sources.size() == 1) return allowed;
        // A folder's region or warehouse may also cover a selected classification zone's samples.
        var samples = sources.stream().filter(ref -> ref.type() == ResourceType.CATEGORY_ZONE)
                .flatMap(ref -> context.categoryZones().get(ref.uuid()).bindings().stream())
                .map(binding -> binding.markerArea()).toList();
        if (samples.isEmpty()) return allowed;
        return allowed.stream().filter(bin -> bin.entrances().stream()
                .noneMatch(p -> samples.stream().anyMatch(area -> area.contains(p)))).toList();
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
            return settleWarehouse(transfer, outcome);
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
        inventory.setLocked(revision, slot, true, lockOwner);
    }

    private TaskModuleResult settleWarehouse(WarehouseModule.Transfer transfer, TaskModuleResult result) {
        var amounts = transfer.quantities();
        int received = amounts.confirmed().getOrDefault(food, 0);
        if (received > 0) {
            if (!WarehouseProvision.reserve(context, food, received, this::lock)) {
                return TaskModuleResult.unconfirmed(sourceName + "补给数量与背包不符，请核对食物", Map.of(food, requested));
            }
            refilled = true;
        }
        if (!amounts.unconfirmed().isEmpty()) {
            return TaskModuleResult.unconfirmed(sourceName + "补给未确认，请核对。" + result.message(), amounts.unconfirmed());
        }
        if (stopped) return TaskModuleResult.succeeded("已取消");
        if (received == 0) return TaskModuleResult.failed(sourceName + "未取到目标食物。" + result.message());
        int missing = amounts.remaining().getOrDefault(food, 0);
        if (result.state() == TaskModuleState.FAILED && transfer.limit(food).isEmpty()) return result;
        if (missing > 0) refillNote = "（" + sourceName + "少取 " + missing + " 个）";
        return TaskModuleResult.running("已从" + sourceName + "补给，正在检查饱食度");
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
