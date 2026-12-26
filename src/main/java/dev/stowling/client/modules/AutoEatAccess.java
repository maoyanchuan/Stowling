package dev.stowling.client.modules;

import com.stowling.modules.cache.ContainerKey;
import com.stowling.modules.cache.ContainerSnapshot;
import com.stowling.modules.container.ContainerAction;
import com.stowling.modules.container.ContainerRequest;
import com.stowling.modules.container.ContainerState;
import com.stowling.modules.container.ContainerStatus;
import com.stowling.modules.inventory.InventoryController;
import com.stowling.modules.inventory.InventoryResult;
import com.stowling.modules.inventory.InventorySlot;
import com.stowling.modules.movement.MovementState;
import com.stowling.modules.scheduler.SchedulerServices;
import com.stowling.modules.warehouse.WarehouseScope;
import dev.stowling.client.automation.MinecraftFoodUseAccess;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;

interface AutoEatAccess {
    boolean canRunMeal();

    boolean hasOpenScreen();

    int foodLevel();

    boolean canEatMore();

    boolean isPlayerUsingItem();

    List<InventorySlot> slots();

    InventorySlot slot(int index);

    Set<Integer> workSlots();

    int selectedSlot();

    boolean canUse(int index);

    boolean canUseSelected();

    InventoryResult selectHotbar(int hotbar);

    InventoryResult equip(int from, int hotbar);

    InventoryResult swap(int first, int second);

    void restoreSelectedSlot(int hotbar);

    boolean lockForAutoEat(int index);

    void beginFoodUseGuard();

    void endFoodUseGuard();

    boolean startUsingMainHand();

    void setUseKeyDown(boolean down);

    List<ContainerKey> stockContainers(WarehouseScope scope, String itemId, Instant at);

    ContainerKey registeredContainerAt(Identifier dimension, BlockPos pos);

    MovementState moveTo(BlockPos pos, Identifier dimension, boolean start);

    void cancelMove();

    ContainerState withdrawFood(BlockPos pos, Identifier dimension, Set<Integer> playerSlots,
            String itemId, int amount, boolean start);

    void cancelContainer();

    void observe(ContainerKey key, ContainerSnapshot snapshot, Instant observedAt);

    final class Shared implements AutoEatAccess {
        private final Minecraft minecraft;
        private final SchedulerServices services;
        private final InventoryController.Access inventoryAccess;
        private final BackpackBridge backpack;

        Shared(Minecraft minecraft, SchedulerServices services, BackpackBridge backpack) {
            this.minecraft = Objects.requireNonNull(minecraft, "minecraft");
            this.services = Objects.requireNonNull(services, "services");
            this.inventoryAccess = services.inventory().forActor(AutoEatSchedulerTask.ACTOR);
            this.backpack = backpack;
        }

        @Override
        public boolean canRunMeal() {
            var player = minecraft.player;
            return minecraft.level != null && player != null && !player.isRemoved()
                    && !player.isCreative() && !player.isSpectator();
        }

        @Override
        public boolean hasOpenScreen() {
            return minecraft.gui != null && minecraft.gui.screen() != null;
        }

        @Override
        public int foodLevel() {
            return minecraft.player == null ? 20 : minecraft.player.getFoodData().getFoodLevel();
        }

        @Override
        public boolean canEatMore() {
            return minecraft.player != null && minecraft.player.canEat(false);
        }

        @Override
        public boolean isPlayerUsingItem() {
            return minecraft.player != null && minecraft.player.isUsingItem();
        }

        @Override
        public List<InventorySlot> slots() {
            return services.inventory().slots();
        }

        @Override
        public InventorySlot slot(int index) {
            return services.inventory().slot(index);
        }

        @Override
        public Set<Integer> workSlots() {
            return services.inventory().layout().workSlots();
        }

        @Override
        public int selectedSlot() {
            return inventoryAccess.selectedSlot();
        }

        @Override
        public boolean canUse(int index) {
            return inventoryAccess.canUse(index);
        }

        @Override
        public boolean canUseSelected() {
            return inventoryAccess.canUseSelected();
        }

        @Override
        public InventoryResult selectHotbar(int hotbar) {
            InventoryResult result = inventoryAccess.select(hotbar);
            if (result == InventoryResult.SUCCESS) {
                syncCarriedSlot(hotbar);
            }
            return result;
        }

        @Override
        public InventoryResult equip(int from, int hotbar) {
            InventoryResult result = inventoryAccess.equip(from, hotbar);
            if (result == InventoryResult.SUCCESS) {
                syncCarriedSlot(hotbar);
            }
            return result;
        }

        private void syncCarriedSlot(int hotbar) {
            var player = minecraft.player;
            if (player != null && player.connection != null
                    && hotbar >= 0 && hotbar < InventoryController.HOTBAR_SIZE) {
                player.connection.send(new ServerboundSetCarriedItemPacket(hotbar));
            }
        }

        @Override
        public InventoryResult swap(int first, int second) {
            return inventoryAccess.swap(first, second);
        }

        @Override
        public void restoreSelectedSlot(int hotbar) {
            var player = minecraft.player;
            if (player == null || hotbar < 0 || hotbar >= InventoryController.HOTBAR_SIZE) {
                return;
            }
            player.getInventory().setSelectedSlot(hotbar);
            if (player.connection != null) {
                player.connection.send(new ServerboundSetCarriedItemPacket(hotbar));
            }
        }

        @Override
        public boolean lockForAutoEat(int index) {
            var current = services.inventory().slot(index);
            if (current.isEmpty()) {
                return false;
            }
            Set<String> actors = Set.of(AutoEatSchedulerTask.ACTOR);
            if (current.locked() && current.allowedActors().contains(AutoEatSchedulerTask.ACTOR)) {
                if (backpack != null && current.itemId() != null) {
                    backpack.recordAutoLock(index, current.itemId(), actors);
                }
                return true;
            }
            boolean ok = services.inventory().lock(index, current.revision(), actors)
                    == InventoryResult.SUCCESS;
            if (ok && backpack != null && current.itemId() != null) {
                backpack.recordAutoLock(index, current.itemId(), actors);
            }
            return ok;
        }

        @Override
        public void beginFoodUseGuard() {
            if (minecraft instanceof MinecraftFoodUseAccess guardAccess) {
                guardAccess.stowling$foodUseGuard().begin();
            }
        }

        @Override
        public void endFoodUseGuard() {
            if (minecraft instanceof MinecraftFoodUseAccess guardAccess) {
                guardAccess.stowling$foodUseGuard().end();
            }
        }

        @Override
        public boolean startUsingMainHand() {
            if (minecraft.player == null || minecraft.gameMode == null) {
                return false;
            }
            syncCarriedSlot(minecraft.player.getInventory().getSelectedSlot());
            minecraft.gameMode.useItem(minecraft.player, InteractionHand.MAIN_HAND);
            return true;
        }

        @Override
        public void setUseKeyDown(boolean down) {
            if (minecraft.options != null && minecraft.options.keyUse != null) {
                minecraft.options.keyUse.setDown(down);
            }
        }

        @Override
        public List<ContainerKey> stockContainers(WarehouseScope scope, String itemId, Instant at) {
            Identifier id = Identifier.tryParse(itemId);
            if (scope == null || id == null) {
                return List.of();
            }
            var stock = services.warehouse().stock(scope, id, at);
            BlockPos origin = minecraft.player == null
                    ? BlockPos.ZERO : minecraft.player.blockPosition();
            return stock.byContainer().entrySet().stream()
                    .filter(entry -> entry.getValue() != null && entry.getValue() > 0)
                    .map(java.util.Map.Entry::getKey)
                    .sorted(Comparator.comparingDouble(key -> key.position().distSqr(origin)))
                    .toList();
        }

        @Override
        public ContainerKey registeredContainerAt(Identifier dimension, BlockPos pos) {
            for (var type : com.stowling.modules.cache.ContainerType.values()) {
                var key = new ContainerKey(dimension, pos, type);
                if (services.warehouse().contains(key)) {
                    return key;
                }
            }
            return null;
        }

        @Override
        public MovementState moveTo(BlockPos pos, Identifier dimension, boolean start) {
            var movement = services.movement();
            if (start && !movement.moveTo(pos, dimension, true)) {
                return MovementState.failedOrCancelled("无法开始移动到食物来源");
            }
            return movement.getState();
        }

        @Override
        public void cancelMove() {
            services.movement().cancel();
        }

        @Override
        public ContainerState withdrawFood(BlockPos pos, Identifier dimension,
                Set<Integer> playerSlots, String itemId, int amount, boolean start) {
            var container = services.container();
            if (start) {
                var request = new ContainerRequest(pos, dimension, AutoEatSchedulerTask.ACTOR,
                        playerSlots, ContainerAction.withdraw(itemId, amount));
                if (!container.start(request)) {
                    return new ContainerState(ContainerStatus.BUSY, 0,
                            List.of(), List.of(), List.of());
                }
            }
            return container.getState();
        }

        @Override
        public void cancelContainer() {
            services.container().cancel();
        }

        @Override
        public void observe(ContainerKey key, ContainerSnapshot snapshot, Instant observedAt) {
            if (key != null && services.warehouse().contains(key)) {
                services.warehouse().observe(key, snapshot, observedAt);
            }
        }
    }
}
