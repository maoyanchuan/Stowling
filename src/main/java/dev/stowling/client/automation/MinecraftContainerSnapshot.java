package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.List;
import java.util.function.BooleanSupplier;
import net.minecraft.world.item.ItemStack;

/** A single server read. Ownership is transferred to the session only to close that exact menu. */
final class MinecraftContainerSnapshot {
    enum Status { WAITING, READ, FAILED, STOPPED }
    record Result(Status status, List<ItemStack> contents) {}

    private final MinecraftContainerVisit visit;
    private final MinecraftStorageSession session;
    private final ContainerTarget target;
    private final BooleanSupplier safe;
    private Result terminal;

    MinecraftContainerSnapshot(MinecraftContainerVisit visit, MinecraftStorageSession session,
            ContainerTarget target, BooleanSupplier safe) {
        this.visit = visit;
        this.session = session;
        this.target = target;
        this.safe = safe;
    }

    Result tick(boolean stopping) {
        if (terminal != null) return terminal;
        if (stopping && !visit.requestedOpen()) return finish(Status.STOPPED, List.of());
        var state = visit.tick().state();
        if (state == TaskModuleState.WAITING || state == TaskModuleState.RUNNING) {
            return new Result(Status.WAITING, List.of());
        }
        if (stopping) return finish(Status.STOPPED, List.of());
        if (state != TaskModuleState.SUCCEEDED || !safe.getAsBoolean()) return finish(Status.FAILED, List.of());
        return finish(Status.READ, MinecraftContainerInteractions.serverContents(visit.menu()));
    }

    void cancel() { finish(Status.STOPPED, List.of()); }

    private Result finish(Status status, List<ItemStack> contents) {
        if (visit.menu() != null && session.retain(target, visit.expectedBlockType())) {
            visit.handOffMenu();
            session.close();
        } else {
            visit.closeMenu();
            visit.cancelNavigation();
        }
        terminal = new Result(status, contents);
        return terminal;
    }
}
