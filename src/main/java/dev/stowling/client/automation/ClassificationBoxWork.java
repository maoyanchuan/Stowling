package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** One exact box. Finish any outstanding receipt before recovering its registered handle. */
final class ClassificationBoxWork implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final ShulkerOperationsPort operations;
    private final PlacementConstraints site;
    private final String key;
    private final Map<String, Integer> items;
    private final boolean withdraw;
    private final ClassificationTransfers transfers;
    private CompletableFuture<PlaceResult> placement;
    private PlacedBox placed;
    private TaskModuleExecutor access;
    private MinecraftContainerModule.StorageRequest removal;
    private TaskModuleResult transferResult;
    private CompletableFuture<RecoverResult> recovery;
    private RecoveredBox recovered;
    private Map<String, Integer> moved = Map.of();
    private boolean placementFailedBeforePlacing;
    private boolean stopping;
    private TaskModuleResult terminal;

    ClassificationBoxWork(TaskExecutionContext context, ClassificationTransfers transfers,
            ShulkerOperationsPort operations, PlacementConstraints site, String key,
            Map<String, Integer> items, boolean withdraw) {
        this.context = context;
        this.transfers = transfers;
        this.operations = operations;
        this.site = site;
        this.key = key;
        this.items = Map.copyOf(items);
        this.withdraw = withdraw;
    }

    Map<String, Integer> moved() { return moved; }
    RecoveredBox recovered() { return recovered; }
    boolean placementFailedBeforePlacing() { return placementFailedBeforePlacing; }

    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (placed == null) {
            if (placement == null) {
                if (stopping) return terminal = TaskModuleResult.succeeded("已停止放盒");
                var request = new PlaceRequest(context.workspace().inventoryAccount().ownerId(),
                        PlacementMode.TEMPORARY, List.of(key), site);
                placement = operations.place(request).toCompletableFuture();
            }
            if (!placement.isDone()) return TaskModuleResult.waiting("等待放盒确认");
            var result = placement.join();
            if (result.unconfirmed() != null || result.status() == PlaceStatus.UNCONFIRMED) {
                return terminal = TaskModuleResult.unconfirmed("放盒位置待核对 " + result.unconfirmed(), Map.of(key, 1));
            }
            if (result.placed().isEmpty()) {
                placementFailedBeforePlacing = result.status() == PlaceStatus.FAILED;
                return terminal = TaskModuleResult.failed("无法放置潜影盒 " + result.reason());
            }
            placed = result.placed().getFirst();
        }
        if (transferResult == null && (!stopping || access != null)) {
            if (access == null) {
                if (withdraw) {
                    removal = transfers.withdrawal(placed.target(), items);
                    access = transfers.visit(removal);
                } else {
                    access = transfers.deposit(List.of(placed.target()), items, (request, result) -> {
                        moved = request.transferred();
                        transferResult = result;
                    });
                }
            }
            var result = access.tick();
            if (ClassificationTransfers.pending(result)) return result;
            if (withdraw) {
                moved = removal.transferred();
            }
            if (transferResult == null) transferResult = result;
            if (!transferResult.unconfirmed().isEmpty()) {
                return terminal = TaskModuleResult.unconfirmed("临时潜影盒 " + placed.target().position(),
                        transferResult.unconfirmed());
            }
        }
        if (recovery == null) {
            recovery = operations.recover(new RecoverRequest(List.of(placed.handle()), true)).toCompletableFuture();
        }
        if (!recovery.isDone()) return TaskModuleResult.waiting("等待实际回收的盒子");
        var result = recovery.join();
        if (result.status() != RecoverStatus.ALL_RECOVERED || result.recoveredItems().size() != 1) {
            String reason = "未完成回收 " + placed.target().position() + "，" + result.status() + " " + result.reason();
            return terminal = result.status() == RecoverStatus.UNCONFIRMED
                    ? TaskModuleResult.unconfirmed(reason, Map.of(key, 1)) : TaskModuleResult.failed(reason);
        }
        recovered = result.recoveredItems().getFirst();
        if (!placed.handle().handleId().equals(recovered.handle().handleId())) {
            return terminal = TaskModuleResult.unconfirmed("回收盒的登记与放盒位置不符 " + placed.target().position(),
                    Map.of(key, 1));
        }
        // A stopped transfer has settled its confirmed quantities. The round can now return them and the shell.
        return terminal = !stopping && transferResult != null && transferResult.state() == TaskModuleState.FAILED
                ? transferResult : TaskModuleResult.succeeded("已收回临时潜影盒");
    }

    public void requestStop() {
        stopping = true;
        if (access != null && transferResult == null) access.requestStop();
    }

    public void cancel() { requestStop(); }
    public boolean safeToStop() { return terminal != null; }
}
