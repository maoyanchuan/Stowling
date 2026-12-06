package dev.stowling.automation;

import dev.stowling.automation.ShulkerOperationsPort.*;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Retains the recovered prefix and partitions the failed or interrupted box from the untouched suffix. */
public final class ShulkerRecoveryBatch {
    private final List<ShulkerHandle> handles;
    private final List<RecoveredBox> recovered = new ArrayList<>();

    public ShulkerRecoveryBatch(RecoverRequest request) { handles = request.handles(); }
    public ShulkerHandle current() { return handles.get(recovered.size()); }
    public boolean complete() { return recovered.size() == handles.size(); }
    public void confirmed(RecoveredBox item) { recovered.add(item); }

    public RecoverResult beforeDig(String dimension, BooleanSupplier resumingReceipt, BooleanSupplier hasCapacity) {
        if (!current().dimensionId().equals(dimension)) {
            return finish(RecoverStatus.UNCONFIRMED, current(), RecoveryFailureReason.DIMENSION_MISMATCH);
        }
        if (!resumingReceipt.getAsBoolean() && !hasCapacity.getAsBoolean()) return finish(RecoverStatus.NEED_RECOVERY_SPACE, null, null);
        return null;
    }

    public RecoverResult finish(RecoverStatus status, ShulkerHandle failed, RecoveryFailureReason reason) {
        var remaining = handles.subList(recovered.size() + (failed == null ? 0 : 1), handles.size());
        return new RecoverResult(status, recovered, failed, reason, remaining, status == RecoverStatus.NEED_RECOVERY_SPACE ? 1 : 0);
    }
}
