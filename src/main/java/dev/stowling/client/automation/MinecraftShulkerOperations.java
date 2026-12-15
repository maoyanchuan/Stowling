package dev.stowling.client.automation;

import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.MovementRequest;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PickupReceipt;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.automation.ShulkerPlacementBatch;
import dev.stowling.automation.ShulkerRecoveryBatch;
import dev.stowling.automation.ShulkerPlacementIntent.State;
import dev.stowling.domain.BlockPosition;
import dev.stowling.client.automation.MinecraftShulkerAction.Access;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.TaskTrace;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;

/** Account-bound requests share the client's single interaction slot and temporary box registry. */
public final class MinecraftShulkerOperations {
    private final Minecraft minecraft;
    private final Control control;
    private final MinecraftContainerModule containers;

    public MinecraftShulkerOperations(Minecraft minecraft, MinecraftContainerModule containers) {
        this.minecraft = minecraft;
        this.containers = containers;
        this.control = new Control(minecraft);
    }

    public Control shulkerControl() { return control; }

    ShulkerOperationsPort forAccount(TaskExecutionContext context) {
        var access = new Access(context.navigation(), context.droppedItems(), context.inventory(), context.workspace());
        UUID owner = access.workspace().inventoryAccount().ownerId();
        return new ShulkerOperationsPort() {
            public SiteCheckResult checkPlacementAvailability(SiteCheckRequest request) {
                return MinecraftShulkerOperations.this.checkPlacementAvailability(request);
            }

            public CompletionStage<PlaceResult> place(PlaceRequest request) {
                if (!request.owner().equals(owner)) throw new IllegalArgumentException("放盒账户不匹配");
                return control.submit(new Placement(access, request));
            }

            public CompletionStage<RecoverResult> recover(RecoverRequest request) {
                return MinecraftShulkerOperations.this.recover(access, owner, request);
            }
        };
    }

    private static Map<String, Integer> contents(ItemStack box) {
        Map<String, Integer> items = new LinkedHashMap<>();
        MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().forEach(stack ->
                items.merge(MinecraftItemIdentity.key(stack), stack.getCount(), Math::addExact));
        return items;
    }

    private static final class Registration {
        final UUID id = UUID.randomUUID();
        UUID owner;
        final PlacementConstraints constraints;
        final MinecraftShulkerAction.Resource box;

        Registration(UUID owner, PlacementConstraints constraints, MinecraftShulkerAction.Resource box) {
            this.owner = owner;
            this.constraints = constraints;
            this.box = box;
        }

        ShulkerHandle handle() {
            return handle(box.expected);
        }

        ShulkerHandle handle(ItemStack expected) {
            var stand = box.verifiedStand;
            return new ShulkerHandle(id, owner, constraints.dimensionId(), box.position,
                    MinecraftItemIdentity.key(box.original), contents(expected), stand == null ? null :
                    new BlockPosition(stand.minX(), stand.minY(), stand.minZ()), box.receipt.begun());
        }
    }

    private abstract static class Work<T> {
        final UUID owner;
        final CompletableFuture<T> result = new CompletableFuture<>();
        boolean stopping;
        final Access context;

        Work(UUID owner, Access context) {
            this.owner = owner;
            this.context = context;
        }

        void tracedTick(boolean force) {
            // The client drives this work after the requesting task has yielded.
            TaskTrace.within(context.workspace().diagnostics(), owner, "SHULKER", "", "SHULKER", () -> {
                tick(force);
                return null;
            });
        }
        abstract void tick(boolean force);
    }

    public static final class Control {
        private final Minecraft minecraft;
        private final Map<UUID, Registration> registrations = new LinkedHashMap<>();
        private final Set<UUID> consumedPickups = new HashSet<>();
        private final Map<UUID, List<UnconfirmedPlacement>> pendingClicks = new LinkedHashMap<>();
        private Work<?> active;

        boolean hasTemporaryResources(UUID owner) {
            return active != null && !active.result.isDone() && active.owner.equals(owner)
                    || pendingClicks.containsKey(owner) || registrations.values().stream().anyMatch(r -> r.owner.equals(owner));
        }

        List<UnconfirmedPlacement> unconfirmed(UUID owner) {
            return List.copyOf(pendingClicks.getOrDefault(owner, List.of()));
        }


        public Control(Minecraft minecraft) { this.minecraft = minecraft; }

        private <T> CompletionStage<T> submit(Work<T> work) {
            if (active != null && !active.result.isDone()) throw new IllegalStateException("潜影盒作业正在执行");
            active = work;
            return work.result.minimalCompletionStage();
        }

        /** Sole driver, called once per client tick by the scheduler. */
        public void tick() {
            var work = active;
            if (work == null) return;
            if (!work.result.isDone()) {
                try {
                    work.tracedTick(false);
                } catch (RuntimeException error) {
                    work.result.completeExceptionally(error);
                }
            }
            if (active == work && work.result.isDone()) active = null;
        }

        public CompletionStage<List<ShulkerHandle>> takeOver(UUID owner) {
            if (active != null && active.owner.equals(owner)) {
                active.stopping = true;
                return active.result.thenApply(ignored -> handles(owner));
            }
            return CompletableFuture.completedFuture(handles(owner));
        }

        public List<ShulkerHandle> handles(UUID owner) {
            return registrations.values().stream().filter(r -> r.owner.equals(owner)).map(Registration::handle).toList();
        }

        boolean retireSkipped(ShulkerHandle handle, RecoveryFailureReason reason) {
            // Older callers ask whether this result closed the registration.
            return handle != null && reason == RecoveryFailureReason.PICKUP_SLOT_UNUSABLE
                    && !registrations.containsKey(handle.handleId());
        }

        public void transfer(UUID previous, UUID next) {
            if (active != null && !active.result.isDone() && active.owner.equals(previous)) {
                throw new IllegalStateException("移交前须结算在途作业");
            }
            var clicks = pendingClicks.remove(previous);
            if (clicks != null) pendingClicks.computeIfAbsent(next, ignored -> new java.util.ArrayList<>()).addAll(clicks);
            registrations.values().stream().filter(r -> r.owner.equals(previous)).forEach(r -> r.owner = next);
        }

        public void release(UUID owner, Set<UUID> inlineOwners) {
            var owners = new HashSet<>(inlineOwners);
            owners.add(owner);
            if (active != null && !active.result.isDone() && owners.contains(active.owner)) {
                active.stopping = true;
                active.tracedTick(true);
            }
            pendingClicks.keySet().removeAll(owners);
            registrations.values().removeIf(r -> owners.contains(r.owner));
            pruneReceipts();
        }

        private void pruneReceipts() {
            if (registrations.values().stream().noneMatch(r -> r.box.receipt.begun())) consumedPickups.clear();
        }

        ShulkerHandle register(UUID owner, PlacementConstraints constraints, MinecraftShulkerAction.Resource box) {
            var r = new Registration(owner, constraints, box);
            registrations.put(r.id, r);
            return r.handle();
        }

        Set<BlockPosition> occupied(String dimension) {
            var cells = new HashSet<BlockPosition>();
            for (var registration : registrations.values()) {
                if (!registration.constraints.dimensionId().equals(dimension)) continue;
                var box = registration.box;
                cells.add(box.position);
                cells.add(box.position.offset(0, 1, 0));
                if (box.verifiedStand != null) cells.add(new BlockPosition(box.verifiedStand.minX(),
                        box.verifiedStand.minY(), box.verifiedStand.minZ()));
            }
            return cells;
        }

        private Registration match(String dimension, UUID id) {
            if (minecraft.level == null || !minecraft.level.dimension().identifier().toString().equals(dimension)) return null;
            Registration candidate = null;
            int matches = 0;
            for (var r : registrations.values()) {
                if (!r.constraints.dimensionId().equals(dimension) || !MinecraftShulkerAction.isRecoveryDrop(minecraft, r.box, id)) continue;
                if (r.box.receipt.tracksDrop(id)) return r;
                matches++;
                candidate = r;
            }
            return matches == 1 ? candidate : null;
        }

        public boolean isRecoveryDrop(String dimension, DroppedItem item) { return match(dimension, item.entityId()) != null; }

        public boolean receivedPickup(PickupReceipt pickup) {
            if (consumedPickups.contains(pickup.entityId())) return false;
            var registration = match(pickup.dimension(), pickup.entityId());
            if (registration == null || !MinecraftShulkerAction.recordRecoveryPickup(registration.box, pickup)) return false;
            consumedPickups.add(pickup.entityId());
            return true;
        }
    }

    private boolean worldAvailable() {
        return minecraft.level != null && minecraft.player != null && minecraft.gameMode != null;
    }

    private boolean inDimension(String dimension) {
        return worldAvailable() && minecraft.level.dimension().identifier().toString().equals(dimension);
    }

    private MinecraftShulkerSites sites(PlacementConstraints c) {
        return new MinecraftShulkerSites(minecraft, c, control.occupied(c.dimensionId()));
    }

    private SiteCheckResult checkPlacementAvailability(SiteCheckRequest request) {
        var c = request.constraints();
        if (!inDimension(c.dimensionId())) return new SiteCheckResult(Availability.UNAVAILABLE, PlacementFailure.WORLD_UNAVAILABLE);
        return sites(c).select(Set.of()).availability();
    }

    private final class Placement extends Work<PlaceResult> {
        final ShulkerPlacementBatch batch;
        final PlacementConstraints c;
        final Set<MinecraftShulkerSites.Candidate> rejected = new HashSet<>();
        MinecraftShulkerSites search;
        MinecraftShulkerSites.Candidate candidate;
        MinecraftShulkerAction.Resource box;
        MinecraftShulkerAction action;
        MovementRequest approach;
        int approachTicks;

        Placement(Access context, PlaceRequest request) {
            super(request.owner(), context);
            batch = new ShulkerPlacementBatch(request);
            c = request.constraints();
        }

        private boolean clicked() { return box != null && box.intent.state() == State.CLICK_SENT; }

        @Override void tick(boolean force) {
            if (force || stopping && !clicked() || !inDimension(c.dimensionId())) {
                if (approach != null) approach.cancel();
                if (force && clicked() && inDimension(c.dimensionId()) && action.settlePlacement()) {
                    batch.confirmed(box.containerTarget(), () -> control.register(owner, c, box));
                }
                if (action != null) action.halt();
                finish(PlacementFailure.WORLD_UNAVAILABLE);
                return;
            }
            if (candidate == null) {
                if (search == null) {
                    search = sites(c);
                    TaskTrace.event("DECISION", "shulker.request", "玩家=" + minecraft.player.position()
                            + "，目标=" + c.anchor() + "，范围=" + (c.area() == null ? "玩家周围逐层扩大" : c.area())
                            + "，盒子=" + batch.current() + "，任务持有="
                            + context.workspace().managedItems().getOrDefault(batch.current(), 0), 0, false);
                }
                var selection = search.select(rejected);
                if (selection.candidate() == null) { finish(selection.failure()); return; }
                candidate = selection.candidate();
                var stack = minecraft.player.getInventory().getNonEquipmentItems().stream()
                        .filter(MinecraftItemIdentity::isBox).filter(item -> MinecraftItemIdentity.key(item).equals(batch.current()))
                        .findFirst();
                if (stack.isEmpty() || context.workspace().managedItems().getOrDefault(batch.current(), 0) < 1) {
                    TaskTrace.event("CAUSE", "shulker.inventory", "背包匹配=" + stack.isPresent()
                            + "，任务持有=" + context.workspace().managedItems().getOrDefault(batch.current(), 0));
                    finish(PlacementFailure.BOX_NOT_AVAILABLE);
                    return;
                }
                box = new MinecraftShulkerAction.Resource(candidate.site(), stack.get());
                if (c.standBeforePlace()) {
                    box.verifiedStand = PackingStandSearch.bounds(candidate.stand(), 0, 0);
                    approach = MovementRequest.toInteraction(context.navigation(), List.of(box.position), box.verifiedStand,
                            c.avoidDroppedItems(), false, true, false);
                    approachTicks = 0;
                }
            }
            if (approach != null) {
                var status = approach.tick();
                if (status == NavigationStatus.NAVIGATING && ++approachTicks < 600) return;
                approach.cancel();
                approach = null;
                if (status != NavigationStatus.ARRIVED) {
                    if (c.reselectOnPreClickInvalid()) reject();
                    else finish(PlacementFailure.NO_REACHABLE_STAND);
                    return;
                }
            }
            if (action == null) {
                action = new MinecraftShulkerAction(minecraft, context, box, true, actionConstraints(c, false),
                        site -> search.stillValid(candidate));
                action.bindRefreshTarget(containers, c.anchor());
            }
            if (stopping) action.requestStop();
            var state = action.tick().state();
            if (state == TaskModuleState.WAITING || state == TaskModuleState.RUNNING) return;
            if (!box.placed) {
                if (box.intent.state() == State.ROLLED_BACK) {
                    if (stopping || !batch.retryRollback(box.intent)) {
                        finish(PlacementFailure.NO_VALID_SITE);
                        return;
                    }
                    TaskTrace.event("DECISION", "shulker.retry", "放盒已回退，重新选位，原位置=" + box.position);
                    candidate = null;
                    action = null;
                    box = null;
                    search = null;
                } else if (!stopping && !clicked() && action.verifiedSiteChanged && c.reselectOnPreClickInvalid()) reject();
                else finish(action.placementFailure);
                return;
            }
            batch.confirmed(box.containerTarget(), () -> control.register(owner, c, box));
            box = null;
            if (stopping || batch.complete()) { finish(null); return; }
            rejected.clear();
            search = null;
            candidate = null;
            action = null;
        }

        private void reject() {
            TaskTrace.event("DECISION", "shulker.reject", (action == null ? "站位不可达 " : "放置前复核失败 ") + candidate);
            rejected.add(candidate);
            candidate = null;
            action = null;
            box = null;
        }

        private void finish(PlacementFailure reason) {
            var outcome = batch.finish(stopping, reason, clicked() ? box.containerTarget() : null);
            if (outcome.unconfirmed() != null) {
                control.pendingClicks.computeIfAbsent(owner, ignored -> new java.util.ArrayList<>()).add(outcome.unconfirmed());
            }
            String detail = switch (outcome.reason()) {
                case NO_VALID_SITE -> "无合适盒位";
                case NO_REACHABLE_STAND -> "无可用相邻站位";
                case WORLD_UNAVAILABLE -> "世界或扫描不可用";
                case BOX_NOT_AVAILABLE -> "目标盒不可用";
                case null -> outcome.status().toString();
            };
            TaskTrace.event(outcome.status() == PlaceStatus.PLACED ? "RESULT" : "CAUSE", "shulker.placement",
                    detail + "，目标=" + c.anchor() + "，已确认放置=" + outcome.placed().size()
                            + "，已点击待确认=" + (outcome.unconfirmed() != null) + "，未放=" + outcome.unplaced().size(),
                    0, false);
            result.complete(outcome);
        }
    }

    private static MinecraftShulkerAction.Constraints actionConstraints(PlacementConstraints c, boolean excludeLocked) {
        return new MinecraftShulkerAction.Constraints(c.avoidEntities(), c.requireSameLevelRecoveryStand() || c.standBeforePlace(),
                c.avoidDroppedItems(), excludeLocked);
    }

    private CompletionStage<RecoverResult> recover(Access context, UUID owner, RecoverRequest request) {
        Set<UUID> seen = new HashSet<>();
        for (var handle : request.handles()) {
            var r = control.registrations.get(handle.handleId());
            if (r == null || !r.owner.equals(owner) || !handle.owner().equals(owner)
                    || !r.constraints.dimensionId().equals(handle.dimensionId()) || !seen.add(r.id)) {
                throw new IllegalArgumentException("回收请求含无效或重复句柄");
            }
        }
        return control.submit(new Recovery(context, owner, request));
    }

    private final class Recovery extends Work<RecoverResult> {
        final RecoverRequest request;
        final ShulkerRecoveryBatch batch;
        MovementRequest approach;
        int approachTicks;
        MinecraftContainerSnapshot read;
        MinecraftShulkerAction action;

        Recovery(Access context, UUID owner, RecoverRequest request) {
            super(owner, context);
            this.request = request;
            this.batch = new ShulkerRecoveryBatch(request);
        }

        @Override void tick(boolean force) {
            if (batch.complete()) {
                finish(stopping ? RecoverStatus.STOPPED : RecoverStatus.ALL_RECOVERED, null, null);
                return;
            }
            var r = control.registrations.get(batch.current().handleId());
            var box = r.box;
            if (!worldAvailable() || force) {
                interruptActions();
                if (stopping) stop(r);
                else fail(r, RecoveryFailureReason.BLOCK_STATE_UNCONFIRMED);
                return;
            }
            var gate = batch.beforeDig(minecraft.level.dimension().identifier().toString(),
                    () -> action != null || read != null || stopping || MinecraftShulkerAction.canResumeWithoutSpace(minecraft, box),
                    () -> MinecraftShulkerAction.hasRecoveryCapacity(minecraft, box.expected, request.excludeLockedSlots()));
            if (gate != null) {
                interruptActions();
                if (stopping) stop(r);
                else if (gate.status() == RecoverStatus.NEED_RECOVERY_SPACE && !box.broken
                        && request.excludeLockedSlots() && MinecraftShulkerAction.miningHotbarSlot(minecraft) < 0) {
                    fail(r, RecoveryFailureReason.HOTBAR_FULLY_LOCKED);
                } else {
                    TaskTrace.event("CAUSE", "shulker.recovery", "位置=" + box.position + "，" + gate.status()
                            + "，原因=" + gate.reason() + "，需要空格=" + gate.requiredFreeSlots());
                    result.complete(gate);
                }
                return;
            }
            if (stopping && read == null && (!box.receipt.begun()
                    || box.localPickupKey == null && MinecraftShulkerAction.RecoveryInventory.read(minecraft).acquiredKey(box) == null)) {
                interruptActions();
                stop(r);
                return;
            }
            if (action == null) {
                if (!box.receipt.begun()) {
                    if (read == null) {
                        if (approach == null) {
                            var area = box.verifiedStand != null ? box.verifiedStand : MinecraftShulkerAction.miningArea(box.position);
                            approach = MovementRequest.toInteraction(context.navigation(), List.of(box.position), area,
                                    r.constraints.avoidDroppedItems(), false,
                                    r.constraints.requireSameLevelRecoveryStand() || r.constraints.standBeforePlace(), false);
                            approachTicks = 0;
                        }
                        var arrival = approach.tick();
                        if (arrival == NavigationStatus.NAVIGATING && ++approachTicks < 600) return;
                        approach.cancel();
                        approach = null;
                        if (arrival != NavigationStatus.ARRIVED) {
                            fail(r, RecoveryFailureReason.BLOCK_STATE_UNCONFIRMED);
                            return;
                        }
                        read = containers.snapshot(box.containerTarget(), r.constraints.avoidDroppedItems());
                    }
                    var snapshot = read.tick(stopping);
                    if (snapshot.status() == MinecraftContainerSnapshot.Status.WAITING) return;
                    read = null;
                    if (stopping) { stop(r); return; }
                    if (snapshot.status() != MinecraftContainerSnapshot.Status.READ) {
                        fail(r, RecoveryFailureReason.BLOCK_STATE_UNCONFIRMED);
                        return;
                    }
                    box.expected = box.original.copyWithCount(1);
                    box.expected.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(snapshot.contents()));
                }
                action = new MinecraftShulkerAction(minecraft, context, box, false,
                        actionConstraints(r.constraints, request.excludeLockedSlots()), site -> true,
                        id -> control.match(r.constraints.dimensionId(), id) == r);
            }
            var expectedBeforePickup = box.expected;
            var state = action.tick().state();
            if (state == TaskModuleState.RUNNING || state == TaskModuleState.WAITING) return;
            if (box.receipt.confirmed()) {
                var handle = r.handle(expectedBeforePickup);
                batch.confirmed(new RecoveredBox(handle, MinecraftItemIdentity.key(box.expected), handle.expectedContents()));
                control.registrations.remove(r.id);
                control.pruneReceipts();
                action = null;
                if (stopping || batch.complete()) {
                    finish(stopping ? RecoverStatus.STOPPED : RecoverStatus.ALL_RECOVERED, null, null);
                }
            } else if (action.unusablePickup) {
                control.registrations.remove(r.id);
                control.pruneReceipts();
                fail(r, RecoveryFailureReason.PICKUP_SLOT_UNUSABLE);
            } else if (stopping) stop(r);
            else if (action.miningFailure != null) fail(r, action.miningFailure);
            else if (action.needsSpace) finish(RecoverStatus.NEED_RECOVERY_SPACE, null, null);
            else fail(r, box.broken ? RecoveryFailureReason.DROP_NOT_CONFIRMED : RecoveryFailureReason.BLOCK_STATE_UNCONFIRMED);
        }

        private void interruptActions() {
            if (approach != null) approach.cancel();
            if (read != null) read.cancel();
            if (action != null) action.halt();
        }

        private void stop(Registration r) { finish(RecoverStatus.STOPPED, r.box.receipt.begun() ? r.handle() : null, null); }
        private void fail(Registration r, RecoveryFailureReason reason) { finish(RecoverStatus.UNCONFIRMED, r.handle(), reason); }

        private void finish(RecoverStatus status, ShulkerHandle failed, RecoveryFailureReason reason) {
            var receipt = batch.finish(status, failed, reason);
            TaskTrace.event(status == RecoverStatus.ALL_RECOVERED ? "RESULT" : "CAUSE", "shulker.recovery",
                    status + "，已回收=" + receipt.recoveredItems().size() + "，待处理=" + receipt.remainingHandles().size()
                            + (failed == null ? "" : "，位置=" + failed.position())
                            + (reason == null ? "" : "，原因=" + reason), 0, false);
            result.complete(receipt);
        }
    }
}
