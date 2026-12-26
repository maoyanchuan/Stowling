package dev.stowling.client.modules;

import com.stowling.modules.cache.ContainerKey;
import com.stowling.modules.cache.ContainerSnapshot;
import com.stowling.modules.container.ContainerRequest;
import com.stowling.modules.container.ContainerState;
import com.stowling.modules.inventory.InventorySlot;
import com.stowling.modules.movement.MovementMode;
import com.stowling.modules.movement.MovementState;
import com.stowling.modules.scan.ScanArea;
import com.stowling.modules.scan.ScanListener;
import com.stowling.modules.scan.ScanRequest;
import com.stowling.modules.scan.ScanState;
import com.stowling.modules.scheduler.SchedulerServices;
import com.stowling.modules.shulker.ShulkerController;
import com.stowling.modules.shulker.ShulkerState;
import com.stowling.modules.warehouse.WarehouseScope;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;

public interface DroppedItemPickupAccess {
    boolean canRun();

    BlockPos playerPosition();

    List<InventorySlot> inventorySlots();

    boolean isEmptyShulkerSlot(int slotIndex);

    default boolean hasAuthorizedPickaxe() {
        return true;
    }

    boolean startScan(ScanRequest request, ScanListener listener);

    ScanState scanState();

    void cancelScan();

    BlockPos locateDroppedItem(UUID entityId, ScanArea pickupArea);

    MovementState moveTo(BlockPos pos, Identifier dimension, boolean moveToContainer, boolean start);

    void cancelMove();

    ContainerState containerState();

    boolean startContainer(ContainerRequest request);

    void cancelContainer();

    ShulkerState shulkerState();

    boolean placeShulker(InventorySlot slot, Identifier dimension);

    boolean recoverShulker(UUID boxId);

    void cancelShulker();

    void discover(ContainerKey key);

    void observe(ContainerKey key, ContainerSnapshot snapshot);

    List<ContainerKey> containers(WarehouseScope scope);

    List<ContainerKey> pendingReview(WarehouseScope scope);

    ContainerSnapshot peek(ContainerKey key);

    default boolean inventoryFull() {
        List<InventorySlot> unlocked = inventorySlots().stream()
                .filter(slot -> slot.index() >= 0 && slot.index() < 36 && !slot.locked())
                .toList();
        return !unlocked.isEmpty() && unlocked.stream().noneMatch(InventorySlot::isEmpty);
    }

    default boolean hasStorableItems() {
        return inventorySlots().stream().anyMatch(slot -> slot.index() >= 0 && slot.index() < 36
                && !slot.locked() && !slot.isEmpty());
    }

    default WarehouseScope scope(List<ScanArea> areas) {
        List<WarehouseScope.Area> regions = areas.stream()
                .<WarehouseScope.Area>map(area -> new WarehouseScope.Region(area, WarehouseScope.Mode.TASK))
                .toList();
        return new WarehouseScope(regions, WarehouseScope.Filter.ANY, Set.of());
    }

    static boolean isShulkerStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        if (stack.getItem() instanceof BlockItem blockItem
                && blockItem.getBlock() instanceof ShulkerBoxBlock) {
            return true;
        }
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        return id.endsWith("shulker_box");
    }

    static boolean isEmptyShulkerStack(ItemStack stack) {
        if (!isShulkerStack(stack)) {
            return false;
        }
        if (stack.has(DataComponents.CONTAINER_LOOT)) {
            return false;
        }
        ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
        return contents == null || !contents.nonEmptyItems().iterator().hasNext();
    }

    static String itemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    final class Shared implements DroppedItemPickupAccess {
        public static final String ACTOR = "dropped_item_pickup";
        private final Minecraft minecraft;
        private final SchedulerServices services;

        public Shared(Minecraft minecraft, SchedulerServices services) {
            this.minecraft = Objects.requireNonNull(minecraft, "minecraft");
            this.services = Objects.requireNonNull(services, "services");
        }

        @Override
        public boolean canRun() {
            var player = minecraft.player;
            return minecraft.level != null && player != null && !player.isRemoved()
                    && !player.isCreative() && !player.isSpectator();
        }

        @Override
        public BlockPos playerPosition() {
            return minecraft.player == null ? BlockPos.ZERO : minecraft.player.blockPosition();
        }

        @Override
        public List<InventorySlot> inventorySlots() {
            return services.inventory().slots();
        }

        @Override
        public boolean isEmptyShulkerSlot(int slotIndex) {
            var player = minecraft.player;
            if (player == null || slotIndex < 0 || slotIndex >= 36) {
                return false;
            }
            if (services.inventory().isLocked(slotIndex)) {
                return false;
            }
            return isEmptyShulkerStack(player.getInventory().getItem(slotIndex));
        }

        @Override
        public boolean hasAuthorizedPickaxe() {
            var player = minecraft.player;
            if (player == null) {
                return false;
            }
            var shulkerAccess = services.inventory().forActor(ShulkerController.ACTOR);
            for (InventorySlot slot : services.inventory().slots()) {
                if (slot.locked()
                        && slot.allowedActors().contains(ShulkerController.ACTOR)
                        && shulkerAccess.canUse(slot.index())
                        && player.getInventory().getItem(slot.index()).is(ItemTags.PICKAXES)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean startScan(ScanRequest request, ScanListener listener) {
            return services.scan().start(request, listener);
        }

        @Override
        public ScanState scanState() {
            return services.scan().getState();
        }

        @Override
        public void cancelScan() {
            services.scan().cancel();
        }

        @Override
        public BlockPos locateDroppedItem(UUID entityId, ScanArea pickupArea) {
            if (minecraft.level == null) {
                return null;
            }
            var entity = minecraft.level.getEntity(entityId);
            if (!(entity instanceof ItemEntity item) || item.isRemoved() || !item.isAlive()
                    || item.getItem().isEmpty() || !pickupArea.intersects(item.getBoundingBox())) {
                return null;
            }
            return item.blockPosition();
        }

        @Override
        public MovementState moveTo(BlockPos pos, Identifier dimension, boolean moveToContainer,
                boolean start) {
            MovementMode mode = moveToContainer ? MovementMode.INTERACT : MovementMode.STAND_AUTO;
            if (start && !services.movement().moveTo(pos, dimension, mode)) {
                return services.movement().getState();
            }
            return services.movement().getState();
        }

        @Override
        public void cancelMove() {
            services.movement().cancel();
        }

        @Override
        public ContainerState containerState() {
            return services.container().getState();
        }

        @Override
        public boolean startContainer(ContainerRequest request) {
            return services.container().start(request);
        }

        @Override
        public void cancelContainer() {
            services.container().cancel();
        }

        @Override
        public ShulkerState shulkerState() {
            return services.shulker().getState();
        }

        @Override
        public boolean placeShulker(InventorySlot slot, Identifier dimension) {
            return services.shulker().place(ACTOR, slot, dimension, null);
        }

        @Override
        public boolean recoverShulker(UUID boxId) {
            return services.shulker().recover(boxId);
        }

        @Override
        public void cancelShulker() {
            services.shulker().cancel();
        }

        @Override
        public void discover(ContainerKey key) {
            services.warehouse().discover(key);
        }

        @Override
        public void observe(ContainerKey key, ContainerSnapshot snapshot) {
            if (key != null && services.warehouse().contains(key)) {
                services.warehouse().observe(key, snapshot, Instant.now());
            }
        }

        @Override
        public List<ContainerKey> containers(WarehouseScope scope) {
            return services.warehouse().containers(scope);
        }

        @Override
        public List<ContainerKey> pendingReview(WarehouseScope scope) {
            return services.warehouse().pendingReview(scope, Instant.now());
        }

        @Override
        public ContainerSnapshot peek(ContainerKey key) {
            return services.warehouse().peek(key, Instant.now())
                    .map(view -> view.current())
                    .orElse(null);
        }
    }
}
