package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.FoodConsumptionPort;
import dev.stowling.automation.FoodConsumptionResult;
import dev.stowling.automation.FoodStatus;
import dev.stowling.client.interaction.ClientActionScheduler;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

public final class MinecraftFoodConsumptionPort
        implements FoodConsumptionPort {
    private static final int EATING_TIMEOUT_TICKS = 100;
    private static final int EATING_START_RETRIES = 4;
    private static final int EATING_RETRY_INTERVAL_TICKS = 3;
    private final Minecraft minecraft;
    private final ClientActionScheduler scheduler;
    private final dev.stowling.automation.FoodUseGuard useGuard;
    private ActiveEating active;
    private final MinecraftContainerFoodAccess foodAccess;

    public MinecraftFoodConsumptionPort(
            Minecraft minecraft,
            ClientActionScheduler scheduler
    ) {
        this(minecraft, scheduler, new MinecraftContainerModule(minecraft));
    }

    public MinecraftFoodConsumptionPort(Minecraft minecraft, ClientActionScheduler scheduler,
            MinecraftContainerModule containers) {
        foodAccess = containers.food(scheduler);
        this.minecraft = Objects.requireNonNull(minecraft, "minecraft");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.useGuard = ((MinecraftFoodUseAccess) minecraft).stowling$foodUseGuard();
    }

    @Override
    public FoodStatus observe() {
        if (!scheduler.isClientThread()) {
            return FoodStatus.disconnected();
        }
        LocalPlayer player = minecraft.player;
        if (player == null || player.isRemoved()) {
            return FoodStatus.disconnected();
        }
        return new FoodStatus(
                true,
                player.getFoodData().getFoodLevel(),
                player.getFoodData().getSaturationLevel()
        );
    }

    @Override
    public FoodConsumptionResult startEating(String itemId) {
        return beginEating(itemId, null);
    }

    @Override
    public FoodConsumptionResult startEating(String itemId, Set<String> allowedKeys) {
        return beginEating(itemId, Set.copyOf(allowedKeys));
    }

    private FoodConsumptionResult beginEating(String itemId, Set<String> allowedKeys) {
        Objects.requireNonNull(itemId, "itemId");
        if (!scheduler.isClientThread()) {
            return FoodConsumptionResult.failed(
                    "自动进食必须在客户端线程执行"
            );
        }
        if (foodAccess.busy()) {
            return FoodConsumptionResult.failed("正在从食物箱取出食物");
        }
        if (active != null) {
            return FoodConsumptionResult.failed("已有进食操作正在进行");
        }
        if (minecraft.gui.screen() != null) {
            return FoodConsumptionResult.failed("请先关闭当前界面");
        }
        LocalPlayer player = minecraft.player;
        MultiPlayerGameMode gameMode = minecraft.gameMode;
        if (player == null || gameMode == null || player.isRemoved()) {
            return FoodConsumptionResult.failed("当前没有可进食的玩家");
        }
        int previousSelected = player.getInventory().getSelectedSlot();
        FoodSlot slot = findFoodSlot(player, itemId, allowedKeys);
        if (slot == null) {
            return FoodConsumptionResult.failed(
                    "背包中没有可用的指定食物: " + itemId
            );
        }
        swapFoodSlot(player, slot);
        ItemStack food = player.getInventory().getItem(slot.index());
        if (!MinecraftItemIdentity.foodMatches(food, itemId, allowedKeys)) {
            restoreFoodSlot(player, slot, previousSelected);
            return FoodConsumptionResult.failed("无法将指定食物放入使用槽");
        }
        String itemKey = MinecraftItemIdentity.key(food);
        int itemCountBefore = allowedKeys == null ? food.getCount() : playerItemCount(player,
                itemKey, slot.hand() == InteractionHand.OFF_HAND);
        int foodLevelBefore = player.getFoodData().getFoodLevel();
        if (slot.hotbar()) {
            player.getInventory().setSelectedSlot(slot.index());
            if (player.connection != null) {
                player.connection.send(new ServerboundSetCarriedItemPacket(
                        slot.index()
                ));
            }
        }
        boolean useKeyWasDown = minecraft.options.keyUse.isDown();
        if (!useKeyWasDown) {
            minecraft.options.keyUse.setDown(true);
        }
        InteractionResult result = gameMode.useItem(player, slot.hand());
        if (!result.consumesAction()) {
            if (!useKeyWasDown) {
                minecraft.options.keyUse.setDown(false);
            }
            restoreFoodSlot(player, slot, previousSelected);
            return FoodConsumptionResult.failed(
                    "无法使用指定食物: " + itemId
            );
        }
        active = new ActiveEating(
                itemId,
                itemKey,
                slot,
                previousSelected,
                foodLevelBefore,
                itemCountBefore,
                allowedKeys != null,
                !useKeyWasDown
        );
        useGuard.begin();
        return FoodConsumptionResult.pending("正在进食 " + itemId);
    }

    @Override
    public FoodConsumptionResult pollEating() {
        if (!scheduler.isClientThread()) {
            return FoodConsumptionResult.failed(
                    "自动进食必须在客户端线程执行"
            );
        }
        if (active == null) {
            return FoodConsumptionResult.failed("当前没有进食操作");
        }
        LocalPlayer player = minecraft.player;
        if (player == null || player.isRemoved()) {
            releaseUseKey();
            active = null;
            return FoodConsumptionResult.failed("进食时玩家不可用");
        }
        active.ticks++;
        if (active.ticks >= EATING_TIMEOUT_TICKS) {
            Map<String, Integer> consumed = consumedItems(player, active);
            player.stopUsingItem();
            releaseUseKey();
            restoreFoodSlot(player, active.slot, active.previousSelected);
            active = null;
            return FoodConsumptionResult.failed("进食超时", consumed);
        }
        if (player.isUsingItem()) {
            return FoodConsumptionResult.pending("正在进食 " + active.itemId);
        }
        if (active.ticks < 2) {
            return FoodConsumptionResult.pending(
                    "等待进食 " + active.itemId
            );
        }
        int foodAfter = player.getFoodData().getFoodLevel();
        int countAfter = remainingFoodCount(player, active);
        boolean consumed = countAfter < active.itemCountBefore
                || !active.restricted && foodAfter > active.foodLevelBefore;
        if (consumed) {
            Map<String, Integer> consumedItems = consumedItems(player, active);
            releaseUseKey();
            restoreFoodSlot(player, active.slot, active.previousSelected);
            active = null;
            return FoodConsumptionResult.succeeded(
                    "已完成一次进食",
                    consumedItems
            );
        }
        MultiPlayerGameMode gameMode = minecraft.gameMode;
        if (canRetryEating(player, gameMode)) {
            if (active.ticks < active.nextRetryTick) {
                return FoodConsumptionResult.pending("等待重试进食 " + active.itemId);
            }
            InteractionResult retry = gameMode.useItem(
                    player,
                    active.slot.hand()
            );
            active.useAttempts++;
            active.nextRetryTick = active.ticks
                    + EATING_RETRY_INTERVAL_TICKS;
            if (retry.consumesAction() || active.useAttempts < EATING_START_RETRIES) {
                return FoodConsumptionResult.pending(
                        "重新开始进食 " + active.itemId
                );
            }
        }
        releaseUseKey();
        restoreFoodSlot(player, active.slot, active.previousSelected);
        active = null;
        return FoodConsumptionResult.failed(
                "食物没有成功消耗（饱食度 "
                        + foodAfter
                        + "，剩余数量 "
                        + countAfter
                        + "）"
        );
    }

    @Override
    public void cancelEating() {
        if (!scheduler.isClientThread() && useGuard.blocksWorldUse()) {
            scheduler.execute(this::cancelEating);
            return;
        }
        if (scheduler.isClientThread()) {
            LocalPlayer player = minecraft.player;
            if (player != null) {
                player.stopUsingItem();
            }
            releaseUseKey();
            if (player != null && active != null) {
                restoreFoodSlot(player, active.slot, active.previousSelected);
            }
        }
        active = null;
    }

    @Override
    public FoodConsumptionResult startAcquiringFood(
            ContainerTarget target,
            String itemId
    ) {
        return startAcquiringFood(target, itemId, false);
    }

    @Override
    public FoodConsumptionResult startAcquiringFood(
            ContainerTarget target, String itemId, boolean replenish
    ) {
        return startAcquiringFood(target, itemId, replenish, replenish ? 64 : 1);
    }

    @Override
    public FoodConsumptionResult startAcquiringFood(
            ContainerTarget target, String itemId, boolean replenish, int count
    ) {
        return foodAccess.start(target, itemId, count, active != null);
    }

    @Override
    public FoodConsumptionResult pollAcquiringFood() {
        return foodAccess.poll();
    }

    @Override
    public void stopAcquiringAfterBatch() {
        foodAccess.stopAfterBatch();
    }

    @Override
    public void cancelAcquiringFood() {
        foodAccess.cancel();
    }

    private static FoodSlot findFoodSlot(
            LocalPlayer player, String itemId, Set<String> allowedKeys
    ) {
        Inventory inventory = player.getInventory();
        for (int slot = 0; slot < Inventory.getSelectionSize(); slot++) {
            if ((allowedKeys == null || MinecraftContainerInteractions.locked(slot))
                    && MinecraftItemIdentity.foodMatches(inventory.getItem(slot), itemId, allowedKeys)) {
                return new FoodSlot(slot, true, InteractionHand.MAIN_HAND, -1);
            }
        }
        if (allowedKeys == null
                && MinecraftItemIdentity.foodMatches(inventory.getItem(Inventory.SLOT_OFFHAND), itemId, allowedKeys)) {
            return new FoodSlot(Inventory.SLOT_OFFHAND, false, InteractionHand.OFF_HAND, -1);
        }
        if (player.containerMenu != player.inventoryMenu) {
            return null;
        }
        for (int index : MinecraftContainerInteractions.slots(player.inventoryMenu, true)) {
            Slot slot = player.inventoryMenu.getSlot(index);
            int inventoryIndex = slot.getContainerSlot();
            if (inventoryIndex >= Inventory.getSelectionSize() && inventoryIndex < 36
                    && (allowedKeys == null || MinecraftContainerInteractions.locked(inventoryIndex))
                    && MinecraftItemIdentity.foodMatches(slot.getItem(), itemId, allowedKeys)) {
                int target = java.util.stream.IntStream.range(0, 9)
                        .filter(candidate -> !MinecraftContainerInteractions.locked(candidate))
                        .findFirst().orElse(-1);
                if (target < 0) return null;
                return new FoodSlot(target, true, InteractionHand.MAIN_HAND, index);
            }
        }
        return null;
    }

    private static int remainingFoodCount(LocalPlayer player, ActiveEating eating) {
        if (eating.restricted) {
            return playerItemCount(player, eating.itemKey,
                    eating.slot.hand() == InteractionHand.OFF_HAND);
        }
        ItemStack stack = player.getInventory().getItem(eating.slot.index());
        return !stack.isEmpty() && eating.itemKey.equals(MinecraftItemIdentity.key(stack))
                ? stack.getCount() : 0;
    }

    private static Map<String, Integer> consumedItems(
            LocalPlayer player,
            ActiveEating eating
    ) {
        int countAfter = remainingFoodCount(player, eating);
        int consumed = Math.max(0, eating.itemCountBefore - countAfter);
        if (eating.restricted) {
            consumed = Math.min(consumed, 1);
        }
        if (!eating.restricted && consumed == 0
                && player.getFoodData().getFoodLevel()
                        > eating.foodLevelBefore) {
            consumed = 1;
        }
        return consumed > 0
                ? Map.of(eating.itemKey, consumed)
                : Map.of();
    }

    private static int playerItemCount(LocalPlayer player, String itemId) {
        return playerItemCount(player, itemId, false);
    }

    private static int playerItemCount(LocalPlayer player, String itemId, boolean includeOffhand) {
        if (player == null) {
            return 0;
        }
        Inventory inventory = player.getInventory();
        int count = 0;
        for (ItemStack stack : inventory.getNonEquipmentItems()) {
            if (!stack.isEmpty() && itemId.equals(MinecraftItemIdentity.key(stack))) {
                count = Math.addExact(count, stack.getCount());
            }
        }
        if (includeOffhand) {
            ItemStack offhand = inventory.getItem(Inventory.SLOT_OFFHAND);
            if (!offhand.isEmpty() && itemId.equals(MinecraftItemIdentity.key(offhand))) {
                count = Math.addExact(count, offhand.getCount());
            }
        }
        return count;
    }

    private boolean canRetryEating(
            LocalPlayer player,
            MultiPlayerGameMode gameMode
    ) {
        if (gameMode == null
                || minecraft.gui.screen() != null
                || active.useAttempts >= EATING_START_RETRIES) {
            return false;
        }
        ItemStack held = player.getItemInHand(active.slot.hand());
        return !held.isEmpty() && active.itemKey.equals(MinecraftItemIdentity.key(held));
    }

    private void releaseUseKey() {
        if (active != null && active.releaseUseKey) {
            minecraft.options.keyUse.setDown(false);
            active.releaseUseKey = false;
        }
        useGuard.end();
    }

    private void swapFoodSlot(LocalPlayer player, FoodSlot slot) {
        if (slot.swapIndex() >= 0 && player.containerMenu == player.inventoryMenu) {
            MinecraftContainerInteractions.clickForUse(minecraft, player.inventoryMenu,
                    slot.swapIndex(), slot.index(), ContainerInput.SWAP);
        }
    }

    private void restoreFoodSlot(LocalPlayer player, FoodSlot slot, int previousSelected) {
        swapFoodSlot(player, slot);
        if (!slot.hotbar()) {
            return;
        }
        player.getInventory().setSelectedSlot(previousSelected);
        if (player.connection != null) {
            player.connection.send(new ServerboundSetCarriedItemPacket(
                    previousSelected
            ));
        }
    }

    private record FoodSlot(
            int index,
            boolean hotbar,
            InteractionHand hand,
            int swapIndex
    ) {
    }

    private static final class ActiveEating {
        private final String itemId;
        private final String itemKey;
        private final FoodSlot slot;
        private final int previousSelected;
        private final int foodLevelBefore;
        private final int itemCountBefore;
        private final boolean restricted;
        private int nextRetryTick = EATING_RETRY_INTERVAL_TICKS;
        private int useAttempts = 1;
        private boolean releaseUseKey;
        private int ticks;

        private ActiveEating(
                String itemId,
                String itemKey,
                FoodSlot slot,
                int previousSelected,
                int foodLevelBefore,
                int itemCountBefore,
                boolean restricted,
                boolean releaseUseKey
        ) {
            this.itemId = itemId;
            this.itemKey = itemKey;
            this.slot = slot;
            this.previousSelected = previousSelected;
            this.foodLevelBefore = foodLevelBefore;
            this.itemCountBefore = itemCountBefore;
            this.restricted = restricted;
            this.releaseUseKey = releaseUseKey;
        }
    }
}
