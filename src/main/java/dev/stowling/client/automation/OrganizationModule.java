package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerOperationsPort.PlacementConstraints;
import dev.stowling.client.automation.OrganizationTransaction.Trip;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.QuotaDelivery;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseAccess;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.world.item.ItemStack;

/** One independent request. A task supplies physical targets and authorized destinations. */
final class OrganizationModule implements TaskModuleExecutor {
    private enum Phase { SORT, MOVE }
    private final TaskExecutionContext context;
    @FunctionalInterface
    interface Rearrange {
        TaskModuleExecutor open(ContainerTarget target,
                Function<List<ItemStack>, Optional<ContainerSlotMove>> next);
    }
    private final Rearrange rearrange;
    private final MinecraftContainerModule.Storage storage;
    private final WarehouseModule warehouse;
    private final ShulkerOperationsPort boxes;
    private final Function<ContainerTarget, PlacementConstraints> sites;
    private final ArrayDeque<ContainerTarget> targets;
    private final List<ContainerTarget> overflow;
    private final List<ContainerTarget> empties;
    private final Set<BlockPosition> fullBoxes = new HashSet<>();
    private final OrganizationCargo pending;
    private boolean flushing;
    private boolean needSpace;
    private final Set<BlockPosition> skipped = new java.util.LinkedHashSet<>();
    private ContainerTarget source;
    private Trip trip;
    private String problem;
    private boolean sorting;
    private List<ItemStack> observed;
    private TaskModuleExecutor active;
    private Phase phase;
    private int completed;
    private int cycles;
    private boolean stopping;
    private boolean restoreQuota;
    private QuotaDelivery waiting;

    OrganizationModule restoreQuotaOnly() {
        return restoreQuotaOnly(null);
    }

    OrganizationModule restoreQuotaOnly(QuotaDelivery delivery) {
        if (delivery != null && targets.size() != 1) {
            throw new IllegalArgumentException("待存散货需要指定一个目标箱");
        }
        waiting = delivery;
        restoreQuota = true;
        return this;
    }
    private TaskModuleResult terminal;

    OrganizationModule(TaskExecutionContext context, MinecraftContainerModule containers, Rearrange rearrange,
            ShulkerOperationsPort boxes, Function<ContainerTarget, PlacementConstraints> sites,
            List<ContainerTarget> targets, List<ContainerTarget> overflow, List<ContainerTarget> empties) {
        this(context, containers, rearrange, boxes, sites, targets, overflow, empties,
                null, null, false, Set.of());
    }

    OrganizationModule(TaskExecutionContext context, MinecraftContainerModule containers, Rearrange rearrange,
            ShulkerOperationsPort boxes, Function<ContainerTarget, PlacementConstraints> sites,
            List<ContainerTarget> route, List<ContainerTarget> overflow, List<ContainerTarget> empties,
            ResourceReference overflowRef, ResourceReference emptyBoxRef, boolean allowBorrowEmptyBoxes,
            Set<BlockPosition> protectedPositions) {
        this.context = context;
        this.rearrange = rearrange;
        this.boxes = boxes;
        this.sites = sites;
        warehouse = context.storageAutomation().warehouseManagement(context);
        storage = containers.storage(context, target -> {
            var access = new WarehouseAccess(context, target);
            return (withdraw, confirmed) -> {
                if (withdraw) access.withdraw(confirmed, java.util.Map.of());
                else access.deposit("managed", confirmed, false);
            };
        });
        var seen = new HashSet<BlockPosition>();
        this.targets = new ArrayDeque<>(unique(route, seen));
        this.empties = unique(empties, seen);
        this.overflow = unique(overflow, seen);
        var excluded = new HashSet<>(protectedPositions);
        this.targets.forEach(target -> excluded.addAll(target.entrances()));
        var excludedSources = Set.copyOf(excluded);
        this.empties.forEach(target -> excluded.addAll(target.entrances()));
        var suppliers = allowBorrowEmptyBoxes && emptyBoxRef != null && !this.empties.isEmpty()
                ? List.of(emptyBoxRef) : List.<ResourceReference>of();
        pending = new OrganizationCargo(context, storage, rearrange, fullBoxes, this.empties, this.overflow,
                overflowRef == null ? null : items -> warehouse.depositRange(new WarehouseModule.RangeDeposit(
                        null, List.of(overflowRef), suppliers, null, true, RegionStorageMode.NORMAL,
                        false, false, items, excluded, excludedSources)));
    }

    private List<ContainerTarget> unique(List<ContainerTarget> inputs, Set<BlockPosition> seen) {
        return ContainerTarget.distinct(inputs).stream()
                .filter(t -> seen.add(context.workspace().warehouse().position(t))).toList();
    }

    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (flushing) return flush();
        if (active == null) {
            if (!pending.isEmpty() && (stopping || source == null && targets.isEmpty())) {
                return flush();
            }
            if (stopping) return terminal = TaskModuleResult.failed("已停止整理");
            if (source == null) {
                if (targets.isEmpty()) {
                    String summary = "已整理 " + completed + " 个箱子";
                    return terminal = skipped.isEmpty() ? TaskModuleResult.succeeded(summary)
                            : TaskModuleResult.failed(summary + "，仍需核对或腾出空间 " + skipped);
                }
                source = targets.removeFirst();
                cycles = 0;
                problem = null;
            }
            phase = Phase.SORT;
            observed = null;
            trip = null;
            needSpace = false;
            sorting = problem != null;
            active = new WarehouseVisit(context.navigation(), source,
                    () -> rearrange.open(source, this::nextMove));
        }
        var result = active.tick();
        if (result.state() == TaskModuleState.WAITING || result.state() == TaskModuleState.RUNNING) {
            return result;
        }
        var transaction = active instanceof OrganizationTransaction tx ? tx : null;
        active = null;
        boolean ok = result.state() == TaskModuleState.SUCCEEDED;
        if (transaction != null && transaction.deposited() > 0) {
            waiting.settled().accept(transaction.deposited());
            waiting = null;
        }
        if (phase == Phase.SORT) {
            if (ok && observed != null) context.workspace().warehouse().observe(source, CacheSnapshot.from(observed));
            else context.workspace().warehouse().forget(source);
        }
        if (!result.unconfirmed().isEmpty()) return terminal = result;
        if (!ok && transaction != null) {
            if (!transaction.restored()) return terminal = result;
            problem = result.message();
        }
        if (ok && transaction != null) pending.collect(trip, transaction);
        if (stopping) {
            if (!pending.isEmpty()) return flush();
            return terminal = TaskModuleResult.failed("已停止整理");
        }
        if (ok && transaction != null && transaction.sourceFinished()) {
            return finishTarget(true, "已就地补货并完成整理");
        }
        if (phase == Phase.MOVE) return TaskModuleResult.running("重新核对整理后的箱子");
        if (!ok || observed == null) return finishTarget(false, result.message());
        if (needSpace) return flush();
        if (trip == null) return finishTarget(problem == null,
                problem == null ? "已完成箱内整理" : problem);
        return move();
    }

    private TaskModuleResult flush() {
        var result = pending.flush();
        if (result.state() == TaskModuleState.FAILED) return terminal = result;
        flushing = result.state() != TaskModuleState.SUCCEEDED;
        return flushing ? result : TaskModuleResult.running(result.message());
    }

    private Optional<ContainerSlotMove> nextMove(List<ItemStack> slots) {
        observed = slots;
        if (sorting) return OrganizationLayout.next(slots, source.storagePolicy());
        var merge = OrganizationLayout.merge(slots);
        if (merge.isPresent()) return merge;
        var goal = OrganizationLayout.goal(slots, source.storagePolicy());
        problem = plan(goal);
        sorting = trip == null && !needSpace;
        return sorting ? OrganizationLayout.arrange(slots, goal) : Optional.empty();
    }

    private String plan(List<ItemStack> goal) {
        if (context.inventory().observe().isEmpty()) return "背包状态未知，已完成箱内排序";
        var pack = context.inventory().backpackContents();
        int free = pack.map(p -> p.freeSlots()).orElse(0);
        int cargo = pack.map(p -> p.cargoFreeSlots()).orElse(0);
        int hotbar = pack.map(p -> p.hotbarFreeSlots()).orElse(0);
        int unpack = cargo - (hotbar == 0 ? 1 : 0);
        // Check the whole next operation before letting carried stock force a partial unpack.
        var jobs = OrganizationPlan.jobs(goal, source.storagePolicy(),
                pending.isEmpty() ? Math.max(1, unpack) : 27);
        if (restoreQuota) jobs = OrganizationPlan.quotaJobs(jobs, goal, source.storagePolicy());
        if (jobs.isEmpty()) return null;
        int noDestination = 0;
        dev.stowling.v2.runtime.TaskTrace.event("DECISION", "organize.plan",
                "原箱=" + source.position() + "，候选=" + jobs.size() + "，主背包空格=" + cargo
                        + "，快捷栏空格=" + hotbar + "，可拆盒格=" + unpack);
        for (var candidate : jobs) {
            boolean loose = candidate.kind() == OrganizationPlan.Kind.OVERFLOW_LOOSE;
            var allowed = candidate.overflow() ? overflow : empties;
            var destinations = loose ? allowed : allowed.stream()
                    .filter(t -> !fullBoxes.contains(t.physicalPosition())).toList();
            if ((candidate.overflow() || candidate.needsEmptyStore()) && destinations.isEmpty()) {
                noDestination++;
                continue;
            }
            int stacks = Math.ceilDiv(candidate.count(), candidate.limit());
            boolean merge = candidate.kind() == OrganizationPlan.Kind.MERGE && candidate.drainsBox();
            boolean canKeepShell = !merge || free >= stacks + 2;
            boolean fits = candidate.opensBox() ? hotbar > 0 && unpack >= stacks && canKeepShell
                    : loose ? pack.map(p -> p.cargoRemainingCapacity(candidate.item(), candidate.limit()))
                            .orElse(0) >= candidate.count() : free > 0;
            if (!pending.isEmpty() && !fits) {
                dev.stowling.v2.runtime.TaskTrace.event("DECISION", "organize.space",
                        "先送存随身物品，下一批需要=" + stacks + "组，主背包空格=" + cargo + "，快捷栏空格=" + hotbar);
                needSpace = true;
                return null;
            }
            if (candidate.opensBox() && unpack < 1) continue;
            if (!candidate.opensBox() && !fits) continue;
            Map<String, Integer> batch = candidate.opensBox() ? Map.of()
                    : loose && cargo == 0 ? Map.of(candidate.item(), candidate.count())
                    : OrganizationPlan.batch(jobs, candidate.kind(), loose ? cargo : free);
            dev.stowling.v2.runtime.TaskTrace.event("DECISION", "organize.select",
                    "原箱=" + source.position() + "，操作=" + candidate.kind() + "，物品=" + candidate.item()
                            + "，数量=" + candidate.count() + "，接收箱=" + destinations.size());
            trip = new Trip(source, destinations, candidate, batch, observed, waiting,
                    !restoreQuota && canKeepShell);
            return null;
        }
        dev.stowling.v2.runtime.TaskTrace.event("CAUSE", "organize.skip",
                "原箱=" + source.position() + "，无接收箱=" + noDestination + "，空间不足=" + (jobs.size() - noDestination));
        return "没有足够的背包空间或可用的接收箱";
    }

    private TaskModuleResult move() {
        if (++cycles > 4 * observed.size()) return finishTarget(false, "箱内物品反复变化");
        PlacementConstraints site = trip.job().opensBox() ? sites.apply(source) : null;
        phase = Phase.MOVE;
        active = new OrganizationTransaction(context, warehouse, storage, boxes, site, trip, fullBoxes, rearrange);
        return TaskModuleResult.running("开始整理 " + source.position());
    }

    private TaskModuleResult finishTarget(boolean success, String reason) {
        if (success) completed++;
        else skipped.add(source.position());
        var position = source.position();
        source = null;
        return TaskModuleResult.running(reason + " " + position);
    }

    public void requestStop() {
        stopping = true;
        if (active != null) active.requestStop();
    }
    public void cancel() { requestStop(); }
    public boolean safeToStop() { return terminal != null || active == null && pending.isEmpty(); }
}
