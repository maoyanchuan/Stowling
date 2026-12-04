package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerRecoveryReceipt;
import dev.stowling.automation.ContainerRecoveryPathPlan;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PickupReceipt;
import dev.stowling.automation.StandingRange;
import dev.stowling.client.automation.MinecraftStorageAutomation.RecoveryAccess;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.TaskTrace;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.SequencedMap;
import java.util.Set;
import java.util.Comparator;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.entity.EntityTypeTest;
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

    static final class Resource {
        final BlockPosition position;
        final ItemStack original;
        AreaBounds verifiedStand;
        final ContainerRecoveryReceipt receipt = new ContainerRecoveryReceipt();
        ItemStack expected;
        boolean placed;
        boolean broken;
        boolean dropLost;
        int inventoryBefore;
        int dropEntityId = -1;
        ItemStack offhandBefore = ItemStack.EMPTY;
        String localPickupKey;
        TaskRunWorkspace recoveryWorkspace;

        Resource(BlockPosition position, ItemStack original) {
            this.position = position;
            this.original = original.copyWithCount(1);
            this.expected = this.original.copy();
        }
    }

    private final Minecraft minecraft;
    private final TaskExecutionContext context;
    private final Resource resource;
    private final boolean place;
    private static final int MISSING_DROP_TICKS = 80;
    private static final String LOST_DROP_REASON = "已挖掉的潜影盒掉落物已消失（可能被其他玩家拾取）";
    private int missingDropTicks;
    private int phase;
    private int ticks;
    private int swapSlot = -1;
    private int selected;
    private int originalSelection = -1;
    private boolean swapping;
    private TaskModuleResult terminal;
    boolean verifiedSiteChanged;
    private BlockPosition placementFeet;
    private final Set<BlockPosition> rejectedPlacementStances = new java.util.HashSet<>();
    private BlockPosition pickupTarget;
    private int pickupRadius;
    private int pickupRetries;
    private int nextPickupRetry;
    private final Set<BlockPosition> rejectedPickupTargets = new java.util.HashSet<>();

    MinecraftShulkerAction(Minecraft minecraft, TaskExecutionContext context,
            Resource resource, boolean place) {
        this.minecraft = minecraft;
        this.context = context;
        this.resource = resource;
        this.place = place;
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
        if (!place && phase == 0 && resource.placed && resource.receipt.begun()
                && minecraft.level.getBlockState(position).isAir()) {
            resource.broken = true;
        }
        if (++ticks > 600) {
            return fail(place ? "潜影盒放置未确认" : resource.broken
                    ? "潜影盒已挖掉，回收物尚未确认；请检查掉落物与背包空间"
                    : "潜影盒挖掘未确认");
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
            NavigationStatus navigation = context.navigation().status(resource.position);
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
            if (placementFeet != null) context.navigation().cancel();
            return prepareHand(site);
        }
        if (placementFeet != null) {
            if (context.navigation().status(placementFeet, 0) == NavigationStatus.NAVIGATING) {
                return waitFor("正在前往潜影盒旁的操作站位");
            }
            rejectedPlacementStances.add(placementFeet);
        }
        BlockPos player = minecraft.player.blockPosition();
        List<BlockPosition> candidates = placementStances(resource.position).stream()
                .filter(feet -> !rejectedPlacementStances.contains(feet))
                .filter(feet -> canStandAt(blockPos(feet)))
                .sorted(Comparator.comparingDouble(feet -> blockPos(feet).distSqr(player)))
                .toList();
        for (BlockPosition candidate : candidates) {
            if (context.navigation().startWithinRadius(candidate, 0) != NavigationStatus.FAILED) {
                placementFeet = candidate;
                phase = 1;
                return waitFor("正在前往潜影盒旁的操作站位");
            }
            rejectedPlacementStances.add(candidate);
        }
        return fail("放置点旁没有可到达的站位；放盒点=" + resource.position);
    }

    static List<BlockPosition> placementStances(BlockPosition site) {
        List<BlockPosition> stances = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                for (int dy = -1; dy <= 1; dy++) {
                    stances.add(site.offset(dx, dy, dz));
                }
            }
        }
        return stances;
    }

    private boolean readyAtVerifiedStand(BlockPos site) {
        return validSite(minecraft, site, true) && canPlaceFromHere(site)
                && MinecraftPickupSafety.safePackingSite(resource.position,
                        MinecraftPickupSafety.hazards(minecraft.player, resource.position))
                && context.navigation().isWithinInteractionRange(resource.position,
                        resource.verifiedStand, true, true);
    }

    private TaskModuleResult changedStand() {
        verifiedSiteChanged = true;
        return fail("放盒前复核未通过，重新选择回收站位");
    }

    private boolean canPlaceFromHere(BlockPos site) {
        return !minecraft.player.getBoundingBox().intersects(new AABB(site))
                && minecraft.player.isWithinBlockInteractionRange(site.below(), 0.0D);
    }

    private boolean placementOccupied(BlockPos site) {
        return context.workspace().classificationTask() && hasPlacementObstacle(minecraft, site);
    }

    private TaskModuleResult occupiedPlacement(BlockPos site) {
        return fail("实体占用了潜影盒放置或开盖空间，已停止放盒。放盒点=" + site.toShortString());
    }

    private TaskModuleResult blockedPlacement() {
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
        return context.navigation().startInteraction(resource.position, recoveryArea(),
                true, context.workspace().classificationTask());
    }

    boolean withinMiningRange() {
        return context.navigation().isWithinInteractionRange(resource.position, recoveryArea(),
                true, context.workspace().classificationTask());
    }

    private TaskModuleResult prepareHand(BlockPos position) {
        selected = minecraft.player.getInventory().getSelectedSlot();
        originalSelection = selected;
        if (place) {
            int source = findBoxSlot(MinecraftItemIdentity.key(resource.original));
            if (source < 0) {
                return fail("任务持有的潜影盒已不在背包中");
            }
            swap(source);
        } else if (!resource.broken) {
            if (!sameBlock(position)) {
                return fail("登记的潜影盒已变化，停止挖掘");
            }
            int tool = findMiningToolSlot();
            if (tool >= 0) {
                swap(tool);
            }
        }
        phase = 2;
        ticks = 0;
        return waitFor("等待手持物品同步");
    }

    private TaskModuleResult tickPlacement(BlockPos position) {
        String key = MinecraftItemIdentity.key(resource.original);
        if (phase == 2) {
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
                return fail("手持潜影盒与任务记录不一致");
            }
            resource.inventoryBefore = inventoryCount(key);
            BlockPos support = position.below();
            minecraft.gameMode.useItemOn(minecraft.player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(Vec3.atCenterOf(support).add(0, 0.5, 0),
                            Direction.UP, support, false));
            phase = 3;
            ticks = 0;
            return waitFor("等待服务器确认潜影盒放置");
        }
        if (sameBlock(position) && inventoryCount(key) == resource.inventoryBefore - 1
                && ticks >= 4) {
            context.workspace().consumeDeposit("managed", Map.of(key, 1), Map.of());
            resource.placed = true;
            restore();
            terminal = TaskModuleResult.succeeded("潜影盒已放置并登记");
            return terminal;
        }
        return waitFor("等待方块与背包同步确认放置");
    }

    private TaskModuleResult tickRecovery(BlockPos position) {
        if (!resource.broken) {
            if (phase == 2) {
                if (!sameBlock(position)) {
                    return fail("潜影盒在开始挖掘前已变化");
                }
                if (!withinMiningRange()) {
                    return fail("未贴近潜影盒，未开始挖掘");
                }
                if (!hasRecoveryCapacity(minecraft, resource.expected)) {
                    return fail("背包没有空位回收潜影盒，尚未开始挖掘");
                }
                if (!resource.receipt.begun()) {
                    RecoveryInventory inventory = RecoveryInventory.read(minecraft);
                    inventory.begin(resource, nearbyDrops(minecraft, resource).stream()
                            .map(ItemEntity::getUUID).collect(java.util.stream.Collectors.toSet()));
                }
                minecraft.gameMode.startDestroyBlock(position, Direction.UP);
                phase = 3;
            }
            if (!sameBlock(position)) {
                if (!minecraft.level.getBlockState(position).isAir()) {
                    return fail("潜影盒位置出现其他方块，停止操作");
                }
                resource.broken = true;
                minecraft.gameMode.stopDestroyBlock();
                restore();
                ticks = 0;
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
            context.navigation().cancel();
            if (inventory.onlyOffhandIncreased(resource, acquired)) {
                terminal = TaskModuleResult.skipped("已确认回收的潜影盒在副手，结束本轮并结算其余物品");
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
        ItemEntity drop = findRecoveryDrop(minecraft, resource);
        if (drop == null) return waitForMissingDrop();
        observeMissingDrop(true);
        if (!hasRecoveryCapacity(minecraft, resource.expected)) {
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
        BlockPosition target = pickupFeet(observed);
        if (target == null) {
            if (pickupTarget != null) context.navigation().cancel();
            pickupTarget = null;
            return waitFor("掉落物附近没有可站立的拾取位置，等待落稳；掉落物=" + observed);
        }
        if (pickupTarget == null || !pickupTarget.equals(target)) {
            if (ticks < nextPickupRetry) return waitFor("等待切换潜影盒安全拾取站位");
            pickupTarget = target;
            pickupRadius = 0;
            dev.stowling.v2.runtime.TaskTrace.event("DECISION", "shulker.pickupTarget",
                    "site=" + resource.position + "; drop=" + observed + "; feet=" + target,
                    0, false);
            context.navigation().startWithinRadius(pickupTarget, pickupRadius);
        }
        if (context.navigation().status(pickupTarget, pickupRadius) == NavigationStatus.FAILED
                && ticks >= nextPickupRetry) {
            if (pickupRetries >= 2) {
                return fail("潜影盒安全拾取站位不可达，已停止寻路；掉落物=" + observed
                        + "；保留回收登记");
            }
            context.navigation().cancel();
            rejectedPickupTargets.add(pickupTarget);
            pickupTarget = null;
            pickupRetries++;
            nextPickupRetry = ticks + 20;
        }
        phase = 5;
        return waitFor("等待拾取并核对潜影盒内容");
    }

    TaskModuleResult waitForMissingDrop() {
        if (pickupTarget != null) {
            context.navigation().cancel();
            pickupTarget = null;
        }
        return observeMissingDrop(false) ? terminal : waitFor("等待潜影盒掉落物或本机拾取回执");
    }

    boolean observeMissingDrop(boolean dropVisible) {
        if (!resource.broken || !resource.receipt.begun() || dropVisible) {
            missingDropTicks = 0;
            return false;
        }
        if (terminal != null) return true;
        if (++missingDropTicks < MISSING_DROP_TICKS) return false;
        resource.dropLost = true;
        context.workspace().recordLostShulker(resource.position, LOST_DROP_REASON + "，已跳过本次回收");
        context.navigation().cancel();
        terminal = TaskModuleResult.skipped(LOST_DROP_REASON);
        return true;
    }

    private BlockPosition pickupFeet(BlockPosition drop) {
        List<BlockPosition> supported = new java.util.ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 0; dy++) {
                    BlockPosition feet = drop.offset(dx, dy, dz);
                    BlockPos position = new BlockPos(feet.x(), feet.y(), feet.z());
                    if (!rejectedPickupTargets.contains(feet) && canStandAt(position)) {
                        supported.add(feet);
                    }
                }
            }
        }
        BlockPos player = minecraft.player.blockPosition();
        return ContainerRecoveryPathPlan.select(resource.position, drop,
                new BlockPosition(player.getX(), player.getY(), player.getZ()), supported,
                minecraft.level.getMinY(), minecraft.level.getMaxY()).orElse(null);
    }

    private boolean canStandAt(BlockPos position) {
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
            resource.receipt.begin(counts(), compatibleKeys(resource), shellKeys(resource), existingDrops);
        }

        String acquiredKey(Resource resource) {
            var counts = counts();
            String compatible = resource.receipt.acquiredKey(counts, compatibleKeys(resource)).orElse(null);
            String pickupKey = resource.localPickupKey;
            if (compatible != null || pickupKey == null) return compatible;
            if (resource.receipt.increased(pickupKey, counts.getOrDefault(pickupKey, 0))) return pickupKey;
            return resource.receipt.uniqueShellIncrease(counts, shellKeys(resource)).orElse(null);
        }

        boolean onlyOffhandIncreased(Resource resource, String acquired) {
            if (count(offhand, acquired) == 0) return false;
            int carried = main.stream().mapToInt(stack -> count(stack, acquired)).sum();
            return !resource.receipt.increased(acquired, carried + count(resource.offhandBefore, acquired));
        }
    }

    static boolean hasRecoveryCapacity(Minecraft minecraft, ItemStack box) {
        if (minecraft.player == null) return false;
        return minecraft.player.getInventory().getNonEquipmentItems().stream()
                .anyMatch(stack -> stack.isEmpty() || ItemStack.isSameItemSameComponents(stack, box)
                        && stack.getCount() < stack.getMaxStackSize());
    }

    static boolean canResumeWithoutSpace(Minecraft minecraft, Resource resource) {
        if (minecraft.player == null || !resource.receipt.begun()) return false;
        return resource.localPickupKey != null
                || RecoveryInventory.read(minecraft).acquiredKey(resource) != null
                || resource.broken && findRecoveryDrop(minecraft, resource) == null;
    }

    private static ItemEntity findRecoveryDrop(Minecraft minecraft, Resource resource) {
        if (minecraft.level.getEntity(resource.dropEntityId) instanceof ItemEntity tracked
                && resource.receipt.tracksDrop(tracked.getUUID()) && tracked.isAlive()
                && !tracked.isRemoved()) return tracked;
        List<ItemEntity> fresh = nearbyDrops(minecraft, resource).stream()
                .filter(entity -> resource.receipt.acceptsDrop(entity.getUUID())).toList();
        var atSite = fresh.stream().filter(entity -> sameShellAtSite(resource,
                entity.blockPosition(), entity.getItem())).toList();
        if (atSite.size() == 1) return atSite.getFirst();
        return fresh.stream().filter(entity -> MinecraftItemIdentity.sameRecoveredBox(
                resource.expected, entity.getItem()))
                .min(Comparator.comparingDouble(entity -> entity.distanceToSqr(
                        resource.position.x() + 0.5, resource.position.y() + 0.5,
                        resource.position.z() + 0.5))).orElse(null);
    }

    static boolean sameShellAtSite(Resource resource, BlockPos position, ItemStack stack) {
        return position.equals(blockPos(resource.position))
                && MinecraftItemIdentity.sameBoxShell(resource.expected, stack);
    }

    static boolean confirmRecoveryPickup(Minecraft minecraft, Resource resource, PickupReceipt pickup) {
        if (!resource.receipt.acceptsDrop(pickup.entityId()) || resource.dropLost
                || resource.receipt.confirmed() || minecraft.level == null
                || !minecraft.level.dimension().identifier().toString().equals(pickup.dimension())
                || !resource.broken && !minecraft.level.getBlockState(blockPos(resource.position)).isAir()) {
            return false;
        }
        if (!resource.receipt.tracksDrop(pickup.entityId())) {
            var candidate = findRecoveryDrop(minecraft, resource);
            if (candidate == null || !candidate.getUUID().equals(pickup.entityId())) return false;
            resource.receipt.trackDrop(pickup.entityId());
        }
        if (resource.localPickupKey != null) return true;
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

    static boolean isRecoveryDrop(Minecraft minecraft, Resource resource, DroppedItem item) {
        if (!resource.receipt.acceptsDrop(item.entityId()) || minecraft.level == null) return false;
        BlockPos site = new BlockPos(resource.position.x(), resource.position.y(),
                resource.position.z());
        if (!resource.broken && !minecraft.level.getBlockState(site).isAir()) return false;
        if (resource.receipt.tracksDrop(item.entityId())) return true;
        ItemEntity drop = findRecoveryDrop(minecraft, resource);
        if (drop == null || !drop.getUUID().equals(item.entityId())) return false;
        resource.receipt.trackDrop(item.entityId());
        resource.dropEntityId = drop.getId();
        return true;
    }

    private static List<ItemEntity> nearbyDrops(Minecraft minecraft, Resource resource) {
        BlockPosition center = resource.position;
        return minecraft.level.getEntities(EntityTypeTest.forClass(ItemEntity.class),
                new AABB(new BlockPos(center.x(), center.y(), center.z())).inflate(4, 8, 4),
                entity -> entity.isAlive() && !entity.isRemoved());
    }

    private boolean sameBlock(BlockPos position) {
        return resource.original.getItem() instanceof BlockItem item
                && minecraft.level.getBlockState(position).is(item.getBlock());
    }

    static boolean validSite(Minecraft minecraft, BlockPos position, boolean classificationTask) {
        return minecraft.player != null && clearPlacementSite(minecraft, position)
                && !minecraft.player.getBoundingBox().intersects(new AABB(position))
                && (!classificationTask || !hasPlacementObstacle(minecraft, position));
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
        BlockPos support = position.below();
        return minecraft.level != null && minecraft.level.hasChunkAt(position)
                && minecraft.level.getBlockState(position).isAir()
                && minecraft.level.getBlockState(position.above()).isAir()
                && minecraft.level.getBlockEntity(support) == null
                && isPlacementSupport(minecraft.level.getBlockState(support),
                        minecraft.level, support);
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
        if (minecraft.player == null || minecraft.gameMode == null) return;
        if (swapping) {
            MinecraftContainerInteractions.click(minecraft, minecraft.player.inventoryMenu,
                    swapSlot, selected, ContainerInput.SWAP);
            swapping = false;
        }
        if (originalSelection >= 0) selectHand(originalSelection);
        originalSelection = -1;
    }

    private int inventoryCount(String key) {
        return context.droppedItems().playerItemCounts().orElse(Map.of()).getOrDefault(key, 0);
    }

    private TaskModuleResult fail(String message) {
        context.navigation().cancel();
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

    @Override
    public boolean safeToStop() {
        return terminal != null;
    }

    @Override
    public void requestStop() {
        // Finish the placement or recovery acknowledgement before handing off to global cleanup.
    }

    @Override
    public void cancel() {
        if (terminal != null) {
            restore();
        } else if (!place && phase == 3 && minecraft.gameMode != null) {
            minecraft.gameMode.stopDestroyBlock();
        }
    }
}
