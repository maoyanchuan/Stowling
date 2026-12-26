package dev.stowling.client.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.stowling.modules.cache.ContainerKey;
import com.stowling.modules.cache.ContainerSnapshot;
import com.stowling.modules.cache.ContainerType;
import com.stowling.modules.container.ContainerAction;
import com.stowling.modules.container.ContainerRequest;
import com.stowling.modules.container.ContainerState;
import com.stowling.modules.container.ContainerStatus;
import com.stowling.modules.inventory.InventorySlot;
import com.stowling.modules.movement.MovementState;
import com.stowling.modules.scan.BoxScanArea;
import com.stowling.modules.scan.EntityObservation;
import com.stowling.modules.scan.ItemObservation;
import com.stowling.modules.scan.ScanArea;
import com.stowling.modules.scan.ScanListener;
import com.stowling.modules.scan.ScanRequest;
import com.stowling.modules.scan.ScanState;
import com.stowling.modules.scan.ScanStatus;
import com.stowling.modules.scheduler.InterruptCause;
import com.stowling.modules.scheduler.SchedulerServices;
import com.stowling.modules.scheduler.SchedulerTaskContext;
import com.stowling.modules.scheduler.SchedulerTaskRequest;
import com.stowling.modules.scheduler.TaskPriority;
import com.stowling.modules.scheduler.TaskStep;
import com.stowling.modules.shulker.PlacedBox;
import com.stowling.modules.shulker.ShulkerState;
import com.stowling.modules.shulker.ShulkerStatus;
import com.stowling.modules.warehouse.WarehouseScope;
import dev.stowling.v2.model.CacheIntakePolicy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class DroppedItemPickupSchedulerTaskTest {
    private static final Identifier DIMENSION = Identifier.parse("minecraft:overworld");
    private static final ScanArea PICKUP_AREA = new BoxScanArea(
            DIMENSION, new BlockPos(-8, 60, -8), new BlockPos(8, 70, 8));
    private static final ScanArea CACHE_AREA = new BoxScanArea(
            DIMENSION, new BlockPos(10, 64, 0), new BlockPos(12, 64, 0));
    private static final ScanArea EMPTY_BOX_AREA = new BoxScanArea(
            DIMENSION, new BlockPos(20, 64, 0), new BlockPos(20, 64, 0));

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(VanillaRegistries.createLookup())
                .forEach(components -> components.apply());
    }

    @Test
    void collectsBatchAndDepositsAllUnlockedIncludingHotbarInSingleOpen() {
        var access = new FakeAccess();
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        access.putContainer(cacheKey, emptyChest(27), false);
        access.setSlot(0, new ItemStack(Items.STONE, 12), false); // hotbar unlocked -> must deposit
        access.setSlot(1, new ItemStack(Items.DIAMOND_PICKAXE, 1), true); // hotbar locked -> must stay
        access.setSlot(9, new ItemStack(Items.COBBLESTONE, 16), false); // work slot unlocked -> must deposit

        UUID dropA = UUID.randomUUID();
        UUID dropB = UUID.randomUUID();
        access.addDrop(dropA, new BlockPos(2, 64, 0), new ItemStack(Items.DIRT, 8));
        access.addDrop(dropB, new BlockPos(4, 64, 0), new ItemStack(Items.SAND, 8));

        var task = createTask(access, false, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        TaskStep result = runUntilFinished(task, 200);

        assertEquals(TaskStep.Status.SUCCESS, result.status());
        assertEquals(1, access.depositOpens, "Both drops and unlocked hotbar/work items should deposit in one container open");
        assertTrue(access.slotStack(0).isEmpty());
        assertTrue(access.slotStack(9).isEmpty());
        assertFalse(access.slotStack(1).isEmpty(), "Locked hotbar item must remain untouched");
        assertTrue(access.lastDepositRequest.playerSlots().contains(0));
        assertTrue(access.lastDepositRequest.playerSlots().contains(9));
        assertFalse(access.lastDepositRequest.playerSlots().contains(1));
    }

    @Test
    void switchesTargetWithoutRescanningWhenDropDisappearsMidMove() {
        var access = new FakeAccess();
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        access.putContainer(cacheKey, emptyChest(27), false);

        UUID vanished = UUID.randomUUID();
        UUID remaining = UUID.randomUUID();
        access.addDrop(vanished, new BlockPos(2, 64, 0), new ItemStack(Items.STONE, 4));
        access.addDrop(remaining, new BlockPos(5, 64, 0), new ItemStack(Items.DIRT, 4));
        access.vanishOnMoveTick.add(vanished);

        var task = createTask(access, false, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        TaskStep result = runUntilFinished(task, 200);

        assertEquals(TaskStep.Status.SUCCESS, result.status());
        assertEquals(2, access.dropScanRequests, "Initial scan + post-deposit confirmation scan only");
        assertEquals(1, access.depositOpens);
    }

    @Test
    void reportsAndSkipsUnreachableDropWhileCollectingReachableOnes() {
        var access = new FakeAccess();
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        access.putContainer(cacheKey, emptyChest(27), false);

        UUID blocked = UUID.randomUUID();
        UUID reachable = UUID.randomUUID();
        access.addDrop(blocked, new BlockPos(1, 64, 0), new ItemStack(Items.IRON_INGOT, 2));
        access.addDrop(reachable, new BlockPos(3, 64, 0), new ItemStack(Items.GOLD_INGOT, 2));
        access.unreachablePositions.add(new BlockPos(1, 64, 0));

        var task = createTask(access, false, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        TaskStep result = runUntilFinished(task, 200);

        assertEquals(TaskStep.Status.SUCCESS, result.status());
        assertTrue(result.reason().contains("已跳过 1 个无法到达的掉落物"));
        assertEquals(1, access.depositOpens);
    }

    @Test
    void passesRawDropPositionToMovementAutoAlignAndFailsWhenAllDropsAreUnreachable() {
        var access = new FakeAccess();
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        access.putContainer(cacheKey, emptyChest(27), false);

        // Two drops resting on block (8, -60, 8), so drop entities sit in air at (8, -59, 8)
        BlockPos dropAirPos = new BlockPos(8, -59, 8);
        access.addDrop(UUID.randomUUID(), dropAirPos, new ItemStack(Items.STONE, 2));
        access.addDrop(UUID.randomUUID(), dropAirPos, new ItemStack(Items.DIRT, 2));
        access.unreachablePositions.add(dropAirPos);

        var task = createTask(access, false, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        TaskStep result = runUntilFinished(task, 200);

        assertEquals(TaskStep.Status.FAILED, result.status());
        assertEquals(dropAirPos, access.lastDropMoveTarget,
                "Task passes raw drop position directly and lets MovementMode.STAND_AUTO align feet");
        assertTrue(result.reason().contains("无法到达检测范围内的全部 2 个掉落物"));
        assertEquals(1, result.reason().split("无法到达掉落物 \\[8, -59, 8\\]", -1).length - 1,
                "Duplicate failure lines for the same position must be deduplicated");
    }

    @Test
    void yieldsOnlyAtSafeBoundariesBeforePlanningNextRoundOrNextBox() {
        var access = new FakeAccess();
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        access.putContainer(cacheKey, emptyChest(27), false);
        access.addDrop(UUID.randomUUID(), new BlockPos(2, 64, 0), new ItemStack(Items.STONE, 4));
        access.moveDelayTicks = 2;

        var task = createTask(access, false, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        var context = new SchedulerTaskContext(new Services(), 0);

        assertTrue(task.canInterrupt(context, InterruptCause.TEMPORARY_PAUSE));
        task.tick(context); // PLAN_ROUND -> SCAN_DROPS
        assertFalse(task.canInterrupt(context, InterruptCause.TEMPORARY_PAUSE));

        boolean observedSafeYieldAfterDeposit = false;
        for (int i = 0; i < 120; i++) {
            TaskStep step = task.tick(context);
            if (access.depositOpens > 0 && task.canInterrupt(context, InterruptCause.TEMPORARY_PAUSE)) {
                observedSafeYieldAfterDeposit = true;
            }
            if (step.status() != TaskStep.Status.RUNNING) {
                break;
            }
        }
        assertTrue(observedSafeYieldAfterDeposit,
                "Must open safe yield point after depositing before planning next round; depositOpens="
                        + access.depositOpens + " progress=" + task.progress());
    }

    @Test
    void packsSameItemMidPickupWhenThresholdReachedWithSinglePlaceAndRecover() {
        var access = new FakeAccess();
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        List<ItemStack> chest = emptyChest(10);
        for (int i = 0; i < 7; i++) {
            chest.set(i, new ItemStack(Items.COBBLESTONE, 64));
        }
        chest.set(7, new ItemStack(Items.DIRT, 16));
        access.putContainer(cacheKey, chest, false);

        var emptyBoxKey = new ContainerKey(DIMENSION, new BlockPos(20, 64, 0), ContainerType.CHEST);
        List<ItemStack> emptyChest = emptyChest(9);
        emptyChest.set(0, new ItemStack(Items.SHULKER_BOX, 1));
        access.putContainer(emptyBoxKey, emptyChest, false);

        // One more item drops -> deposit pushes occupancy to 9/10 = 90% >= 80% threshold
        access.addDrop(UUID.randomUUID(), new BlockPos(2, 64, 0), new ItemStack(Items.COBBLESTONE, 32));

        var task = createTask(access, true, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        TaskStep result = runUntilFinished(task, 300);

        assertEquals(TaskStep.Status.SUCCESS, result.status());
        assertEquals(0, access.baselineReadOpens, "Trusted cache container must not be re-read");
        assertEquals(1, access.shulkerPlaces,
                "Must place shulker exactly once per box; reason=" + result.reason()
                        + " depositOpens=" + access.depositOpens + " progress=" + task.progress());
        assertEquals(1, access.shulkerRecovers, "Must recover shulker exactly once per box");
        assertEquals(1, access.shulkerFillOpens, "Must fill shulker in a single container open");
        assertTrue(result.reason().contains("已打包 1 盒"));
    }

    @Test
    void packsMixedItemsToFreeSpaceAndResumesCollecting() {
        var access = new FakeAccess();
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        List<ItemStack> chest = emptyChest(10);
        chest.set(0, new ItemStack(Items.STONE, 64));
        chest.set(1, new ItemStack(Items.DIRT, 64));
        chest.set(2, new ItemStack(Items.SAND, 64));
        chest.set(3, new ItemStack(Items.GRAVEL, 64));
        chest.set(4, new ItemStack(Items.OAK_PLANKS, 64));
        chest.set(5, new ItemStack(Items.GLASS, 64));
        chest.set(6, new ItemStack(Items.BRICKS, 64));
        chest.set(7, new ItemStack(Items.CLAY, 64));
        access.putContainer(cacheKey, chest, false);

        var emptyBoxKey = new ContainerKey(DIMENSION, new BlockPos(20, 64, 0), ContainerType.CHEST);
        List<ItemStack> emptyChest = emptyChest(9);
        emptyChest.set(0, new ItemStack(Items.SHULKER_BOX, 1));
        access.putContainer(emptyBoxKey, emptyChest, false);

        access.addDrop(UUID.randomUUID(), new BlockPos(2, 64, 0), new ItemStack(Items.ANDESITE, 16));

        var task = createTask(access, true, 80, CacheIntakePolicy.PackingMode.MIXED_ITEM);
        TaskStep result = runUntilFinished(task, 300);

        assertEquals(TaskStep.Status.SUCCESS, result.status());
        assertEquals(1, access.shulkerPlaces,
                "Mixed pack reason=" + result.reason()
                        + " depositOpens=" + access.depositOpens + " progress=" + task.progress());
        assertEquals(1, access.shulkerRecovers);
        assertEquals(1, access.shulkerFillOpens);
        assertTrue(access.filledShulkerSlotCount >= 8,
                "Mixed packing should pack all loose stacks together instead of stopping at 2 slots");
    }

    @Test
    void failsClearlyWhenCacheIsFullAndPackingDisabled() {
        var access = new FakeAccess();
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        List<ItemStack> fullChest = emptyChest(2);
        fullChest.set(0, new ItemStack(Items.STONE, 64));
        fullChest.set(1, new ItemStack(Items.DIRT, 64));
        access.putContainer(cacheKey, fullChest, false);
        access.setSlot(9, new ItemStack(Items.COBBLESTONE, 16), false);

        var task = createTask(access, false, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        TaskStep result = runUntilFinished(task, 120);

        assertEquals(TaskStep.Status.FAILED, result.status());
        assertTrue(result.reason().contains("缓存区已满"));
    }

    @Test
    void skipsPackingBeforePlacingBoxWhenNoAuthorizedPickaxe() {
        var access = new FakeAccess();
        access.authorizedPickaxe = false;
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        List<ItemStack> chest = emptyChest(10);
        for (int i = 0; i < 7; i++) {
            chest.set(i, new ItemStack(Items.COBBLESTONE, 64));
        }
        chest.set(7, new ItemStack(Items.DIRT, 16));
        access.putContainer(cacheKey, chest, false);

        var emptyBoxKey = new ContainerKey(DIMENSION, new BlockPos(20, 64, 0), ContainerType.CHEST);
        List<ItemStack> emptyChest = emptyChest(9);
        emptyChest.set(0, new ItemStack(Items.SHULKER_BOX, 1));
        access.putContainer(emptyBoxKey, emptyChest, false);

        access.addDrop(UUID.randomUUID(), new BlockPos(2, 64, 0), new ItemStack(Items.COBBLESTONE, 32));

        var task = createTask(access, true, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        TaskStep result = runUntilFinished(task, 200);

        assertEquals(TaskStep.Status.SUCCESS, result.status());
        assertEquals(0, access.shulkerPlaces, "Must not place any shulker box when no locked pickaxe exists");
        assertEquals(0, access.shulkerRecovers);
        assertEquals(1, access.depositOpens);
        assertTrue(result.reason().contains("背包中没有已锁定的镐子"));
    }

    @Test
    void failsTaskWhenPlacedShulkerCannotBeRecovered() {
        var access = new FakeAccess();
        access.recoverFailure = ShulkerStatus.NO_PICKAXE;
        var cacheKey = new ContainerKey(DIMENSION, new BlockPos(10, 64, 0), ContainerType.CHEST);
        List<ItemStack> chest = emptyChest(10);
        for (int i = 0; i < 7; i++) {
            chest.set(i, new ItemStack(Items.COBBLESTONE, 64));
        }
        chest.set(7, new ItemStack(Items.DIRT, 16));
        access.putContainer(cacheKey, chest, false);

        var emptyBoxKey = new ContainerKey(DIMENSION, new BlockPos(20, 64, 0), ContainerType.CHEST);
        List<ItemStack> emptyChest = emptyChest(9);
        emptyChest.set(0, new ItemStack(Items.SHULKER_BOX, 1));
        access.putContainer(emptyBoxKey, emptyChest, false);

        access.addDrop(UUID.randomUUID(), new BlockPos(2, 64, 0), new ItemStack(Items.COBBLESTONE, 32));

        var task = createTask(access, true, 80, CacheIntakePolicy.PackingMode.SAME_ITEM);
        TaskStep result = runUntilFinished(task, 250);

        assertEquals(TaskStep.Status.FAILED, result.status());
        assertEquals(1, access.shulkerPlaces);
        assertEquals(1, access.shulkerRecovers);
        assertTrue(result.reason().contains("回收已放置的潜影盒失败"));
    }

    private static DroppedItemPickupSchedulerTask createTask(FakeAccess access, boolean packing,
            int threshold, CacheIntakePolicy.PackingMode mode) {
        var parameters = new DroppedItemPickupParameters(
                PICKUP_AREA, List.of(CACHE_AREA), List.of(EMPTY_BOX_AREA),
                packing, threshold, mode, null, 0, DIMENSION);
        return new DroppedItemPickupSchedulerTask(
                new SchedulerTaskRequest("pickup-test", DroppedItemPickupSchedulerTask.TYPE,
                        TaskPriority.NORMAL, Set.of(), OptionalLong.empty(), parameters),
                access);
    }

    private static TaskStep runUntilFinished(DroppedItemPickupSchedulerTask task, int maxTicks) {
        var context = new SchedulerTaskContext(new Services(), 0);
        TaskStep last = TaskStep.running();
        for (int i = 0; i < maxTicks; i++) {
            last = task.tick(context);
            if (last.status() != TaskStep.Status.RUNNING) {
                return last;
            }
        }
        return last;
    }

    private static List<ItemStack> emptyChest(int size) {
        List<ItemStack> list = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            list.add(ItemStack.EMPTY);
        }
        return list;
    }

    private static final class FakeAccess implements DroppedItemPickupAccess {
        private final ItemStack[] inventory = new ItemStack[36];
        private final boolean[] locked = new boolean[36];
        private final Map<UUID, DropEntry> drops = new LinkedHashMap<>();
        private final Set<UUID> vanishOnMoveTick = new LinkedHashSet<>();
        private final Set<BlockPos> unreachablePositions = new LinkedHashSet<>();
        private final Map<ContainerKey, List<ItemStack>> containers = new LinkedHashMap<>();
        private final Set<ContainerKey> pendingReview = new LinkedHashSet<>();

        private BlockPos playerPos = BlockPos.ZERO;
        private ScanState scanState = new ScanState(ScanStatus.IDLE, null, 0, 0, 0, 0, 0);
        private MovementState movementState = MovementState.success();
        private ContainerState containerState = new ContainerState(ContainerStatus.IDLE, 0, List.of(), List.of(), List.of());
        private ShulkerState shulkerState = new ShulkerState(ShulkerStatus.IDLE, false, null, null, List.of());
        private BlockPos activePlacedBoxPos;
        private UUID activePlacedBoxId;
        private List<ItemStack> activePlacedBoxContents = emptyChest(27);

        private int moveDelayTicks;
        private int remainingMoveTicks;
        private int dropScanRequests;
        private int baselineReadOpens;
        private int depositOpens;
        private int shulkerPlaces;
        private int shulkerRecovers;
        private int shulkerFillOpens;
        private int filledShulkerSlotCount;
        private ContainerRequest lastDepositRequest;
        private BlockPos lastDropMoveTarget;
        private boolean authorizedPickaxe = true;
        private ShulkerStatus recoverFailure;

        private record DropEntry(UUID id, BlockPos pos, ItemStack stack) {
        }

        FakeAccess() {
            for (int i = 0; i < inventory.length; i++) {
                inventory[i] = ItemStack.EMPTY;
            }
        }

        void setSlot(int index, ItemStack stack, boolean isLocked) {
            inventory[index] = stack.copy();
            locked[index] = isLocked;
        }

        ItemStack slotStack(int index) {
            return inventory[index];
        }

        void addDrop(UUID id, BlockPos pos, ItemStack stack) {
            drops.put(id, new DropEntry(id, pos, stack.copy()));
        }

        void putContainer(ContainerKey key, List<ItemStack> slots, boolean needsReview) {
            containers.put(key, new ArrayList<>(slots));
            if (needsReview) {
                pendingReview.add(key);
            }
        }

        @Override
        public boolean canRun() {
            return true;
        }

        @Override
        public BlockPos playerPosition() {
            return playerPos;
        }

        @Override
        public List<InventorySlot> inventorySlots() {
            List<InventorySlot> result = new ArrayList<>(36);
            for (int i = 0; i < 36; i++) {
                ItemStack stack = inventory[i];
                if (stack.isEmpty()) {
                    result.add(new InventorySlot(i, "v" + i, null, "", 0, 0, -1, locked[i], Set.of()));
                } else {
                    result.add(new InventorySlot(i, "v" + i, DroppedItemPickupAccess.itemId(stack),
                            stack.getHoverName().getString(), stack.getCount(), stack.getMaxStackSize(),
                            -1, locked[i], Set.of()));
                }
            }
            return result;
        }

        @Override
        public boolean isEmptyShulkerSlot(int slotIndex) {
            return slotIndex >= 0 && slotIndex < 36 && !locked[slotIndex]
                    && DroppedItemPickupAccess.isEmptyShulkerStack(inventory[slotIndex]);
        }

        @Override
        public boolean hasAuthorizedPickaxe() {
            return authorizedPickaxe;
        }

        @Override
        public boolean startScan(ScanRequest request, ScanListener listener) {
            if (request.scanEntities()) {
                dropScanRequests++;
                for (DropEntry drop : drops.values()) {
                    Vec3 center = Vec3.atCenterOf(drop.pos());
                    listener.onEntity(new EntityObservation(
                            drop.id(), Identifier.parse("minecraft:item"), center, drop.pos(),
                            new AABB(drop.pos()),
                            List.of(new ItemObservation(
                                    Identifier.parse(DroppedItemPickupAccess.itemId(drop.stack())),
                                    drop.stack().getCount()))));
                }
            }
            scanState = new ScanState(ScanStatus.SUCCESS, null, 1, 0, drops.size(), 0, 1);
            return true;
        }

        @Override
        public ScanState scanState() {
            return scanState;
        }

        @Override
        public void cancelScan() {
            scanState = new ScanState(ScanStatus.IDLE, null, 0, 0, 0, 0, 0);
        }

        @Override
        public BlockPos locateDroppedItem(UUID entityId, ScanArea pickupArea) {
            DropEntry entry = drops.get(entityId);
            return entry == null ? null : entry.pos();
        }

        @Override
        public MovementState moveTo(BlockPos pos, Identifier dimension, boolean moveToContainer,
                boolean start) {
            if (!moveToContainer) {
                lastDropMoveTarget = pos;
            }
            if (unreachablePositions.contains(pos)) {
                movementState = MovementState.failedOrCancelled("路径不可达");
                return movementState;
            }
            if (start) {
                remainingMoveTicks = moveDelayTicks;
            }
            BlockPos standingPos = pos;
            for (UUID id : List.copyOf(vanishOnMoveTick)) {
                DropEntry entry = drops.get(id);
                if (entry != null && entry.pos().equals(standingPos)) {
                    drops.remove(id);
                    vanishOnMoveTick.remove(id);
                }
            }
            if (remainingMoveTicks > 0) {
                remainingMoveTicks--;
                movementState = MovementState.inProgress();
                return movementState;
            }
            playerPos = standingPos;
            if (!moveToContainer) {
                // Absorb any drops at the standing block above the target support block.
                List<UUID> picked = new ArrayList<>();
                for (DropEntry entry : drops.values()) {
                    if (entry.pos().equals(standingPos) && addToUnlockedInventory(entry.stack())) {
                        picked.add(entry.id());
                    }
                }
                picked.forEach(drops::remove);
            }
            movementState = MovementState.success();
            return movementState;
        }

        private boolean addToUnlockedInventory(ItemStack stack) {
            for (int i = 0; i < 36; i++) {
                if (!locked[i] && inventory[i].isEmpty()) {
                    inventory[i] = stack.copy();
                    return true;
                }
            }
            return false;
        }

        @Override
        public void cancelMove() {
            remainingMoveTicks = 0;
            movementState = MovementState.success();
        }

        @Override
        public ContainerState containerState() {
            return containerState;
        }

        @Override
        public boolean startContainer(ContainerRequest request) {
            List<ItemStack> targetSlots;
            boolean isPlacedShulker = activePlacedBoxPos != null
                    && activePlacedBoxPos.equals(request.target());
            if (isPlacedShulker) {
                targetSlots = activePlacedBoxContents;
                shulkerFillOpens++;
            } else {
                ContainerKey key = containers.keySet().stream()
                        .filter(k -> k.position().equals(request.target()))
                        .findFirst().orElse(null);
                if (key == null) {
                    containerState = new ContainerState(ContainerStatus.OPEN_FAILED, 0, List.of(), List.of(), List.of());
                    return true;
                }
                targetSlots = containers.get(key);
                if (request.actions().isEmpty()) {
                    baselineReadOpens++;
                    containerState = new ContainerState(ContainerStatus.SUCCESS, 0, List.of(), List.of(), copyList(targetSlots));
                    return true;
                }
            }

            int moved = 0;
            boolean anyNoSpace = false;
            boolean isDeposit = request.actions().stream().anyMatch(
                    a -> a instanceof ContainerAction.Transfer t
                            && t.direction() == ContainerAction.Direction.DEPOSIT);
            if (isDeposit && !isPlacedShulker) {
                depositOpens++;
                lastDepositRequest = request;
            }

            for (ContainerAction action : request.actions()) {
                if (action instanceof ContainerAction.Transfer transfer
                        && transfer.direction() == ContainerAction.Direction.DEPOSIT) {
                    int remaining = transfer.amount() == ContainerAction.ALL ? Integer.MAX_VALUE : transfer.amount();
                    for (int slot : request.playerSlots()) {
                        if (remaining <= 0 || locked[slot] || inventory[slot].isEmpty()) {
                            continue;
                        }
                        if (!transfer.filter().test(inventory[slot])) {
                            continue;
                        }
                        int free = firstEmpty(targetSlots);
                        if (free < 0) {
                            anyNoSpace = true;
                            break;
                        }
                        int count = Math.min(remaining, inventory[slot].getCount());
                        targetSlots.set(free, inventory[slot].copyWithCount(count));
                        inventory[slot].shrink(count);
                        if (inventory[slot].isEmpty()) {
                            inventory[slot] = ItemStack.EMPTY;
                        }
                        moved += count;
                        remaining -= count;
                        if (isPlacedShulker) {
                            filledShulkerSlotCount++;
                        }
                    }
                } else if (action instanceof ContainerAction.Transfer transfer
                        && transfer.direction() == ContainerAction.Direction.WITHDRAW) {
                    int remaining = transfer.amount() == ContainerAction.ALL ? Integer.MAX_VALUE : transfer.amount();
                    for (int c = 0; c < targetSlots.size() && remaining > 0; c++) {
                        ItemStack stack = targetSlots.get(c);
                        if (stack.isEmpty() || !transfer.filter().test(stack)) {
                            continue;
                        }
                        int targetPlayerSlot = firstUnlockedEmpty(request.playerSlots());
                        if (targetPlayerSlot < 0) {
                            anyNoSpace = true;
                            break;
                        }
                        int count = Math.min(remaining, stack.getCount());
                        inventory[targetPlayerSlot] = stack.copyWithCount(count);
                        stack.shrink(count);
                        if (stack.isEmpty()) {
                            targetSlots.set(c, ItemStack.EMPTY);
                        }
                        moved += count;
                        remaining -= count;
                    }
                }
            }
            ContainerStatus status = anyNoSpace ? ContainerStatus.NO_SPACE : ContainerStatus.SUCCESS;
            var transfers = moved > 0
                    ? List.of(new ContainerState.TransferResult(0, ContainerAction.ALL, moved))
                    : List.<ContainerState.TransferResult>of();
            containerState = new ContainerState(status, anyNoSpace ? 0 : request.actions().size(),
                    transfers, List.of(), copyList(targetSlots));
            return true;
        }

        private int firstEmpty(List<ItemStack> slots) {
            for (int i = 0; i < slots.size(); i++) {
                if (slots.get(i).isEmpty()) {
                    return i;
                }
            }
            return -1;
        }

        private int firstUnlockedEmpty(Set<Integer> allowed) {
            for (int slot : allowed) {
                if (slot >= 0 && slot < 36 && !locked[slot] && inventory[slot].isEmpty()) {
                    return slot;
                }
            }
            return -1;
        }

        private static List<ItemStack> copyList(List<ItemStack> slots) {
            return slots.stream().map(ItemStack::copy).toList();
        }

        @Override
        public void cancelContainer() {
            containerState = new ContainerState(ContainerStatus.IDLE, 0, List.of(), List.of(), List.of());
        }

        @Override
        public ShulkerState shulkerState() {
            return shulkerState;
        }

        @Override
        public boolean placeShulker(InventorySlot slot, Identifier dimension) {
            shulkerPlaces++;
            inventory[slot.index()] = ItemStack.EMPTY;
            activePlacedBoxId = UUID.randomUUID();
            activePlacedBoxPos = new BlockPos(11, 64, 1);
            activePlacedBoxContents = emptyChest(27);
            PlacedBox box = new PlacedBox(activePlacedBoxId, DroppedItemPickupAccess.Shared.ACTOR,
                    dimension, activePlacedBoxPos, BlockPos.ZERO, "minecraft:shulker_box");
            shulkerState = new ShulkerState(ShulkerStatus.SUCCESS, false, null, box, List.of());
            return true;
        }

        @Override
        public boolean recoverShulker(UUID boxId) {
            shulkerRecovers++;
            if (recoverFailure != null) {
                shulkerState = new ShulkerState(recoverFailure, false, null, null, List.of());
                return true;
            }
            ItemStack filledBox = new ItemStack(Items.SHULKER_BOX, 1);
            filledBox.set(DataComponents.CONTAINER,
                    ItemContainerContents.fromItems(activePlacedBoxContents));
            addToUnlockedInventory(filledBox);
            activePlacedBoxPos = null;
            activePlacedBoxId = null;
            shulkerState = new ShulkerState(ShulkerStatus.SUCCESS, false, null, null, List.of());
            return true;
        }

        @Override
        public void cancelShulker() {
            shulkerState = new ShulkerState(ShulkerStatus.IDLE, false, null, null, List.of());
        }

        @Override
        public void discover(ContainerKey key) {
            containers.putIfAbsent(key, emptyChest(27));
        }

        @Override
        public void observe(ContainerKey key, ContainerSnapshot snapshot) {
            containers.put(key, new ArrayList<>(snapshot.slots().stream().map(ItemStack::copy).toList()));
            pendingReview.remove(key);
        }

        @Override
        public List<ContainerKey> containers(WarehouseScope scope) {
            return containers.keySet().stream()
                    .filter(scope::contains)
                    .toList();
        }

        @Override
        public List<ContainerKey> pendingReview(WarehouseScope scope) {
            return containers(scope).stream().filter(pendingReview::contains).toList();
        }

        @Override
        public ContainerSnapshot peek(ContainerKey key) {
            List<ItemStack> slots = containers.get(key);
            return slots == null ? null : new ContainerSnapshot(copyList(slots));
        }
    }

    private static final class Services implements SchedulerServices {
        @Override public com.stowling.modules.inventory.InventoryController inventory() { return null; }
        @Override public com.stowling.modules.movement.MovementController movement() { return null; }
        @Override public com.stowling.modules.scan.AreaScanController scan() { return null; }
        @Override public com.stowling.modules.container.ContainerController container() { return null; }
        @Override public com.stowling.modules.shulker.ShulkerController shulker() { return null; }
        @Override public com.stowling.modules.warehouse.Warehouse warehouse() { return null; }
        @Override public void tick() { }
    }
}
