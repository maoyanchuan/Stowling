package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

/** Drives the existing asynchronous chest doubles through the warehouse's ordinary transfer. */
final class PickupTestTransfer implements WarehouseModule.RangeTransfer {
    private final WarehouseModule.Transfer transfer;
    private final BooleanSupplier full;
    private String failure;
    private boolean stopping;

    PickupTestTransfer(TaskExecutionContext context, WarehouseModule.RangeDeposit request,
            List<ContainerTarget> targets, BooleanSupplier full) {
        assertNull(request.source());
        assertTrue(request.includeUnlocked() && request.depositRemainingEmptyBoxes() && request.refillExisting());
        assertEquals(context.inventory().unlockedItems(), request.items());
        this.full = full;
        var items = request.items().entrySet().stream()
                .map(e -> new WarehouseModule.Item(e.getKey(), e.getValue(), 64)).toList();
        transfer = WarehouseModule.forContext(context, null).depositAvailable(targets, items);
    }

    public WarehouseModule.Quantities quantities() { return transfer.quantities(); }
    public Optional<String> failureReason() { return Optional.ofNullable(failure); }
    public boolean rangeFull() { return full.getAsBoolean(); }
    public TaskModuleResult start() { return tick(); }
    public TaskModuleResult tick() {
        var result = transfer.tick();
        if (result.state() == TaskModuleState.FAILED) {
            if (stopping && quantities().remaining().isEmpty() && result.unconfirmed().isEmpty())
                return TaskModuleResult.succeeded("已确认当前操作");
            failure = rangeFull() ? "所有缓存均已满" : result.message();
        }
        return result;
    }

    public void cancel() {
        stopping = true;
        transfer.requestStop();
    }
}
