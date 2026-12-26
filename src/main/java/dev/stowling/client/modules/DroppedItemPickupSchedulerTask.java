package dev.stowling.client.modules;

import com.stowling.modules.cache.ContainerKey;
import com.stowling.modules.cache.ContainerSnapshot;
import com.stowling.modules.cache.ContainerType;
import com.stowling.modules.container.ContainerAction;
import com.stowling.modules.container.ContainerRequest;
import com.stowling.modules.container.ContainerState;
import com.stowling.modules.container.ContainerStatus;
import com.stowling.modules.inventory.InventorySlot;
import com.stowling.modules.movement.MovementState;
import com.stowling.modules.movement.MovementStatus;
import com.stowling.modules.scan.BlockObservation;
import com.stowling.modules.scan.EntityObservation;
import com.stowling.modules.scan.ScanArea;
import com.stowling.modules.scan.ScanListener;
import com.stowling.modules.scan.ScanRequest;
import com.stowling.modules.scan.ScanState;
import com.stowling.modules.scan.ScanStatus;
import com.stowling.modules.scheduler.InterruptCause;
import com.stowling.modules.scheduler.InterruptDecision;
import com.stowling.modules.scheduler.PreemptionMode;
import com.stowling.modules.scheduler.SchedulerServices;
import com.stowling.modules.scheduler.SchedulerTask;
import com.stowling.modules.scheduler.SchedulerTaskContext;
import com.stowling.modules.scheduler.SchedulerTaskFactory;
import com.stowling.modules.scheduler.SchedulerTaskRequest;
import com.stowling.modules.scheduler.TaskPriority;
import com.stowling.modules.scheduler.TaskProgress;
import com.stowling.modules.scheduler.TaskResource;
import com.stowling.modules.scheduler.TaskStep;
import com.stowling.modules.shulker.PlacedBox;
import com.stowling.modules.shulker.ShulkerState;
import com.stowling.modules.shulker.ShulkerStatus;
import com.stowling.modules.warehouse.WarehouseScope;
import dev.stowling.v2.model.CacheIntakePolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

public final class DroppedItemPickupSchedulerTask implements SchedulerTask {
    public static final String TYPE = "dropped_item_pickup";
    private static final int SETTLE_WAIT_TICKS = 10;
    private static final int FINAL_RECHECK_TICKS = 10;
    private static final int MAX_SHULKER_SLOTS = 27;
    private static final int MIN_SLOTS_TO_PACK = 2;
    private static final Set<TaskResource> RESOURCES = Set.of(
            TaskResource.MOVEMENT, TaskResource.SCAN, TaskResource.CONTAINER,
            TaskResource.INVENTORY, TaskResource.SHULKER, TaskResource.WAREHOUSE);
    private static final String ACTOR = DroppedItemPickupAccess.Shared.ACTOR;

    private enum Phase {
        PLAN_ROUND,
        SCAN_DROPS,
        MOVE_TO_DROP,
        SETTLE_DROP,
        ENSURE_CACHE_BASELINE,
        DEPOSIT_CACHE,
        PACK_CHECK,
        PACK_SCAN_EMPTY_BOXES,
        PACK_PREPARE_EMPTY_BOX,
        PACK_WITHDRAW_LOOSE,
        PACK_PLACE_BOX,
        PACK_FILL_BOX,
        PACK_RECOVER_BOX,
        PACK_STORE_BOX,
        FINAL_RECHECK,
        DONE
    }

    private record ContainerPickPlan(ContainerKey key, Map<String, Integer> itemCounts) {
    }

    private final String id;
    private final TaskPriority priority;
    private final OptionalLong deadlineTick;
    private final DroppedItemPickupParameters parameters;
    private final DroppedItemPickupAccess access;

    private Phase phase = Phase.PLAN_ROUND;
    private boolean scanStarted;
    private boolean moveStarted;
    private boolean containerStarted;
    private boolean shulkerStarted;
    private int settleTicks;
    private int finalTicks;

    private List<EntityObservation> drops = List.of();
    private int dropIndex;
    private int pickedCount;
    private final Set<UUID> unreachableIds = new LinkedHashSet<>();
    private final List<String> failures = new ArrayList<>();

    private boolean baselineInitialized;
    private int baselineAreaIndex;
    private boolean baselineScanning;
    private final Map<ContainerKey, ContainerKey> discoveredCache = new LinkedHashMap<>();
    private List<ContainerKey> cacheKeys = List.of();
    private List<ContainerKey> reviewKeys = List.of();
    private int reviewIndex;
    private final Set<ContainerKey> fullThisCycle = new LinkedHashSet<>();
    private ContainerKey activeCache;
    private boolean movedToActiveContainer;

    private boolean emptyBoxScanned;
    private int emptyBoxAreaIndex;
    private boolean emptyBoxScanning;
    private final Map<ContainerKey, ContainerKey> discoveredEmptyBoxes = new LinkedHashMap<>();
    private List<ContainerKey> emptyBoxCandidates = List.of();
    private int emptyBoxCandidateIndex;
    private ContainerKey activeEmptyBox;
    private InventorySlot emptyBoxSlot;
    private PlacedBox placedBox;

    private boolean packFailedThisCycle;
    private boolean fullBoxRescue;
    private List<ContainerPickPlan> packPlans = List.of();
    private int packPlanIndex;
    private int packedBoxes;

    DroppedItemPickupSchedulerTask(SchedulerTaskRequest request, DroppedItemPickupAccess access) {
        Objects.requireNonNull(request, "request");
        if (!(request.parameters() instanceof DroppedItemPickupParameters value)) {
            throw new IllegalArgumentException("掉落物拾取任务参数类型不正确");
        }
        this.id = request.id();
        this.priority = request.priority();
        this.deadlineTick = request.deadlineTick();
        this.parameters = value;
        this.access = Objects.requireNonNull(access, "access");
    }

    public static SchedulerTaskFactory factory(net.minecraft.client.Minecraft minecraft,
            SchedulerServices services) {
        return new SchedulerTaskFactory() {
            @Override
            public String type() {
                return TYPE;
            }

            @Override
            public SchedulerTask create(SchedulerTaskRequest request, SchedulerServices ignored) {
                return new DroppedItemPickupSchedulerTask(request,
                        new DroppedItemPickupAccess.Shared(minecraft, services));
            }
        };
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public TaskPriority priority() {
        return priority;
    }

    @Override
    public Set<TaskResource> resources() {
        return RESOURCES;
    }

    @Override
    public OptionalLong deadlineTick() {
        return deadlineTick;
    }

    @Override
    public PreemptionMode preemptionMode() {
        return PreemptionMode.INTERRUPT;
    }

    @Override
    public boolean canInterrupt(SchedulerTaskContext context) {
        return isSafeYieldPoint();
    }

    @Override
    public boolean canInterrupt(SchedulerTaskContext context, InterruptCause cause) {
        return isSafeYieldPoint();
    }

    private boolean isSafeYieldPoint() {
        if (scanStarted || baselineScanning || emptyBoxScanning
                || moveStarted || containerStarted || shulkerStarted) {
            return false;
        }
        return phase == Phase.PLAN_ROUND || phase == Phase.PACK_CHECK;
    }

    @Override
    public InterruptDecision onInterrupted(SchedulerTaskContext context, InterruptCause cause) {
        return InterruptDecision.resume();
    }

    @Override
    public TaskProgress progress() {
        return switch (phase) {
            case PLAN_ROUND -> new TaskProgress("准备拾取", pickedCount, Math.max(1, pickedCount), null);
            case SCAN_DROPS -> new TaskProgress("扫描掉落物", pickedCount, -1, null);
            case MOVE_TO_DROP -> new TaskProgress("前往掉落物", dropIndex, Math.max(1, drops.size()), null);
            case SETTLE_DROP -> new TaskProgress("等待吸附", settleTicks, SETTLE_WAIT_TICKS, null);
            case ENSURE_CACHE_BASELINE -> new TaskProgress("核对缓存基线", reviewIndex,
                    Math.max(1, reviewKeys.size()), null);
            case DEPOSIT_CACHE -> new TaskProgress("存入缓存区", pickedCount, Math.max(1, pickedCount), null);
            case PACK_CHECK, PACK_SCAN_EMPTY_BOXES, PACK_PREPARE_EMPTY_BOX, PACK_WITHDRAW_LOOSE,
                    PACK_PLACE_BOX, PACK_FILL_BOX, PACK_RECOVER_BOX, PACK_STORE_BOX ->
                    new TaskProgress("缓存区打包", packedBoxes, -1,
                            packedBoxes > 0 ? "已打包 " + packedBoxes + " 盒" : null);
            case FINAL_RECHECK -> new TaskProgress("复查掉落物", finalTicks, FINAL_RECHECK_TICKS, null);
            case DONE -> {
                if (pickedCount == 0 && !unreachableIds.isEmpty()) {
                    yield new TaskProgress("拾取完成", 0, unreachableIds.size(), null);
                }
                int completed = Math.max(1, pickedCount);
                yield new TaskProgress("拾取完成", completed, completed, null);
            }
        };
    }

    @Override
    public TaskStep tick(SchedulerTaskContext context) {
        if (!access.canRun()) {
            cancel(context);
            return TaskStep.failed("当前状态无法执行掉落物拾取");
        }
        return switch (phase) {
            case PLAN_ROUND -> tickPlanRound();
            case SCAN_DROPS -> tickScanDrops();
            case MOVE_TO_DROP -> tickMoveToDrop();
            case SETTLE_DROP -> tickSettleDrop();
            case ENSURE_CACHE_BASELINE -> tickEnsureCacheBaseline();
            case DEPOSIT_CACHE -> tickDepositCache();
            case PACK_CHECK -> tickPackCheck();
            case PACK_SCAN_EMPTY_BOXES -> tickPackScanEmptyBoxes();
            case PACK_PREPARE_EMPTY_BOX -> tickPackPrepareEmptyBox();
            case PACK_WITHDRAW_LOOSE -> tickPackWithdrawLoose();
            case PACK_PLACE_BOX -> tickPackPlaceBox();
            case PACK_FILL_BOX -> tickPackFillBox();
            case PACK_RECOVER_BOX -> tickPackRecoverBox();
            case PACK_STORE_BOX -> tickPackStoreBox();
            case FINAL_RECHECK -> tickFinalRecheck();
            case DONE -> finishSuccess();
        };
    }

    private TaskStep tickPlanRound() {
        drops = List.of();
        dropIndex = 0;
        scanStarted = false;
        fullThisCycle.clear();
        activeCache = null;
        movedToActiveContainer = false;
        if (access.inventoryFull() && access.hasStorableItems()) {
            phase = Phase.ENSURE_CACHE_BASELINE;
            return TaskStep.running();
        }
        phase = Phase.SCAN_DROPS;
        return TaskStep.running();
    }

    private TaskStep tickScanDrops() {
        if (!scanStarted) {
            List<EntityObservation> found = new ArrayList<>();
            drops = found;
            boolean accepted = access.startScan(
                    ScanRequest.builder(parameters.pickupArea())
                            .scanEntities(true)
                            .includeEntityItems(true)
                            .build(),
                    new ScanListener() {
                        @Override
                        public void onEntity(EntityObservation entity) {
                            if (!unreachableIds.contains(entity.uuid())
                                    && !entity.carriedItems().isEmpty()) {
                                found.add(entity);
                            }
                        }
                    });
            if (!accepted) {
                return TaskStep.running();
            }
            scanStarted = true;
            return TaskStep.running();
        }
        ScanState state = access.scanState();
        if (state.status() == ScanStatus.IN_PROGRESS || state.status() == ScanStatus.IDLE) {
            return TaskStep.running();
        }
        scanStarted = false;
        if (state.status() != ScanStatus.SUCCESS) {
            return TaskStep.failed("掉落物扫描失败：" + Objects.requireNonNullElse(state.reason(), "未知原因"));
        }
        drops = drops.stream()
                .sorted(Comparator.comparingDouble(this::distanceToPlayer))
                .toList();
        dropIndex = 0;
        if (!drops.isEmpty()) {
            phase = Phase.MOVE_TO_DROP;
            return TaskStep.running();
        }
        if (access.hasStorableItems()) {
            phase = Phase.ENSURE_CACHE_BASELINE;
            return TaskStep.running();
        }
        finalTicks = 0;
        phase = Phase.FINAL_RECHECK;
        return TaskStep.running();
    }

    private TaskStep tickMoveToDrop() {
        if (access.inventoryFull()) {
            if (moveStarted) {
                access.cancelMove();
                moveStarted = false;
            }
            phase = Phase.ENSURE_CACHE_BASELINE;
            return TaskStep.running();
        }
        if (dropIndex >= drops.size()) {
            return proceedAfterDropsBatch();
        }
        EntityObservation target = drops.get(dropIndex);
        BlockPos pos = access.locateDroppedItem(target.uuid(), parameters.pickupArea());
        if (pos == null) {
            if (moveStarted) {
                access.cancelMove();
                moveStarted = false;
                pickedCount++;
            }
            dropIndex++;
            return proceedAfterDropsBatch();
        }
        MovementState state = access.moveTo(pos, parameters.dimension(), false, !moveStarted);
        if (state.status() == MovementStatus.IN_PROGRESS) {
            moveStarted = true;
            return TaskStep.running();
        }
        moveStarted = false;
        if (state.status() != MovementStatus.SUCCESS) {
            unreachableIds.add(target.uuid());
            String failure = "无法到达掉落物 [" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "]："
                    + Objects.requireNonNullElse(state.reason(), "移动失败");
            if (!failures.contains(failure)) {
                failures.add(failure);
            }
            dropIndex++;
            return proceedAfterDropsBatch();
        }
        pickedCount++;
        settleTicks = 0;
        phase = Phase.SETTLE_DROP;
        return TaskStep.running();
    }

    private TaskStep tickSettleDrop() {
        if (++settleTicks < SETTLE_WAIT_TICKS) {
            return TaskStep.running();
        }
        dropIndex++;
        if (access.inventoryFull()) {
            phase = Phase.ENSURE_CACHE_BASELINE;
            return TaskStep.running();
        }
        return proceedAfterDropsBatch();
    }

    private TaskStep proceedAfterDropsBatch() {
        if (dropIndex < drops.size()) {
            phase = Phase.MOVE_TO_DROP;
            return TaskStep.running();
        }
        if (access.hasStorableItems()) {
            phase = Phase.ENSURE_CACHE_BASELINE;
            return TaskStep.running();
        }
        finalTicks = 0;
        phase = Phase.FINAL_RECHECK;
        return TaskStep.running();
    }

    private TaskStep tickEnsureCacheBaseline() {
        WarehouseScope scope = access.scope(parameters.cacheAreas());
        if (!baselineInitialized) {
            List<ContainerKey> existing = access.containers(scope);
            boolean needAreaScan = existing.isEmpty() || parameters.packingEnabled();
            if (needAreaScan && !baselineScanning && baselineAreaIndex < parameters.cacheAreas().size()) {
                ScanArea area = parameters.cacheAreas().get(baselineAreaIndex);
                ContainerScanListener listener = new ContainerScanListener(area, discoveredCache);
                if (!access.startScan(ScanRequest.blocksOnly(area), listener)) {
                    return TaskStep.running();
                }
                baselineScanning = true;
                return TaskStep.running();
            }
            if (baselineScanning) {
                ScanState state = access.scanState();
                if (state.status() == ScanStatus.IN_PROGRESS || state.status() == ScanStatus.IDLE) {
                    return TaskStep.running();
                }
                baselineScanning = false;
                if (state.status() != ScanStatus.SUCCESS) {
                    return TaskStep.failed("缓存区扫描失败：" + Objects.requireNonNullElse(state.reason(), "未知原因"));
                }
                baselineAreaIndex++;
                return TaskStep.running();
            }
            for (ContainerKey key : discoveredCache.keySet()) {
                access.discover(key);
            }
            cacheKeys = access.containers(scope);
            if (cacheKeys.isEmpty()) {
                cacheKeys = List.copyOf(discoveredCache.keySet());
            }
            List<ContainerKey> pending = access.pendingReview(scope);
            boolean hasAnyTrusted = cacheKeys.stream().anyMatch(key -> access.peek(key) != null);
            if (!parameters.packingEnabled() && hasAnyTrusted) {
                reviewKeys = List.of();
            } else {
                reviewKeys = pending.stream()
                        .sorted(Comparator.comparingDouble(this::distanceToPlayer))
                        .toList();
            }
            reviewIndex = 0;
            movedToActiveContainer = false;
            baselineInitialized = true;
        }
        if (reviewIndex < reviewKeys.size()) {
            ContainerKey key = reviewKeys.get(reviewIndex);
            if (!movedToActiveContainer) {
                MovementState movement = access.moveTo(key.position(), key.dimension(), true, !moveStarted);
                if (movement.status() == MovementStatus.IN_PROGRESS) {
                    moveStarted = true;
                    return TaskStep.running();
                }
                moveStarted = false;
                if (movement.status() != MovementStatus.SUCCESS) {
                    failures.add("无法到达缓存容器 [" + key.position().getX() + ", "
                            + key.position().getY() + ", " + key.position().getZ() + "]");
                    reviewIndex++;
                    return TaskStep.running();
                }
                movedToActiveContainer = true;
            }
            if (!containerStarted) {
                if (!access.startContainer(new ContainerRequest(key.position(), key.dimension(), ACTOR))) {
                    return TaskStep.running();
                }
                containerStarted = true;
                return TaskStep.running();
            }
            ContainerState state = access.containerState();
            if (state.status() == ContainerStatus.OPENING
                    || state.status() == ContainerStatus.RUNNING
                    || state.status() == ContainerStatus.IDLE) {
                return TaskStep.running();
            }
            containerStarted = false;
            movedToActiveContainer = false;
            if (state.status() == ContainerStatus.SUCCESS && !state.slots().isEmpty()) {
                access.observe(key, new ContainerSnapshot(state.slots()));
            }
            reviewIndex++;
            return TaskStep.running();
        }
        activeCache = null;
        movedToActiveContainer = false;
        phase = Phase.DEPOSIT_CACHE;
        return TaskStep.running();
    }

    private TaskStep tickDepositCache() {
        if (containerStarted) {
            ContainerState state = access.containerState();
            if (state.status() == ContainerStatus.OPENING
                    || state.status() == ContainerStatus.RUNNING
                    || state.status() == ContainerStatus.IDLE) {
                return TaskStep.running();
            }
            containerStarted = false;
            movedToActiveContainer = false;
            if (activeCache != null && !state.slots().isEmpty()) {
                access.observe(activeCache, new ContainerSnapshot(state.slots()));
            }
            if (state.moved() > 0) {
                pickedCount = Math.max(pickedCount, 1);
            }
            if (!access.hasStorableItems()) {
                activeCache = null;
                phase = Phase.PACK_CHECK;
                return TaskStep.running();
            }
            if (activeCache != null) {
                fullThisCycle.add(activeCache);
            }
            activeCache = null;
            return TaskStep.running();
        }
        List<Integer> storable = storableSlotIndexes();
        if (storable.isEmpty()) {
            activeCache = null;
            movedToActiveContainer = false;
            phase = Phase.PACK_CHECK;
            return TaskStep.running();
        }
        if (activeCache == null || fullThisCycle.contains(activeCache)) {
            activeCache = chooseCache();
            movedToActiveContainer = false;
        }
        if (activeCache == null) {
            if (parameters.packingEnabled() && !packFailedThisCycle) {
                fullBoxRescue = true;
                phase = Phase.PACK_CHECK;
                return TaskStep.running();
            }
            return TaskStep.failed("缓存区已满，无法继续存入");
        }
        if (!movedToActiveContainer) {
            MovementState movement = access.moveTo(activeCache.position(), activeCache.dimension(),
                    true, !moveStarted);
            if (movement.status() == MovementStatus.IN_PROGRESS) {
                moveStarted = true;
                return TaskStep.running();
            }
            moveStarted = false;
            if (movement.status() != MovementStatus.SUCCESS) {
                failures.add("无法到达缓存容器 [" + activeCache.position().getX() + ", "
                        + activeCache.position().getY() + ", " + activeCache.position().getZ() + "]");
                fullThisCycle.add(activeCache);
                activeCache = null;
                return TaskStep.running();
            }
            movedToActiveContainer = true;
        }
        ContainerRequest request = new ContainerRequest(
                activeCache.position(), activeCache.dimension(), ACTOR,
                Set.copyOf(storable),
                ContainerAction.deposit(stack -> true, ContainerAction.ALL));
        if (!access.startContainer(request)) {
            return TaskStep.running();
        }
        containerStarted = true;
        return TaskStep.running();
    }

    private TaskStep tickPackCheck() {
        if (!parameters.packingEnabled() || packFailedThisCycle) {
            fullBoxRescue = false;
            phase = access.hasStorableItems() ? Phase.DEPOSIT_CACHE : Phase.PLAN_ROUND;
            return TaskStep.running();
        }
        WarehouseScope scope = access.scope(parameters.cacheAreas());
        int occupied = 0;
        int total = 0;
        for (ContainerKey key : access.containers(scope)) {
            ContainerSnapshot snapshot = access.peek(key);
            if (snapshot == null) {
                continue;
            }
            total += snapshot.size();
            for (ItemStack stack : snapshot.slots()) {
                if (!stack.isEmpty()) {
                    occupied++;
                }
            }
        }
        int percent = total == 0 ? 0 : (occupied * 100) / total;
        if (!fullBoxRescue && percent < parameters.packingThresholdPercent()) {
            phase = access.hasStorableItems() ? Phase.DEPOSIT_CACHE : Phase.PLAN_ROUND;
            return TaskStep.running();
        }
        if (!access.hasAuthorizedPickaxe()) {
            return packingFailure("背包中没有已锁定的镐子，请先在背包页锁定一把镐子");
        }
        boolean hasEmptyBoxInInv = findEmptyShulkerSlot() != null;
        int unlockedFree = unlockedEmptySlotIndexes().size();
        int availableForLoose = Math.min(MAX_SHULKER_SLOTS,
                unlockedFree - (hasEmptyBoxInInv ? 0 : 1));
        if (availableForLoose < MIN_SLOTS_TO_PACK) {
            if (fullBoxRescue) {
                return TaskStep.failed("缓存区已满且背包空位不足，无法执行打包");
            }
            phase = Phase.PLAN_ROUND;
            return TaskStep.running();
        }
        packPlans = planOneBox(scope, availableForLoose);
        if (packPlans.isEmpty()) {
            if (fullBoxRescue) {
                return TaskStep.failed("缓存区已满，且没有足够的可打包散货");
            }
            phase = Phase.PLAN_ROUND;
            return TaskStep.running();
        }
        packPlanIndex = 0;
        emptyBoxSlot = findEmptyShulkerSlot();
        placedBox = null;
        movedToActiveContainer = false;
        if (emptyBoxSlot != null) {
            phase = Phase.PACK_WITHDRAW_LOOSE;
            return TaskStep.running();
        }
        if (parameters.emptyBoxAreas().isEmpty()) {
            return packingFailure("未配置空盒位置");
        }
        if (!emptyBoxScanned && access.containers(access.scope(parameters.emptyBoxAreas())).isEmpty()) {
            emptyBoxAreaIndex = 0;
            emptyBoxScanning = false;
            phase = Phase.PACK_SCAN_EMPTY_BOXES;
            return TaskStep.running();
        }
        prepareEmptyBoxCandidates();
        phase = Phase.PACK_PREPARE_EMPTY_BOX;
        return TaskStep.running();
    }

    private TaskStep tickPackScanEmptyBoxes() {
        if (!emptyBoxScanning && emptyBoxAreaIndex < parameters.emptyBoxAreas().size()) {
            ScanArea area = parameters.emptyBoxAreas().get(emptyBoxAreaIndex);
            ContainerScanListener listener = new ContainerScanListener(area, discoveredEmptyBoxes);
            if (!access.startScan(ScanRequest.blocksOnly(area), listener)) {
                return TaskStep.running();
            }
            emptyBoxScanning = true;
            return TaskStep.running();
        }
        if (emptyBoxScanning) {
            ScanState state = access.scanState();
            if (state.status() == ScanStatus.IN_PROGRESS || state.status() == ScanStatus.IDLE) {
                return TaskStep.running();
            }
            emptyBoxScanning = false;
            if (state.status() != ScanStatus.SUCCESS) {
                return packingFailure("空盒位置扫描失败：" + Objects.requireNonNullElse(state.reason(), "未知原因"));
            }
            emptyBoxAreaIndex++;
            return TaskStep.running();
        }
        for (ContainerKey key : discoveredEmptyBoxes.keySet()) {
            access.discover(key);
        }
        emptyBoxScanned = true;
        prepareEmptyBoxCandidates();
        phase = Phase.PACK_PREPARE_EMPTY_BOX;
        return TaskStep.running();
    }

    private void prepareEmptyBoxCandidates() {
        WarehouseScope scope = access.scope(parameters.emptyBoxAreas());
        List<ContainerKey> keys = access.containers(scope);
        if (keys.isEmpty()) {
            keys = List.copyOf(discoveredEmptyBoxes.keySet());
        }
        emptyBoxCandidates = keys.stream()
                .sorted(Comparator.comparingInt(this::emptyBoxScore)
                        .thenComparingDouble(this::distanceToPlayer))
                .toList();
        emptyBoxCandidateIndex = 0;
        activeEmptyBox = null;
        movedToActiveContainer = false;
    }

    private int emptyBoxScore(ContainerKey key) {
        ContainerSnapshot snapshot = access.peek(key);
        if (snapshot == null) {
            return 1;
        }
        return snapshot.slots().stream().anyMatch(DroppedItemPickupAccess::isEmptyShulkerStack) ? 0 : 2;
    }

    private TaskStep tickPackPrepareEmptyBox() {
        if (containerStarted) {
            ContainerState state = access.containerState();
            if (state.status() == ContainerStatus.OPENING
                    || state.status() == ContainerStatus.RUNNING
                    || state.status() == ContainerStatus.IDLE) {
                return TaskStep.running();
            }
            containerStarted = false;
            movedToActiveContainer = false;
            if (activeEmptyBox != null && !state.slots().isEmpty()) {
                access.observe(activeEmptyBox, new ContainerSnapshot(state.slots()));
            }
            emptyBoxSlot = findEmptyShulkerSlot();
            if (emptyBoxSlot != null) {
                phase = Phase.PACK_WITHDRAW_LOOSE;
                return TaskStep.running();
            }
            emptyBoxCandidateIndex++;
            return TaskStep.running();
        }
        emptyBoxSlot = findEmptyShulkerSlot();
        if (emptyBoxSlot != null) {
            phase = Phase.PACK_WITHDRAW_LOOSE;
            movedToActiveContainer = false;
            return TaskStep.running();
        }
        if (emptyBoxCandidateIndex >= emptyBoxCandidates.size()) {
            return packingFailure("空盒位置没有可用的空潜影盒");
        }
        activeEmptyBox = emptyBoxCandidates.get(emptyBoxCandidateIndex);
        if (!movedToActiveContainer) {
            MovementState movement = access.moveTo(activeEmptyBox.position(),
                    activeEmptyBox.dimension(), true, !moveStarted);
            if (movement.status() == MovementStatus.IN_PROGRESS) {
                moveStarted = true;
                return TaskStep.running();
            }
            moveStarted = false;
            if (movement.status() != MovementStatus.SUCCESS) {
                emptyBoxCandidateIndex++;
                return TaskStep.running();
            }
            movedToActiveContainer = true;
        }
        Set<Integer> playerSlots = Set.copyOf(unlockedSlotIndexes());
        if (playerSlots.isEmpty()) {
            return packingFailure("背包没有可用的未锁定空位存放空潜影盒");
        }
        ContainerRequest request = new ContainerRequest(
                activeEmptyBox.position(), activeEmptyBox.dimension(), ACTOR,
                playerSlots,
                ContainerAction.withdraw(DroppedItemPickupAccess::isEmptyShulkerStack, 1));
        if (!access.startContainer(request)) {
            return TaskStep.running();
        }
        containerStarted = true;
        return TaskStep.running();
    }

    private TaskStep tickPackWithdrawLoose() {
        if (packPlanIndex >= packPlans.size()) {
            emptyBoxSlot = findEmptyShulkerSlot();
            if (emptyBoxSlot == null) {
                return packingFailure("缺少可用于放置的空潜影盒");
            }
            shulkerStarted = false;
            phase = Phase.PACK_PLACE_BOX;
            return TaskStep.running();
        }
        ContainerPickPlan plan = packPlans.get(packPlanIndex);
        ContainerKey key = plan.key();
        if (!movedToActiveContainer) {
            MovementState movement = access.moveTo(key.position(), key.dimension(), true, !moveStarted);
            if (movement.status() == MovementStatus.IN_PROGRESS) {
                moveStarted = true;
                return TaskStep.running();
            }
            moveStarted = false;
            if (movement.status() != MovementStatus.SUCCESS) {
                return packingFailure("无法到达待打包缓存箱");
            }
            movedToActiveContainer = true;
        }
        if (!containerStarted) {
            Set<Integer> playerSlots = Set.copyOf(unlockedSlotIndexes());
            if (playerSlots.isEmpty()) {
                return packingFailure("背包没有可用空位取出待打包散货");
            }
            List<ContainerAction> actions = new ArrayList<>();
            for (var entry : plan.itemCounts().entrySet()) {
                String targetId = entry.getKey();
                int count = entry.getValue();
                actions.add(ContainerAction.withdraw(
                        stack -> !DroppedItemPickupAccess.isShulkerStack(stack)
                                && targetId.equals(DroppedItemPickupAccess.itemId(stack)),
                        count));
            }
            ContainerRequest request = new ContainerRequest(
                    key.position(), key.dimension(), ACTOR, playerSlots, actions);
            if (!access.startContainer(request)) {
                return TaskStep.running();
            }
            containerStarted = true;
            return TaskStep.running();
        }
        ContainerState state = access.containerState();
        if (state.status() == ContainerStatus.OPENING
                || state.status() == ContainerStatus.RUNNING
                || state.status() == ContainerStatus.IDLE) {
            return TaskStep.running();
        }
        containerStarted = false;
        movedToActiveContainer = false;
        if (!state.slots().isEmpty()) {
            access.observe(key, new ContainerSnapshot(state.slots()));
        }
        if (state.status() != ContainerStatus.SUCCESS && state.moved() == 0) {
            return packingFailure("从缓存箱取出待打包散货失败：" + state.status());
        }
        packPlanIndex++;
        return TaskStep.running();
    }

    private TaskStep tickPackPlaceBox() {
        if (!shulkerStarted) {
            if (emptyBoxSlot == null) {
                return packingFailure("缺少空潜影盒");
            }
            if (!access.placeShulker(emptyBoxSlot, parameters.dimension())) {
                return TaskStep.running();
            }
            shulkerStarted = true;
            return TaskStep.running();
        }
        ShulkerState state = access.shulkerState();
        if (state.busy()) {
            return TaskStep.running();
        }
        shulkerStarted = false;
        if (state.status() == ShulkerStatus.SUCCESS && state.box() != null) {
            placedBox = state.box();
            movedToActiveContainer = false;
            phase = Phase.PACK_FILL_BOX;
            return TaskStep.running();
        }
        return packingFailure("放置潜影盒失败：" + describeShulkerFailure(state.status()));
    }

    private static String describeShulkerFailure(ShulkerStatus status) {
        if (status == null) {
            return "未知状态";
        }
        return switch (status) {
            case NO_PICKAXE -> "背包中没有已锁定的镐子";
            case NO_SPACE -> "背包工作区没有可用空位";
            case NO_HOTBAR -> "快捷栏没有可用空位";
            case UNREACHABLE -> "无法到达潜影盒位置";
            case NO_SITE, UNSAFE_SITE -> "附近没有安全的放盒位置";
            case TOOL_CHANGED -> "挖掘过程中镐子发生变化";
            case BREAK_TIMEOUT -> "挖掘潜影盒超时";
            case PICKUP_UNCONFIRMED -> "未能确认拾取潜影盒";
            case PLACEMENT_UNCONFIRMED -> "未能确认放置潜影盒";
            case INVALID_BOX, BOX_CHANGED -> "潜影盒物品状态变化";
            case BUSY -> "潜影盒操作正忙";
            case WRONG_DIMENSION, SESSION_CHANGED -> "世界或维度状态发生变化";
            case CANCELLED -> "操作已取消";
            default -> "执行未完成";
        };
    }

    private TaskStep tickPackFillBox() {
        if (placedBox == null) {
            return packingFailure("未取得已放置潜影盒信息");
        }
        if (!movedToActiveContainer) {
            MovementState movement = access.moveTo(placedBox.position(), placedBox.dimension(),
                    true, !moveStarted);
            if (movement.status() == MovementStatus.IN_PROGRESS) {
                moveStarted = true;
                return TaskStep.running();
            }
            moveStarted = false;
            if (movement.status() != MovementStatus.SUCCESS) {
                shulkerStarted = false;
                phase = Phase.PACK_RECOVER_BOX;
                return TaskStep.running();
            }
            movedToActiveContainer = true;
        }
        if (!containerStarted) {
            Set<Integer> looseSlots = Set.copyOf(storableSlotIndexes());
            if (looseSlots.isEmpty()) {
                shulkerStarted = false;
                phase = Phase.PACK_RECOVER_BOX;
                return TaskStep.running();
            }
            ContainerRequest request = new ContainerRequest(
                    placedBox.position(), placedBox.dimension(), ACTOR, looseSlots,
                    ContainerAction.deposit(
                            stack -> !DroppedItemPickupAccess.isShulkerStack(stack),
                            ContainerAction.ALL));
            if (!access.startContainer(request)) {
                return TaskStep.running();
            }
            containerStarted = true;
            return TaskStep.running();
        }
        ContainerState state = access.containerState();
        if (state.status() == ContainerStatus.OPENING
                || state.status() == ContainerStatus.RUNNING
                || state.status() == ContainerStatus.IDLE) {
            return TaskStep.running();
        }
        containerStarted = false;
        movedToActiveContainer = false;
        shulkerStarted = false;
        phase = Phase.PACK_RECOVER_BOX;
        return TaskStep.running();
    }

    private TaskStep tickPackRecoverBox() {
        if (placedBox == null) {
            return packingFailure("缺少待回收的潜影盒记录");
        }
        if (!shulkerStarted) {
            if (!access.recoverShulker(placedBox.id())) {
                return TaskStep.running();
            }
            shulkerStarted = true;
            return TaskStep.running();
        }
        ShulkerState state = access.shulkerState();
        if (state.busy()) {
            return TaskStep.running();
        }
        shulkerStarted = false;
        boolean recovered = state.status() == ShulkerStatus.SUCCESS
                || state.recoveries().stream().anyMatch(entry ->
                        entry.box() != null && entry.box().id().equals(placedBox.id())
                                && entry.status() == ShulkerStatus.SUCCESS);
        if (!recovered) {
            shulkerStarted = false;
            containerStarted = false;
            moveStarted = false;
            movedToActiveContainer = false;
            return TaskStep.failed("回收已放置的潜影盒失败（"
                    + describeShulkerFailure(state.status())
                    + "），请检查地面潜影盒并确认背包已锁定镐子且留有空位");
        }
        placedBox = null;
        fullThisCycle.clear();
        activeCache = null;
        movedToActiveContainer = false;
        phase = Phase.PACK_STORE_BOX;
        return TaskStep.running();
    }

    private TaskStep tickPackStoreBox() {
        if (containerStarted) {
            ContainerState state = access.containerState();
            if (state.status() == ContainerStatus.OPENING
                    || state.status() == ContainerStatus.RUNNING
                    || state.status() == ContainerStatus.IDLE) {
                return TaskStep.running();
            }
            containerStarted = false;
            movedToActiveContainer = false;
            if (activeCache != null && !state.slots().isEmpty()) {
                access.observe(activeCache, new ContainerSnapshot(state.slots()));
            }
            if (!access.hasStorableItems()) {
                packedBoxes++;
                fullBoxRescue = false;
                activeCache = null;
                phase = Phase.PACK_CHECK;
                return TaskStep.running();
            }
            if (activeCache != null) {
                fullThisCycle.add(activeCache);
            }
            activeCache = null;
            return TaskStep.running();
        }
        List<Integer> slots = storableSlotIndexes();
        if (slots.isEmpty()) {
            packedBoxes++;
            fullBoxRescue = false;
            activeCache = null;
            movedToActiveContainer = false;
            phase = Phase.PACK_CHECK;
            return TaskStep.running();
        }
        if (activeCache == null || fullThisCycle.contains(activeCache)) {
            activeCache = chooseCache();
            movedToActiveContainer = false;
        }
        if (activeCache == null) {
            return packingFailure("打包完成后缓存区仍无可用空位存回潜影盒");
        }
        if (!movedToActiveContainer) {
            MovementState movement = access.moveTo(activeCache.position(), activeCache.dimension(),
                    true, !moveStarted);
            if (movement.status() == MovementStatus.IN_PROGRESS) {
                moveStarted = true;
                return TaskStep.running();
            }
            moveStarted = false;
            if (movement.status() != MovementStatus.SUCCESS) {
                fullThisCycle.add(activeCache);
                activeCache = null;
                return TaskStep.running();
            }
            movedToActiveContainer = true;
        }
        ContainerRequest request = new ContainerRequest(
                activeCache.position(), activeCache.dimension(), ACTOR,
                Set.copyOf(slots),
                ContainerAction.deposit(stack -> true, ContainerAction.ALL));
        if (!access.startContainer(request)) {
            return TaskStep.running();
        }
        containerStarted = true;
        return TaskStep.running();
    }

    private TaskStep tickFinalRecheck() {
        if (++finalTicks < FINAL_RECHECK_TICKS) {
            return TaskStep.running();
        }
        if (access.hasStorableItems()) {
            phase = Phase.ENSURE_CACHE_BASELINE;
            return TaskStep.running();
        }
        phase = Phase.DONE;
        return finishSuccess();
    }

    private TaskStep packingFailure(String reason) {
        failures.add("缓存打包跳过：" + reason);
        packFailedThisCycle = true;
        shulkerStarted = false;
        containerStarted = false;
        moveStarted = false;
        movedToActiveContainer = false;
        if (fullBoxRescue) {
            return TaskStep.failed("缓存区已满且打包失败：" + reason);
        }
        phase = access.hasStorableItems() ? Phase.DEPOSIT_CACHE : Phase.PLAN_ROUND;
        return TaskStep.running();
    }

    private TaskStep finishSuccess() {
        if (pickedCount == 0 && !unreachableIds.isEmpty()) {
            String detail = failures.isEmpty() ? "" : "；" + String.join("；", failures);
            return TaskStep.failed("无法到达检测范围内的全部 " + unreachableIds.size()
                    + " 个掉落物" + detail);
        }
        StringBuilder message = new StringBuilder("拾取完成");
        if (packedBoxes > 0) {
            message.append("，已打包 ").append(packedBoxes).append(" 盒");
        }
        if (!unreachableIds.isEmpty()) {
            message.append("（已跳过 ").append(unreachableIds.size()).append(" 个无法到达的掉落物）");
        }
        if (!failures.isEmpty()) {
            message.append("；").append(String.join("；", failures));
        }
        return TaskStep.success(message.toString());
    }

    @Override
    public void cancel(SchedulerTaskContext context) {
        if (scanStarted || baselineScanning || emptyBoxScanning) {
            access.cancelScan();
            scanStarted = false;
            baselineScanning = false;
            emptyBoxScanning = false;
        }
        if (moveStarted) {
            access.cancelMove();
            moveStarted = false;
        }
        if (containerStarted) {
            access.cancelContainer();
            containerStarted = false;
        }
        if (shulkerStarted) {
            access.cancelShulker();
            shulkerStarted = false;
        }
        phase = Phase.DONE;
    }

    private List<Integer> storableSlotIndexes() {
        return access.inventorySlots().stream()
                .filter(slot -> slot.index() >= 0 && slot.index() < 36
                        && !slot.locked() && !slot.isEmpty())
                .map(InventorySlot::index)
                .toList();
    }

    private List<Integer> unlockedSlotIndexes() {
        return access.inventorySlots().stream()
                .filter(slot -> slot.index() >= 0 && slot.index() < 36 && !slot.locked())
                .map(InventorySlot::index)
                .toList();
    }

    private List<Integer> unlockedEmptySlotIndexes() {
        return access.inventorySlots().stream()
                .filter(slot -> slot.index() >= 0 && slot.index() < 36
                        && !slot.locked() && slot.isEmpty())
                .map(InventorySlot::index)
                .toList();
    }

    private InventorySlot findEmptyShulkerSlot() {
        for (InventorySlot slot : access.inventorySlots()) {
            if (slot.index() >= 0 && slot.index() < 36 && !slot.locked() && !slot.isEmpty()
                    && access.isEmptyShulkerSlot(slot.index())) {
                return slot;
            }
        }
        return null;
    }

    private ContainerKey chooseCache() {
        List<ContainerKey> candidates = access.containers(access.scope(parameters.cacheAreas()));
        if (candidates.isEmpty()) {
            candidates = cacheKeys;
        }
        return candidates.stream()
                .filter(key -> !fullThisCycle.contains(key))
                .sorted(Comparator.comparingInt(this::cacheSpaceScore)
                        .thenComparingDouble(this::distanceToPlayer))
                .findFirst()
                .orElse(null);
    }

    private int cacheSpaceScore(ContainerKey key) {
        ContainerSnapshot snapshot = access.peek(key);
        if (snapshot == null) {
            return 2;
        }
        return snapshot.slots().stream().anyMatch(ItemStack::isEmpty) ? 0 : 1;
    }

    private List<ContainerPickPlan> planOneBox(WarehouseScope scope, int maxSlots) {
        List<ContainerKey> keys = access.containers(scope);
        if (keys.isEmpty()) {
            return List.of();
        }
        if (parameters.packingMode() == CacheIntakePolicy.PackingMode.SAME_ITEM) {
            Map<String, Integer> slotCountsByItem = new LinkedHashMap<>();
            for (ContainerKey key : keys) {
                ContainerSnapshot snapshot = access.peek(key);
                if (snapshot == null) {
                    continue;
                }
                for (ItemStack stack : snapshot.slots()) {
                    if (!stack.isEmpty() && !DroppedItemPickupAccess.isShulkerStack(stack)) {
                        slotCountsByItem.merge(DroppedItemPickupAccess.itemId(stack), 1, Integer::sum);
                    }
                }
            }
            String bestItem = slotCountsByItem.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .orElse(null);
            if (bestItem == null || slotCountsByItem.get(bestItem) < MIN_SLOTS_TO_PACK) {
                return List.of();
            }
            List<ContainerKey> ordered = keys.stream()
                    .sorted(Comparator.comparingInt((ContainerKey key) -> countMatchingSlots(key, bestItem))
                            .reversed()
                            .thenComparingDouble(this::distanceToPlayer))
                    .toList();
            List<ContainerPickPlan> plans = new ArrayList<>();
            int takenSlots = 0;
            for (ContainerKey key : ordered) {
                if (takenSlots >= maxSlots) {
                    break;
                }
                ContainerSnapshot snapshot = access.peek(key);
                if (snapshot == null) {
                    continue;
                }
                int count = 0;
                for (ItemStack stack : snapshot.slots()) {
                    if (takenSlots >= maxSlots) {
                        break;
                    }
                    if (!stack.isEmpty() && !DroppedItemPickupAccess.isShulkerStack(stack)
                            && bestItem.equals(DroppedItemPickupAccess.itemId(stack))) {
                        count += stack.getCount();
                        takenSlots++;
                    }
                }
                if (count > 0) {
                    plans.add(new ContainerPickPlan(key, Map.of(bestItem, count)));
                }
            }
            return takenSlots >= MIN_SLOTS_TO_PACK ? List.copyOf(plans) : List.of();
        }

        List<ContainerKey> ordered = keys.stream()
                .sorted(Comparator.comparingInt(this::countLooseSlots).reversed()
                        .thenComparingDouble(this::distanceToPlayer))
                .toList();
        List<ContainerPickPlan> plans = new ArrayList<>();
        int takenSlots = 0;
        for (ContainerKey key : ordered) {
            if (takenSlots >= maxSlots) {
                break;
            }
            ContainerSnapshot snapshot = access.peek(key);
            if (snapshot == null) {
                continue;
            }
            Map<String, Integer> perItem = new LinkedHashMap<>();
            for (ItemStack stack : snapshot.slots()) {
                if (takenSlots >= maxSlots) {
                    break;
                }
                if (!stack.isEmpty() && !DroppedItemPickupAccess.isShulkerStack(stack)) {
                    perItem.merge(DroppedItemPickupAccess.itemId(stack), stack.getCount(), Integer::sum);
                    takenSlots++;
                }
            }
            if (!perItem.isEmpty()) {
                plans.add(new ContainerPickPlan(key, Map.copyOf(perItem)));
            }
        }
        return takenSlots >= MIN_SLOTS_TO_PACK ? List.copyOf(plans) : List.of();
    }

    private int countMatchingSlots(ContainerKey key, String itemId) {
        ContainerSnapshot snapshot = access.peek(key);
        if (snapshot == null) {
            return 0;
        }
        int count = 0;
        for (ItemStack stack : snapshot.slots()) {
            if (!stack.isEmpty() && !DroppedItemPickupAccess.isShulkerStack(stack)
                    && itemId.equals(DroppedItemPickupAccess.itemId(stack))) {
                count++;
            }
        }
        return count;
    }

    private int countLooseSlots(ContainerKey key) {
        ContainerSnapshot snapshot = access.peek(key);
        if (snapshot == null) {
            return 0;
        }
        int count = 0;
        for (ItemStack stack : snapshot.slots()) {
            if (!stack.isEmpty() && !DroppedItemPickupAccess.isShulkerStack(stack)) {
                count++;
            }
        }
        return count;
    }

    private double distanceToPlayer(EntityObservation entity) {
        return access.playerPosition().distSqr(entity.blockPosition());
    }

    private double distanceToPlayer(ContainerKey key) {
        return access.playerPosition().distSqr(key.position());
    }

    private static final class ContainerScanListener implements ScanListener {
        private final ScanArea area;
        private final Map<ContainerKey, ContainerKey> target;

        private ContainerScanListener(ScanArea area, Map<ContainerKey, ContainerKey> target) {
            this.area = area;
            this.target = target;
        }

        @Override
        public void onBlock(BlockObservation block) {
            var state = block.state();
            ContainerType type;
            ContainerKey otherHalf = null;
            if (state.getBlock() instanceof ChestBlock) {
                type = ContainerType.CHEST;
                if (state.hasProperty(ChestBlock.TYPE)
                        && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                    Direction direction = ChestBlock.getConnectedDirection(state);
                    otherHalf = new ContainerKey(area.dimension(),
                            block.position().relative(direction), type);
                }
            } else if (state.getBlock() instanceof BarrelBlock) {
                type = ContainerType.BARREL;
            } else if (state.getBlock() instanceof ShulkerBoxBlock) {
                type = ContainerType.SHULKER_BOX;
            } else {
                return;
            }
            ContainerKey key = new ContainerKey(area.dimension(), block.position(), type);
            if (otherHalf != null && target.containsKey(otherHalf)) {
                return;
            }
            target.putIfAbsent(key, key);
        }
    }
}
