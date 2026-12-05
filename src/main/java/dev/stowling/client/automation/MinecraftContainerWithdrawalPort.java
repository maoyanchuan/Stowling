package dev.stowling.client.automation;

import dev.stowling.automation.ClassificationBatchPolicy;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerInteractionBatch;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.ContainerWithdrawalPort;
import dev.stowling.automation.ContainerWithdrawalResult;
import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.automation.NavigationPort;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

final class MinecraftContainerWithdrawalPort
        implements ContainerWithdrawalPort {
    private static final Duration WITHDRAW_TIMEOUT = Duration.ofSeconds(8);
    private static final int CONFIRM_POLLS = 2;

    private final Minecraft minecraft;
    private final ClientActionScheduler scheduler;
    private final NavigationPort navigation;
    private final MinecraftContainerOpenHand.Mode handMode;
    private ActiveWithdrawal active;

    public MinecraftContainerWithdrawalPort(
            Minecraft minecraft,
            ClientActionScheduler scheduler,
            NavigationPort navigation
    ) {
        this(minecraft, scheduler, navigation, MinecraftContainerOpenHand.Mode.TEMPORARY);
    }

    private MinecraftContainerWithdrawalPort(Minecraft minecraft, ClientActionScheduler scheduler,
            NavigationPort navigation, MinecraftContainerOpenHand.Mode handMode) {
        this.minecraft = Objects.requireNonNull(minecraft, "minecraft");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.handMode = handMode;
    }

    @Override
    public ContainerWithdrawalPort withOnDemandHand() {
        return new MinecraftContainerWithdrawalPort(minecraft, scheduler, navigation, MinecraftContainerOpenHand.Mode.ON_DEMAND);
    }

    @Override
    public ContainerWithdrawalResult startWithdrawal(
            ContainerTarget target,
            Set<String> matchingItemIds
    ) {
        return startWithdrawal(target, matchingItemIds, false);
    }

    @Override
    public ContainerWithdrawalResult startClassificationBatch(
            ContainerTarget target, Set<String> matchingItemIds) {
        return startWithdrawal(target, matchingItemIds, true);
    }

    @Override
    public ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories) {
        return startClassificationBatch(target, matchingItemIds, fullBoxCategories, List.of());
    }

    @Override
    public ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories, List<String> itemOrder) {
        return startClassificationBatch(target, matchingItemIds, fullBoxCategories, itemOrder, 27);
    }

    @Override
    public ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories, List<String> itemOrder,
            int stackLimit) {
        return startClassificationBatch(target, matchingItemIds, fullBoxCategories, itemOrder,
                stackLimit, false);
    }

    @Override
    public ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories, List<String> itemOrder,
            int stackLimit, boolean tightApproach) {
        return startClassificationBatch(target, matchingItemIds, fullBoxCategories, itemOrder,
                stackLimit, tightApproach, false);
    }

    @Override
    public ContainerWithdrawalResult startClassificationBatch(ContainerTarget target,
            Set<String> matchingItemIds, Set<String> fullBoxCategories, List<String> itemOrder,
            int stackLimit, boolean tightApproach, boolean independentClassification) {
        ClassificationBatchPolicy policy = new ClassificationBatchPolicy(fullBoxCategories,
                itemOrder, stackLimit, independentClassification);
        ContainerWithdrawalResult result = startWithdrawal(target, matchingItemIds, true,
                tightApproach);
        if (result.state() == ContainerTransferState.PENDING) {
            active.batchPolicy = policy;
        }
        return result;
    }

    private ContainerWithdrawalResult startWithdrawal(
            ContainerTarget target, Set<String> matchingItemIds, boolean classificationBatch) {
        return startWithdrawal(target, matchingItemIds, classificationBatch, false);
    }

    private ContainerWithdrawalResult startWithdrawal(
            ContainerTarget target, Set<String> matchingItemIds, boolean classificationBatch,
            boolean tightApproach) {
        Objects.requireNonNull(target, "target");
        Set<String> itemIds = checkedItemIds(matchingItemIds);
        if (!scheduler.isClientThread()) {
            return ContainerWithdrawalResult.failed(
                    "缓存取出必须在客户端线程执行",
                    Map.of(),
                    false
            );
        }
        if (itemIds.isEmpty()) {
            return ContainerWithdrawalResult.succeeded(
                    "没有需要从缓存取出的物品",
                    Map.of(),
                    false
            );
        }
        if (active != null) {
            return ContainerWithdrawalResult.failed(
                    "已有缓存取出操作正在进行",
                    Map.of(),
                    false
            );
        }
        active = new ActiveWithdrawal(itemIds, classificationBatch);
        active.visit = new MinecraftContainerVisit(minecraft, navigation, target,
                new MinecraftContainerOpenHand(minecraft, handMode), false, false, tightApproach);
        return ContainerWithdrawalResult.pending("正在打开缓存容器");
    }

    @Override
    public ContainerWithdrawalResult pollWithdrawal() {
        if (!scheduler.isClientThread()) {
            return ContainerWithdrawalResult.failed(
                    "缓存取出必须在客户端线程执行",
                    Map.of(),
                    false
            );
        }
        if (active == null) {
            return ContainerWithdrawalResult.failed(
                    "当前没有缓存取出操作",
                    Map.of(),
                    false
            );
        }
        if (active.phase != Phase.OPENING && Instant.now().isAfter(active.deadline)) {
            return fail("缓存取出超时");
        }
        return switch (active.phase) {
            case OPENING -> pollOpening();
            case READY -> pollReady();
            case CONFIRMING -> pollConfirmation();
        };
    }

    @Override
    public boolean cancelApproach() {
        if (active.phase != Phase.OPENING || active.visit.requestedOpen()) return false;
        cancelWithdrawal();
        return true;
    }

    @Override
    public void cancelWithdrawal() {
        if (!scheduler.isClientThread()) {
            scheduler.execute(this::cancelWithdrawal);
            return;
        }
        closeContainer();
        active = null;
    }

    private ContainerWithdrawalResult pollOpening() {
        TaskModuleResult result = active.visit.tick();
        if (result.state() == TaskModuleState.FAILED) return fail(result.message());
        if (result.state() != TaskModuleState.SUCCEEDED) {
            return ContainerWithdrawalResult.pending(result.message());
        }
        active.phase = Phase.READY;
        active.deadline = Instant.now().plus(WITHDRAW_TIMEOUT);
        return pollReady();
    }

    private ContainerWithdrawalResult pollReady() {
        AbstractContainerMenu menu = active.visit.menu();
        if (menu == null) {
            return fail("缓存容器在取出前关闭");
        }
        if (!menu.getCarried().isEmpty()) return ContainerWithdrawalResult.pending("等待取出光标清空");
        Candidate candidate = findCandidate(menu, active);
        if (candidate == null) {
            boolean remaining = containerHasMatching(menu, active);
            String message = !remaining ? "缓存中没有可分类物品"
                    : active.classificationBatch && !active.receipt.confirmed().isEmpty()
                            ? "本批取出完成，缓存仍有待分类物品"
                            : "玩家背包空间不足，稍后继续";
            return complete(message, remaining);
        }
        active.phase = Phase.CONFIRMING;
        active.receiptBatch = active.receipt.beginBatch();
        active.clicks = active.visit.beginBatch();
        active.pendingItemId = candidate.itemId();
        active.pendingCount = 0;
        active.before = counts(menu, candidate.itemId());
        active.confirmationPolls = 0;
        active.deadline = Instant.now().plus(WITHDRAW_TIMEOUT);
        var batch = new ContainerInteractionBatch(candidate.itemId());
        while (candidate != null && batch.accepts(candidate.itemId(), 1)) {
            active.pendingCount += candidate.count();
            active.clicks.click(candidate.slot(), 0, ContainerInput.QUICK_MOVE);
            batch.record(candidate.count(), 1);
            // Reserve classification capacity immediately; the ledger is booked on confirmation.
            active.batchPolicy.recordConfirmed(candidate.itemId());
            candidate = findCandidate(menu, active, active.pendingItemId);
        }
        return ContainerWithdrawalResult.pending("等待服务器确认取出");
    }

    private ContainerWithdrawalResult pollConfirmation() {
        AbstractContainerMenu menu = active.visit.menu();
        if (menu == null) {
            return fail("缓存容器在确认取出前关闭");
        }
        if (!active.clicks.answered()) return ContainerWithdrawalResult.pending("等待本批服务器槽位快照");
        active.confirmationPolls++;
        int moved = active.pendingCount;
        var now = counts(menu, active.pendingItemId);
        var observed = active.before.confirmedWithdrawal(now, moved);
        dev.stowling.v2.runtime.TaskTrace.event("WAIT", "withdraw.confirm",
                "item=" + active.pendingItemId + "; planned=" + moved + "; before=" + active.before
                        + "; now=" + now + "; confirmed=" + observed
                        + "; polls=" + Math.min(active.confirmationPolls, CONFIRM_POLLS));
        if (active.confirmationPolls >= CONFIRM_POLLS
                && observed.orElse(-1) == moved
                && menu.getCarried().isEmpty()) {
            active.receiptBatch.settle(Map.of(active.pendingItemId, moved));
            active.phase = Phase.READY;
            active.deadline = Instant.now().plus(WITHDRAW_TIMEOUT);
            active.pendingItemId = "";
            active.pendingCount = 0;
            return pollReady();
        }
        if (active.confirmationPolls >= CONFIRM_POLLS && observed.isPresent()
                && menu.getCarried().isEmpty()) {
            return fail("服务器仅确认部分取出，已记录实际数量");
        }
        return ContainerWithdrawalResult.pending("等待服务器确认取出");
    }

    private ContainerWithdrawalResult complete(
            String message,
            boolean matchingItemsRemain
    ) {
        Map<String, Integer> withdrawn = active.receipt.confirmed();
        var menu = active.visit.menu();
        var observed = java.util.Optional.ofNullable(menu).map(MinecraftContainerInteractions::stockSnapshot);
        closeContainer();
        active = null;
        return new ContainerWithdrawalResult(ContainerTransferState.SUCCEEDED, message, withdrawn,
                matchingItemsRemain, Map.of(), observed);
    }

    private ContainerWithdrawalResult fail(String message) {
        Map<String, Integer> unresolved = Map.of();
        if (active != null && active.phase == Phase.CONFIRMING) {
            var menu = active.clicks.menu;
            var observed = active.clicks.hasResponse() && MinecraftContainerInteractions.serverCursorEmpty(menu)
                    ? active.before.confirmedWithdrawal(counts(menu, active.pendingItemId), active.pendingCount)
                    : java.util.OptionalInt.empty();
            int moved = observed.orElse(0);
            if (moved > 0) active.receiptBatch.settle(Map.of(active.pendingItemId, moved));
            if (moved < active.pendingCount && (observed.isEmpty() || !active.clicks.answered())) {
                unresolved = Map.of(active.pendingItemId, active.pendingCount - moved);
            }
        }
        Map<String, Integer> withdrawn = active == null
                ? Map.of()
                : active.receipt.confirmed();
        closeContainer();
        active = null;
        return new ContainerWithdrawalResult(ContainerTransferState.FAILED, message, withdrawn, false, unresolved);
    }

    private static Candidate findCandidate(
            AbstractContainerMenu menu,
            ActiveWithdrawal batch
    ) {
        return findCandidate(menu, batch, "");
    }

    private static Candidate findCandidate(AbstractContainerMenu menu, ActiveWithdrawal batch,
            String exactKey) {
        if (batch.classificationBatch && !batch.batchPolicy.hasCapacity()) {
            return null;
        }
        Candidate best = null;
        int fewestStacks = Integer.MAX_VALUE;
        for (int slotIndex : containerSlots(menu)) {
            Slot slot = menu.getSlot(slotIndex);
            ItemStack stack = slot.getItem();
            if (stack.isEmpty()) {
                continue;
            }
            String itemId = itemId(stack);
            if (!exactKey.isEmpty() && !exactKey.equals(itemId)) continue;
            if (!batch.batchPolicy.matches(itemId, batch.matchingItemIds)) {
                continue;
            }
            if (batch.classificationBatch && !batch.batchPolicy.accepts(itemId)) {
                continue;
            }
            if (playerCapacity(menu, stack) < stack.getCount()) {
                continue;
            }
            Candidate candidate = new Candidate(slotIndex, itemId, stack.getCount());
            if (!batch.classificationBatch) {
                return candidate;
            }
            int taken = batch.batchPolicy.priority(itemId);
            if (taken < fewestStacks) {
                best = candidate;
                fewestStacks = taken;
            }
        }
        return best;
    }

    private static int playerCapacity(
            AbstractContainerMenu menu,
            ItemStack stack
    ) {
        int capacity = 0;
        int reservedEmptySlots = 2;
        for (int slotIndex : playerSlots(menu)) {
            Slot slot = menu.getSlot(slotIndex);
            int space = MinecraftContainerInteractions.capacity(slot, stack);
            if (space > 0 && slot.getItem().isEmpty() && reservedEmptySlots-- > 0) continue;
            capacity += space;
        }
        return capacity;
    }

    private static boolean containerHasMatching(
            AbstractContainerMenu menu,
            ActiveWithdrawal batch
    ) {
        for (int slotIndex : containerSlots(menu)) {
            ItemStack stack = menu.getSlot(slotIndex).getItem();
            if (!stack.isEmpty() && batch.batchPolicy.matches(itemId(stack), batch.matchingItemIds)) {
                return true;
            }
        }
        return false;
    }

    private static List<Integer> playerSlots(AbstractContainerMenu menu) {
        return MinecraftContainerInteractions.transferSlots(menu, true);
    }

    private static List<Integer> containerSlots(AbstractContainerMenu menu) {
        return MinecraftContainerInteractions.slots(menu, false);
    }

    private ContainerItemCounts counts(AbstractContainerMenu menu, String key) {
        return new ContainerItemCounts(
                MinecraftContainerInteractions.serverCount(menu, playerSlots(menu), key),
                MinecraftContainerInteractions.serverCount(menu, containerSlots(menu), key),
                MinecraftInventoryPickups.count(minecraft, key));
    }

    private void closeContainer() {
        if (active != null) {
            active.visit.cancelNavigation();
            active.visit.closeMenu();
        }
    }

    private static String itemId(ItemStack stack) {
        return MinecraftItemIdentity.key(stack);
    }

    private static Set<String> checkedItemIds(Set<String> values) {
        Objects.requireNonNull(values, "matchingItemIds");
        Set<String> result = new LinkedHashSet<>();
        for (String value : values) {
            String itemId = value == null ? "" : value.trim();
            if (!itemId.isEmpty()) {
                result.add(itemId);
            }
        }
        return Set.copyOf(result);
    }

    private enum Phase {
        OPENING,
        READY,
        CONFIRMING
    }

    private record Candidate(int slot, String itemId, int count) {
    }

    private static final class ActiveWithdrawal {
        private MinecraftContainerVisit visit;
        private final Set<String> matchingItemIds;
        private final boolean classificationBatch;
        private final ContainerTransferReceipt receipt = new ContainerTransferReceipt();
        private ContainerTransferReceipt.Batch receiptBatch;
        private ClassificationBatchPolicy batchPolicy = new ClassificationBatchPolicy(Set.of());
        private Phase phase = Phase.OPENING;
        private Instant deadline;
        private String pendingItemId = "";
        private int pendingCount;
        private ContainerItemCounts before;
        private int confirmationPolls;
        private MinecraftContainerInteractions.Batch clicks;

        private ActiveWithdrawal(
                Set<String> matchingItemIds,
                boolean classificationBatch
        ) {
            this.matchingItemIds = matchingItemIds;
            this.classificationBatch = classificationBatch;
        }
    }
}
