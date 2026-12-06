package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.ContainerWithdrawalResult;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.WithdrawalRequest;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.WithdrawalBatchResult;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Coordinates cache unpacking and the subsequent loose withdrawal as one warehouse request. */
public final class WarehouseWithdrawal implements TaskModuleExecutor {

    private final TaskExecutionContext context;
    private final ContainerTarget target;
    private final Set<String> matchingItemIds;
    private final boolean classificationBatch;
    private final WithdrawalRequest request;
    private final Consumer<WithdrawalBatchResult> settled;
    private final Supplier<Optional<TaskModuleExecutor>> unpack;
    private TaskModuleExecutor unpacking;
    // This ledger contains only confirmed transfers. A batch can return everything to the cache.
    private Map<String, Integer> beforeUnpacking = Map.of();
    private Set<String> beforeUnpackingCategories = Set.of();
    private boolean unpackingStarted;
    private boolean started;
    private TaskModuleResult terminal;
    private boolean inFlight;
    private WarehouseAccess visit;
    private boolean stopRequested;

    public WarehouseWithdrawal(TaskExecutionContext context, WithdrawalRequest request,
            Supplier<Optional<TaskModuleExecutor>> unpack, Consumer<WithdrawalBatchResult> settled) {
        this.context = context;
        this.request = request;
        this.target = request.target();
        this.matchingItemIds = request.matchingItemIds();
        this.classificationBatch = request.classificationBatch();
        this.unpack = unpack;
        this.settled = settled;
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    private TaskModuleResult begin() {
        started = true;
        if (classificationBatch) {
            beforeUnpacking = context.workspace().carriedItems();
            beforeUnpackingCategories = context.workspace().remainingCacheCategories(target);
            unpacking = unpack.get().orElse(null);
            if (unpacking != null) {
                unpackingStarted = true;
                return handleUnpacking(unpacking.start());
            }
        }
        return startWithdrawal();
    }

    private TaskModuleResult startWithdrawal() {
        Set<String> selected = classificationBatch
                ? context.workspace().remainingCacheCategories(target) : matchingItemIds;
        if (classificationBatch && context.workspace().cacheContents(target)
                .filter(items -> items.keySet().stream()
                        .noneMatch(key -> context.workspace().matchesClassificationItem(key, selected))).isPresent()) {
            settled.accept(new WithdrawalBatchResult(false, false));
            return TaskModuleResult.succeeded("缓存已无可取出的分类物品");
        }
        visit = new WarehouseAccess(context, target);
        inFlight = true;
        return handle(classificationBatch
                ? visit.startBatch(selected,
                        request.fullBoxCategories(), context.workspace()
                                .classificationItemOrder(selected), 27,
                        request.tightApproach())
                : visit.startWithdrawal(matchingItemIds));
    }

    private TaskModuleResult handleUnpacking(TaskModuleResult result) {
        if (result.state() != TaskModuleState.SUCCEEDED) {
            if (result.state() == TaskModuleState.FAILED
                    && request.skipFailedSource()
                    && result.unconfirmed().isEmpty() && unpacking.safeToStop()
                    && !context.storageAutomation().hasTemporaryResources(
                            context.workspace().inventoryAccount().ownerId())) {
                context.workspace().recordAnomaly(target.position(), "来源拆盒", result.message());
                unpacking = null;
                settled.accept(new WithdrawalBatchResult(false, false));
                return TaskModuleResult.succeeded("来源容器处理失败，已跳过 " + target.position());
            }
            return result;
        }
        unpacking = null;
        if (!beforeUnpacking.equals(context.workspace().carriedItems())) {
            settled.accept(new WithdrawalBatchResult(true, true));
            return TaskModuleResult.succeeded("缓存潜影盒与散货已组成批次，按仓储排版分类");
        }
        Set<String> remaining = context.workspace().remainingCacheCategories(target);
        if (!stopRequested && !remaining.equals(beforeUnpackingCategories)) {
            dev.stowling.v2.runtime.TaskTrace.event("DECISION", "cache.nextPackingCategory",
                    "已合并分类留在缓存，继续处理剩余分类；source=" + target.position()
                            + "; remaining=" + remaining, 0, false);
            beforeUnpackingCategories = remaining;
            unpacking = unpack.get().orElse(null);
            if (unpacking != null) {
                unpackingStarted = false;
                return TaskModuleResult.waiting("当前分类已合并，正在处理下一个分类");
            }
        }
        return stopRequested ? TaskModuleResult.succeeded("拆盒已确认，可安全停止")
                : startWithdrawal();
    }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        var result = started ? advance() : begin();
        if (result.state() != TaskModuleState.WAITING && result.state() != TaskModuleState.RUNNING) {
            terminal = result;
        }
        return result;
    }

    private TaskModuleResult advance() {
        if (unpacking != null) {
            if (!unpackingStarted) {
                if (stopRequested) return TaskModuleResult.succeeded("拆盒已确认，可安全停止");
                unpackingStarted = true;
                return handleUnpacking(unpacking.start());
            }
            return handleUnpacking(unpacking.tick());
        }
        if (!inFlight) {
            return TaskModuleResult.succeeded("取出操作已完成");
        }
        if (stopRequested && context.containerWithdrawals().cancelApproach()) {
            inFlight = false;
            return TaskModuleResult.succeeded("已在开箱前停止");
        }
        return handle(visit.pollWithdrawal());
    }

    @Override
    public void requestStop() {
        stopRequested = true;
        if (unpacking != null) {
            unpacking.requestStop();
        }
    }

    @Override
    public boolean safeToStop() {
        return unpacking == null ? !inFlight : unpacking.safeToStop();
    }

    @Override
    public void cancel() {
        if (unpacking != null) {
            unpacking.cancel();
        }
        if (inFlight) {
            context.containerWithdrawals().cancelWithdrawal();
        }
        inFlight = false;
    }

    private TaskModuleResult handle(ContainerWithdrawalResult result) {
        if (result.state() == ContainerTransferState.PENDING) {
            return TaskModuleResult.waiting(result.message());
        }
        inFlight = false;
        boolean hasCargo = !result.withdrawn().isEmpty();
        boolean skip = result.state() == ContainerTransferState.FAILED && result.unconfirmed().isEmpty()
                && request.skipFailedSource() && !context.storageAutomation().hasTemporaryResources(
                        context.workspace().inventoryAccount().ownerId());
        settled.accept(new WithdrawalBatchResult(hasCargo,
                !skip && result.matchingItemsRemain() && (!classificationBatch || hasCargo)));
        if (!result.unconfirmed().isEmpty()) return TaskModuleResult.unconfirmed(result.message(), result.unconfirmed());
        if (skip) {
            context.workspace().recordAnomaly(target.position(), "来源取料", result.message());
            return TaskModuleResult.succeeded("来源容器取料失败，已跳过 " + target.position());
        }
        if (result.state() == ContainerTransferState.FAILED) return TaskModuleResult.failed(result.message());
        if (stopRequested) {
            return TaskModuleResult.succeeded("取出已确认，可安全停止");
        }
        return matchingItemIds.isEmpty()
                ? TaskModuleResult.succeeded("没有需要取出的物品")
                : TaskModuleResult.succeeded(result.message());
    }

}
