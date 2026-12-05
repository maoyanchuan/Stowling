package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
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
    private final java.util.function.Consumer<MinecraftContainerModule.ExchangeSettlement> onSettlement;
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
            java.util.function.Consumer<MinecraftContainerModule.ExchangeSettlement> onSettlement) {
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
        if (stop && sent && (supplySnapshot != null || current == null)) {
            return finish(false, "已停止空盒交换并结算在途操作");
        }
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
        var stashed = stashBefore.confirmedMovement(counts(menu, stashedKey), stashedCount, false);
        var taken = boxBefore.confirmedWithdrawal(counts(menu, boxKey), 1);
        if (stashed.isPresent() && taken.isPresent()
                && (stashed.getAsInt() != stashedCount || taken.getAsInt() != 1)) {
            return finish(false, "重开供应箱后确认交换未全部成交");
        }
        if (!removed.matchesServerContainer(true, count(menu, false, stashedKey))
                || !acquired.matches(count(menu, true, boxKey),
                        MinecraftInventoryPickups.count(minecraft, boxKey) - boxBefore.pickups(),
                        true, () -> count(menu, false, boxKey))) {
            if (current == null) return finish(false, "供应箱已关闭，交换尚未确认");
            return TaskModuleResult.waiting("等待服务器确认暂存物品与空盒交换");
        }
        settle(stashedCount, 1, true, true);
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

    private void settle(int stashed, int taken, boolean depositKnown, boolean withdrawalKnown) {
        String boxKey = MinecraftItemIdentity.key(box);
        var stored = depositBatch.settle(stashed == 0 ? Map.of() : Map.of(stashedKey, stashed));
        var received = withdrawalBatch.settle(taken == 0 ? Map.of() : Map.of(boxKey, taken));
        onSettlement.accept(new MinecraftContainerModule.ExchangeSettlement(
                side(stored, stashedKey, stashedCount - stashed, depositKnown),
                side(received, boxKey, 1 - taken, withdrawalKnown)));
    }

    private static ContainerTransferResult side(Map<String, Integer> moved, String key, int left, boolean known) {
        var remaining = left == 0 ? Map.<String, Integer>of() : Map.of(key, left);
        return new ContainerTransferResult(known ? ContainerTransferState.SUCCEEDED : ContainerTransferState.FAILED,
                known ? "已核对交换数量" : "交换数量仍待确认", remaining, moved, known ? Map.of() : remaining);
    }

    private TaskModuleResult finish(boolean success, String message) {
        terminal = success ? TaskModuleResult.succeeded(message) : TaskModuleResult.failed(message);
        if (!success && sent) {
            String boxKey = MinecraftItemIdentity.key(box);
            var evidence = supplySnapshot != null ? supplySnapshot : clicks.menu;
            boolean complete = supplySnapshot != null || clicks.answered();
            var stash = java.util.OptionalInt.empty();
            var take = java.util.OptionalInt.empty();
            if (minecraft.player != null && (complete || clicks.hasResponse())
                    && MinecraftContainerInteractions.serverCursorEmpty(evidence)) {
                stash = stashBefore.confirmedMovement(counts(evidence, stashedKey), stashedCount, false);
                take = boxBefore.confirmedWithdrawal(counts(evidence, boxKey), 1);
            }
            int stashed = stash.orElse(0);
            int taken = take.orElse(0);
            boolean stashKnown = stashed == stashedCount || complete && stash.isPresent();
            boolean takeKnown = taken == 1 || complete && take.isPresent();
            settle(stashed, taken, stashKnown, takeKnown);
            if (stashed == stashedCount && taken == 1) {
                terminal = TaskModuleResult.succeeded("原供应箱回执已确认空盒交换");
            } else {
                Map<String, Integer> unresolved = new java.util.LinkedHashMap<>();
                if (!stashKnown) unresolved.put(stashedKey, stashedCount - stashed);
                if (!takeKnown) unresolved.merge(boxKey, 1, Math::addExact);
                if (!unresolved.isEmpty()) {
                    terminal = TaskModuleResult.unconfirmed(message, unresolved);
                }
                else if (stashed > 0 || taken > 0) terminal = TaskModuleResult.failed(message + "；交换仅部分成交");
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
