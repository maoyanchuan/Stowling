package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;

/** Exchanges one fully owned stack for an empty box when the player's inventory is full. */
final class MinecraftEmptyBoxExchange implements MinecraftContainerModule.ExchangeRequest {
    private final Minecraft minecraft;
    private final TaskExecutionContext context;
    private final ContainerTarget supply;
    private MinecraftContainerVisit visit;
    private ItemStack box = ItemStack.EMPTY;
    private String stashedKey;
    private int stashedCount;
    private StorageTransferConfirmation removed;
    private StorageTransferConfirmation acquired;
    private ContainerItemCounts stashBefore;
    private ContainerItemCounts boxBefore;
    private final java.util.function.BiConsumer<Map<String, Integer>, Map<String, Integer>> onSettlement;
    private boolean opened;
    private final ContainerTransferReceipt deposits = new ContainerTransferReceipt();
    private final ContainerTransferReceipt withdrawals = new ContainerTransferReceipt();
    private ContainerTransferReceipt.Batch depositBatch;
    private ContainerTransferReceipt.Batch withdrawalBatch;
    private MinecraftContainerInteractions.Batch clicks;
    private boolean sent;
    private boolean reread;
    private AbstractContainerMenu supplySnapshot;
    private boolean stop;
    private int settle;
    private TaskModuleResult terminal;

    MinecraftEmptyBoxExchange(Minecraft minecraft, TaskExecutionContext context,
            ContainerTarget supply,
            java.util.function.BiConsumer<Map<String, Integer>, Map<String, Integer>> onSettlement) {
        this.minecraft = minecraft;
        this.context = context;
        this.supply = supply;
        this.onSettlement = onSettlement;
        visit = newVisit();
    }

    private MinecraftContainerVisit newVisit() {
        boolean classification = context.workspace().classificationTask();
        var mode = classification
                ? MinecraftContainerOpenHand.Mode.ON_DEMAND : MinecraftContainerOpenHand.Mode.TEMPORARY;
        return new MinecraftContainerVisit(minecraft, context.navigation(), supply,
                new MinecraftContainerOpenHand(minecraft, mode), false, false,
                classification);
    }

    @Override
    public ItemStack box() {
        return box.copy();
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (stop && !sent) return finish(false, "取空盒前已停止");
        if (!opened) {
            TaskModuleResult result = visit.tick();
            if (result.state() == TaskModuleState.FAILED) {
                return finish(false, result.message());
            }
            if (result.state() != TaskModuleState.SUCCEEDED) return result;
            opened = true;
            if (reread) supplySnapshot = visit.menu();
        }
        var current = visit.menu();
        if (current == null && supplySnapshot == null) {
            if (sent && !reread) return reopenSupply();
            return finish(false, "空盒供应箱已关闭或被替换");
        }
        var menu = reread ? supplySnapshot : current;
        if (!sent) return exchange(menu);
        if (++settle < 2 || !menu.getCarried().isEmpty()) {
            return TaskModuleResult.waiting("等待空盒交换确认");
        }
        if (!reread) return reopenSupply();
        String boxKey = MinecraftItemIdentity.key(box);
        boolean confirmed = removed.matches(count(menu, true, stashedKey),
                MinecraftInventoryPickups.count(minecraft, stashedKey) - stashBefore.pickups(),
                true, () -> count(menu, false, stashedKey))
                && acquired.matches(count(menu, true, boxKey),
                        MinecraftInventoryPickups.count(minecraft, boxKey) - boxBefore.pickups(),
                        true, () -> count(menu, false, boxKey));
        if (!confirmed && !removed.matchesServerContainer(true,
                count(menu, false, stashedKey))) {
            if (current == null) return finish(false, "供应箱已关闭，暂存物品尚未确认");
            return TaskModuleResult.waiting("等待服务器确认空盒交换，暂存物品尚未记账");
        }
        if (count(menu, true, boxKey) < acquired.expectedPlayer()) {
            if (current == null) return finish(false, "供应箱已关闭，空盒尚未确认");
            return TaskModuleResult.waiting("等待空潜影盒进入背包");
        }
        settle(stashedCount, 1);
        return finish(true, "空盒交换已确认，装盒后取回暂存物品");
    }

    private TaskModuleResult reopenSupply() {
        visit.closeMenu();
        visit = newVisit();
        opened = false;
        reread = true;
        settle = 0;
        return TaskModuleResult.waiting("重新读取供应箱，确认暂存物品与空盒交换");
    }

    private TaskModuleResult exchange(AbstractContainerMenu menu) {
        if (!menu.getCarried().isEmpty()) return TaskModuleResult.waiting("等待鼠标物品归位");
        Map<String, Integer> owned = context.workspace().managedItems();
        for (int supplySlot : MinecraftContainerInteractions.slots(menu, false)) {
            var from = menu.getSlot(supplySlot);
            ItemStack empty = from.getItem();
            if (empty.getCount() != 1 || !MinecraftItemIdentity.isBox(empty)
                    || !MinecraftItemIdentity.contents(empty)
                    .nonEmptyItemCopyStream().findAny().isEmpty()
                    || !from.mayPickup(minecraft.player)) continue;
            for (int playerSlot : MinecraftContainerInteractions.transferSlots(menu, true)) {
                var to = menu.getSlot(playerSlot);
                ItemStack stack = to.getItem();
                if (stack.isEmpty()) continue;
                String key = MinecraftItemIdentity.key(stack);
                if (owned.getOrDefault(key, 0) < stack.getCount()
                        || !to.mayPickup(minecraft.player) || !from.mayPlace(stack)
                        || !to.mayPlace(empty) || from.getMaxStackSize(stack) < stack.getCount()) {
                    continue;
                }
                box = empty.copyWithCount(1);
                stashedKey = key;
                stashedCount = stack.getCount();
                stashBefore = counts(menu, key);
                removed = StorageTransferConfirmation.exact(stashBefore.player(), stashBefore.container(), -stashedCount);
                String boxKey = MinecraftItemIdentity.key(box);
                boxBefore = counts(menu, boxKey);
                acquired = StorageTransferConfirmation.emptyBoxSupply(boxBefore.player());
                clicks = visit.beginBatch();
                depositBatch = deposits.beginBatch();
                withdrawalBatch = withdrawals.beginBatch();
                sent = true;
                clicks.click(supplySlot, 0, ContainerInput.PICKUP);
                clicks.click(playerSlot, 0, ContainerInput.PICKUP);
                clicks.click(supplySlot, 0, ContainerInput.PICKUP);
                return TaskModuleResult.waiting("暂存一组任务物品以取出空潜影盒");
            }
        }
        return finish(false, "空盒供应箱无法交换任务物品，请补充空盒或腾出背包空间");
    }

    private static int count(AbstractContainerMenu menu, boolean player, String key) {
        return MinecraftContainerInteractions.serverCount(menu, MinecraftContainerInteractions.slots(menu, player), key);
    }

    private ContainerItemCounts counts(AbstractContainerMenu menu, String key) {
        return new ContainerItemCounts(count(menu, true, key), count(menu, false, key),
                MinecraftInventoryPickups.count(minecraft, key));
    }

    private void settle(int stashed, int taken) {
        var stored = depositBatch.settle(stashed == 0 ? Map.of() : Map.of(stashedKey, stashed));
        var received = withdrawalBatch.settle(taken == 0 ? Map.of() : Map.of(MinecraftItemIdentity.key(box), taken));
        onSettlement.accept(stored, received);
    }

    private TaskModuleResult finish(boolean success, String message) {
        terminal = success ? TaskModuleResult.succeeded(message) : TaskModuleResult.failed(message);
        if (!success && sent) {
            String boxKey = MinecraftItemIdentity.key(box);
            int stashed = 0;
            int taken = 0;
            if (minecraft.player != null && clicks.hasResponse()
                    && MinecraftContainerInteractions.serverCursorEmpty(clicks.menu)) {
                stashed = stashBefore.confirmedMovement(counts(clicks.menu, stashedKey), stashedCount, false).orElse(0);
                taken = boxBefore.confirmedWithdrawal(counts(clicks.menu, boxKey), 1).orElse(0);
            }
            settle(stashed, taken);
            if (stashed == stashedCount && taken == 1) {
                terminal = TaskModuleResult.succeeded("原供应箱回执已确认空盒交换");
            } else {
                Map<String, Integer> unresolved = new java.util.LinkedHashMap<>();
                if (stashed < stashedCount) unresolved.put(stashedKey, stashedCount - stashed);
                if (taken == 0) unresolved.merge(boxKey, 1, Math::addExact);
                terminal = TaskModuleResult.unconfirmed(message, unresolved);
            }
        }
        visit.cancelNavigation();
        if (minecraft.player != null && minecraft.player.containerMenu.getCarried().isEmpty()) {
            visit.closeMenu();
        }
        return terminal;
    }

    @Override
    public void requestStop() {
        stop = true;
    }

    @Override
    public boolean safeToStop() {
        return !sent || terminal != null;
    }

    @Override
    public void cancel() {
        requestStop();
    }
}
