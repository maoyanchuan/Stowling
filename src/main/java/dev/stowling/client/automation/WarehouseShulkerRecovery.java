package dev.stowling.client.automation;

import dev.stowling.automation.ShulkerOperationsPort.RecoverRequest;
import dev.stowling.automation.ShulkerOperationsPort.RecoverResult;
import dev.stowling.automation.ShulkerOperationsPort.RecoverStatus;
import dev.stowling.automation.ShulkerOperationsPort.RecoveredBox;
import dev.stowling.automation.ShulkerOperationsPort.RecoveryFailureReason;
import dev.stowling.automation.ShulkerOperationsPort.ShulkerHandle;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.BatchRecoveryResult;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.BatchRecoveryStatus;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Function;

/** Alternates a whole recovery request with a warehouse space request. Neither owns the other's ticks. */
final class WarehouseShulkerRecovery implements TaskModuleExecutor {
    private final Function<RecoverRequest, CompletionStage<RecoverResult>> recover;
    private final Runnable stopRecovery;
    private final Function<RecoverResult, TaskModuleExecutor> freeSpace;
    private final Consumer<BatchRecoveryResult> settled;
    private final boolean excludeLocked;
    private final List<RecoveredBox> recovered = new ArrayList<>();
    private List<ShulkerHandle> remaining;
    private CompletableFuture<RecoverResult> inFlight;
    private TaskModuleExecutor deposit;
    private boolean stopping;
    private TaskModuleResult terminal;

    WarehouseShulkerRecovery(RecoverRequest request, Function<RecoverRequest, CompletionStage<RecoverResult>> recover,
            Runnable stopRecovery, Function<RecoverResult, TaskModuleExecutor> freeSpace,
            Consumer<BatchRecoveryResult> settled) {
        remaining = request.handles();
        excludeLocked = request.excludeLockedSlots();
        this.recover = recover;
        this.stopRecovery = stopRecovery;
        this.freeSpace = freeSpace;
        this.settled = settled;
    }

    @Override public TaskModuleResult start() { return tick(); }

    @Override public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (deposit != null) {
            var progress = deposit.tick();
            if (progress.state() == TaskModuleState.WAITING || progress.state() == TaskModuleState.RUNNING) return progress;
            deposit = null;
            if (progress.state() == TaskModuleState.FAILED) {
                var status = stopping ? BatchRecoveryStatus.STOPPED : progress.unconfirmed().isEmpty()
                        ? BatchRecoveryStatus.RECOVERY_SPACE_EXHAUSTED : BatchRecoveryStatus.UNCONFIRMED;
                return finish(status, null, null, progress);
            }
        }
        if (inFlight == null) {
            if (stopping) return finish(BatchRecoveryStatus.STOPPED, null, null, null);
            inFlight = recover.apply(new RecoverRequest(remaining, excludeLocked)).toCompletableFuture();
        }
        if (!inFlight.isDone()) return TaskModuleResult.waiting("正在回收潜影盒");
        var result = inFlight.join();
        inFlight = null;
        recovered.addAll(result.recoveredItems());
        remaining = result.remainingHandles();
        if (stopping || result.status() == RecoverStatus.STOPPED) {
            return finish(BatchRecoveryStatus.STOPPED, result.failedHandle(), result.reason(), null);
        }
        return switch (result.status()) {
            case ALL_RECOVERED -> finish(BatchRecoveryStatus.ALL_RECOVERED, null, null, null);
            case UNCONFIRMED -> finish(BatchRecoveryStatus.UNCONFIRMED, result.failedHandle(), result.reason(), null);
            case NEED_RECOVERY_SPACE -> {
                deposit = freeSpace.apply(result);
                yield TaskModuleResult.running("正在声明的储存范围内腾格");
            }
            case STOPPED -> throw new AssertionError();
        };
    }

    private TaskModuleResult finish(BatchRecoveryStatus status, ShulkerHandle failed,
            RecoveryFailureReason reason, TaskModuleResult progress) {
        terminal = progress != null ? progress : switch (status) {
            case ALL_RECOVERED, STOPPED -> TaskModuleResult.succeeded(status.name());
            case RECOVERY_SPACE_EXHAUSTED, UNCONFIRMED -> TaskModuleResult.failed(status.name());
        };
        settled.accept(new BatchRecoveryResult(status, recovered, failed, reason, remaining, terminal.unconfirmed()));
        return terminal;
    }

    @Override public void requestStop() {
        stopping = true;
        if (inFlight != null && !inFlight.isDone()) stopRecovery.run();
        if (deposit != null) deposit.requestStop();
    }
    @Override public void cancel() { requestStop(); }
    @Override public boolean safeToStop() {
        return terminal != null || deposit == null && (inFlight == null || inFlight.isCompletedExceptionally());
    }
}
