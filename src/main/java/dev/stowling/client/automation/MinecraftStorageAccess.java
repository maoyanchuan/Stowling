package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerClickPlan;
import dev.stowling.automation.ContainerInteractionBatch;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.HopperMenu;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** Navigation, exact component-aware transfers, and acknowledgement at one container. */
final class MinecraftStorageAccess implements MinecraftContainerModule.StorageRequest {
    private final Minecraft minecraft;
    private final TaskExecutionContext context;
    private final ContainerTarget target;
    private MinecraftContainerVisit visit;
    private final Map<String, Integer> remaining;
    private final ContainerTransferReceipt receipt = new ContainerTransferReceipt();
    private ContainerTransferReceipt.Batch receiptBatch;
    private Set<String> requestedBases;
    private Function<List<ItemStack>, Map<String, Integer>> withdrawalPlan;
    private final boolean quickWithdrawal;
    private final boolean withdraw;
    private final boolean inspect;
    private final boolean emptyBoxSupply;
    private final boolean emptyBoxReturn;
    private final MinecraftContainerOpenHand returnHand;
    private final Runnable warehouseConfirmation;
    private final MinecraftStorageSession session;
    private boolean sessionStarted;
    private List<ItemStack> contents = List.of();
    private boolean finalObservation;

    @Override
    public boolean hasFinalObservation() {
        return finalObservation;
    }

    private boolean opened;
    private boolean stop;
    private boolean done;
    private int age;
    private int settle;
    private String pendingKey;
    private MinecraftContainerInteractions.Batch clicks;
    private final Map<String, Integer> pendingMoves = new LinkedHashMap<>();
    private final Map<String, ContainerItemCounts> pendingBefore =
            new LinkedHashMap<>();
    private long pendingStartedAt;
    private boolean rereading;
    private AbstractContainerMenu rereadMenu;
    private StorageTransferBatchConfirmation pendingConfirmation;
    private TaskModuleResult result;

    enum Operation { READ, WITHDRAW, DEPOSIT, EMPTY_BOX_SUPPLY, EMPTY_BOX_RETURN }

    private final MinecraftContainerModule.StorageConfirmation confirmed;

    MinecraftStorageAccess(Minecraft minecraft, TaskExecutionContext context,
            ContainerTarget target, Map<String, Integer> requested, Operation operation,
            Function<List<ItemStack>, Map<String, Integer>> withdrawalPlan,
            MinecraftContainerModule.StorageConfirmation confirmed, Runnable warehouseConfirmation,
            MinecraftStorageSession session) {
        this.confirmed = confirmed;
        this.minecraft = minecraft;
        this.context = context;
        this.target = target;
        emptyBoxReturn = operation == Operation.EMPTY_BOX_RETURN;
        this.returnHand = emptyBoxReturn && !context.workspace().classificationTask()
                ? new MinecraftContainerOpenHand(minecraft) : null;
        this.session = session;
        this.remaining = new LinkedHashMap<>(requested);
        this.requestedBases = itemBases(requested);
        emptyBoxSupply = operation == Operation.EMPTY_BOX_SUPPLY;
        withdraw = emptyBoxSupply || operation == Operation.WITHDRAW;
        inspect = operation == Operation.READ;
        this.withdrawalPlan = withdrawalPlan;
        this.quickWithdrawal = withdrawalPlan != null;
        this.warehouseConfirmation = warehouseConfirmation;
        this.visit = newVisit();
    }

    private MinecraftContainerVisit newVisit() {
        if (context.workspace().classificationTask()) {
            return new MinecraftContainerVisit(minecraft, context.navigation(), target,
                    new MinecraftContainerOpenHand(minecraft, MinecraftContainerOpenHand.Mode.ON_DEMAND),
                    false, session != null && target.standingArea() == null, true);
        }
        return returnHand == null
                ? new MinecraftContainerVisit(minecraft, context.navigation(), target)
                : new MinecraftContainerVisit(minecraft, context.navigation(), target, returnHand);
    }

    @Override
    public List<ItemStack> contents() {
        return contents;
    }

    @Override
    public ContainerTarget target() {
        return target;
    }

    @Override
    public Map<String, Integer> transferred() {
        return receipt.confirmed();
    }

    @Override
    public Map<String, Integer> remaining() {
        return Map.copyOf(remaining);
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (done) {
            return result;
        }
        if (minecraft.player == null || minecraft.gameMode == null || minecraft.level == null) {
            return finish(false, "当前世界不可用，物品归属已保留");
        }
        if (++age > 2400) {
            return finish(false, "容器存取超时");
        }
        if (stop && pendingKey == null) {
            return finish(true, "容器操作已安全停止");
        }
        if (session != null && !sessionStarted) {
            opened = session.begin(target);
            if (opened) visit.adoptDisplayedMenu();
            sessionStarted = true;
        }
        if (!opened) {
            TaskModuleResult access = visit.tick();
            if (access.state() == TaskModuleState.FAILED) {
                TaskModuleResult settled = finish(false, access.message());
                if (access.unreachableTarget() != null && !rereading && settled.unconfirmed().isEmpty()) {
                    result = access;
                }
                return result;
            }
            if (access.state() != TaskModuleState.SUCCEEDED) {
                return access;
            }
            opened = true;
            rereadMenu = rereading ? visit.menu() : null;
            rereading = false;
            age = 0;
        }
        AbstractContainerMenu current = visit.menu();
        boolean lostMenu = current == null;
        boolean serverReread = rereadMenu != null;
        boolean requiredReread = pendingKey != null && !serverReread
                && (warehouseConfirmation != null || pendingConfirmation.requiresServerSnapshot(false));
        if (requiredReread) {
            if (++settle < 2 || !lostMenu && !current.getCarried().isEmpty()) {
                return TaskModuleResult.waiting("等待批量存取同步");
            }
            return reopenForConfirmation();
        }
        if (lostMenu && (pendingKey == null || !serverReread && !clicks.answered())) {
            return finish(false, "容器已关闭，已确认的存取数量已保留");
        }
        AbstractContainerMenu menu = serverReread ? rereadMenu : lostMenu ? clicks.menu : current;
        if (pendingKey != null && (!lostMenu && !serverReread && !clicks.answered() || ++settle < 2)) {
            return TaskModuleResult.waiting("等待批量存取同步");
        }
        if (pendingKey != null) {
            boolean cursorEmpty = MinecraftContainerInteractions.serverCursorEmpty(menu);
            dev.stowling.v2.runtime.TaskTrace.event("WAIT", "storage.confirm",
                    "withdraw=" + withdraw + "; planned=" + pendingMoves
                            + "; before=" + pendingBefore
                            + "; playerNow=" + pendingMoves.keySet().stream().map(key ->
                                    key + "=" + count(menu, true, key)).toList()
                            + "; containerNow=" + pendingMoves.keySet().stream().map(key ->
                                    key + "=" + count(menu, false, key)).toList()
                            + "; pickedUp=" + pendingMoves.keySet().stream().map(key -> key + "="
                                    + (MinecraftInventoryPickups.count(minecraft, key)
                                            - pendingBefore.get(key).pickups())).toList()
                            + "; cursorEmpty=" + cursorEmpty,
                    (System.nanoTime() - pendingStartedAt) / 1_000_000, true);
            boolean confirmed = pendingConfirmation.matches(key -> count(menu, true, key),
                    key -> count(menu, false, key),
                    key -> MinecraftInventoryPickups.count(minecraft, key),
                    cursorEmpty);
            boolean destinationConfirmed = pendingConfirmation.matchesServerContainer(
                    key -> count(menu, false, key), cursorEmpty);
            if (!serverReread && cursorEmpty && !confirmed && !lostMenu
                    && pendingConfirmation.hasContainerProgress(key -> count(menu, false, key))) {
                return reopenForConfirmation();
            }
            Map<String, Integer> accepted = Map.copyOf(pendingMoves);
            boolean sourceSnapshot = emptyBoxReturn && serverReread;
            if (sourceSnapshot || !confirmed && !(serverReread && destinationConfirmed)) {
                var observed = sourceSnapshot
                        ? pendingConfirmation.acceptedServerPlayerSnapshot(
                                key -> count(menu, true, key),
                                key -> MinecraftInventoryPickups.count(minecraft, key),
                                cursorEmpty, serverReread)
                        : pendingConfirmation.acceptedServerSnapshot(
                                key -> count(menu, false, key), cursorEmpty);
                if (observed.isEmpty()) {
                    if (lostMenu) return finish(false, "菜单已失效，本批数量未确认");
                    return TaskModuleResult.waiting(emptyBoxSupply
                            ? "等待确认空潜影盒进入背包" : "等待服务器确认精确存取");
                }
                accepted = observed.orElseThrow();
            }
            boolean partial = !accepted.equals(pendingMoves);
            recordConfirmed(accepted);
            age = 0;
            if (emptyBoxReturn && !lostMenu) {
                contents = MinecraftContainerInteractions.contents(menu);
            }
            if (lostMenu) return finish(false, "菜单已关闭，已记录本批确认数量");
            if (partial) return finish(false, "服务器仅接受本批部分物品，已记账，剩余物品交给下一容器");
            if (stop) {
                return finish(true, "精确存取已确认，可安全停止");
            }
        }
        if (!MinecraftPickupSafety.safe(minecraft.player.getBoundingBox(),
                MinecraftPickupSafety.hazards(minecraft.player, target.position()))) {
            if (!menu.getCarried().isEmpty()) {
                return TaskModuleResult.waiting("等待鼠标物品归位后离开投料范围");
            }
            visit.closeMenu();
            visit = newVisit();
            opened = false;
            return TaskModuleResult.waiting("离开掉落物拾取范围后继续存取");
        }
        contents = MinecraftContainerInteractions.contents(menu);
        if (inspect) return finish(true, "已读取容器内容");
        if (!menu.getCarried().isEmpty()) return TaskModuleResult.waiting("等待存取光标清空");
        if (withdrawalPlan != null) {
            var planned = withdrawalPlan.apply(contents);
            remaining.putAll(planned);
            requestedBases = itemBases(planned);
            withdrawalPlan = null;
        }
        Move candidate = findMove(menu, Map.of());
        if (candidate == null) return finish(true, "容器存取已完成");
        pendingKey = candidate.key();
        rereadMenu = null;
        receiptBatch = receipt.beginBatch();
        clicks = visit.beginBatch();
        pendingStartedAt = System.nanoTime();
        var batch = new ContainerInteractionBatch(pendingKey, true);
        while (candidate != null && batch.accepts(candidate.key(), candidate.clicks())) {
            String key = candidate.key();
            pendingBefore.computeIfAbsent(key, item -> new ContainerItemCounts(
                    count(menu, true, item), count(menu, false, item),
                    MinecraftInventoryPickups.count(minecraft, item)));
            pendingMoves.merge(key, candidate.amount(), Math::addExact);
            if (candidate.destination() == -1) {
                clicks.click(candidate.source(), 0,
                        ContainerInput.QUICK_MOVE);
            } else {
                clicks.moveExact(candidate.source(),
                        candidate.destination(), candidate.amount());
            }
            batch.record(candidate.amount(), candidate.clicks());
            candidate = findMove(menu, pendingMoves);
        }
        pendingConfirmation = new StorageTransferBatchConfirmation(pendingBefore, pendingMoves,
                withdraw, emptyBoxSupply, emptyBoxReturn, context.workspace().classificationTask());
        settle = 0;
        return TaskModuleResult.waiting("正在批量" + (withdraw ? "取出" : "存入"));
    }

    private void recordConfirmed(Map<String, Integer> accepted) {
        var booked = receiptBatch.settle(accepted);
        if (!booked.isEmpty()) confirmed.accept(withdraw, receipt.confirmed());
        booked.forEach((key, amount) -> remaining.compute(key,
                (ignored, value) -> Math.max(0, value - amount)));
        pendingKey = null;
        pendingMoves.clear();
        pendingBefore.clear();
        if (warehouseConfirmation != null && !booked.isEmpty()) warehouseConfirmation.run();
    }

    private TaskModuleResult reopenForConfirmation() {
        dev.stowling.v2.runtime.TaskTrace.event("RESYNC", "storage.reopen",
                "读取服务器快照确认容器存取; items=" + pendingMoves, 0, false);
        visit.closeMenu();
        visit = newVisit();
        opened = false;
        rereading = true;
        settle = 0;
        age = 0;
        return TaskModuleResult.waiting("立即读取原容器服务器快照，核对整批存取");
    }

    private Move findMove(AbstractContainerMenu menu, Map<String, Integer> planned) {
        var destinations = slots(menu, withdraw);
        boolean quick = (!withdraw || quickWithdrawal) && (menu instanceof ChestMenu
                || menu instanceof ShulkerBoxMenu || menu instanceof HopperMenu);
        for (int source : slots(menu, !withdraw)) {
            Slot from = menu.getSlot(source);
            ItemStack stack = from.getItem();
            if (stack.isEmpty() || !requestedBases.contains(MinecraftItemIdentity.base(stack))
                    || !from.mayPickup(minecraft.player)) continue;
            String key = MinecraftItemIdentity.key(stack);
            int wanted = remaining.getOrDefault(key, 0);
            if (!withdraw) {
                wanted = Math.min(wanted, context.workspace().managedItems().getOrDefault(key, 0));
            }
            wanted -= planned.getOrDefault(key, 0);
            if (wanted <= 0) continue;
            if (quick && DepositTransferPlan.canQuickMove(wanted, stack.getCount(),
                    destinations.stream().map(menu::getSlot)
                            .mapToInt(slot -> MinecraftContainerInteractions.capacity(slot, stack)).sum())) {
                return new Move(source, -1, key, stack.getCount(), 1);
            }
            for (int destination : destinations) {
                Slot slot = menu.getSlot(destination);
                int amount = Math.min(Math.min(wanted, stack.getCount()), MinecraftContainerInteractions.capacity(slot, stack));
                if (amount > 0) {
                    int clicks = ContainerClickPlan.exact(stack.getCount(), amount).size();
                    return new Move(source, destination, key, amount, clicks);
                }
            }
        }
        return null;
    }

    private static Set<String> itemBases(Map<String, Integer> requested) {
        return requested.keySet().stream().map(ItemIdentity::base)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private record Move(int source, int destination, String key, int amount, int clicks) {
    }

    private TaskModuleResult finish(boolean success, String message) {
        done = true;
        var finalMenu = visit.menu();
        if (opened && finalMenu != null && MinecraftContainerInteractions.ready(finalMenu)
                && (pendingKey == null || clicks.answered() && clicks.menu == finalMenu)) {
            contents = MinecraftContainerInteractions.serverContents(finalMenu);
            finalObservation = true;
        }
        boolean retain = session != null && success && !stop && visit.menu() != null
                && session.retain(target);
        if (retain) {
            visit.handOffMenu();
        } else {
            visit.cancelNavigation();
            if (session != null) session.close();
        }
        if (!retain && minecraft.player != null
                && minecraft.player.containerMenu.getCarried().isEmpty()) {
            dev.stowling.v2.runtime.TaskTrace.event("CALL", "game.closeContainer",
                    "target=" + target.position() + "; success=" + success, 0, false);
            visit.closeMenu();
        }
        if (!success && pendingKey != null) {
            Map<String, Integer> unresolved = Map.copyOf(pendingMoves);
            if (clicks.hasResponse() && minecraft.player != null && minecraft.level != null) {
                var original = clicks.menu;
                var settlement = pendingConfirmation.interrupted(key -> new ContainerItemCounts(
                        count(original, true, key), count(original, false, key),
                        MinecraftInventoryPickups.count(minecraft, key)),
                        MinecraftContainerInteractions.serverCursorEmpty(original), clicks.answered());
                unresolved = settlement.unconfirmed();
                recordConfirmed(settlement.accepted());
            }
            result = unresolved.isEmpty() ? TaskModuleResult.failed(message)
                    : TaskModuleResult.unconfirmed(message, unresolved);
        } else {
            result = success ? TaskModuleResult.succeeded(message) : TaskModuleResult.failed(message);
        }
        return result;
    }

    @Override
    public void requestStop() {
        stop = true;
    }

    @Override
    public boolean safeToStop() {
        var menu = visit.menu();
        return done || pendingKey == null && (menu == null || menu.getCarried().isEmpty());
    }

    @Override
    public void cancel() {
        requestStop();
        if (!emptyBoxReturn || safeToStop()) visit.cancelNavigation();
        if (safeToStop() && minecraft.player != null) {
            visit.closeMenu();
        }
    }

    private static List<Integer> slots(AbstractContainerMenu menu, boolean player) {
        return MinecraftContainerInteractions.transferSlots(menu, player);
    }

    private static int count(AbstractContainerMenu menu, boolean player, String key) {
        return MinecraftContainerInteractions.serverCount(menu, slots(menu, player), key);
    }

}
