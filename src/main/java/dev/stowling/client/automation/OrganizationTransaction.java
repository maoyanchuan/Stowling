package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.client.automation.OrganizationPlan.Job;
import dev.stowling.client.automation.OrganizationPlan.Kind;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.QuotaDelivery;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseDepositRange;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.item.ItemStack;

/** Finish a single batch or borrowed-box cycle before honoring a normal stop. */
final class OrganizationTransaction implements TaskModuleExecutor {
    record Trip(ContainerTarget source, List<ContainerTarget> destinations, Job job,
            Map<String, Integer> items, List<ItemStack> observed, QuotaDelivery waiting,
            boolean deferDelivery) {}

    private enum Phase { BORROW, PLACE, ACCESS, RECOVER, STORE, RETURN, TAKE_BATCH, DEPOSIT,
        FILL, ALIGN, UNDO_FILL, RESTORE }
    private final QuotaDelivery waiting;
    private final OrganizationModule.Rearrange rearrange;
    private int planned;
    private int deposited;
    private int originalCount;
    private boolean sourceFinished;
    private List<ItemStack> localSlots;
    private final TaskExecutionContext context;
    private final WarehouseModule warehouse;
    private final MinecraftContainerModule.Storage storage;
    private final ShulkerOperationsPort shulkers;
    private final PlacementConstraints site;
    private final ContainerTarget source;
    private final List<ContainerTarget> destinations;
    private final Set<BlockPosition> fullBoxes;
    private final List<ItemStack> observed;
    private Map<String, Integer> batch;
    private WarehouseDepositRange<MinecraftContainerModule.StorageRequest> delivery;
    private final Job job;
    private final boolean deferDelivery;
    private Map<String, Integer> pickup = Map.of();
    private Phase phase;
    private TaskModuleExecutor active;
    private MinecraftContainerModule.StorageRequest transfer;
    private CompletableFuture<PlaceResult> placement;
    private CompletableFuture<RecoverResult> recovery;
    private PlacedBox placed;
    private String box;
    private String emptyShell;
    private boolean receiving;
    private int carried;
    private String failure;
    private boolean restored;
    private TaskModuleResult terminal;

    OrganizationTransaction(TaskExecutionContext context, WarehouseModule warehouse,
            MinecraftContainerModule.Storage storage, ShulkerOperationsPort shulkers,
            PlacementConstraints site, Trip trip, Set<BlockPosition> fullBoxes,
            OrganizationModule.Rearrange rearrange) {
        this.context = context;
        this.warehouse = warehouse;
        this.storage = storage;
        this.shulkers = shulkers;
        this.site = site;
        this.rearrange = rearrange;
        waiting = trip.waiting();
        source = trip.source();
        destinations = trip.destinations();
        this.fullBoxes = fullBoxes;
        observed = trip.observed();
        batch = trip.items();
        job = trip.job();
        deferDelivery = trip.deferDelivery();
        box = job.box();
        phase = job.opensBox() ? Phase.BORROW : Phase.TAKE_BATCH;
    }

    public TaskModuleResult start() { return tick(); }

    boolean restored() { return restored; }
    String emptyShell() { return emptyShell; }
    Map<String, Integer> pickup() { return pickup; }
    int deposited() { return deposited; }
    boolean sourceFinished() { return sourceFinished; }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (phase == Phase.PLACE) return place();
        if (phase == Phase.RECOVER) return recover();
        if (active == null) {
            active = switch (phase) {
                case BORROW -> warehouse.withdrawBox(source, box);
                case STORE -> delivery = deliver(context, storage, destinations, fullBoxes,
                        job.opensBox() ? Map.of(box, 1) : batch);
                case RETURN -> warehouse.returnBox(source, box);
                case TAKE_BATCH -> takeBatch();
                case FILL -> visit(storage.depositInOrder(source, Map.of(waiting.item(), planned)));
                case ALIGN -> new WarehouseVisit(context.navigation(), source,
                        () -> rearrange.open(source, slots -> {
                            localSlots = slots;
                            return OrganizationLayout.next(slots, source.storagePolicy());
                        }));
                case UNDO_FILL -> visit(storage.collect(source, slots ->
                        matchesDeposit(CacheSnapshot.from(slots)) ? Map.of(waiting.item(), deposited) : Map.of()));
                case ACCESS -> transfer(placed.target(), !receiving, receiving ? carried : job.count());
                case DEPOSIT -> transfer(source, false, carried);
                case RESTORE -> visit(storage.transfer(source, batch, false, null));
                default -> throw new IllegalStateException();
            };
        }
        var result = active.tick();
        if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) {
            return result;
        }
        active = null;
        if (phase == Phase.FILL) deposited = transfer.transferred().getOrDefault(waiting.item(), 0);
        if (phase == Phase.UNDO_FILL) deposited -= transfer.transferred().getOrDefault(waiting.item(), 0);
        if (phase == Phase.RETURN) {
            String returned = !result.unconfirmed().isEmpty() ? "归还未确认"
                    : result.state() == TaskModuleState.SUCCEEDED ? "已确认归还原箱" : "归还失败";
            dev.stowling.v2.runtime.TaskTrace.event("OUTCOME", "organize.return",
                    returned + "，原箱=" + source.position() + "，盒子=" + box + "，" + result.message(), 0, false);
        }
        if (!result.unconfirmed().isEmpty()) return terminal = result;
        boolean ok = result.state() == TaskModuleState.SUCCEEDED;
        switch (phase) {
            case BORROW -> {
                if (!ok) return fail(result.message());
                phase = Phase.PLACE;
            }
            case ACCESS -> {
                int moved = transfer.transferred().getOrDefault(job.item(), 0);
                if (receiving) carried -= moved;
                else carried = moved;
                if (!ok || (receiving ? carried != 0 : carried != job.count())) {
                    failure = "盒内搬运数量不足，" + result.message();
                }
                phase = Phase.RECOVER;
            }
            case STORE -> {
                if (delivery.remaining().isEmpty()) return job.opensBox() ? afterBox() : done();
                if (job.opensBox()) {
                    // No room for the drained shell. Put its contents back before returning it.
                    failure = "空盒仓库无法接收，尝试装回原盒";
                    receiving = true;
                    phase = Phase.PLACE;
                } else {
                    batch = delivery.remaining();
                    phase = deposited > 0 ? Phase.UNDO_FILL : Phase.RESTORE;
                }
            }
            case RETURN -> {
                if (!ok) return fail("潜影盒未能归还，仍在背包 " + box);
                return afterBox();
            }
            case TAKE_BATCH -> {
                batch = transfer.transferred();
                if (batch.isEmpty()) return fail(ok ? "原箱已变化或背包无空间" : result.message());
                if (ok && deferDelivery) {
                    pickup = Map.copyOf(batch);
                    return done();
                }
                if (!ok) failure = result.message();
                phase = !ok ? Phase.RESTORE : prepareFill() ? Phase.FILL : Phase.STORE;
            }
            case FILL -> {
                phase = Phase.STORE;
                if (ok && deposited > 0 && transfer.hasFinalObservation()) {
                    var slots = transfer.contents();
                    var snapshot = CacheSnapshot.from(slots);
                    if (!quota(snapshot).needsRepair() && matchesDeposit(snapshot)) {
                        if (OrganizationLayout.next(slots, source.storagePolicy()).isEmpty()) {
                            sourceFinished = true;
                        } else phase = Phase.ALIGN;
                    }
                }
            }
            case ALIGN -> {
                if (ok && localSlots != null) {
                    var snapshot = CacheSnapshot.from(localSlots);
                    context.workspace().warehouse().observe(source, snapshot);
                    sourceFinished = !quota(snapshot).needsRepair() && matchesDeposit(snapshot);
                } else context.workspace().warehouse().forget(source);
                phase = Phase.STORE;
            }
            case UNDO_FILL -> {
                if (deposited != 0) {
                    return fail("无法安全撤回补货，待归还的盒子仍在背包 " + batch);
                }
                phase = Phase.RESTORE;
            }
            case RESTORE -> {
                if (!batch.equals(transfer.transferred())) {
                    return fail("余货未能全部归还，请核对背包 " + transfer.remaining());
                }
                restored = true;
                return fail(failure == null ? "接收箱空间不足，余货已归还" : failure);
            }
            case DEPOSIT -> {
                carried -= transfer.transferred().getOrDefault(job.item(), 0);
                return carried == 0 ? done() : fail("散货未全部存入");
            }
        }
        return TaskModuleResult.running("正在整理 " + source.position());
    }

    private TaskModuleExecutor transfer(ContainerTarget target, boolean take, int count) {
        return visit(storage.transfer(target, Map.of(job.item(), count), take, null));
    }

    // Only the last batch may claim the freed slots. Earlier trips still need a new plan.
    private boolean prepareFill() {
        if (waiting == null || job.kind() != Kind.OVERFLOW_BOX || !source.storagePolicy().ordered()
                || !transfer.hasFinalObservation()) return false;
        var snapshot = CacheSnapshot.from(transfer.contents());
        var room = quota(snapshot);
        if (room.needsRepair()) return false;
        originalCount = snapshot.counts().getOrDefault(waiting.item(), 0);
        int owned = context.workspace().managedItems().getOrDefault(waiting.item(), 0);
        planned = Math.min(room.looseSpace(), Math.min(waiting.count(), owned));
        return planned > 0;
    }

    private WarehouseQuota quota(CacheSnapshot snapshot) {
        return WarehouseQuota.inspect(snapshot, source.storagePolicy(), waiting.item(), waiting.stackLimit());
    }

    private boolean matchesDeposit(CacheSnapshot snapshot) {
        return snapshot.slots() == observed.size() && snapshot.counts()
                .getOrDefault(waiting.item(), 0) == originalCount + deposited;
    }

    private TaskModuleExecutor takeBatch() {
        var placement = job.kind() == Kind.OVERFLOW_LOOSE
                ? WithdrawalPlacement.CARGO : WithdrawalPlacement.HOTBAR_FIRST;
        return visit(storage.collect(source, slots ->
                ContainerSlotMove.matches(observed, slots) ? batch : Map.of(), placement));
    }

    static WarehouseDepositRange<MinecraftContainerModule.StorageRequest> deliver(
            TaskExecutionContext context, MinecraftContainerModule.Storage storage,
            List<ContainerTarget> destinations, Set<BlockPosition> fullBoxes, Map<String, Integer> items) {
        var stock = context.workspace().warehouse();
        return new WarehouseDepositRange<>(context.navigation(), destinations, items, true,
                (target, left) -> storage.transfer(target, left, false, null),
                (request, result) -> {
                    var target = request.target();
                    if (!result.unconfirmed().isEmpty()) stock.forget(target);
                    else if (request.hasFinalObservation()) {
                        var slots = request.contents();
                        stock.observe(target, CacheSnapshot.from(slots));
                        if (slots.stream().noneMatch(ItemStack::isEmpty)) {
                            fullBoxes.add(target.physicalPosition());
                        }
                    }
                });
    }

    private TaskModuleExecutor visit(MinecraftContainerModule.StorageRequest request) {
        transfer = request;
        return new WarehouseVisit(context.navigation(), request.target(), () ->
                MinecraftWarehouseManagement.observeRequest(context.workspace().warehouse(), request, null));
    }

    private TaskModuleResult place() {
        if (placement == null) {
            var request = new PlaceRequest(context.workspace().inventoryAccount().ownerId(),
                    PlacementMode.TEMPORARY, List.of(box), site);
            placement = shulkers.place(request).toCompletableFuture();
        }
        if (!placement.isDone()) return TaskModuleResult.waiting("等待整理用潜影盒放置");
        var result = placement.join();
        placement = null;
        if (result.status() == PlaceStatus.UNCONFIRMED || result.unconfirmed() != null) {
            return terminal = TaskModuleResult.unconfirmed("放盒位置待核对 " + result.unconfirmed(),
                    Map.of(box, 1));
        }
        if (result.placed().isEmpty()) {
            dev.stowling.v2.runtime.TaskTrace.event("CAUSE", "organize.placement",
                    "放置失败，准备归还原箱 " + source.position() + "，原因=" + result.reason(), 0, false);
            failure = "无法放置潜影盒，已尝试归还";
            phase = Phase.RETURN;
        } else {
            placed = result.placed().getFirst();
            phase = Phase.ACCESS;
        }
        return TaskModuleResult.running("正在核对整理用潜影盒");
    }

    private TaskModuleResult recover() {
        if (recovery == null) {
            recovery = shulkers.recover(new RecoverRequest(List.of(placed.handle()), true))
                    .toCompletableFuture();
        }
        if (!recovery.isDone()) return TaskModuleResult.waiting("等待收回整理用潜影盒");
        var result = recovery.join();
        recovery = null;
        if (result.status() != RecoverStatus.ALL_RECOVERED || result.recoveredItems().size() != 1
                || !placed.handle().handleId().equals(result.recoveredItems().getFirst().handle().handleId())) {
            return terminal = TaskModuleResult.unconfirmed("请核对潜影盒 " + placed.target().position(),
                    Map.of(box, 1));
        }
        var recovered = result.recoveredItems().getFirst();
        box = recovered.actualBoxItemKey();
        boolean drained = !receiving && job.drainsBox() && recovered.contents().isEmpty();
        if (drained && deferDelivery) {
            emptyShell = box;
            return afterBox();
        }
        phase = drained ? Phase.STORE : Phase.RETURN;
        return TaskModuleResult.running("正在归还潜影盒");
    }

    private TaskModuleResult afterBox() {
        if (failure != null || receiving || carried == 0) return done();
        if (job.kind() == Kind.MERGE) {
            receiving = true;
            box = job.receiver();
            phase = Phase.BORROW;
        } else phase = Phase.DEPOSIT;
        return TaskModuleResult.running("继续存入已取出的散货");
    }

    private TaskModuleResult done() {
        if (failure != null) return fail(failure);
        return terminal = TaskModuleResult.succeeded("已完成一笔整理");
    }

    private TaskModuleResult fail(String reason) {
        return terminal = TaskModuleResult.failed(reason + "，原箱 " + source.position()
                + (carried == 0 ? "" : "，背包仍有 " + job.item() + " × " + carried));
    }

    public boolean safeToStop() { return terminal != null; }
    public void cancel() {
        // Once a withdrawal is in progress, complete this one cycle including recovery.
        if (terminal == null && active == null && !receiving
                && (phase == Phase.BORROW || phase == Phase.TAKE_BATCH)) {
            terminal = TaskModuleResult.succeeded("已在取物前停止整理");
        }
    }
}
