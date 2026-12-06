package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.modules.PlayerInventoryAccount;
import dev.stowling.v2.runtime.modules.PlayerInventoryManager;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseAccess;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

/** Tries owned, movable stacks within the declared range until the requested physical space exists. */
final class RecoverySpaceDeposit implements TaskModuleExecutor {
    private final Minecraft minecraft;
    private final TaskExecutionContext context;
    private final List<ContainerTarget> targets;
    private final String dimension;
    private final boolean excludeLocked;
    private final int required;
    private final MinecraftContainerModule.Storage storage;
    private final Set<String> tried = new HashSet<>();
    private int index;
    private MinecraftContainerModule.StorageRequest visit;
    private boolean stopping;
    private TaskModuleResult terminal;

    RecoverySpaceDeposit(Minecraft minecraft, MinecraftContainerModule containers, TaskExecutionContext context,
            List<ContainerTarget> targets, String dimension, boolean excludeLocked, int required) {
        this.minecraft = minecraft;
        this.context = context;
        this.targets = targets;
        this.dimension = dimension;
        this.excludeLocked = excludeLocked;
        this.required = required;
        storage = containers.storage(context, target -> {
            var warehouse = new WarehouseAccess(context, target);
            return (withdraw, cumulative) -> warehouse.deposit("managed", cumulative, false);
        });
    }

    @Override public TaskModuleResult start() { return tick(); }

    @Override public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        boolean available = minecraft.player != null && minecraft.level != null
                && minecraft.level.dimension().identifier().toString().equals(dimension);
        if (visit != null) {
            if (!available) visit.requestStop();
            var result = visit.tick();
            if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
            if (!result.unconfirmed().isEmpty()) {
                context.workspace().warehouse().forget(visit.target());
                return terminal = result;
            }
            if (visit.hasFinalObservation()) {
                context.workspace().warehouse().observe(visit.target(), CacheSnapshot.from(visit.contents()));
            }
            // A successful partial deposit may have made a second stack of this key movable.
            if (!visit.transferred().isEmpty()) tried.clear();
            visit = null;
        }
        if (stopping) return terminal = TaskModuleResult.succeeded("已结算腾格存入并停止");
        if (!available) return terminal = TaskModuleResult.failed("腾格目标维度不可用");
        var inventory = minecraft.player.getInventory().getNonEquipmentItems();
        int empty = 0;
        for (int i = 0; i < inventory.size(); i++) {
            if ((!excludeLocked || !MinecraftContainerInteractions.locked(i)) && inventory.get(i).isEmpty()) empty++;
        }
        if (empty >= required) return terminal = TaskModuleResult.succeeded("已腾出回收空间");
        while (index < targets.size()) {
            var stack = movableStack(inventory, MinecraftContainerInteractions::locked, tried,
                    context.inventory(), context.workspace().inventoryAccount());
            if (!stack.isEmpty()) {
                String key = MinecraftItemIdentity.key(stack);
                tried.add(key);
                visit = storage.transfer(targets.get(index), Map.of(key, stack.getCount()), false, null);
                return TaskModuleResult.running("正在存入任务物品以腾出回收空间");
            }
            tried.clear();
            index++;
        }
        return terminal = TaskModuleResult.failed("声明的储存范围无法腾出回收空间");
    }

    static ItemStack movableStack(List<ItemStack> slots, IntPredicate locked, Set<String> tried,
            PlayerInventoryManager inventory, PlayerInventoryAccount account) {
        inventory.observe();
        var unlocked = IntStream.range(0, slots.size()).filter(i -> !locked.test(i))
                .mapToObj(slots::get).filter(stack -> !stack.isEmpty()).toList();
        // A full intake inventory may still belong to the same warehouse's pickup account.
        for (var stack : unlocked) {
            if (MinecraftItemIdentity.isBox(stack)) continue;
            String key = MinecraftItemIdentity.key(stack);
            if (account.managedItems().getOrDefault(key, 0) >= stack.getCount()
                    || inventory.claimRecoveryInput(account, key, stack.getCount()) > 0) break;
        }
        var owned = account.managedItems();
        return unlocked.stream().filter(stack -> {
            String key = MinecraftItemIdentity.key(stack);
            return !tried.contains(key) && owned.getOrDefault(key, 0) >= stack.getCount();
        }).min(Comparator.comparing(MinecraftItemIdentity::isBox)).orElse(ItemStack.EMPTY);
    }

    @Override public void requestStop() {
        stopping = true;
        if (visit != null) visit.requestStop();
    }
    @Override public void cancel() { requestStop(); }
    @Override public boolean safeToStop() { return terminal != null; }
}
