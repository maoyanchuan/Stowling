package dev.stowling.client.automation;

import dev.stowling.automation.ContainerClickPlan;
import dev.stowling.automation.ContainerInteractionBatch;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.NavigationPort;
import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.v2.runtime.TaskTrace;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

final class MinecraftContainerTransferPort
        implements ContainerTransferPort {
    private static final Duration TRANSFER_TIMEOUT = Duration.ofSeconds(8);
    private static final int CURSOR_PRIMARY = 0;

    private final Minecraft minecraft;
    private final ClientActionScheduler scheduler;
    private final NavigationPort navigation;
    private final MinecraftContainerOpenHand.Mode handMode;
    private ActiveDeposit active;
    private MinecraftContainerVisit retainedVisit;

    public MinecraftContainerTransferPort(
            Minecraft minecraft,
            ClientActionScheduler scheduler,
            NavigationPort navigation
    ) {
        this(minecraft, scheduler, navigation, MinecraftContainerOpenHand.Mode.TEMPORARY);
    }

    private MinecraftContainerTransferPort(Minecraft minecraft, ClientActionScheduler scheduler,
            NavigationPort navigation, MinecraftContainerOpenHand.Mode handMode) {
        this.minecraft = Objects.requireNonNull(minecraft, "minecraft");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.handMode = handMode;
    }

    @Override
    public ContainerTransferPort withOnDemandHand() {
        return new MinecraftContainerTransferPort(minecraft, scheduler, navigation, MinecraftContainerOpenHand.Mode.ON_DEMAND);
    }

    @Override
    public ContainerTransferResult startDeposit(
            ContainerTarget target,
            Map<String, Integer> items
    ) {
        return startDeposit(target, items, false);
    }

    @Override
    public ContainerTransferResult startDeposit(
            ContainerTarget target,
            Map<String, Integer> items,
            boolean tightApproach
    ) {
        return startDeposit(target, items, tightApproach, false);
    }

    @Override
    public ContainerTransferResult startDeposit(ContainerTarget target, Map<String, Integer> items,
            boolean tightApproach, boolean allowFullInventoryOpenFallback) {
        return startDeposit(ActiveDeposit.ordinary(target, items, tightApproach, allowFullInventoryOpenFallback));
    }

    @Override
    public ContainerTransferResult startCollectedCacheDeposit(ContainerTarget target,
            Map<String, Integer> items) {
        return startCollectedCacheDeposit(target, items, false);
    }

    @Override
    public ContainerTransferResult startCollectedCacheDeposit(ContainerTarget target,
            Map<String, Integer> items, boolean allowFullInventoryOpenFallback) {
        return startDeposit(ActiveDeposit.collectedCache(target, items, allowFullInventoryOpenFallback));
    }

    @Override
    public ContainerTransferResult startPickupCacheDeposit(ContainerTarget target,
            Map<String, Integer> items) {
        return startPickupCacheDeposit(target, items, false);
    }

    @Override
    public ContainerTransferResult startPickupCacheDeposit(ContainerTarget target,
            Map<String, Integer> items, boolean reselectOpenHand) {
        return startDeposit(ActiveDeposit.pickupCache(target, items, reselectOpenHand));
    }

    @Override
    public boolean isPickupCacheFull(ContainerTarget target) {
        if (!scheduler.isClientThread() || active != null || retainedVisit == null
                || !retainedVisit.targets(target)) return false;
        var menu = retainedVisit.menu();
        if (menu == null) return false;
        List<Integer> slots = containerSlots(menu);
        for (int index : slots) {
            Slot slot = menu.getSlot(index);
            ItemStack stack = slot.getItem();
            if (stack.isEmpty() || stack.getCount() < slot.getMaxStackSize(stack)) return false;
        }
        return !slots.isEmpty();
    }

    private ContainerTransferResult startDeposit(ActiveDeposit deposit) {
        Map<String, Integer> remaining = deposit.remaining;
        if (!scheduler.isClientThread()) {
            return ContainerTransferResult.failed(
                    "容器存入必须在客户端线程执行",
                    remaining
            );
        }
        if (remaining.isEmpty()) {
            return ContainerTransferResult.succeeded("没有需要存入的物品", Map.of());
        }
        if (active != null) {
            return ContainerTransferResult.failed(
                    "已有容器存入操作正在进行",
                    remaining
            );
        }
        active = deposit;
        active.handMode = handMode;
        if (active.keepOpen && retainedVisit != null && retainedVisit.targets(active.target)
                && retainedVisit.menu() != null) {
            active.visit = retainedVisit;
            retainedVisit = null;
            active.phase = Phase.READY;
            active.deadline = Instant.now().plus(TRANSFER_TIMEOUT);
            return pollReady();
        }
        releaseRetained();
        active.visit = active.newVisit(minecraft, navigation, new MinecraftContainerOpenHand.ClientHand(minecraft, minecraft.player));
        return ContainerTransferResult.pending("正在打开容器", remaining);
    }

    @Override
    public ContainerTransferResult pollDeposit() {
        if (!scheduler.isClientThread()) {
            return ContainerTransferResult.failed(
                    "容器存入必须在客户端线程执行",
                    remaining()
            );
        }
        if (active == null) {
            return ContainerTransferResult.failed(
                    "当前没有容器存入操作",
                    Map.of()
            );
        }
        if (active.phase != Phase.OPENING && active.phase != Phase.RESYNCHRONIZING
                && Instant.now().isAfter(active.deadline)) {
            return timeout();
        }
        return switch (active.phase) {
            case OPENING -> pollOpening();
            case READY -> pollReady();
            case CONFIRMING -> pollConfirmation();
            case ROLLBACK -> pollRollback();
            case RESYNCHRONIZING -> pollResynchronization();
        };
    }

    @Override
    public boolean cancelApproach() {
        if (active.phase != Phase.OPENING || active.visit.requestedOpen()) return false;
        cancelDeposit();
        return true;
    }

    @Override
    public void cancelDeposit() {
        if (!scheduler.isClientThread()) {
            scheduler.execute(this::cancelDeposit);
            return;
        }
        if (active == null) {
            closeContainer();
            return;
        }
        active.cancelled = true;
        active.visit.cancelNavigation();
        AbstractContainerMenu menu = active.visit.menu();
        if (menu != null && (active.batch == null || active.clicks.answered())) {
            restoreCarried(menu);
            if (!menu.getCarried().isEmpty()) {
                beginRollback("容器存入已取消");
                return;
            }
        }
        if (active.batch != null) {
            if (active.phase == Phase.RESYNCHRONIZING) return;
            active.phase = Phase.ROLLBACK;
            active.rollbackMessage = "容器存入已取消";
            return;
        }
        closeContainer();
        active = null;
    }

    private ContainerTransferResult pollOpening() {
        TaskModuleResult result = active.visit.tick();
        if (result.state() == TaskModuleState.FAILED) {
            active.unreachableTarget = result.unreachableTarget();
            return finishFailure(result.message());
        }
        if (result.state() != TaskModuleState.SUCCEEDED) {
            return ContainerTransferResult.pending(result.message(), remaining());
        }
        active.phase = Phase.READY;
        active.deadline = Instant.now().plus(TRANSFER_TIMEOUT);
        return pollReady();
    }

    private ContainerTransferResult pollReady() {
        AbstractContainerMenu menu = active.visit.menu();
        if (menu == null) {
            return fail("容器在存入前关闭");
        }
        if (!menu.getCarried().isEmpty()) {
            return ContainerTransferResult.pending(
                    "等待容器光标清空",
                    remaining()
            );
        }
        TransferCandidate candidate = findCandidate(menu, active.remaining);
        if (candidate == null) {
            if (hasRequestedStack(menu, active.remaining)) {
                return succeed("当前容器容量不足，仍有物品待存入");
            }
            return fail("当前容器没有可安全转移的物品");
        }

        active.phase = Phase.CONFIRMING;
        active.beginBatch();
        active.clicks = active.visit.beginBatch();
        active.deadline = Instant.now().plus(TRANSFER_TIMEOUT);
        active.pendingStartedAt = System.nanoTime();
        var budget = new ContainerInteractionBatch(candidate.itemId(), true);
        var before = inventoryCounts(menu);
        Set<Integer> sources = new LinkedHashSet<>();
        Map<String, Integer> request = new LinkedHashMap<>(active.remaining);
        while (candidate != null) {
            int clicks = active.keepOpen || candidate.plan().usesQuickMove() ? 1
                    : ContainerClickPlan.exact(menu.getSlot(candidate.slot()).getItem().getCount(),
                            candidate.plan().moveCount()).size();
            String key = candidate.itemId();
            if (!budget.accepts(key, clicks)) break;
            active.sourceSlot = candidate.slot();
            int moved = candidate.plan().moveCount();
            if (active.keepOpen && moved > request.getOrDefault(key, 0)) {
                active.remaining.merge(key, moved - request.getOrDefault(key, 0), Math::addExact);
            }
            active.batch.record(key, moved, before);
            if (active.keepOpen || candidate.plan().usesQuickMove()) {
                active.clicks.click(candidate.slot(), CURSOR_PRIMARY, ContainerInput.QUICK_MOVE);
            } else {
                splitDeposit(candidate.slot(), candidate.plan());
            }
            budget.record(moved, clicks);
            if (!menu.getCarried().isEmpty()) return beginRollback("无法安全完成批量存入");
            decrement(request, key, moved);
            if (active.keepOpen) sources.add(candidate.slot());
            candidate = findCandidate(menu, request, sources);
        }
        return ContainerTransferResult.pending(
                "等待服务器确认存入",
                remaining()
        );
    }

    private ContainerTransferResult confirmPickupBatch(AbstractContainerMenu menu) {
        if (!active.clicks.answered()) {
            return ContainerTransferResult.pending("原地等待服务器处理本批存入", remaining());
        }
        var counts = MinecraftContainerInteractions.serverCounts(menu, containerSlots(menu));
        try {
            active.batch.observeDestination(key -> counts.getOrDefault(key, 0));
        } catch (IllegalStateException failure) {
            return finishFailure(failure.getMessage());
        }
        if (!menu.getCarried().isEmpty()) return beginRollback("服务器确认后鼠标仍有物品");
        if (active.batch.accepted().isEmpty()) {
            return Instant.now().isAfter(active.deadline) ? finishFailure("服务器未接受本批存入")
                    : ContainerTransferResult.pending("等待服务器确认本批存入", remaining());
        }
        active.applyConfirmed();
        return active.phase == Phase.ROLLBACK ? finishFailure(active.rollbackMessage)
                : succeed("本批实际存入已由服务器确认，继续核对背包");
    }

    private ContainerTransferResult pollConfirmation() {
        AbstractContainerMenu menu = active.visit.menu();
        if (menu == null) {
            return awaitResolution("容器已关闭，等待恢复后确认在途物品");
        }
        if (active.keepOpen) return confirmPickupBatch(menu);
        if (active.clicks.answered() && !menu.getCarried().isEmpty()) {
            restoreCarried(menu);
            if (!menu.getCarried().isEmpty()) {
                return beginRollback("服务器未完成拆分归还");
            }
        }
        if (active.clicks.answered() && observeBatch(menu, DepositBatchConfirmation.Mode.LIVE)) {
            return beginResynchronization("箱子数量与拾取回执不一致，立即读取服务器快照");
        }
        if (active.batch.settled()) {
            return settleConfirmed("服务器没有确认到物品转出，尝试其他缓存");
        }
        if (!active.avoidPickups && active.batch.stalled(
                Duration.ofNanos(System.nanoTime() - active.pendingStartedAt))) {
            return beginResynchronization("原地存入确认停滞，保持原站位规则重新核对");
        }
        return ContainerTransferResult.pending(
                "等待服务器确认实际存入数量",
                remaining()
        );
    }

    private ContainerTransferResult pollRollback() {
        AbstractContainerMenu menu = active.visit.menu();
        if (menu == null) {
            return awaitResolution("容器已关闭，等待恢复后确认在途物品");
        }
        if (active.batch != null && !active.clicks.answered() && !Instant.now().isAfter(active.deadline)) {
            return ContainerTransferResult.pending("等待在途存入完成后归还光标", remaining());
        }
        if (!restoreCarried(menu)) {
            return rollbackPending();
        }
        return reconcileBeforeFailure(menu, active.rollbackMessage);
    }

    private ContainerTransferResult timeout() {
        TaskTrace.event("TIMEOUT", "deposit.deadline", "phase=" + active.phase
                + "; remaining=" + active.remaining, 0, false);
        AbstractContainerMenu menu = active.visit.menu();
        if (menu == null) {
            if (active.batch != null || active.phase == Phase.ROLLBACK) {
                return awaitResolution("容器已关闭，等待恢复后确认在途物品");
            }
            return finishFailure("容器操作超时");
        }
        if (!menu.getCarried().isEmpty()) {
            if (active.phase != Phase.ROLLBACK) {
                active.phase = Phase.ROLLBACK;
                active.rollbackMessage = "容器操作超时";
            }
            return pollRollback();
        }
        String message = active.phase == Phase.ROLLBACK
                ? active.rollbackMessage
                : "容器操作超时";
        return reconcileBeforeFailure(menu, message);
    }

    private void splitDeposit(
            int sourceSlot,
            DepositTransferPlan plan
    ) {
        for (DepositTransferPlan.Placement placement : plan.placements()) {
            active.clicks.moveExact(sourceSlot,
                    placement.slot(), placement.count());
        }
    }

    private boolean restoreCarried(AbstractContainerMenu menu) {
        int attempts = menu.slots.size() + 1;
        while (!menu.getCarried().isEmpty() && attempts-- > 0) {
            int slot = findReturnSlot(menu, menu.getCarried(), active.sourceSlot);
            if (slot < 0) {
                return false;
            }
            click(menu, slot, CURSOR_PRIMARY, ContainerInput.PICKUP);
        }
        return menu.getCarried().isEmpty();
    }

    private static int findReturnSlot(
            AbstractContainerMenu menu,
            ItemStack carried,
            int preferredSlot
    ) {
        if (canReturnTo(menu, preferredSlot, carried)) {
            return preferredSlot;
        }
        for (int slotIndex : playerSlots(menu)) {
            if (canReturnTo(menu, slotIndex, carried)) {
                return slotIndex;
            }
        }
        return -1;
    }

    private static boolean canReturnTo(
            AbstractContainerMenu menu,
            int slotIndex,
            ItemStack carried
    ) {
        if (slotIndex < 0 || slotIndex >= menu.slots.size()) {
            return false;
        }
        Slot slot = menu.getSlot(slotIndex);
        if (!slot.mayPlace(carried)) {
            return false;
        }
        ItemStack current = slot.getItem();
        if (current.isEmpty()) {
            return true;
        }
        return ItemStack.isSameItemSameComponents(current, carried)
                && current.getCount() < slot.getMaxStackSize(carried);
    }

    private ContainerTransferResult complete() {
        return succeed("拾取物品已存入容器");
    }

    private ContainerTransferResult settleConfirmed(String failureMessage) {
        if (!active.batch.fullyAccepted()) {
            int accepted = active.batch.accepted().values().stream().mapToInt(Integer::intValue)
                    .sum();
            return finishFailure(accepted == 0 ? failureMessage
                    : "服务器仅确认存入 " + accepted + " 个物品，剩余物品需要换箱");
        }
        active.applyConfirmed();
        if (active.cancelled) return finishFailure("容器存入已取消");
        active.phase = Phase.READY;
        active.deadline = Instant.now().plus(TRANSFER_TIMEOUT);
        return active.remaining.isEmpty() ? complete() : pollReady();
    }

    private ContainerTransferResult reconcileBeforeFailure(
            AbstractContainerMenu menu,
            String message
    ) {
        if (active.batch == null) {
            return finishFailure(message);
        }
        if (active.keepOpen) {
            if (!active.clicks.answered() && Instant.now().isAfter(active.deadline)) {
                return finishFailure("服务器未在期限内确认存入");
            }
            return confirmPickupBatch(menu);
        }
        if (active.clicks.answered()) observeBatch(menu, DepositBatchConfirmation.Mode.SETTLEMENT);
        if (active.batch.settled()) {
            return settleConfirmed(message);
        }
        if (Instant.now().isAfter(active.deadline)) {
            return beginResynchronization(message);
        }
        return ContainerTransferResult.pending("等待服务器确认实际存入数量", remaining());
    }

    private Function<String, ContainerItemCounts> inventoryCounts(
            AbstractContainerMenu menu
    ) {
        Map<String, Integer> player = MinecraftContainerInteractions.serverCounts(menu, playerSlots(menu));
        Map<String, Integer> container = MinecraftContainerInteractions.serverCounts(menu, containerSlots(menu));
        return key -> new ContainerItemCounts(player.getOrDefault(key, 0),
                container.getOrDefault(key, 0), MinecraftInventoryPickups.count(minecraft, key));
    }

    private boolean observeBatch(AbstractContainerMenu menu, DepositBatchConfirmation.Mode mode) {
        var current = inventoryCounts(menu);
        boolean needsSnapshot = active.batch.observe(mode, current);
        if (TaskTrace.active()) {
            TaskTrace.event("WAIT", "deposit.confirm", "phase=" + active.phase
                    + "; moves=" + active.batch.describe(current),
                    (System.nanoTime() - active.pendingStartedAt) / 1_000_000, true);
        }
        return needsSnapshot;
    }

    private ContainerTransferResult beginResynchronization(String message) {
        TaskTrace.event("RESYNC", "deposit.reopen", "reason=" + message
                + "; target=" + active.target.position(),
                0, false);
        if (minecraft.player == null) return finishFailure("重新核对存入时玩家不可用");
        var menu = active.visit.menu();
        if (menu != null && !menu.getCarried().isEmpty()) {
            return beginRollback(message);
        }
        closeContainer();
        active.batch.resetUnsettled();
        active.visit = active.reopenForResynchronization(message, minecraft, navigation,
                new MinecraftContainerOpenHand.ClientHand(minecraft, minecraft.player));
        return ContainerTransferResult.pending("正在重新读取原缓存，核对实际存入", remaining());
    }

    private ContainerTransferResult pollResynchronization() {
        if (active.rereadReady && Instant.now().isAfter(active.deadline)) {
            return finishFailure("重新读取缓存后仍无法核对存入数量，请检查容器或背包变化");
        }
        if (!active.rereadReady) {
            TaskModuleResult visit = active.visit.tick();
            if (visit.state() == TaskModuleState.FAILED) return finishFailure(visit.message());
            if (visit.state() != TaskModuleState.SUCCEEDED) {
                return ContainerTransferResult.pending(visit.message(), remaining());
            }
            active.rereadReady = true;
            active.deadline = Instant.now().plus(TRANSFER_TIMEOUT);
        }
        var menu = active.visit.menu();
        if (menu == null) return finishFailure("重新核对的缓存已关闭");
        if (!menu.getCarried().isEmpty()) {
            return ContainerTransferResult.pending("等待重新核对的缓存界面", remaining());
        }
        observeBatch(menu, DepositBatchConfirmation.Mode.SERVER_SNAPSHOT);
        if (!active.batch.settled()) {
            return ContainerTransferResult.pending("核对缓存服务器快照中的实际存入量", remaining());
        }
        return settleConfirmed("重新核对后没有确认到物品转出，尝试其他缓存");
    }

    private ContainerTransferResult succeed(String message) {
        AbstractContainerMenu menu = active.visit.menu();
        if (menu != null) {
            if (!restoreCarried(menu)) {
                return beginRollback("存入完成时仍有持有物");
            }
        }
        if (menu != null && MinecraftContainerInteractions.ready(menu)) {
            active.observedStock = java.util.Optional.of(MinecraftContainerInteractions.stockSnapshot(menu));
        }
        if (active.keepOpen) retainedVisit = active.visit;
        else closeContainer();
        return end(ContainerTransferState.SUCCEEDED, message);
    }

    private ContainerTransferResult fail(String message) {
        AbstractContainerMenu menu = active.visit.menu();
        if (menu == null) {
            if (active.batch != null) {
                return awaitResolution("容器已关闭，等待恢复后确认在途物品");
            }
            return finishFailure(message);
        }
        if (!restoreCarried(menu)) {
            return beginRollback(message);
        }
        if (active.batch != null) {
            return reconcileBeforeFailure(menu, message);
        }
        return finishFailure(message);
    }

    private ContainerTransferResult beginRollback(String message) {
        active.phase = Phase.ROLLBACK;
        active.rollbackMessage = message;
        return rollbackPending();
    }

    private ContainerTransferResult rollbackPending() {
        return ContainerTransferResult.pending(
                "背包没有空间，请腾出空间后继续归还持有物",
                remaining()
        );
    }

    private ContainerTransferResult awaitResolution(String message) {
        if (active.batch != null && active.clicks.answered()) {
            return finishFailure("存入界面已关闭，已记录服务器确认的数量");
        }
        if (active.keepOpen) return finishFailure("存入界面已关闭，服务器批次未确认，停止继续拾取");
        if (active.batch != null) return beginResynchronization(message);
        return finishFailure(message);
    }

    private ContainerTransferResult finishFailure(String message) {
        active.visit.cancelNavigation();
        AbstractContainerMenu menu = active.visit.menu();
        if (menu != null && !restoreCarried(menu)) {
            return beginRollback(message);
        }
        if (active.batch != null && active.clicks.hasResponse()
                && MinecraftContainerInteractions.serverCursorEmpty(active.clicks.menu)) {
            var sentMenu = active.clicks.menu;
            var counts = MinecraftContainerInteractions.serverCounts(sentMenu, containerSlots(sentMenu));
            try {
                active.batch.observeDestination(key -> counts.getOrDefault(key, 0));
            } catch (IllegalStateException failure) {
                message = failure.getMessage();
            }
        }
        if (active.batch != null) {
            active.unconfirmed = active.batch.unconfirmed(active.clicks.answered()
                    || active.rereadReady && active.batch.settled());
            if (!active.unconfirmed.isEmpty()) message += "；在途存入未确认 " + active.unconfirmed;
        }
        if (menu != null && MinecraftContainerInteractions.ready(menu) && active.unconfirmed.isEmpty()
                && (active.batch == null || active.clicks.answered() || active.rereadReady && active.batch.settled())) {
            active.observedStock = java.util.Optional.of(MinecraftContainerInteractions.stockSnapshot(menu));
        }
        active.applyConfirmed();
        closeContainer();
        return end(ContainerTransferState.FAILED, message);
    }

    private ContainerTransferResult end(ContainerTransferState state, String message) {
        var result = active.result(state, message);
        active = null;
        return result;
    }

    private Map<String, Integer> remaining() {
        return active == null ? Map.of() : Map.copyOf(active.remaining);
    }

    private TransferCandidate findCandidate(
            AbstractContainerMenu menu,
            Map<String, Integer> remaining
    ) {
        return findCandidate(menu, remaining, Set.of());
    }

    private TransferCandidate findCandidate(
            AbstractContainerMenu menu,
            Map<String, Integer> remaining,
            Set<Integer> transferredSlots
    ) {
        if (remaining.isEmpty()) return null;
        for (int slotIndex : playerSlots(menu)) {
            if (transferredSlots.contains(slotIndex)) continue;
            Slot slot = menu.getSlot(slotIndex);
            ItemStack stack = slot.getItem();
            if (stack.isEmpty() || !slot.mayPickup(minecraft.player)) continue;
            String key = itemId(stack);
            int wanted = active.keepOpen ? stack.getCount() : remaining.getOrDefault(key, 0);
            if (wanted <= 0) continue;
            DepositTransferPlan plan = DepositTransferPlan.create(
                    wanted,
                    stack.getCount(),
                    destinationSlots(menu, stack)
            );
            if (!plan.hasMovement()) {
                continue;
            }
            if (!active.keepOpen && !plan.usesQuickMove() && plan.placements().size() > 1) {
                var first = plan.placements().getFirst();
                plan = DepositTransferPlan.create(wanted, stack.getCount(),
                        List.of(new DepositTransferPlan.Destination(first.slot(), first.count())));
            }
            return new TransferCandidate(slotIndex, key, plan);
        }
        return null;
    }

    private static boolean hasRequestedStack(
            AbstractContainerMenu menu,
            Map<String, Integer> remaining
    ) {
        for (int slotIndex : playerSlots(menu)) {
            if (matchesRequest(menu.getSlot(slotIndex).getItem(), remaining)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesRequest(
            ItemStack stack,
            Map<String, Integer> remaining
    ) {
        if (stack.isEmpty()) {
            return false;
        }
        return remaining.getOrDefault(itemId(stack), 0) > 0;
    }

    private static List<DepositTransferPlan.Destination> destinationSlots(
            AbstractContainerMenu menu,
            ItemStack stack
    ) {
        List<DepositTransferPlan.Destination> destinations = new ArrayList<>();
        for (int slotIndex : containerSlots(menu)) {
            Slot slot = menu.getSlot(slotIndex);
            int capacity = MinecraftContainerInteractions.capacity(slot, stack);
            if (capacity > 0) destinations.add(new DepositTransferPlan.Destination(slotIndex, capacity));
        }
        return destinations;
    }

    private static List<Integer> playerSlots(AbstractContainerMenu menu) {
        return MinecraftContainerInteractions.transferSlots(menu, true);
    }

    private static List<Integer> containerSlots(AbstractContainerMenu menu) {
        return MinecraftContainerInteractions.slots(menu, false);
    }

    private void click(
            AbstractContainerMenu menu,
            int slot,
            int button,
            ContainerInput input
    ) {
        MinecraftContainerInteractions.click(minecraft, menu, slot, button, input);
    }

    private void closeContainer() {
        releaseRetained();
        if (active != null) active.visit.closeMenu();
    }

    private void releaseRetained() {
        if (retainedVisit != null) {
            retainedVisit.closeMenu();
            retainedVisit = null;
        }
    }

    private static String itemId(ItemStack stack) {
        return MinecraftItemIdentity.key(stack);
    }

    private static Map<String, Integer> checkedItems(
            Map<String, Integer> items
    ) {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : items.entrySet()) {
            String itemId = entry.getKey() == null ? "" : entry.getKey().trim();
            int count = entry.getValue() == null ? 0 : entry.getValue();
            if (itemId.isEmpty() || count <= 0) {
                throw new IllegalArgumentException(
                        "container transfer items must be positive"
                );
            }
            result.merge(itemId, count, Math::addExact);
        }
        return result;
    }

    private static void decrement(
            Map<String, Integer> remaining,
            String itemId,
            int amount
    ) {
        int next = remaining.getOrDefault(itemId, 0) - amount;
        if (next <= 0) {
            remaining.remove(itemId);
        } else {
            remaining.put(itemId, next);
        }
    }

    private enum Phase {
        OPENING,
        READY,
        CONFIRMING,
        ROLLBACK,
        RESYNCHRONIZING
    }

    private record TransferCandidate(
            int slot,
            String itemId,
            DepositTransferPlan plan
    ) {
    }

    static final class ActiveDeposit {
        private MinecraftContainerOpenHand.Mode handMode = MinecraftContainerOpenHand.Mode.TEMPORARY;
        private MinecraftContainerVisit visit;
        private final ContainerTarget target;
        private final Map<String, Integer> remaining;
        private final ContainerTransferReceipt receipt = new ContainerTransferReceipt();
        private ContainerTransferReceipt.Batch receiptBatch;
        private Map<String, Integer> unconfirmed = Map.of();
        private java.util.Optional<dev.stowling.automation.ContainerStockSnapshot> observedStock = java.util.Optional.empty();
        private final boolean avoidPickups;
        private final boolean keepOpen;
        private final boolean tightApproach;
        private final boolean allowFullInventoryOpenFallback;
        private final boolean reselectOpenHand;
        private Phase phase = Phase.OPENING;
        private Instant deadline;
        private boolean rereadReady;
        private boolean cancelled;
        private dev.stowling.domain.BlockPosition unreachableTarget;
        private DepositBatchConfirmation batch;
        private MinecraftContainerInteractions.Batch clicks;
        private int sourceSlot = -1;
        private long pendingStartedAt;
        private String rollbackMessage = "";

        DepositBatchConfirmation beginBatch() {
            receiptBatch = receipt.beginBatch();
            batch = new DepositBatchConfirmation();
            return batch;
        }

        void applyConfirmed() {
            if (batch == null) return;
            receiptBatch.settle(batch.accepted()).forEach((key, count) -> decrement(remaining, key, count));
            batch = null;
            sourceSlot = -1;
        }

        ContainerTransferResult result(ContainerTransferState state, String message) {
            return new ContainerTransferResult(state, message, remaining, receipt.confirmed(), unconfirmed,
                    observedStock, unreachableTarget);
        }

        static ActiveDeposit ordinary(ContainerTarget target, Map<String, Integer> items,
                boolean tightApproach, boolean pickupReturn) {
            return new ActiveDeposit(target, items, true, false, tightApproach, pickupReturn, false);
        }

        static ActiveDeposit collectedCache(ContainerTarget target, Map<String, Integer> items,
                boolean pickupDeposit) {
            return new ActiveDeposit(target, items, false, false, false, pickupDeposit, false);
        }

        static ActiveDeposit pickupCache(ContainerTarget target, Map<String, Integer> items,
                boolean reselectOpenHand) {
            return new ActiveDeposit(target, items, false, true, false, true, reselectOpenHand);
        }

        MinecraftContainerVisit reopenForResynchronization(String reason, Minecraft minecraft,
                NavigationPort navigation, MinecraftContainerOpenHand.HandAccess access) {
            phase = Phase.RESYNCHRONIZING;
            rereadReady = false;
            rollbackMessage = reason;
            return newVisit(minecraft, navigation, access);
        }

        MinecraftContainerVisit newVisit(Minecraft minecraft, NavigationPort navigation,
                MinecraftContainerOpenHand.HandAccess access) {
            var hand = new MinecraftContainerOpenHand(access, handMode, reselectOpenHand);
            return new MinecraftContainerVisit(minecraft, navigation, target, avoidPickups, hand,
                    true, false, tightApproach, allowFullInventoryOpenFallback);
        }

        private ActiveDeposit(
                ContainerTarget target,
                Map<String, Integer> remaining,
                boolean avoidPickups,
                boolean keepOpen,
                boolean tightApproach,
                boolean allowFullInventoryOpenFallback,
                boolean reselectOpenHand
        ) {
            this.target = Objects.requireNonNull(target, "target");
            this.remaining = checkedItems(Objects.requireNonNull(remaining, "items"));
            this.avoidPickups = avoidPickups;
            this.keepOpen = keepOpen;
            this.tightApproach = tightApproach;
            this.allowFullInventoryOpenFallback = allowFullInventoryOpenFallback;
            this.reselectOpenHand = reselectOpenHand;
        }
    }
}
