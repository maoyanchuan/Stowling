package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CoordinateMovement;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.backpack.BackpackModule.Contents;
import dev.stowling.client.automation.WorldScanResult.EntityHit;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** One pass over a collection point. Only confirmed receipts count as cargo. */
final class DroppedItemPickupRound implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final CoordinatePoint point;
    private final ResourceReference destination;
    private final Clock clock;
    private final int radius;
    private final Set<UUID> skipped = new HashSet<>();
    private final Set<UUID> madeSpace = new HashSet<>();
    private CoordinateMovement movement;
    private UUID target;
    private BlockPosition arrivalCell;
    private int arrivalTicks;
    private int quietTicks;
    private Instant lastProgress;
    private PickupDeposit deposit;
    private int depositObserved;
    private int deposited;
    private boolean pickedUp;
    private boolean stopped;
    private boolean timedOut;

    DroppedItemPickupRound(TaskExecutionContext context, TaskStep step) {
        this(context, step, Clock.systemUTC());
    }

    DroppedItemPickupRound(TaskExecutionContext context, TaskStep step, Clock clock) {
        this.context = context;
        this.clock = clock;
        var parameters = step.parameters();
        point = ResourceReferenceSupport.coordinate(context, ResourceReference.parse(parameters.get(ConfigValidator.AREA_REF)));
        var override = parameters.get(ConfigValidator.PICKUP_RADIUS);
        radius = PickupScan.radius(point, override == null ? null : Integer.valueOf(override));
        destination = ResourceReference.parse(parameters.get(ConfigValidator.CACHE_LOCATION_REF));
    }

    public TaskModuleResult start() {
        lastProgress = clock.instant();
        return tick();
    }

    public TaskModuleResult tick() {
        var inventory = context.inventory();
        var account = context.workspace().inventoryAccount();
        var receipts = context.workspace().takePickupReceipts();
        inventory.observe();
        if (account.collectionTask() != null && inventory.hasCollectedInput(account.collectionTask())
                && inventory.claimCollectionItems(account, Set.of()) > 0) {
            pickedUp = true;
            lastProgress = clock.instant();
            quietTicks = 0;
        }
        if (deposit != null) {
            if (!stopped && !timedOut && expired()) {
                timedOut = true;
                deposit.requestStop();
            }
            var result = deposit.tick();
            int confirmed = deposit.confirmed();
            if (confirmed > depositObserved) {
                deposited += confirmed - depositObserved;
                depositObserved = confirmed;
                lastProgress = clock.instant();
            }
            if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) {
                return result;
            }
            deposit = null;
            if (!result.unconfirmed().isEmpty()) {
                return new TaskModuleResult(TaskModuleState.FAILED, "存箱数量待核实：" + result.message(),
                        result.unconfirmed());
            }
            if (confirmed > 0) dev.stowling.v2.runtime.TaskTrace.milestone("本批已存箱 " + confirmed + " 件");
            if (!stopped && !timedOut && result.state() != TaskModuleState.SUCCEEDED) {
                return TaskModuleResult.failed(result.message() + "（本轮已确认存入 " + deposited + " 个）");
            }
            quietTicks = 0;
            if (!stopped && !timedOut) return TaskModuleResult.running("已确认存箱，重新检查掉落物");
        }
        if (stopped) return TaskModuleResult.succeeded("已取消");
        if (timedOut || expired()) return fail("等待拾取进展超时");
        var contents = inventory.backpackContents().orElse(null);
        if (contents == null) return fail("背包不可用");

        var scan = context.pickupScan().drops(point, radius);
        if (!scan.succeeded()) return fail(scan.error());
        var drops = PickupScan.items(scan, context.storageAutomation()::isRecoveryDrop).stream()
                .filter(hit -> !skipped.contains(hit.id()) && !receipts.contains(hit.id())).toList();
        if (target != null) {
            var current = drops.stream().filter(hit -> hit.id().equals(target) && canFit(contents, hit)).findFirst();
            if (current.isPresent()) return track(current.get(), contents);
            stopMoving();
        }
        if (drops.isEmpty()) {
            if (contents.pickupFreeSlots() == 0 && !contents.unlockedItems().isEmpty()) return unload(contents);
            return settle(contents);
        }
        quietTicks = 0;
        var player = context.pickupScan().playerPosition();
        var cells = new LinkedHashMap<BlockPosition, EntityHit>();
        drops.stream().filter(hit -> canFit(contents, hit))
                .sorted(Comparator.comparingDouble((EntityHit hit) -> hit.position().distanceToSqr(player))
                        .thenComparingDouble(hit -> hit.position().distanceToSqr(point.x() + 0.5,
                                point.y() + 0.5, point.z() + 0.5)))
                .forEach(hit -> cells.putIfAbsent(PickupScan.position(hit.cell()), hit));
        if (cells.isEmpty()) return unload(contents);
        // Keep tracking one live entity. The next selection uses a fresh scan and inventory.
        var planner = new GlobalRoutePlanner();
        cells.forEach((cell, hit) -> planner.put(new GlobalRoutePlanner.Work(hit.id().toString(),
                cell, GlobalRoutePlanner.Timing.DIRECT, 0, Set.of())));
        var here = new BlockPosition((int) Math.floor(player.x), (int) Math.floor(player.y),
                (int) Math.floor(player.z));
        var next = cells.get(planner.plan(here, 0).stops().getFirst().stand());
        target = next.id();
        movement = CoordinateMovement.tracking(context.navigation(), 1, Duration.ofMillis(500), clock);
        return track(next, contents);
    }

    private boolean expired() {
        return !clock.instant().isBefore(lastProgress.plusSeconds(120));
    }

    private boolean canFit(Contents contents, EntityHit hit) {
        if (contents.pickupFreeSlots() > 0) return true;
        String type = hit.item().type();
        // The scan exposes base IDs. Check the live entity's components before pursuing a partial stack.
        return contents.unlockedItems().keySet().stream().anyMatch(key -> ItemIdentity.base(key).equals(type)
                && contents.pickupRemainingCapacity(key, Integer.MAX_VALUE) > 0)
                && context.droppedItems().canPickUp(new DroppedItem(hit.id(), type, hit.item().count(),
                        PickupScan.position(hit.cell())));
    }

    private TaskModuleResult track(EntityHit hit, Contents contents) {
        var cell = PickupScan.position(hit.cell());
        if (!cell.equals(arrivalCell)) {
            arrivalCell = null;
            arrivalTicks = 0;
        }
        if (arrivalCell == null) {
            switch (movement.tick(cell)) {
                case NAVIGATING -> { return TaskModuleResult.running("正在前往掉落物"); }
                case FAILED -> { return skip(); }
                case ARRIVED -> arrivalCell = cell;
            }
        }
        if (++arrivalTicks < 40) return TaskModuleResult.waiting("等待掉落物吸入");
        if (contents.pickupFreeSlots() == 0 && !contents.unlockedItems().isEmpty() && madeSpace.add(target)) {
            stopMoving();
            return unload(contents);
        }
        return skip();
    }

    private TaskModuleResult skip() {
        skipped.add(target);
        stopMoving();
        return TaskModuleResult.running("已跳过无法拾取的掉落物，继续扫描");
    }

    private TaskModuleResult settle(Contents contents) {
        if (++quietTicks <= 3 || context.inventory().pendingPickupCount(context.workspace().inventoryAccount()) > 0) {
            return TaskModuleResult.waiting("等待拾取回执");
        }
        if (!contents.unlockedItems().isEmpty()) return unload(contents);
        if (context.workspace().hasManagedItems()) {
            return TaskModuleResult.unconfirmed("拾取物品去向待核实", context.workspace().managedItems());
        }
        if (!pickedUp && !skipped.isEmpty()) return TaskModuleResult.failed("范围内的掉落物均无法拾取");
        if (!pickedUp && deposited == 0) return TaskModuleResult.succeeded("范围内已无掉落物");
        return TaskModuleResult.succeeded("已拾取并存入" + (skipped.isEmpty() ? ""
                : "（跳过 " + skipped.size() + " 件无法拾取的掉落物）"));
    }

    private TaskModuleResult unload(Contents contents) {
        Map<String, Integer> cargo = contents.unlockedItems();
        if (cargo.isEmpty()) return TaskModuleResult.failed("背包空间不足");
        context.inventory().claimAllUnprotectedForCollection(context.workspace().inventoryAccount());
        deposit = new PickupDeposit(context, destination, point.dimension(), cargo);
        depositObserved = 0;
        return TaskModuleResult.running("准备存入全部未锁定物品");
    }

    private TaskModuleResult fail(String reason) {
        stopMoving();
        return TaskModuleResult.failed(reason);
    }

    private void stopMoving() {
        if (movement != null) movement.cancel();
        target = null;
        movement = null;
        arrivalCell = null;
        arrivalTicks = 0;
    }

    public void requestStop() {
        stopped = true;
        stopMoving();
        if (deposit != null) deposit.requestStop();
    }

    public boolean safeToStop() {
        return deposit == null && movement == null;
    }

    public void cancel() {
        requestStop();
    }
}
