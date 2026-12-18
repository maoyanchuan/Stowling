package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.v2.runtime.modules.*;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.world.item.ItemStack;

/** Only withdraw shells. The manifest reserves room before starting a load. */
final class WarehouseBoxSupply implements TaskModuleExecutor {
    private static final String BOX = "minecraft:shulker_box";
    private final TaskExecutionContext context;
    private final List<ContainerTarget> allowed;
    private final Supplier<List<ItemStack>> inventory;
    private TaskModuleExecutor visit;
    private Map<String, Integer> before;
    private ItemStack box = ItemStack.EMPTY;
    private boolean stopping;
    private TaskModuleResult terminal;

    WarehouseBoxSupply(TaskExecutionContext context, List<ContainerTarget> allowed,
            Supplier<List<ItemStack>> inventory) {
        this.context = context;
        this.allowed = List.copyOf(allowed);
        this.inventory = inventory;
    }

    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (visit == null && stopping) return terminal = TaskModuleResult.failed("已停止领取空盒");
        if (visit == null) {
            context.inventory().observe();
            if (context.inventory().backpackContents().orElseThrow().freeSlots() == 0) {
                return terminal = TaskModuleResult.failed("预留的空盒位置已被占用，请腾出一格");
            }
            before = context.workspace().managedItems();
            var warehouse = context.storageAutomation().warehouseManagement(context).forUse(WarehouseModule.ItemUse.PACKING);
            visit = warehouse.withdraw(allowed, List.of(new WarehouseModule.Item(BOX, 1, 1)));
            return settle(visit.start());
        }
        return settle(visit.tick());
    }

    private TaskModuleResult settle(TaskModuleResult result) {
        if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
        if (result.state() == TaskModuleState.SUCCEEDED) box = acquiredBox();
        return terminal = result;
    }

    private ItemStack acquiredBox() {
        var owned = context.workspace().managedItems();
        return inventory.get().stream().filter(MinecraftItemIdentity::isBox).filter(stack -> {
            String key = MinecraftItemIdentity.key(stack);
            return ItemIdentity.isEmptyBox(key) && owned.getOrDefault(key, 0) > before.getOrDefault(key, 0);
        }).findFirst().orElseThrow(() -> new IllegalStateException("已取空盒未在可用背包内确认"));
    }

    ItemStack box() { return box.copy(); }
    public boolean safeToStop() { return visit == null || visit.safeToStop(); }
    public void requestStop() {
        stopping = true;
        if (visit != null) visit.requestStop();
    }
    public void cancel() { requestStop(); }
}
