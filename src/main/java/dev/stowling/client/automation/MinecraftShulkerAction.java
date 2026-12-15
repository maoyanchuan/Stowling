package dev.stowling.client.automation;

import dev.stowling.automation.MovementRequest;
import dev.stowling.automation.CoordinateStandRoute;
import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerRecoveryReceipt;
import dev.stowling.automation.ContainerRecoveryPathPlan;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PickupReceipt;
import dev.stowling.automation.StandingRange;
import dev.stowling.automation.ShulkerPlacementIntent;
import dev.stowling.automation.ShulkerOperationsPort.PlacementFailure;
import dev.stowling.automation.ShulkerOperationsPort.RecoveryFailureReason;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.TaskTrace;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Only operates on the one registered box; never asks pathfinding to mine storage blocks. */
final class MinecraftShulkerAction implements TaskModuleExecutor {
    private static final ClassValue<Boolean> HAS_BLOCK_INTERACTION = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> block = type; block != BlockBehaviour.class;
                    block = block.getSuperclass()) {
                if (declaresMethod(block, "useWithoutItem", BlockState.class, Level.class,
                        BlockPos.class, Player.class, BlockHitResult.class)
                        || declaresMethod(block, "useItemOn", ItemStack.class, BlockState.class,
                                Level.class, BlockPos.class, Player.class, InteractionHand.class,
                                BlockHitResult.class)) {
                    return true;
                }
            }
            return false;
        }
    };

    enum RecoveryAccess { BLOCKED, OPEN, FROM_HERE }

    record Access(dev.stowling.automation.NavigationPort navigation,
            dev.stowling.automation.DroppedItemObserverPort droppedItems,
            dev.stowling.v2.runtime.modules.PlayerInventoryManager inventory, TaskRunWorkspace workspace) {}

    record Constraints(boolean avoidEntities, boolean sameLevelStand, boolean avoidDrops,
            boolean excludeLockedSlots) {}

    static final class Resource {
        final BlockPosition position;
        final ItemStack original;
        AreaBounds verifiedStand;
        final ContainerRecoveryReceipt receipt = new ContainerRecoveryReceipt();
        ItemStack expected;
        boolean placed;
        boolean broken;
        final ShulkerPlacementIntent intent = new ShulkerPlacementIntent();
        List<ItemStack> mainBefore = List.of();
        int dropEntityId = -1;
        ItemStack offhandBefore = ItemStack.EMPTY;
        String localPickupKey;
        boolean needsPickupIdentity;
        TaskRunWorkspace recoveryWorkspace;

        Resource(BlockPosition position, ItemStack original) {
            this.position = position;
            this.original = original.copyWithCount(1);
            this.expected = this.original.copy();
        }

        ContainerTarget containerTarget() {
            return new ContainerTarget(position, MinecraftItemIdentity.base(original));
        }
    }

    private final Minecraft minecraft;
    private final Access context;
    private final Resource resource;
    private final boolean place;
    private static final int MISSING_DROP_TICKS = 80;
    private static final WorldScanModule.Targets DROPS =
            new WorldScanModule.Targets(Set.of(), Set.of("minecraft:item"), false);
    private int missingDropTicks;
    private int phase;
    private int ticks;
    private int swapSlot = -1;
    private int selected;
    private int originalSelection = -1;
    private net.minecraft.client.player.LocalPlayer handOwner;
    private boolean swapping;
    private TaskModuleResult terminal;
    boolean verifiedSiteChanged;
    boolean needsSpace;
    RecoveryFailureReason miningFailure;
    boolean unusablePickup;
    PlacementFailure placementFailure = PlacementFailure.NO_VALID_SITE;
    private final Constraints constraints;
    private final Predicate<BlockPosition> recheckSite;
    private final Predicate<UUID> ownsDrop;
    private final CoordinateStandRoute stands;
    private final ContainerApproach recoveryApproach;
    private static final int REFRESH_AFTER_TICKS = 60;
    private Supplier<MinecraftContainerSnapshot> openTarget;
    private MinecraftContainerSnapshot refresh;
    private boolean stopping;

    MinecraftShulkerAction(Minecraft minecraft, Access context,
            Resource resource, boolean place, Constraints constraints, Predicate<BlockPosition> recheckSite) {
        this(minecraft, context, resource, place, constraints, recheckSite, id -> true);
    }

    MinecraftShulkerAction(Minecraft minecraft, Access context,
            Resource resource, boolean place, Constraints constraints, Predicate<BlockPosition> recheckSite,
            Predicate<UUID> ownsDrop) {
        this.constraints = constraints;
        this.recheckSite = recheckSite;
        this.ownsDrop = ownsDrop;
        this.minecraft = minecraft;
        this.context = context;
        this.resource = resource;
        this.place = place;
        if (place && resource.intent.state() == ShulkerPlacementIntent.State.CLICK_SENT) phase = 3;
        stands = new CoordinateStandRoute(context.navigation());
        recoveryApproach = MovementRequest.toInteraction(context.navigation(), List.of(resource.position),
                recoveryArea(), constraints.avoidDrops(), false, constraints.sameLevelStand(), false);
        if (!place) resource.recoveryWorkspace = context.workspace();
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) {
            return terminal;
        }
        if (!place && resource.receipt.confirmed()) {
            terminal = TaskModuleResult.succeeded("潜影盒回收已确认，无需重复入账");
            return terminal;
        }
        if (minecraft.player == null || minecraft.level == null || minecraft.gameMode == null) {
            return fail("潜影盒操作需要已加载世界");
        }
        BlockPos position = new BlockPos(resource.position.x(), resource.position.y(),
                resource.position.z());
        if (!place && resource.receipt.begun() && minecraft.level.getBlockState(position).isAir()) {
            if (!resource.broken) finishMining();
            phase = 4;
        }
        if (++ticks > 600) {
            if (place && resource.intent.state() == ShulkerPlacementIntent.State.CLICK_SENT) {
                traceNearbyBoxes();
            }
            return fail(place ? "潜影盒放置未确认" : resource.broken
                    ? "潜影盒已挖掉，回收物尚未确认；请检查掉落物与背包空间"
                    : "潜影盒挖掘未确认");
        }
        if (!place && !resource.broken && resource.receipt.begun()
                && (resource.localPickupKey != null || RecoveryInventory.read(minecraft).acquiredKey(resource) != null)) {
            // An inventory receipt cannot authorize mining a second block at this coordinate.
            return fail("已观测回收物，但原方块消失尚未确认");
        }
        if (place && phase < 2) {
            return approachPlacement(position);
        }
        if (phase == 0) {
            if (minecraft.gui.screen() != null) {
                minecraft.player.closeContainer();
                return waitFor("正在关闭界面");
            }
            NavigationStatus navigation = resource.broken ? NavigationStatus.ARRIVED
                    : startRecoveryApproach();
            if (navigation == NavigationStatus.FAILED) {
                return fail("无法到达潜影盒操作点");
            }
            if (navigation == NavigationStatus.ARRIVED) {
                return prepareHand(position);
            }
            phase = 1;
            return waitFor("正在前往潜影盒操作点");
        }
        if (phase == 1) {
            NavigationStatus navigation = recoveryApproach.tick();
            if (navigation == NavigationStatus.FAILED) {
                return fail("潜影盒操作点不可达");
            }
            if (navigation != NavigationStatus.ARRIVED) {
                return waitFor("正在靠近潜影盒");
            }
            return prepareHand(position);
        }
        if (phase == 2 && ticks < 4) {
            return waitFor("等待手持物品同步");
        }
        if (place) {
            return tickPlacement(position);
        }
        return tickRecovery(position);
    }

    private TaskModuleResult approachPlacement(BlockPos site) {
        if (resource.verifiedStand != null) {
            if (!readyAtVerifiedStand(site)) return changedStand();
            if (minecraft.gui.screen() != null) {
                minecraft.player.closeContainer();
                return waitFor("正在关闭界面");
            }
            return prepareHand(site);
        }
        if (!clearPlacementSite(minecraft, site)) return blockedPlacement();
        if (placementOccupied(site)) return occupiedPlacement(site);
        if (minecraft.gui.screen() != null) {
            minecraft.player.closeContainer();
            return waitFor("正在关闭界面");
        }
        if (canPlaceFromHere(site)) {
            stands.cancel();
            return prepareHand(site);
        }
        NavigationStatus status = stands.approachPlacement(resource.position, playerFeet(), this::canStandAt);
        if (status == NavigationStatus.FAILED) {
            placementFailure = PlacementFailure.NO_REACHABLE_STAND;
            verifiedSiteChanged = true;
            return fail("放置点旁没有可到达的站位；放盒点=" + resource.position);
        }
        phase = 1;
        return waitFor("正在前往潜影盒旁的操作站位");
    }

    private boolean readyAtVerifiedStand(BlockPos site) {
        return validSite(minecraft, site, constraints.avoidEntities()) && canPlaceFromHere(site)
                && (!constraints.avoidDrops() || MinecraftPickupSafety.safePackingSite(resource.position,
                        MinecraftPickupSafety.hazards(minecraft.player, resource.position)))
                && context.navigation().isWithinInteractionRange(resource.position,
                        resource.verifiedStand, constraints.avoidDrops(), true);
    }

    private TaskModuleResult changedStand() {
        placementFailure = PlacementFailure.NO_REACHABLE_STAND;
        verifiedSiteChanged = true;
        return fail("放盒前复核未通过，重新选择回收站位");
    }

    private boolean canPlaceFromHere(BlockPos site) {
        return !minecraft.player.getBoundingBox().intersects(new AABB(site))
                && minecraft.player.isWithinBlockInteractionRange(site.below(), 0.0D);
    }

    private boolean placementOccupied(BlockPos site) {
        return constraints.avoidEntities() && hasPlacementObstacle(minecraft, site);
    }

    private TaskModuleResult occupiedPlacement(BlockPos site) {
        verifiedSiteChanged = true;
        return fail("实体占用了潜影盒放置或开盖空间，已停止放盒。放盒点=" + site.toShortString());
    }

    private TaskModuleResult blockedPlacement() {
        verifiedSiteChanged = true;
        return fail("潜影盒放置点不可用。需要空置的放盒和开盖空间，且下方为不可右键交互的坚固方块。放盒点="
                + resource.position);
    }

    private static BlockPos blockPos(BlockPosition position) {
        return new BlockPos(position.x(), position.y(), position.z());
    }

    static AreaBounds miningArea(BlockPosition box) {
        return new AreaBounds(box.x() - 1, box.y(), box.z() - 1,
                box.x() + 1, box.y(), box.z() + 1);
    }

    // validSite already excludes a player overlapping the proposed box.
    static RecoveryAccess recoveryAccess(Minecraft minecraft, BlockPosition site, List<AABB> hazards) {
        var player = minecraft.player;
        var area = miningArea(site);
        var velocity = player.getDeltaMovement();
        boolean settled = StandingRange.settled(area, player.getX(), player.getY(), player.getZ(),
                player.onGround(), velocity.x, velocity.z)
                && MinecraftPickupSafety.safe(player.getBoundingBox(), hazards);
        BlockPos box = blockPos(site);
        boolean inReach = settled && player.isWithinBlockInteractionRange(box.below(), 0.0D)
                && player.isWithinBlockInteractionRange(box, 0.0D);
        return recoveryAccess(site, player.blockPosition(), settled, inReach,
                stand -> canStandForRecovery(minecraft, area, stand, hazards));
    }

    static boolean canStandForRecovery(Minecraft minecraft, AreaBounds area,
            BlockPosition stand, List<AABB> hazards) {
        var player = minecraft.player;
        if (!minecraft.level.hasChunkAt(blockPos(stand))) return false;
        AABB body = player.getDimensions(Pose.STANDING)
                .makeBoundingBox(stand.x() + 0.5, stand.y(), stand.z() + 0.5);
        return canStandForRecovery(area, body,
                minecraft.level.getBlockCollisions(player, body.inflate(0, 1, 0)),
                standing -> minecraft.level.noBlockCollision(player, standing), hazards);
    }

    static RecoveryAccess recoveryAccess(BlockPosition site, BlockPos playerFeet, boolean settled,
            boolean inReach, Predicate<BlockPosition> canStand) {
        boolean settledCardinal = settled
                && Math.abs(playerFeet.getX() - site.x()) + Math.abs(playerFeet.getZ() - site.z()) == 1;
        if (settledCardinal) {
            return inReach ? RecoveryAccess.FROM_HERE : RecoveryAccess.OPEN;
        }
        for (Direction side : Direction.Plane.HORIZONTAL) {
            if (canStand.test(site.offset(side.getStepX(), 0, side.getStepZ()))) {
                return RecoveryAccess.OPEN;
            }
        }
        return RecoveryAccess.BLOCKED;
    }

    static boolean canStandForRecovery(AreaBounds area, AABB body, Iterable<VoxelShape> collisions,
            Predicate<AABB> clearBody, List<AABB> hazards) {
        // Sweep down over the allowed foot heights using the player's actual footprint.
        AABB start = body.move(0, StandingRange.maxFeetY(area) - body.minY, 0);
        double drop = Shapes.collide(Direction.Axis.Y, start, collisions, area.minY() - 1.0 - start.minY);
        AABB standing = start.move(0, drop, 0);
        return standing.minY >= StandingRange.minFeetY(area)
                && clearBody.test(standing) && MinecraftPickupSafety.safe(standing, hazards);
    }

    private AreaBounds recoveryArea() {
        return resource.verifiedStand == null ? miningArea(resource.position) : resource.verifiedStand;
    }

    NavigationStatus startRecoveryApproach() {
        return recoveryApproach.tick();
    }

    boolean withinMiningRange() {
        return context.navigation().isWithinInteractionRange(resource.position, recoveryArea(),
                constraints.avoidDrops(), constraints.sameLevelStand());
    }

    private TaskModuleResult prepareHand(BlockPos position) {
        selected = minecraft.player.getInventory().getSelectedSlot();
        originalSelection = selected;
        handOwner = minecraft.player;
        if (place) {
            int source = findBoxSlot(MinecraftItemIdentity.key(resource.original));
            if (source < 0 || !canSwap(source)) {
                placementFailure = PlacementFailure.BOX_NOT_AVAILABLE;
                return fail("任务持有的潜影盒已不在背包中");
            }
            swap(source);
        } else if (!resource.broken) {
            if (!sameBlock(position)) {
                return fail("登记的潜影盒已变化，停止挖掘");
            }
            if (!prepareMiningHand()) return failLockedHotbar();
        }
        phase = 2;
        ticks = 0;
        return waitFor("等待手持物品同步");
    }

    void bindRefreshTarget(MinecraftContainerModule containers, BlockPosition anchor) {
        // A packing anchor can also be a workstation or the player's feet.
        var pos = blockPos(anchor);
        if (!minecraft.level.hasChunkAt(pos)) return;
        var entity = minecraft.level.getBlockEntity(pos);
        var target = refreshTarget(anchor, resource.position, entity);
        if (target == null) return;
        openTarget = () -> {
            if (minecraft.level.getBlockEntity(pos) != entity || minecraft.gui.screen() != null
                    || minecraft.player != handOwner || minecraft.player.isSecondaryUseActive()
                    || !minecraft.player.isWithinBlockInteractionRange(pos, 0.0D)) return null;
            TaskTrace.event("DECISION", "shulker.refresh", "只读打开本次目标容器=" + anchor);
            return containers.snapshot(target, false);
        };
    }

    static ContainerTarget refreshTarget(BlockPosition anchor, BlockPosition site, BlockEntity entity) {
        if (anchor.equals(site) || entity == null || !entity.getBlockPos().equals(blockPos(anchor))) {
            return null;
        }
        if (!(entity instanceof net.minecraft.world.Container && entity instanceof net.minecraft.world.MenuProvider)
                && !(entity instanceof net.minecraft.world.level.block.entity.EnderChestBlockEntity)) return null;
        String type = BuiltInRegistries.BLOCK.getKey(entity.getBlockState().getBlock()).toString();
        return new ContainerTarget(anchor, type);
    }

    private void traceNearbyBoxes() {
        String type = MinecraftItemIdentity.base(resource.original);
        var scan = new WorldScanModule(minecraft).scan(minecraft.level.dimension().identifier().toString(),
                resource.position, 2, new WorldScanModule.Targets(Set.of(type), Set.of("minecraft:item"), false)).join();
        if (!scan.succeeded()) return;
        TaskTrace.event("DECISION", "shulker.nearby", "附近同色盒位置="
                + scan.blocks().stream().map(WorldScanResult.BlockHit::position).toList()
                + "，同色盒掉落物=" + scan.entities().stream()
                        .filter(hit -> hit.item() != null && type.equals(hit.item().type()))
                        .map(WorldScanResult.EntityHit::cell).toList());
    }

    private TaskModuleResult tickPlacement(BlockPos position) {
        String key = MinecraftItemIdentity.key(resource.original);
        if (phase == 2) {
            if (!recheckSite.test(resource.position)) return changedStand();
            if (resource.verifiedStand != null) {
                if (!readyAtVerifiedStand(position)) return changedStand();
            } else {
                if (!clearPlacementSite(minecraft, position)) return blockedPlacement();
                if (placementOccupied(position)) return occupiedPlacement(position);
                if (!canPlaceFromHere(position)) {
                    restore();
                    phase = 0;
                    return waitFor("正在重新选择潜影盒旁的操作站位");
                }
            }
            ItemStack held = minecraft.player.getMainHandItem();
            if (held.isEmpty() || !MinecraftItemIdentity.key(held).equals(key)) {
                placementFailure = PlacementFailure.BOX_NOT_AVAILABLE;
                return fail("手持潜影盒与任务记录不一致");
            }
            OptionalInt before = inventoryCount(key);
            if (before.isEmpty()) {
                placementFailure = PlacementFailure.WORLD_UNAVAILABLE;
                return fail("主背包观测不可用");
            }
            if (before.getAsInt() == 0) {
                placementFailure = PlacementFailure.BOX_NOT_AVAILABLE;
                return fail("主背包没有请求的潜影盒");
            }
            BlockPos support = position.below();
            minecraft.gameMode.useItemOn(minecraft.player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(Vec3.atCenterOf(support).add(0, 0.5, 0),
                            Direction.UP, support, false));
            resource.intent.sent(before.getAsInt());
            TaskTrace.event("DECISION", "shulker.click", "已点击放盒 " + resource.position
                    + "，点击前背包同款盒数=" + before.getAsInt(), 0, false);
            phase = 3;
            ticks = 0;
            return waitFor("等待服务器确认潜影盒放置");
        }
        if (refresh == null && ticks >= 4 && settlePlacement()) {
            terminal = TaskModuleResult.succeeded("潜影盒已放置并登记");
            return terminal;
        }
        if (ticks == REFRESH_AFTER_TICKS && !stopping && openTarget != null) {
            refresh = openTarget.get();
        }
        if (refresh != null) {
            var result = refresh.tick(stopping);
            if (result.status() == MinecraftContainerSnapshot.Status.WAITING) {
                return waitFor("等待目标容器同步背包");
            }
            refresh = null;
            var observed = inventoryCount(key);
            var hand = minecraft.player.getMainHandItem();
            boolean returned = resource.intent.confirmRollback(
                    result.status() == MinecraftContainerSnapshot.Status.READ,
                    minecraft.level.hasChunkAt(position) && minecraft.level.getBlockState(position).isAir(),
                    !hand.isEmpty() && MinecraftItemIdentity.key(hand).equals(key), observed);
            TaskTrace.event("DECISION", "shulker.refresh", "目标容器同步=" + result.status()
                    + "，放盒位置=" + resource.position + "，方块=" + minecraft.level.getBlockState(position)
                    + "，背包同款盒数=" + observed.orElse(-1) + "，已确认回退=" + returned);
            if (returned) {
                restore();
                return terminal = TaskModuleResult.failed("放盒已回退，潜影盒仍在背包");
            }
        }
        return waitFor("等待方块与背包同步确认放置");
    }

    boolean settlePlacement() {
        cancelRefresh();
        String key = MinecraftItemIdentity.key(resource.original);
        resource.placed = resource.intent.settle(sameBlock(blockPos(resource.position)), inventoryCount(key),
                () -> context.workspace().consumeDeposit("managed", Map.of(key, 1), Map.of()));
        if (resource.placed) restore();
        return resource.placed;
    }

    private void cancelRefresh() {
        if (refresh != null) {
            refresh.cancel();
            refresh = null;
        }
    }

    private void finishMining() {
        minecraft.gameMode.stopDestroyBlock();
        // Keep the mining hand through pickup, including later cancellation or pickup failure.
        originalSelection = -1;
        swapping = false;
        resource.broken = true;
        ticks = 0;
    }

    private TaskModuleResult tickRecovery(BlockPos position) {
        if (!resource.broken) {
            if (constraints.excludeLockedSlots() && MinecraftContainerInteractions.locked(
                    minecraft.player.getInventory().getSelectedSlot())
                    && !minecraft.player.getMainHandItem().is(ItemTags.PICKAXES)) {
                if (!prepareMiningHand()) return failLockedHotbar();
            }
            if (phase == 2) {
                if (!sameBlock(position)) {
                    return fail("潜影盒在开始挖掘前已变化");
                }
                if (!withinMiningRange()) {
                    return fail("未贴近潜影盒，未开始挖掘");
                }
                if (!hasRecoveryCapacity(minecraft, resource.expected, constraints.excludeLockedSlots())) {
                    needsSpace = true;
                    return fail("背包没有空位回收潜影盒，尚未开始挖掘");
                }
                if (!resource.receipt.begun()) {
                    var before = scanDrops(minecraft, resource.position, false);
                    if (!before.succeeded()) return fail(before.error());
                    String boxType = MinecraftItemIdentity.base(resource.original);
                    resource.needsPickupIdentity = before.entities().stream()
                            .anyMatch(hit -> hit.item() != null && boxType.equals(hit.item().type()));
                    RecoveryInventory.read(minecraft).begin(resource, before.entities().stream()
                            .map(WorldScanResult.EntityHit::id).collect(java.util.stream.Collectors.toSet()));
                }
                minecraft.gameMode.startDestroyBlock(position, Direction.UP);
                TaskTrace.event("DECISION", "shulker.dig", "开始挖掘 " + resource.position);
                phase = 3;
            }
            if (!sameBlock(position)) {
                if (!minecraft.level.getBlockState(position).isAir()) {
                    return fail("潜影盒位置出现其他方块，停止操作");
                }
                finishMining();
                phase = 4;
            } else {
                minecraft.gameMode.continueDestroyBlock(position, Direction.UP);
                minecraft.player.swing(InteractionHand.MAIN_HAND);
                return waitFor("正在挖掘本次登记的潜影盒");
            }
        }
        RecoveryInventory inventory = RecoveryInventory.read(minecraft);
        String acquired = inventory.acquiredKey(resource);
        if (acquired != null) {
            missingDropTicks = 0;
            stands.cancel();
            if (!inventory.usablePickup(resource, acquired, constraints.excludeLockedSlots(),
                    MinecraftContainerInteractions::locked)) {
                unusablePickup = true;
                restore();
                terminal = TaskModuleResult.skipped("已确认回收的潜影盒未进入可用主背包槽");
                return terminal;
            }
            resource.expected = inventory.main().stream().filter(stack -> count(stack, acquired) > 0)
                    .findFirst().orElseThrow().copyWithCount(1);
            resource.receipt.confirm(() -> context.inventory().recordWithdrawn(
                    context.workspace().inventoryAccount(), Map.of(acquired, 1)));
            terminal = TaskModuleResult.succeeded("已回收并核对潜影盒");
            return terminal;
        }
        if (!resource.receipt.begun()) {
            return fail("缺少潜影盒挖掘前的回收快照，已保留收尾记录");
        }
        if (resource.localPickupKey != null) return waitFor("已收到本机拾取回执，等待背包同步");
        var search = findRecoveryDrop(minecraft, resource);
        if (search.error() != null) return fail(search.error());
        ItemEntity drop = search.drop();
        if (drop == null) return waitForMissingDrop();
        if (!resource.receipt.tracksDrop(drop.getUUID()) && !ownsDrop.test(drop.getUUID())) {
            return fail("无法确认掉落物属于当前回收句柄");
        }
        missingDropTicks = 0;
        if (!hasRecoveryCapacity(minecraft, resource.expected, constraints.excludeLockedSlots())) {
            needsSpace = true;
            return fail("背包没有空位拾取已挖掉的潜影盒，请腾出一格后重试收尾");
        }
        resource.receipt.trackDrop(drop.getUUID());
        resource.dropEntityId = drop.getId();
        BlockPosition observed = new BlockPosition(drop.blockPosition().getX(),
                drop.blockPosition().getY(), drop.blockPosition().getZ());
        if (!ContainerRecoveryPathPlan.withinArea(resource.position, observed,
                minecraft.level.getMinY(), minecraft.level.getMaxY())) {
            return fail("潜影盒掉落物已离开安全回收范围，已停止追踪；放盒点="
                    + resource.position + "；掉落物=" + observed + "；保留回收登记");
        }
        if (stands.trackRecovery(resource.position, observed, playerFeet(), this::canStandAt,
                minecraft.level.getMinY(), minecraft.level.getMaxY(), ticks) == NavigationStatus.FAILED) {
            return fail("潜影盒安全拾取站位不可达，已停止寻路；掉落物=" + observed + "；保留回收登记");
        }
        phase = 5;
        return waitFor("等待拾取并核对潜影盒内容");
    }

    TaskModuleResult waitForMissingDrop() {
        stands.cancel();
        if (++missingDropTicks < MISSING_DROP_TICKS) return waitFor("等待潜影盒掉落物或本机拾取回执");
        terminal = TaskModuleResult.failed("潜影盒已挖掉，掉落物和拾取均未确认，保留回收记录");
        return terminal;
    }

    private BlockPosition playerFeet() {
        BlockPos feet = minecraft.player.blockPosition();
        return new BlockPosition(feet.getX(), feet.getY(), feet.getZ());
    }

    private boolean canStandAt(BlockPosition feet) {
        BlockPos position = blockPos(feet);
        return minecraft.level.hasChunkAt(position)
                && minecraft.level.hasChunkAt(position.below())
                && minecraft.level.getBlockState(position).getCollisionShape(
                        minecraft.level, position).isEmpty()
                && minecraft.level.getBlockState(position.above()).getCollisionShape(
                        minecraft.level, position.above()).isEmpty()
                && minecraft.level.getBlockState(position.below()).isFaceSturdy(
                        minecraft.level, position.below(), Direction.UP);
    }

    private static int count(ItemStack stack, String key) {
        return !stack.isEmpty() && MinecraftItemIdentity.key(stack).equals(key) ? stack.getCount() : 0;
    }

    record RecoveryInventory(List<ItemStack> main, ItemStack offhand) {
        static RecoveryInventory read(Minecraft minecraft) {
            return new RecoveryInventory(minecraft.player.getInventory().getNonEquipmentItems(),
                    minecraft.player.getOffhandItem());
        }

        private Stream<ItemStack> boxes() {
            return Stream.concat(main.stream(), Stream.of(offhand)).filter(MinecraftItemIdentity::isBox);
        }

        private Map<String, Integer> counts() {
            Map<String, Integer> counts = new LinkedHashMap<>();
            boxes().forEach(stack -> counts.merge(MinecraftItemIdentity.key(stack),
                    stack.getCount(), Math::addExact));
            return counts;
        }

        private Set<String> compatibleKeys(Resource resource) {
            return boxes().filter(stack -> MinecraftItemIdentity.sameRecoveredBox(resource.expected, stack))
                    .map(MinecraftItemIdentity::key).collect(java.util.stream.Collectors.toSet());
        }

        private Set<String> shellKeys(Resource resource) {
            return boxes().filter(stack -> MinecraftItemIdentity.sameBoxShell(resource.expected, stack))
                    .map(MinecraftItemIdentity::key).collect(java.util.stream.Collectors.toSet());
        }

        void begin(Resource resource, Set<java.util.UUID> existingDrops) {
            resource.offhandBefore = offhand.copy();
            resource.mainBefore = main.stream().map(ItemStack::copy).toList();
            resource.receipt.begin(counts(), compatibleKeys(resource), shellKeys(resource), existingDrops);
        }

        String acquiredKey(Resource resource) {
            if (resource.needsPickupIdentity && resource.localPickupKey == null) return null;
            var counts = counts();
            String compatible = resource.receipt.acquiredKey(counts, compatibleKeys(resource)).orElse(null);
            String pickupKey = resource.localPickupKey;
            if (compatible != null || pickupKey == null) return compatible;
            if (resource.receipt.increased(pickupKey, counts.getOrDefault(pickupKey, 0))) return pickupKey;
            return resource.receipt.uniqueShellIncrease(counts, shellKeys(resource)).orElse(null);
        }

        boolean usablePickup(Resource resource, String key, boolean excludeLockedSlots, IntPredicate locked) {
            if (onlyOffhandIncreased(resource, key)) return false;
            if (!excludeLockedSlots) return true;
            int before = 0;
            int after = 0;
            for (int i = 0; i < main.size(); i++) {
                if (locked.test(i)) continue;
                after += count(main.get(i), key);
            }
            for (int i = 0; i < resource.mainBefore.size(); i++) {
                if (!locked.test(i)) before += count(resource.mainBefore.get(i), key);
            }
            return after > before;
        }

        boolean onlyOffhandIncreased(Resource resource, String acquired) {
            if (count(offhand, acquired) == 0) return false;
            int carried = main.stream().mapToInt(stack -> count(stack, acquired)).sum();
            return !resource.receipt.increased(acquired, carried + count(resource.offhandBefore, acquired));
        }
    }

    static boolean hasRecoveryCapacity(Minecraft minecraft, ItemStack box, boolean excludeLockedSlots) {
        return minecraft.player != null && hasCapacity(minecraft.player.getInventory().getNonEquipmentItems(),
                box, excludeLockedSlots, MinecraftContainerInteractions::locked);
    }

    static boolean hasCapacity(List<ItemStack> main, ItemStack box, boolean excludeLockedSlots, IntPredicate locked) {
        for (int i = 0; i < main.size(); i++) {
            if (excludeLockedSlots && locked.test(i)) continue;
            var stack = main.get(i);
            if (stack.isEmpty() || ItemStack.isSameItemSameComponents(stack, box)
                    && stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    static boolean canResumeWithoutSpace(Minecraft minecraft, Resource resource) {
        if (minecraft.player == null || !resource.receipt.begun()) return false;
        return resource.localPickupKey != null
                || RecoveryInventory.read(minecraft).acquiredKey(resource) != null
                || minecraft.level != null && minecraft.level.getBlockState(blockPos(resource.position)).isAir()
                        && findRecoveryDrop(minecraft, resource).missing();
    }

    private record DropSearch(ItemEntity drop, String error) {
        boolean missing() { return drop == null && error == null; }
    }

    private static DropSearch findRecoveryDrop(Minecraft minecraft, Resource resource) {
        if (minecraft.level.getEntity(resource.dropEntityId) instanceof ItemEntity tracked
                && resource.receipt.tracksDrop(tracked.getUUID()) && tracked.isAlive()
                && !tracked.isRemoved()) return new DropSearch(tracked, null);
        var near = matchScan(minecraft, resource, scanDrops(minecraft, resource.position, true));
        return near.missing() ? matchScan(minecraft, resource, scanDrops(minecraft, resource.position, false)) : near;
    }

    private static DropSearch matchScan(Minecraft minecraft, Resource resource, WorldScanResult scan) {
        if (!scan.succeeded()) return new DropSearch(null, scan.error());
        var fresh = scan.entities().stream().filter(hit -> resource.receipt.acceptsDrop(hit.id()))
                .map(hit -> minecraft.level.getEntity(hit.id())).filter(ItemEntity.class::isInstance)
                .map(ItemEntity.class::cast).toList();
        var atSite = fresh.stream().filter(entity -> sameShellAtSite(resource,
                entity.blockPosition(), entity.getItem())).toList();
        if (atSite.size() == 1) return new DropSearch(atSite.getFirst(), null);
        var matches = fresh.stream().filter(entity -> MinecraftItemIdentity.sameRecoveredBox(
                resource.expected, entity.getItem())).toList();
        if (matches.size() == 1) return new DropSearch(matches.getFirst(), null);
        return new DropSearch(null, matches.isEmpty() && atSite.isEmpty() ? null : "附近有多个相符的潜影盒，保留回收记录");
    }

    static boolean sameShellAtSite(Resource resource, BlockPos position, ItemStack stack) {
        return position.equals(blockPos(resource.position))
                && MinecraftItemIdentity.sameBoxShell(resource.expected, stack);
    }

    static boolean recordRecoveryPickup(Resource resource, PickupReceipt pickup) {
        if (resource.localPickupKey != null) return false;
        resource.receipt.trackDrop(pickup.entityId());
        resource.localPickupKey = pickup.itemId();
        // Packet callbacks run outside the task tick's trace scope.
        var workspace = resource.recoveryWorkspace;
        return TaskTrace.within(workspace.diagnostics(), workspace.inventoryAccount().ownerId(),
                "PICKUP", "", "SHULKER", () -> {
                    TaskTrace.event("DECISION", "shulker.localPickup", "drop=" + pickup.entityId()
                            + "; pickupKey=" + pickup.itemId()
                            + "; expectedKey=" + MinecraftItemIdentity.key(resource.expected));
                    return true;
                });
    }

    static boolean isRecoveryDrop(Minecraft minecraft, Resource resource, UUID id) {
        return minecraft.level != null && isRecoveryDrop(resource, id,
                () -> minecraft.level.getBlockState(blockPos(resource.position)).isAir(), () -> {
                    ItemEntity drop = findRecoveryDrop(minecraft, resource).drop();
                    return drop == null ? null : drop.getUUID();
                });
    }

    static boolean isRecoveryDrop(Resource resource, UUID id, BooleanSupplier blockGone, Supplier<UUID> candidate) {
        return !resource.receipt.confirmed() && resource.receipt.acceptsDrop(id)
                && (resource.broken || blockGone.getAsBoolean())
                && (resource.receipt.tracksDrop(id) || id.equals(candidate.get()));
    }

    private static WorldScanResult scanDrops(Minecraft minecraft, BlockPosition site, boolean nearby) {
        var scanner = new WorldScanModule(minecraft);
        var level = minecraft.level;
        var dimension = level.dimension().identifier().toString();
        if (nearby && site.y() - 2 >= level.getMinY() && site.y() + 2 <= level.getMaxY()) {
            return scanner.scan(dimension, site, 2, DROPS).join();
        }
        // Clip the search to actual world cells when mining near the floor or ceiling.
        int width = nearby ? 2 : 4;
        int height = nearby ? 2 : 8;
        var area = new AreaBounds(site.x() - width, Math.max(level.getMinY(), site.y() - height), site.z() - width,
                site.x() + width, Math.min(level.getMaxY(), site.y() + height), site.z() + width);
        return scanner.scan(dimension, area, DROPS).join();
    }

    private boolean sameBlock(BlockPos position) {
        return resource.original.getItem() instanceof BlockItem item
                && minecraft.level.getBlockState(position).is(item.getBlock());
    }

    static boolean validSite(Minecraft minecraft, BlockPos position, boolean avoidEntities) {
        return siteProblem(minecraft, position, avoidEntities) == null;
    }

    static String siteProblem(Minecraft minecraft, BlockPos position, boolean avoidEntities) {
        if (minecraft.player == null) return "玩家不可用";
        String problem = supportProblem(minecraft, position);
        if (problem != null) return problem;
        if (minecraft.player.getBoundingBox().intersects(new AABB(position))) return "玩家占位";
        return avoidEntities && hasPlacementObstacle(minecraft, position) ? "实体阻挡" : null;
    }

    private static boolean hasPlacementObstacle(Minecraft minecraft, BlockPos site) {
        return !minecraft.level.getEntities(minecraft.player, openBoxBounds(site),
                entity -> entity.isAlive() && !entity.isSpectator()
                        && isPlacementObstacleType(entity.getClass())).isEmpty();
    }

    static AABB openBoxBounds(BlockPos site) {
        // Placement clicks the upper face of the support, so the fully open lid extends upwards.
        return new AABB(site).expandTowards(0, 0.5, 0);
    }

    static boolean isPlacementObstacleType(Class<? extends Entity> type) {
        return LivingEntity.class.isAssignableFrom(type) || ItemFrame.class.isAssignableFrom(type)
                || Painting.class.isAssignableFrom(type);
    }

    private static boolean clearPlacementSite(Minecraft minecraft, BlockPos position) {
        return supportProblem(minecraft, position) == null;
    }

    private static String supportProblem(Minecraft minecraft, BlockPos position) {
        var level = minecraft.level;
        BlockPos support = position.below();
        if (level == null || !level.hasChunkAt(position)) return "区块未加载";
        if (!level.getBlockState(position).isAir()) return "非空气";
        if (!level.getBlockState(position.above()).isAir()) return "开盖空间不足";
        if (level.getBlockEntity(support) != null) return "下方有方块实体";
        return isPlacementSupport(level.getBlockState(support), level, support) ? null : "支撑面不合格";
    }

    static boolean isPlacementSupport(BlockState support, BlockGetter level, BlockPos position) {
        // Check for right-click handlers without calling them on the live world.
        return support.isFaceSturdy(level, position, Direction.UP)
                && !HAS_BLOCK_INTERACTION.get(support.getBlock().getClass());
    }

    private static boolean declaresMethod(Class<?> type, String name, Class<?>... parameters) {
        try {
            type.getDeclaredMethod(name, parameters);
            return true;
        } catch (NoSuchMethodException ignored) {
            return false;
        }
    }

    private int findBoxSlot(String key) {
        for (int index : MinecraftContainerInteractions.transferSlots(minecraft.player.inventoryMenu, true)) {
            Slot slot = minecraft.player.inventoryMenu.getSlot(index);
            if (slot.getContainerSlot() >= 36 || slot.getItem().isEmpty()) {
                continue;
            }
            if (MinecraftItemIdentity.key(slot.getItem()).equals(key)) {
                return index;
            }
        }
        return -1;
    }

    private boolean prepareMiningHand() {
        var inventory = minecraft.player.getInventory();
        int hand = miningHotbarSlot(minecraft);
        if (constraints.excludeLockedSlots() || hand >= 0 && MinecraftContainerInteractions.locked(hand)) {
            if (hand < 0) return false;
            if (hand != inventory.getSelectedSlot()) selectHand(hand);
        } else {
            int tool = findMiningToolSlot();
            if (tool >= 0 && canSwap(tool)) swap(tool);
        }
        return true;
    }

    private TaskModuleResult failLockedHotbar() {
        miningFailure = RecoveryFailureReason.HOTBAR_FULLY_LOCKED;
        originalSelection = -1;
        return fail("快捷栏已全部锁定且没有镐子，无法挖掘潜影盒，保留回收登记");
    }

    static int miningHotbarSlot(Minecraft minecraft) {
        return miningHotbarSlot(minecraft.player.getInventory().getNonEquipmentItems(),
                MinecraftContainerInteractions::locked, stack -> stack.is(ItemTags.PICKAXES));
    }

    static int miningHotbarSlot(List<ItemStack> inventory, IntPredicate locked, Predicate<ItemStack> pickaxe) {
        int firstPickaxe = -1;
        int firstAvailable = -1;
        int firstEmpty = -1;
        for (int i = 0; i < 9; i++) {
            var stack = inventory.get(i);
            if (locked.test(i)) {
                if (pickaxe.test(stack)) return i;
                continue;
            }
            if (firstPickaxe < 0 && pickaxe.test(stack)) firstPickaxe = i;
            if (firstAvailable < 0) firstAvailable = i;
            if (firstEmpty < 0 && stack.isEmpty()) firstEmpty = i;
        }
        if (firstPickaxe >= 0) return firstPickaxe;
        return firstEmpty >= 0 ? firstEmpty : firstAvailable;
    }

    private int findMiningToolSlot() {
        var menu = minecraft.player.inventoryMenu;
        var pickaxes = new LinkedHashMap<Integer, String>();
        for (int index : MinecraftContainerInteractions.slots(menu, true)) {
            Slot slot = menu.getSlot(index);
            ItemStack stack = slot.getItem();
            if (slot.getContainerSlot() < 36
                    && (slot.getContainerSlot() < 9
                            || !MinecraftContainerInteractions.locked(slot.getContainerSlot()))
                    && !stack.isEmpty() && stack.is(ItemTags.PICKAXES)) {
                pickaxes.put(index, MinecraftItemIdentity.key(stack));
            }
        }
        return selectMiningToolSlot(pickaxes, context.inventory().protectedItemKeys());
    }

    static int selectMiningToolSlot(SequencedMap<Integer, String> pickaxes,
            Set<String> protectedItemKeys) {
        for (var candidate : pickaxes.entrySet()) {
            if (protectedItemKeys.contains(candidate.getValue())) return candidate.getKey();
        }
        return pickaxes.isEmpty() ? -1 : pickaxes.firstEntry().getKey();
    }

    private void selectHand(int index) {
        minecraft.player.getInventory().setSelectedSlot(index);
        minecraft.player.connection.send(
                new net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket(index));
    }

    private boolean canSwap(int source) {
        return minecraft.player.inventoryMenu.getSlot(source).getContainerSlot() < 9
                || java.util.stream.IntStream.range(0, 9).anyMatch(i -> !MinecraftContainerInteractions.locked(i));
    }

    private void swap(int source) {
        int index = minecraft.player.inventoryMenu.getSlot(source).getContainerSlot();
        if (index < 9) {
            selectHand(index);
            return;
        }
        if (MinecraftContainerInteractions.locked(selected)) {
            selected = java.util.stream.IntStream.range(0, 9)
                    .filter(slot -> !MinecraftContainerInteractions.locked(slot)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("没有可用于自动换手的未锁定快捷栏"));
            selectHand(selected);
        }
        swapSlot = source;
        MinecraftContainerInteractions.click(minecraft, minecraft.player.inventoryMenu,
                source, selected, ContainerInput.SWAP);
        swapping = true;
    }

    private void restore() {
        if (minecraft.player == null || minecraft.gameMode == null || minecraft.player != handOwner) return;
        if (swapping) {
            MinecraftContainerInteractions.click(minecraft, minecraft.player.inventoryMenu,
                    swapSlot, selected, ContainerInput.SWAP);
            swapping = false;
        }
        if (originalSelection >= 0) selectHand(originalSelection);
        originalSelection = -1;
    }

    private OptionalInt inventoryCount(String key) {
        return context.droppedItems().playerItemCounts().map(items -> OptionalInt.of(items.getOrDefault(key, 0)))
                .orElseGet(OptionalInt::empty);
    }

    private TaskModuleResult fail(String message) {
        cancelRefresh();
        TaskTrace.event(verifiedSiteChanged ? "DECISION" : "CAUSE", place ? "shulker.place" : "shulker.recover",
                message + "，位置=" + resource.position);
        stands.cancel();
        recoveryApproach.cancel();
        if (minecraft.gameMode != null) {
            minecraft.gameMode.stopDestroyBlock();
        }
        restore();
        terminal = TaskModuleResult.failed(message);
        return terminal;
    }

    private static TaskModuleResult waitFor(String message) {
        return TaskModuleResult.waiting(message);
    }

    void halt() {
        fail("潜影盒操作已停止");
    }

    @Override
    public boolean safeToStop() {
        return terminal != null;
    }

    @Override
    public void requestStop() {
        stopping = true;
    }

    @Override
    public void cancel() {
        cancelRefresh();
        stands.cancel();
        recoveryApproach.cancel();
        if (terminal != null) {
            restore();
        } else if (!place && phase == 3 && minecraft.gameMode != null) {
            minecraft.gameMode.stopDestroyBlock();
        }
    }
}
