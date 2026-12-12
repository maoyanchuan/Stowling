package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.client.automation.OrganizationPlan.Job;
import dev.stowling.client.automation.OrganizationPlan.Kind;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Finish a single borrowed-box cycle before honoring a normal stop. */
final class OrganizationTransaction implements TaskModuleExecutor {
    private enum Phase { BORROW, PLACE, ACCESS, RECOVER, STORE, RETURN, TAKE_LOOSE, DEPOSIT, RESTORE }
    private final TaskExecutionContext context;
    private final WarehouseModule warehouse;
    private final MinecraftContainerModule.Storage storage;
    private final ShulkerOperationsPort shulkers;
    private final PlacementConstraints site;
    private final ContainerTarget source;
    private final ContainerTarget destination;
    private final Job job;
    private Phase phase;
    private TaskModuleExecutor active;
    private MinecraftContainerModule.StorageRequest transfer;
    private CompletableFuture<PlaceResult> placement;
    private CompletableFuture<RecoverResult> recovery;
    private PlacedBox placed;
    private String box;
    private boolean receiving;
    private int carried;
    private String failure;
    private TaskModuleResult terminal;

    OrganizationTransaction(TaskExecutionContext context, WarehouseModule warehouse,
            MinecraftContainerModule.Storage storage, ShulkerOperationsPort shulkers,
            PlacementConstraints site, ContainerTarget source, ContainerTarget destination, Job job) {
        this.context = context;
        this.warehouse = warehouse;
        this.storage = storage;
        this.shulkers = shulkers;
        this.site = site;
        this.source = source;
        this.destination = destination;
        this.job = job;
        box = job.box();
        phase = box == null ? Phase.TAKE_LOOSE : Phase.BORROW;
    }

    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (phase == Phase.PLACE) return place();
        if (phase == Phase.RECOVER) return recover();
        if (active == null) {
            active = switch (phase) {
                case BORROW -> warehouse.withdrawBox(source, box);
                case STORE -> warehouse.returnBox(destination, box);
                case RETURN -> warehouse.returnBox(source, box);
                case TAKE_LOOSE -> transfer(source, true, job.count());
                case ACCESS -> transfer(placed.target(), !receiving, receiving ? carried : job.count());
                case DEPOSIT -> transfer(job.overflow() ? destination : source, false, carried);
                case RESTORE -> transfer(source, false, carried);
                default -> throw new IllegalStateException();
            };
        }
        var result = active.tick();
        if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) {
            return result;
        }
        active = null;
        if (!result.unconfirmed().isEmpty()) return terminal = result;
        boolean ok = result.state() == TaskModuleState.SUCCEEDED;
        switch (phase) {
            case BORROW -> {
                if (!ok) return fail(result.message());
                phase = job.opensBox() ? Phase.PLACE : Phase.STORE;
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
                if (!ok) {
                    failure = "接收箱未能存入，尝试归还原箱";
                    phase = Phase.RETURN;
                } else return afterBox();
            }
            case RETURN -> {
                if (!ok) return fail("潜影盒未能归还，仍在背包 " + box);
                return afterBox();
            }
            case TAKE_LOOSE -> {
                carried = transfer.transferred().getOrDefault(job.item(), 0);
                if (carried == 0) return fail(result.message());
                if (carried != job.count() || !ok) {
                    failure = "未能完整取出散货";
                    phase = Phase.RESTORE;
                } else phase = Phase.DEPOSIT;
            }
            case DEPOSIT, RESTORE -> {
                carried -= transfer.transferred().getOrDefault(job.item(), 0);
                if (carried == 0) return done();
                if (phase == Phase.RESTORE || !job.overflow()) return fail("散货未全部存入");
                failure = "接收箱容量已变化";
                phase = Phase.RESTORE;
            }
            default -> throw new IllegalStateException();
        }
        return TaskModuleResult.running("正在整理 " + source.position());
    }

    private TaskModuleExecutor transfer(ContainerTarget target, boolean take, int count) {
        transfer = storage.transfer(target, Map.of(job.item(), count), take, null);
        return new WarehouseVisit(context.navigation(), target, () ->
                MinecraftWarehouseManagement.observeRequest(context.workspace().warehouse(), transfer, null));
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
        phase = !receiving && job.drainsBox() && recovered.contents().isEmpty()
                ? Phase.STORE : Phase.RETURN;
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
                && (phase == Phase.BORROW || phase == Phase.TAKE_LOOSE)) {
            terminal = TaskModuleResult.failed("已在取物前停止整理");
        }
    }
}
