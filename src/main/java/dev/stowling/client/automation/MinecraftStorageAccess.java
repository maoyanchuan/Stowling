package dev.stowling.client.automation;

import dev.stowling.v2.runtime.modules.ContainerInteractionReceipt;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerClickPlan;
import dev.stowling.automation.ContainerInteractionBatch;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.WithdrawalPlacement;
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

/** In-place, exact component-aware transfers, and acknowledgement at one container. */
final class MinecraftStorageAccess implements MinecraftContainerModule.StorageRequest {
    private final Minecraft minecraft;
    private final CountedWithdrawalSlots counted;
    private final ContainerInteraction direct;
    private final TaskExecutionContext context;
    private final ContainerTarget target;
    private MinecraftContainerVisit visit;
    private final Map<String, Integer> remaining;
    private final ContainerTransferReceipt receipt = new ContainerTransferReceipt();
    private ContainerTransferReceipt.Batch receiptBatch;
    private Set<String> requestedBases;
    private Function<List<ItemStack>, Map<String, Integer>> withdrawalPlan;
    private final WithdrawalPlacement placement;
    private final boolean withdraw;
    private final boolean inspect;
    private final boolean emptyBoxSupply;
    private final boolean emptyBoxReturn;
    private final Runnable warehouseConfirmation;
    private final MinecraftStorageSession session;
    private boolean sessionStarted;
    private List<ItemStack> contents = List.of();
    private boolean finalObservation;

    @Override
    public boolean hasFinalObservation() {
        return finalObservation;
    }

    private boolean ordered;
    private MinecraftContainerRearrangement layout;

    @Override
    public void useTargetLayout() {
        ordered = !withdraw && !inspect && target.storagePolicy().ordered();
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

    enum Operation {
        READ(null), WITHDRAW(WithdrawalPlacement.CARGO), WITHDRAW_HOTBAR_FIRST(WithdrawalPlacement.HOTBAR_FIRST),
        DEPOSIT(null), EMPTY_BOX_SUPPLY(WithdrawalPlacement.HOTBAR_FIRST), EMPTY_BOX_RETURN(null);

        final WithdrawalPlacement placement;

        Operation(WithdrawalPlacement placement) {
            this.placement = placement;
        }

        static Operation withdraw(WithdrawalPlacement placement) {
            return switch (placement) {
                case CARGO -> WITHDRAW;
                case HOTBAR_FIRST -> WITHDRAW_HOTBAR_FIRST;
            };
        }
    }

    private final MinecraftContainerModule.StorageConfirmation confirmed;

    MinecraftStorageAccess(Minecraft minecraft, TaskExecutionContext context,
            ContainerTarget target, Map<String, Integer> requested, Operation operation,
            Function<List<ItemStack>, Map<String, Integer>> withdrawalPlan,
            MinecraftContainerModule.StorageConfirmation confirmed, Runnable warehouseConfirmation,
            MinecraftStorageSession session, CountedWithdrawalSlots counted,
            ContainerInteraction direct) {
        this.direct = direct;
        this.counted = counted;
        this.confirmed = confirmed;
        this.minecraft = minecraft;
        this.context = context;
        this.target = target;
        emptyBoxReturn = operation == Operation.EMPTY_BOX_RETURN;
        this.session = session;
        this.remaining = new LinkedHashMap<>(requested);
        this.requestedBases = itemBases(requested);
        emptyBoxSupply = operation == Operation.EMPTY_BOX_SUPPLY;
        this.placement = operation.placement;
        withdraw = placement != null;
        inspect = operation == Operation.READ;
        this.withdrawalPlan = withdrawalPlan;
        this.warehouseConfirmation = warehouseConfirmation;
        this.visit = new MinecraftContainerVisit(minecraft, target);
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
        if (stop && layout == null && pendingKey == null && (counted == null && direct == null || opened || !visit.requestedOpen())) {
            return finish(direct == null, "容器操作已安全停止");
        }
        if (session != null && !sessionStarted) {
            String retainedType = session.begin(target);
            opened = retainedType != null;
            if (opened) visit.adoptDisplayedMenu(MinecraftVisitMenu.forClient(minecraft), retainedType);
            sessionStarted = true;
        }
        if (!opened) {
            TaskModuleResult access = visit.tick();
            if (access.state() == TaskModuleState.FAILED) {
                TaskModuleResult settled = finish(false, access.message());
                if (access.unreachableTarget() != null && !rereading && settled.unconfirmed().isEmpty()) {
                    result = new TaskModuleResult(settled.state(), settled.message(), settled.unconfirmed(),
                            access.unreachableTarget(), settled.containerReceipt());
                }
                return result;
            }
            if (access.state() != TaskModuleState.SUCCEEDED) {
                return access;
            }
            opened = true;
            if (direct != null && stop && pendingKey == null) return finish(false, "已取消容器交互");
            if (counted != null && stop && pendingKey == null) return finish(true, "开箱后已停止取出");
            rereadMenu = rereading ? visit.menu() : null;
            rereading = false;
            age = 0;
        }
        if (layout != null) {
            var step = advanceLayout();
            if (step != null) return step;
        }
        AbstractContainerMenu current = visit.menu();
        boolean lostMenu = current == null;
        boolean serverReread = rereadMenu != null;
        boolean requiredReread = pendingKey != null && counted == null && !serverReread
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
        if (pendingKey != null && direct != null) {
            var settlement = interruptedBatch(menu, clicks.answered());
            boolean complete = settlement.accepted().equals(pendingMoves);
            recordConfirmed(settlement.accepted());
            age = 0;
            if (!settlement.unconfirmed().isEmpty()) {
                return finish(false, "箱内与背包的变化无法核对", settlement.unconfirmed());
            }
            if (!complete) return finish(false, "服务器只接受了部分搬运");
            if (lostMenu) return finish(false, "容器已关闭");
            if (stop) return finish(false, "已确认当前批次并停止");
        }
        if (pendingKey != null && counted != null) {
            String key = pendingKey;
            int sent = pendingMoves.get(key);
            var settlement = countedSettlement(menu);
            recordConfirmed(settlement.accepted());
            age = 0;
            if (!settlement.unconfirmed().isEmpty()) {
                return finish(false, "取出数量与目标背包格无法完全核对", settlement.unconfirmed());
            }
            if (settlement.accepted().isEmpty()) return finish(false, "服务器未确认取入目标背包格");
            if (settlement.accepted().get(key) < sent) {
                return finish(false, "服务器仅接受部分取出，已记录实际数量");
            }
            if (lostMenu) return finish(false, "菜单已关闭，已记录本批确认数量");
            if (stop) return finish(true, "已结算当前批次并停止取出");
            if (remaining.get(counted.request.itemId()) == 0) {
                return finish(true, "已取出 " + counted.request.count() + "，剩余 0");
            }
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
            if (partial) dev.stowling.v2.runtime.TaskTrace.event("CAUSE", "container.partial",
                    "目标=" + target.position() + "，本批计划=" + pendingMoves + "，实际确认=" + accepted
                            + "，是否重读=" + serverReread + "，鼠标为空=" + cursorEmpty, 0, false);
            recordConfirmed(accepted);
            age = 0;
            if (emptyBoxReturn && !lostMenu) {
                contents = MinecraftContainerInteractions.contents(menu);
            }
            if (lostMenu) return finish(false, "菜单已关闭，已记录本批确认数量");
            if (partial) return finish(false, "服务器仅确认了本批部分物品");
            if (stop) {
                return finish(true, "精确存取已确认，可安全停止");
            }
        }
        if (direct == null && !MinecraftPickupSafety.safe(minecraft.player.getBoundingBox(),
                MinecraftPickupSafety.hazards(minecraft.player, target.position()))) {
            return finish(false, "当前位置有掉落物，存取已停止");
        }
        contents = MinecraftContainerInteractions.contents(menu);
        if (inspect) return finish(true, direct == null ? "已读取容器内容" : "已打开容器");
        if (!menu.getCarried().isEmpty()) return TaskModuleResult.waiting("等待存取光标清空");
        if (withdrawalPlan != null) {
            var planned = withdrawalPlan.apply(contents);
            remaining.putAll(planned);
            requestedBases = itemBases(planned);
            withdrawalPlan = null;
        }
        if (ordered && menu instanceof ChestMenu) {
            if (stop) return finish(true, "已确认箱内移动并停止");
            var limits = new LinkedHashMap<String, Integer>();
            for (int index : slots(menu, true)) {
                var stack = menu.getSlot(index).getItem();
                if (!stack.isEmpty() && requestedBases.contains(MinecraftItemIdentity.base(stack))) {
                    limits.put(MinecraftItemIdentity.key(stack), stack.getMaxStackSize());
                }
            }
            var incoming = new LinkedHashMap<>(remaining);
            incoming.keySet().retainAll(limits.keySet());
            layout = new MinecraftContainerRearrangement(minecraft, visit,
                    slots -> ContainerLayout.next(slots, target.storagePolicy(), incoming, limits));
            var step = advanceLayout();
            if (step != null) return step;
            contents = MinecraftContainerInteractions.contents(menu);
        }
        Move candidate = findMove(menu, Map.of());
        if (candidate == null) {
            if (direct != null && remaining.get(direct.itemId()) > 0) {
                boolean available = slots(menu, !withdraw).stream().map(menu::getSlot)
                        .anyMatch(slot -> slot.mayPickup(minecraft.player) && !slot.getItem().isEmpty()
                                && MinecraftItemIdentity.base(slot.getItem()).equals(direct.itemId()));
                return finish(false, available ? "目标没有可用空间" : "可搬运的物品不足");
            }
            if (counted == null) return finish(true, "容器存取已完成");
            int missing = remaining.get(counted.request.itemId());
            String reason = contents.stream().anyMatch(counted::matches)
                    ? "没有可用的搬运槽位" : "指定容器中可取的物品已用尽";
            int moved = counted.request.count() - missing;
            return finish(moved > 0, "已取出 " + moved + "，剩余 " + missing + "，" + reason);
        }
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
            if (counted != null) {
                counted.begin(menu, candidate.destination(), key);
            }
            if (candidate.destination() == -1) {
                clicks.click(candidate.source(), 0,
                        ContainerInput.QUICK_MOVE);
            } else {
                clicks.moveExact(candidate.source(),
                        candidate.destination(), candidate.amount());
            }
            batch.record(candidate.amount(), candidate.clicks());
            // A counted receipt ties each acknowledged amount to one actual inventory slot.
            if (counted != null) break;
            candidate = findMove(menu, pendingMoves);
        }
        if (counted == null) {
            pendingConfirmation = new StorageTransferBatchConfirmation(pendingBefore, pendingMoves,
                    withdraw, emptyBoxSupply, emptyBoxReturn);
        }
        settle = 0;
        return TaskModuleResult.waiting("正在批量" + (withdraw ? "取出" : "存入"));
    }

    private TaskModuleResult advanceLayout() {
        if (stop) layout.requestStop();
        var step = layout.tick();
        if (step.state() == TaskModuleState.WAITING || step.state() == TaskModuleState.RUNNING) {
            return step;
        }
        layout = null;
        if (step.state() != TaskModuleState.SUCCEEDED) {
            return finish(false, step.message(), step.unconfirmed());
        }
        return null;
    }

    private void recordConfirmed(Map<String, Integer> accepted) {
        var booked = receiptBatch.settle(accepted);
        if (!booked.isEmpty()) {
            if (confirmed != null) confirmed.accept(withdraw, receipt.confirmed());
            if (counted != null) counted.confirmSlot();
        }
        booked.forEach((key, amount) -> remaining.compute(requestKey(key),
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
        visit = visit.reopen();
        opened = false;
        rereading = true;
        settle = 0;
        age = 0;
        return TaskModuleResult.waiting("立即读取原容器服务器快照，核对整批存取");
    }

    private String requestKey(String exactKey) {
        if (direct != null) return direct.itemId();
        return counted == null ? exactKey : counted.request.itemId();
    }

    private Move findMove(AbstractContainerMenu menu, Map<String, Integer> planned) {
        var destinations = withdraw ? List.<Integer>of() : slots(menu, false);
        boolean bySlot = ordered && menu instanceof ChestMenu;
        boolean quick = !withdraw && !bySlot && (menu instanceof ChestMenu
                || menu instanceof ShulkerBoxMenu || menu instanceof HopperMenu);
        for (int source : slots(menu, !withdraw)) {
            Slot from = menu.getSlot(source);
            ItemStack stack = from.getItem();
            if (stack.isEmpty() || !from.mayPickup(minecraft.player)) continue;
            boolean matches = counted == null ? requestedBases.contains(MinecraftItemIdentity.base(stack))
                    : counted.matches(stack);
            if (!matches) continue;
            String key = MinecraftItemIdentity.key(stack);
            int wanted = remaining.getOrDefault(requestKey(key), 0);
            if (!withdraw && direct == null) {
                wanted = Math.min(wanted, context.workspace().managedItems().getOrDefault(key, 0));
            }
            wanted -= direct == null ? planned.getOrDefault(key, 0)
                    : planned.values().stream().mapToInt(Integer::intValue).sum();
            if (wanted <= 0) continue;
            if (withdraw) {
                var plan = MinecraftContainerInteractions.planWithdrawal(menu, minecraft.player.getInventory(),
                        stack, wanted, placement);
                if (plan.isEmpty()) continue;
                var to = plan.getFirst();
                return new Move(source, to.menuSlot(), key, to.amount(),
                        ContainerClickPlan.exact(stack.getCount(), to.amount()).size());
            }
            if (quick && DepositTransferPlan.canQuickMove(wanted, stack.getCount(),
                    destinations.stream().map(menu::getSlot)
                            .mapToInt(slot -> MinecraftContainerInteractions.capacity(slot, stack)).sum())) {
                return new Move(source, -1, key, stack.getCount(), 1);
            }
            var choices = bySlot ? ContainerLayout.destinations(MinecraftContainerInteractions.contents(menu),
                    target.storagePolicy(), stack).stream().map(destinations::get).toList() : destinations;
            for (int destination : choices) {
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

    private StorageTransferBatchConfirmation.Interrupted countedSettlement(AbstractContainerMenu menu) {
        var now = new ContainerItemCounts(count(menu, true, pendingKey), count(menu, false, pendingKey),
                MinecraftInventoryPickups.count(minecraft, pendingKey));
        return counted.settlement(menu, pendingKey, pendingMoves.get(pendingKey), pendingBefore.get(pendingKey),
                now, clicks.answered());
    }

    private StorageTransferBatchConfirmation.Interrupted interruptedBatch(AbstractContainerMenu menu, boolean finalReply) {
        return pendingConfirmation.interrupted(key -> new ContainerItemCounts(
                count(menu, true, key), count(menu, false, key), MinecraftInventoryPickups.count(minecraft, key)),
                MinecraftContainerInteractions.serverCursorEmpty(menu), finalReply);
    }

    private TaskModuleResult finish(boolean success, String message) {
        return finish(success, message, Map.of());
    }

    private TaskModuleResult finish(boolean success, String message, Map<String, Integer> unresolved) {
        if (layout != null && !layout.unsettled().isEmpty()) {
            unresolved = layout.unsettled();
            success = false;
        }
        done = true;
        var finalMenu = visit.menu();
        if (opened && finalMenu != null && MinecraftContainerInteractions.ready(finalMenu)
                && (pendingKey == null || clicks.answered() && clicks.menu == finalMenu)) {
            contents = MinecraftContainerInteractions.serverContents(finalMenu);
            finalObservation = true;
        }
        boolean retain = success && !stop && visit.menu() != null && (direct != null && inspect
                || session != null && session.retain(target, visit.expectedBlockType()));
        if (retain) {
            visit.handOffMenu();
        } else if (session != null) {
            session.close();
        }
        if (!retain && minecraft.player != null
                && (!ordered || finalMenu == null || !MinecraftContainerInteractions.ready(finalMenu)
                        || MinecraftContainerInteractions.serverCursorEmpty(finalMenu))
                && minecraft.player.containerMenu.getCarried().isEmpty()) {
            dev.stowling.v2.runtime.TaskTrace.event("CALL", "game.closeContainer",
                    "target=" + target.position() + "; success=" + success, 0, false);
            visit.closeMenu();
        }
        if (!success && pendingKey != null) {
            unresolved = Map.copyOf(pendingMoves);
            if (clicks.hasResponse() && minecraft.player != null && minecraft.level != null) {
                var original = clicks.menu;
                var settlement = counted != null ? countedSettlement(original)
                        : interruptedBatch(original, clicks.answered());
                unresolved = settlement.unconfirmed();
                recordConfirmed(settlement.accepted());
            }
        }
        result = success ? TaskModuleResult.succeeded(message)
                : unresolved.isEmpty() ? TaskModuleResult.failed(message) : TaskModuleResult.unconfirmed(message, unresolved);
        if (direct != null) {
            var actual = new ContainerInteractionReceipt(
                    direct, target, receipt.confirmed(), unresolved);
            result = actual.finish(result);
        }
        if (counted != null) {
            counted.finish(receipt.confirmed(), remaining.get(counted.request.itemId()), unresolved);
        }
        if (dev.stowling.v2.runtime.TaskTrace.active()) {
            dev.stowling.v2.runtime.TaskTrace.event(result.state() == TaskModuleState.FAILED ? "CAUSE" : "RESULT",
                    "container.receipt", result.message() + "，目标=" + target.position()
                            + "，操作=" + (inspect ? "查看" : withdraw ? "取出" : "存入")
                            + "，已确认=" + receipt.confirmed() + "，未确认=" + unresolved
                            + "，待处理清单=" + remaining + "，有最终读数=" + finalObservation, 0, false);
        }
        return result;
    }

    @Override
    public void requestStop() {
        if (counted == null || counted.request.stopAfterBatch() || !visit.requestedOpen()) stop = true;
    }

    @Override
    public boolean safeToStop() {
        if (counted != null || direct != null) return done;
        var menu = visit.menu();
        return done || layout == null && pendingKey == null && (menu == null || menu.getCarried().isEmpty());
    }

    @Override
    public void cancel() {
        if (counted != null || direct != null) {
            if (!minecraft.isSameThread()) {
                minecraft.execute(this::cancel);
            } else if (!done) {
                finish(false, direct == null ? "已取消定量取出" : "已取消容器交互");
                if (direct != null) context.workspace().recordContainerReceipt(result.containerReceipt());
            }
            return;
        }
        requestStop();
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
