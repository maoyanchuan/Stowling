package dev.stowling.client.automation;

import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.FoodConsumptionResult;
import dev.stowling.client.interaction.ClientActionScheduler;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** Food supply visit with the current hand and the food request's destination-slot policy. */
final class MinecraftContainerFoodAccess {
    private static final Duration TAKING_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration CLOSING_TIMEOUT = Duration.ofSeconds(2);
    private static final int CONFIRM_POLLS = 2;

    private final Minecraft minecraft;
    private final ClientActionScheduler scheduler;
    private final NavigationPort navigation;
    private ActiveAcquiringFood acquiring;

    MinecraftContainerFoodAccess(Minecraft minecraft, ClientActionScheduler scheduler, NavigationPort navigation) {
        this.minecraft = minecraft;
        this.scheduler = scheduler;
        this.navigation = navigation;
    }

    boolean busy() {
        return acquiring != null;
    }

    FoodConsumptionResult start(ContainerTarget target, String itemId, int count, boolean eating) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(itemId, "itemId");
        String checkedItemId = itemId.trim();
        if (checkedItemId.isEmpty()) {
            return FoodConsumptionResult.failed("食物 ID 不能为空");
        }
        if (count < 1 || count > dev.stowling.v2.model.AutoEatOptions.MAX_REFILL_COUNT) {
            return FoodConsumptionResult.failed("拿取数量必须在 1 到 2304 之间");
        }
        if (!scheduler.isClientThread()) {
            return FoodConsumptionResult.failed(
                    "从食物箱取食必须在客户端线程执行"
            );
        }
        if (eating) {
            return FoodConsumptionResult.failed("已有进食操作正在进行");
        }
        if (acquiring != null) {
            return FoodConsumptionResult.failed("已有食物取出操作正在进行");
        }
        if (minecraft.gui.screen() != null) {
            return FoodConsumptionResult.failed("请先关闭当前界面");
        }
        acquiring = new ActiveAcquiringFood(MinecraftContainerVisit.food(minecraft, navigation, target), checkedItemId, count);
        return FoodConsumptionResult.pending("正在打开食物箱");
    }

    FoodConsumptionResult poll() {
        if (!scheduler.isClientThread()) {
            return FoodConsumptionResult.failed(
                    "从食物箱取食必须在客户端线程执行"
            );
        }
        if (acquiring == null) {
            return FoodConsumptionResult.failed("当前没有食物取出操作");
        }
        if (acquiring.phase != AcquisitionPhase.OPENING && Instant.now().isAfter(acquiring.deadline)) {
            return failAcquiring("从食物箱取出食物超时");
        }
        return switch (acquiring.phase) {
            case OPENING -> pollOpeningFoodContainer();
            case WAITING_FOR_SOURCE -> pollSourcePickup();
            case WAITING_FOR_PLACEMENT -> pollFoodPlacement();
            case RETURNING_REMAINDER -> pollRemainderReturn();
            case CONFIRMING -> pollAcquisitionConfirmation();
            case CLOSING -> pollFoodContainerClosing();
        };
    }

    void stopApproach() {
        if (acquiring.phase == AcquisitionPhase.OPENING && !acquiring.visit.requestedOpen()) {
            acquiring.stopAfterBatch = true;
        }
    }

    void stopAfterBatch() {
        acquiring.stopAfterBatch = true;
    }

    void cancel() {
        if (!scheduler.isClientThread()) {
            scheduler.execute(this::cancel);
            return;
        }
        if (acquiring != null) {
            returnCarriedToSource();
            closeContainer();
        }
        acquiring = null;
    }

    private FoodConsumptionResult pollOpeningFoodContainer() {
        if (acquiring.stopAfterBatch && !acquiring.visit.requestedOpen()) return finishStoppedOpening();
        var result = acquiring.visit.tick();
        if (result.state() == dev.stowling.v2.runtime.modules.TaskModuleState.FAILED) {
            return failAcquiring(result.message());
        }
        if (result.state() != dev.stowling.v2.runtime.modules.TaskModuleState.SUCCEEDED) {
            return FoodConsumptionResult.pending(result.message());
        }
        if (acquiring.stopAfterBatch) return finishStoppedOpening();
        var menu = acquiring.visit.menu();
        if (!menu.getCarried().isEmpty()) {
            return failAcquiring("请先清空鼠标光标上的物品");
        }
        return prepareFoodTransfer(menu);
    }

    private FoodConsumptionResult finishStoppedOpening() {
        closeContainer();
        acquiring = null;
        return new FoodConsumptionResult(ContainerTransferState.SUCCEEDED, "已停止食物补给", Map.of(), Set.of());
    }

    private FoodConsumptionResult prepareFoodTransfer(AbstractContainerMenu menu) {
        int sourceSlot = findFoodSource(menu, acquiring.itemId);
        if (sourceSlot < 0) {
            if (!acquiring.receipt.confirmed().isEmpty()) return closeAcquisition();
            return failAcquiring("食物箱中没有指定食物: "
                    + acquiring.itemId);
        }
        ItemStack source = menu.getSlot(sourceSlot).getItem();
        int destinationSlot = findFoodDestination(menu, source);
        if (destinationSlot < 0) {
            if (!acquiring.receipt.confirmed().isEmpty()) return closeAcquisition();
            return failAcquiring("背包没有空间存放食物");
        }
        acquiring.sourceSlot = sourceSlot;
        acquiring.destinationSlot = destinationSlot;
        acquiring.destinationInventoryIndex = MinecraftContainerInteractions.inventoryIndex(menu, destinationSlot);
        acquiring.itemKey = MinecraftItemIdentity.key(source);
        Slot destination = menu.getSlot(destinationSlot);
        int capacity = MinecraftContainerInteractions.capacity(destination, source);
        acquiring.sourceCount = source.getCount();
        acquiring.takeCount = Math.min(acquiring.remainingCount,
                Math.min(source.getCount(), capacity));
        acquiring.bulkPlacement = acquiring.takeCount == Math.min(source.getCount(), capacity);
        acquiring.placedCount = 0;
        acquiring.placementSent = false;
        acquiring.before = counts(menu, acquiring.itemKey);
        acquiring.destinationBefore = destination.getItem().getCount();
        acquiring.receiptBatch = acquiring.receipt.beginBatch();
        acquiring.clicks = acquiring.visit.beginBatch();
        acquiring.clicks.click(sourceSlot, 0, ContainerInput.PICKUP);
        acquiring.phase = AcquisitionPhase.WAITING_FOR_SOURCE;
        acquiring.deadline = Instant.now().plus(TAKING_TIMEOUT);
        return FoodConsumptionResult.pending("正在从食物箱取出食物");
    }

    private FoodConsumptionResult pollSourcePickup() {
        var menu = acquiring.visit.menu();
        if (menu == null) {
            return failAcquiring("食物箱在取出食物前关闭");
        }
        ItemStack carried = menu.getCarried();
        if (carried.isEmpty()) {
            return FoodConsumptionResult.pending("等待食物进入手持槽");
        }
        if (!acquiring.itemKey.equals(MinecraftItemIdentity.key(carried))
                || carried.getCount() != acquiring.sourceCount) {
            return failAcquiring("食物箱取出的物品与目标食物不匹配");
        }
        placeFood();
        acquiring.phase = AcquisitionPhase.WAITING_FOR_PLACEMENT;
        acquiring.placementSent = true;
        return FoodConsumptionResult.pending("正在将食物放入背包");
    }

    private void placeFood() {
        acquiring.clicks.click(acquiring.destinationSlot, acquiring.bulkPlacement ? 0 : 1,
                ContainerInput.PICKUP);
        acquiring.placedCount = acquiring.bulkPlacement ? acquiring.takeCount
                : acquiring.placedCount + 1;
        acquiring.deadline = Instant.now().plus(TAKING_TIMEOUT);
    }

    private FoodConsumptionResult pollFoodPlacement() {
        var menu = acquiring.visit.menu();
        if (menu == null) {
            return failAcquiring("食物箱在放入食物前关闭");
        }
        ItemStack carried = menu.getCarried();
        int remaining = acquiring.sourceCount - acquiring.placedCount;
        if (carried.isEmpty() && remaining == 0) {
            acquiring.phase = AcquisitionPhase.CONFIRMING;
            acquiring.confirmationPolls = 0;
            return FoodConsumptionResult.pending("等待服务器确认取食");
        }
        if (carried.isEmpty()) {
            return FoodConsumptionResult.pending("等待食物放入背包");
        }
        if (!acquiring.itemKey.equals(MinecraftItemIdentity.key(carried))) {
            return failAcquiring("手持槽物品已变化");
        }
        if (carried.getCount() != remaining) {
            return FoodConsumptionResult.pending("等待食物放入背包");
        }
        if (acquiring.placedCount < acquiring.takeCount) {
            placeFood();
            return FoodConsumptionResult.pending("正在按指定数量放入食物");
        }
        acquiring.clicks.click(acquiring.sourceSlot, 0, ContainerInput.PICKUP);
        acquiring.phase = AcquisitionPhase.RETURNING_REMAINDER;
        return FoodConsumptionResult.pending("正在放回剩余食物");
    }

    private FoodConsumptionResult pollRemainderReturn() {
        var menu = acquiring.visit.menu();
        if (menu == null) {
            return failAcquiring("食物箱在放回剩余食物前关闭");
        }
        if (!menu.getCarried().isEmpty()) {
            return FoodConsumptionResult.pending("等待剩余食物放回箱子");
        }
        acquiring.phase = AcquisitionPhase.CONFIRMING;
        acquiring.confirmationPolls = 0;
        return FoodConsumptionResult.pending("等待服务器确认取食");
    }

    private FoodConsumptionResult pollAcquisitionConfirmation() {
        var menu = acquiring.visit.menu();
        if (menu == null) {
            return failAcquiring("食物箱在确认取食前关闭");
        }
        if (!acquiring.clicks.answered()) return FoodConsumptionResult.pending("等待取食批次的服务器快照");
        acquiring.confirmationPolls++;
        int confirmed = acquiring.before.confirmedWithdrawal(counts(menu, acquiring.itemKey),
                acquiring.takeCount).orElse(0);
        if (acquiring.confirmationPolls >= CONFIRM_POLLS
                && confirmed == acquiring.takeCount
                && menu.getCarried().isEmpty()) {
            acquiring.receiptBatch.settle(Map.of(acquiring.itemKey, acquiring.takeCount));
            acquiring.acquiredSlots.add(MinecraftContainerInteractions.inventoryIndex(
                    menu, acquiring.destinationSlot));
            acquiring.remainingCount -= acquiring.takeCount;
            acquiring.placementSent = false;
            return !acquiring.stopAfterBatch && acquiring.remainingCount > 0 ? prepareFoodTransfer(menu) : closeAcquisition();
        }
        return FoodConsumptionResult.pending("等待服务器确认取食");
    }

    private FoodConsumptionResult closeAcquisition() {
        closeContainer();
        acquiring.phase = AcquisitionPhase.CLOSING;
        acquiring.deadline = Instant.now().plus(CLOSING_TIMEOUT);
        return FoodConsumptionResult.pending("正在关闭食物箱");
    }

    private FoodConsumptionResult pollFoodContainerClosing() {
        if (MinecraftVisitMenu.displayed(minecraft) == acquiring.clicks.menu) {
            return FoodConsumptionResult.pending("等待食物箱关闭");
        }
        Map<String, Integer> items = acquiring.receipt.confirmed();
        int acquired = items.values().stream().mapToInt(Integer::intValue).sum();
        var acquiredSlots = Set.copyOf(acquiring.acquiredSlots);
        acquiring = null;
        return new FoodConsumptionResult(ContainerTransferState.SUCCEEDED,
                "已从食物箱取出 " + acquired + " 个食物", items, acquiredSlots);
    }

    private FoodConsumptionResult failAcquiring(String message) {
        String itemKey = acquiring.itemKey;
        Map<String, Integer> unresolved = Map.of();
        if (acquiring.placementSent) {
            var menu = acquiring.clicks.menu;
            int atDestination = MinecraftContainerInteractions.serverCount(menu,
                    java.util.List.of(acquiring.destinationSlot), itemKey);
            int removed = acquiring.before.container() - containerItemCount(menu, itemKey);
            int acquired = acquiring.clicks.hasResponse() ? Math.max(0, Math.min(acquiring.placedCount,
                    Math.min(atDestination - acquiring.destinationBefore, removed))) : 0;
            if (acquired < acquiring.placedCount && (!acquiring.clicks.answered()
                    || !MinecraftContainerInteractions.serverCursorEmpty(menu)
                    || atDestination - acquiring.destinationBefore != removed)) {
                unresolved = Map.of(itemKey, acquiring.placedCount - acquired);
            }
            if (acquired > 0) {
                acquiring.receiptBatch.settle(Map.of(itemKey, acquired));
                acquiring.acquiredSlots.add(acquiring.destinationInventoryIndex);
            }
        }
        var items = acquiring.receipt.confirmed();
        returnCarriedToSource();
        closeContainer();
        var acquiredSlots = Set.copyOf(acquiring.acquiredSlots);
        acquiring = null;
        return new FoodConsumptionResult(ContainerTransferState.FAILED,
                message, items, acquiredSlots, unresolved);
    }

    private void returnCarriedToSource() {
        if (acquiring == null || acquiring.sourceSlot < 0) {
            return;
        }
        var menu = acquiring.visit.menu();
        if (menu == null) {
            return;
        }
        ItemStack carried = menu.getCarried();
        if (carried.isEmpty() || !acquiring.itemKey.equals(MinecraftItemIdentity.key(carried))) {
            return;
        }
        acquiring.clicks.click(
                acquiring.sourceSlot,
                0,
                ContainerInput.PICKUP
        );
    }

    private static int findFoodSource(
            AbstractContainerMenu menu,
            String itemId
    ) {
        for (int slotIndex : containerSlots(menu)) {
            ItemStack stack = menu.getSlot(slotIndex).getItem();
            if (MinecraftItemIdentity.foodMatches(stack, itemId, null)) {
                return slotIndex;
            }
        }
        return -1;
    }

    private static int findFoodDestination(
            AbstractContainerMenu menu,
            ItemStack food
    ) {
        int stackingSlot = -1;
        int emptySlot = -1;
        int backpackSlot = -1;
        for (int slotIndex : playerSlots(menu)) {
            Slot slot = menu.getSlot(slotIndex);
            if (!MinecraftContainerInteractions.movable(menu, slotIndex) || !slot.mayPlace(food)) {
                continue;
            }
            int containerSlot = slot.getContainerSlot();
            boolean quickAccess = containerSlot >= 0 && containerSlot < 9
                    || containerSlot == Inventory.SLOT_OFFHAND;
            ItemStack current = slot.getItem();
            boolean canStack = ItemStack.isSameItemSameComponents(current, food)
                    && current.getCount() < slot.getMaxStackSize(food);
            if (!quickAccess) {
                if (backpackSlot < 0 && containerSlot >= 9 && containerSlot < 36
                        && (current.isEmpty() || canStack)) {
                    backpackSlot = slotIndex;
                }
                continue;
            }
            if (current.isEmpty() && emptySlot < 0) {
                emptySlot = slotIndex;
            } else if (canStack && stackingSlot < 0) {
                stackingSlot = slotIndex;
            }
        }
        if (stackingSlot >= 0) return stackingSlot;
        return emptySlot >= 0 ? emptySlot : backpackSlot;
    }

    private static java.util.List<Integer> playerSlots(
            AbstractContainerMenu menu
    ) {
        return MinecraftContainerInteractions.slots(menu, true);
    }

    private static java.util.List<Integer> containerSlots(AbstractContainerMenu menu) {
        return MinecraftContainerInteractions.slots(menu, false);
    }

    private static int containerItemCount(AbstractContainerMenu menu, String itemId) {
        return MinecraftContainerInteractions.serverCount(menu, containerSlots(menu), itemId);
    }

    private static ContainerItemCounts counts(AbstractContainerMenu menu, String itemId) {
        return new ContainerItemCounts(MinecraftContainerInteractions.serverCount(menu, playerSlots(menu), itemId),
                containerItemCount(menu, itemId), 0);
    }

    private void closeContainer() {
        acquiring.visit.cancelNavigation();
        acquiring.visit.closeMenu();
    }

    private enum AcquisitionPhase {
        OPENING,
        WAITING_FOR_SOURCE,
        WAITING_FOR_PLACEMENT,
        RETURNING_REMAINDER,
        CONFIRMING,
        CLOSING
    }

    private static final class ActiveAcquiringFood {
        private final MinecraftContainerVisit visit;
        private final String itemId;
        private final ContainerTransferReceipt receipt = new ContainerTransferReceipt();
        private ContainerTransferReceipt.Batch receiptBatch;
        private final Set<Integer> acquiredSlots = new java.util.LinkedHashSet<>();
        private int remainingCount;
        private String itemKey;
        private AcquisitionPhase phase = AcquisitionPhase.OPENING;
        private Instant deadline;
        private int sourceSlot = -1;
        private MinecraftContainerInteractions.Batch clicks;
        private int destinationInventoryIndex;
        private int destinationSlot = -1;
        private ContainerItemCounts before;
        private int destinationBefore;
        private int sourceCount;
        private int takeCount;
        private int placedCount;
        private boolean bulkPlacement;
        private boolean placementSent;
        private boolean stopAfterBatch;
        private int confirmationPolls;

        private ActiveAcquiringFood(
                MinecraftContainerVisit visit,
                String itemId,
                int count
        ) {
            this.visit = visit;
            this.itemId = itemId;
            remainingCount = count;
        }
    }
}
