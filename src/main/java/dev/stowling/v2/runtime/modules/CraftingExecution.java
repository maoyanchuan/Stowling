package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipePort;
import dev.stowling.automation.MovementRequest;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.WorkstationInteractionPort;
import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationInteractionResult;
import dev.stowling.automation.WorkstationType;
import dev.stowling.backpack.BackpackModule.Contents;
import dev.stowling.v2.runtime.modules.CraftingExecutionRequest.Station;
import dev.stowling.v2.runtime.modules.CraftingExecutionResult.State;
import dev.stowling.v2.runtime.modules.CraftingPlan.Step;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/** Client-thread execution of one plan, with at most one workstation receipt outstanding. */
public final class CraftingExecution {
    private final CraftingExecutionRequest request;
    private final CraftingRecipeCheck recipeCheck;
    private final NavigationPort navigation;
    private final PlayerInventoryManager inventory;
    private final WorkstationInteractionPort workstations;
    private final ToIntFunction<String> stackLimit;
    private final Map<String, Long> consumed = new HashMap<>();
    private final Map<String, Long> products = new HashMap<>();
    private final Map<String, Long> byproducts = new HashMap<>();
    private MovementRequest movement;
    private WorkstationInteractionPort.Batch batch;
    private int requestedCrafts;
    private boolean atStation;
    private boolean cancelling;
    private int stepIndex;
    private int craftsInStep;
    private long confirmed;
    private CraftingExecutionResult terminal;

    CraftingExecution(CraftingExecutionRequest request, CraftingRecipePort recipes, NavigationPort navigation,
            PlayerInventoryManager inventory, WorkstationInteractionPort workstations, ToIntFunction<String> stackLimit) {
        this.request = request;
        this.recipeCheck = new CraftingRecipeCheck(recipes, request.snapshot(), request.plan().steps());
        this.navigation = navigation;
        this.inventory = inventory;
        this.workstations = workstations;
        this.stackLimit = stackLimit;
        if (!recipeCheck.canContinue() || request.snapshot().generation() != request.plan().generation()) {
            stop(State.FAILED, "配方快照已失效或与计划不符");
        } else {
            inventory.register(request.account());
        }
    }

    public CraftingExecutionResult poll() {
        if (terminal != null) return terminal;
        if (batch != null) return receive(batch.poll());
        if (stepIndex == request.plan().steps().size()) return finishPlan();

        Step step = request.plan().steps().get(stepIndex);
        Station station = request.stations().get(step.workstation());
        if (!atStation) {
            if (movement == null) {
                if (!recipeCheck.canContinue()) return stop(State.FAILED, "配方快照已失效");
                if (station == null) return stop(State.FAILED, step.workstation() == WorkstationType.STONECUTTER
                        ? "未配置切石机" : "未配置工作台");
                if (!navigation.isInDimension(station.dimension())) return stop(State.FAILED, "目标工位维度不匹配");
                movement = station.standing() == null
                        ? MovementRequest.toInteraction(navigation, List.of(station.position()), null, true, false, false, false)
                        : MovementRequest.toStandingCoordinate(navigation, station.standing(), station.position());
            }
            var status = movement.tick();
            if (status == NavigationStatus.NAVIGATING) return pending("正在前往工位");
            movement = null;
            if (status == NavigationStatus.FAILED) return stop(State.FAILED, "无法到达目标工位");
            atStation = true;
        }
        if (!recipeCheck.canContinue()) return stop(State.FAILED, "配方快照已失效");
        return startBatch(step, station);
    }

    private CraftingExecutionResult startBatch(Step step, Station station) {
        var observation = inventory.observe();
        var backpack = inventory.backpackContents();
        if (observation.isEmpty() || backpack.isEmpty()) return stop(State.FAILED, "无法读取完整背包");
        var contents = backpack.get();
        int upper = Math.min(step.crafts() - craftsInStep, request.batchLimit());
        var available = contents.unlockedItems();
        Map<String, Integer> inputs = new HashMap<>();
        step.inputs().values().forEach(key -> inputs.merge(key, 1, Integer::sum));
        for (var input : inputs.entrySet()) {
            upper = Math.min(upper, available.getOrDefault(input.getKey(), 0) / input.getValue());
            if (upper == 0) {
                dev.stowling.v2.runtime.TaskTrace.event("CAUSE", "craft.input",
                        "原料=" + input.getKey() + "，单次需要=" + input.getValue()
                                + "，未锁定=" + available.getOrDefault(input.getKey(), 0));
                return stop(State.FAILED, "未锁定原料不足：" + input.getKey());
            }
        }
        var slots = observation.get().snapshot().slots();
        int crafts = fittingCrafts(step, contents, slots, upper);
        if (crafts < upper && step.returned().isEmpty() && !inputs.containsKey(step.resultPerCraft().itemKey())) {
            crafts = continuousCrafts(step, inputs, contents, slots, crafts, upper);
        }
        dev.stowling.v2.runtime.TaskTrace.event("DECISION", "craft.batch",
                "工位=" + step.workstation() + " " + station.position() + "，单次产出=" + step.resultPerCraft()
                        + "，按原料和批量上限=" + upper + "，主背包空格=" + contents.cargoFreeSlots()
                        + "，本批可做=" + crafts + "，每次用料=" + inputs, 0, false);
        if (crafts == 0) return stop(State.FAILED, "主背包放不下本次成品和返还物");
        requestedCrafts = crafts;
        batch = workstations.start(new WorkstationInteractionRequest(station.dimension(), station.position(),
                step.workstation(), step.inputs(), step.resultPerCraft().itemKey(), step.resultPerCraft().count(), crafts, step.displayId(), !step.returned().isEmpty()));
        return pending("等待工作站回执");
    }

    private int continuousCrafts(Step step, Map<String, Integer> inputs, Contents contents,
            List<PlayerInventorySlot> slots, int alreadyFit, int upper) {
        var locks = inventory.lockedSlots();
        // Count hotbar ingredients first so consuming them can never earn a cargo slot.
        var sources = slots.stream().filter(s -> inputs.containsKey(s.key()) && !locks.contains(s.index()))
                .sorted(java.util.Comparator.comparingInt(PlayerInventorySlot::index)).toList();
        int wave = sources.stream().mapToInt(PlayerInventorySlot::maxCount).min().orElse(1);
        String product = step.resultPerCraft().itemKey();
        int size = slots.stream().filter(s -> s.key().equals(product) && s.count() > 0)
                .mapToInt(PlayerInventorySlot::maxCount).findFirst().orElseGet(() -> stackLimit.applyAsInt(product));
        int room = contents.cargoRemainingCapacity(product, size);
        int fitted = 0;
        while (fitted < upper) {
            int end = fitted + Math.min(wave, upper - fitted);
            int count = end;
            for (; count > fitted; count--) {
                var used = new HashMap<String, Integer>();
                for (var e : inputs.entrySet()) used.put(e.getKey(), count * e.getValue());
                int freed = 0;
                for (var slot : sources) {
                    int left = used.get(slot.key());
                    if (left >= slot.count() && slot.index() >= 9) freed++;
                    used.put(slot.key(), Math.max(0, left - slot.count()));
                }
                if ((long) count * step.resultPerCraft().count() <= room + (long) freed * size) break;
            }
            if (count < end) return Math.max(alreadyFit, count);
            fitted = end;
        }
        return fitted;
    }

    private record OutputSpace(long perCraft, int stackSize, int partialRoom) {
        long newSlots(int crafts) {
            return Math.ceilDiv(Math.max(0L, perCraft * crafts - partialRoom), stackSize);
        }
    }

    private int fittingCrafts(Step step, Contents contents, List<PlayerInventorySlot> slots, int upper) {
        Map<String, Long> perCraft = new HashMap<>();
        step.returned().forEach((key, total) -> perCraft.put(key, total / step.crafts()));
        perCraft.merge(step.resultPerCraft().itemKey(), (long) step.resultPerCraft().count(), Long::sum);
        int empty = contents.cargoFreeSlots();
        List<OutputSpace> outputs = new ArrayList<>();
        for (var item : perCraft.entrySet()) {
            String key = item.getKey();
            int size = slots.stream().filter(slot -> slot.count() > 0 && slot.key().equals(key))
                    .mapToInt(PlayerInventorySlot::maxCount).findFirst().orElseGet(() -> stackLimit.applyAsInt(key));
            int capacity = contents.cargoRemainingCapacity(key, size);
            upper = (int) Math.min(upper, capacity / item.getValue());
            outputs.add(new OutputSpace(item.getValue(), size, capacity - empty * size));
        }
        // Each identity can top up its own stacks. All identities then compete for the same empty slots.
        int lower = 0;
        while (lower < upper) {
            int mid = lower + (upper - lower + 1) / 2;
            if (outputs.stream().mapToLong(output -> output.newSlots(mid)).sum() <= empty) lower = mid;
            else upper = mid - 1;
        }
        return lower;
    }

    private CraftingExecutionResult receive(WorkstationInteractionResult receipt) {
        if (receipt.state() == WorkstationInteractionResult.State.PENDING) return pending(receipt.reason());
        if (dev.stowling.v2.runtime.TaskTrace.active()) {
            boolean clean = receipt.state() == WorkstationInteractionResult.State.SUCCEEDED
                    && receipt.unconfirmedCrafts() == 0 && receipt.residues().isEmpty();
            dev.stowling.v2.runtime.TaskTrace.event(clean ? "RESULT" : "CAUSE", "craft.receipt",
                    receipt.reason() + "，请求次数=" + requestedCrafts + "，确认=" + receipt.confirmedCrafts()
                            + "，剩余=" + receipt.remainingCrafts() + "，未确认=" + receipt.unconfirmedCrafts()
                            + "，残留=" + receipt.residues() + "，消耗=" + receipt.consumed()
                            + "，产出=" + receipt.products() + "，返还=" + receipt.byproducts(), 0, false);
        }
        batch = null;
        var account = request.account();
        account.confirmDeposit("managed", receipt.consumed(), Map.of());
        receipt.products().forEach(account::recordManagedAcquired);
        receipt.byproducts().forEach(account::recordManagedAcquired);
        accumulate(consumed, receipt.consumed());
        accumulate(products, receipt.products());
        accumulate(byproducts, receipt.byproducts());
        confirmed += receipt.confirmedCrafts();
        craftsInStep += receipt.confirmedCrafts();

        if (cancelling || receipt.state() == WorkstationInteractionResult.State.CANCELLED
                || receipt.state() == WorkstationInteractionResult.State.FAILED
                || receipt.unconfirmedCrafts() > 0 || !receipt.residues().isEmpty()) {
            State state = cancelling || receipt.state() == WorkstationInteractionResult.State.CANCELLED
                    ? State.CANCELLED : State.FAILED;
            terminal = new CraftingExecutionResult(state, receipt.reason(), stepIndex, confirmed,
                    receipt.unconfirmedCrafts(), consumed, products, byproducts, receipt.residues());
            return terminal;
        }
        Step step = request.plan().steps().get(stepIndex);
        int n = receipt.confirmedCrafts();
        var expectedInputs = new HashMap<String,Integer>();
        step.inputs().values().forEach(key -> expectedInputs.merge(key,n,Math::addExact));
        var expectedReturns = new HashMap<String,Integer>();
        step.returned().forEach((key,total) -> expectedReturns.put(key, Math.toIntExact(total / step.crafts() * n)));
        if (n <= 0 || n > requestedCrafts || !receipt.consumed().equals(expectedInputs)
                || !receipt.byproducts().equals(expectedReturns)
                || !receipt.products().equals(Map.of(step.resultPerCraft().itemKey(),
                        Math.multiplyExact(n,step.resultPerCraft().count())))) {
            return stop(State.FAILED, "本步实耗、产出或返还与确认制作次数不符");
        }
        if (craftsInStep == step.crafts()) {
            stepIndex++;
            craftsInStep = 0;
            atStation = false;
            if (stepIndex == request.plan().steps().size()) return finishPlan();
        }
        return pending("已结算本批制作");
    }

    private static void accumulate(Map<String, Long> totals, Map<String, Integer> receipt) {
        receipt.forEach((key, count) -> totals.merge(key, count.longValue(), Long::sum));
    }

    public CraftingExecutionResult cancel() {
        if (terminal != null) return terminal;
        if (cancelling) return poll();
        cancelling = true;
        if (batch != null) return receive(batch.cancel());
        if (movement != null) movement.cancel();
        return stop(State.CANCELLED, "已取消合成");
    }

    private CraftingExecutionResult finishPlan() {
        return request.plan().complete() ? stop(State.SUCCEEDED, "已完成合成计划")
                : stop(State.FAILED, "已完成计划中可制作的部分，未达到请求数量：" + request.plan().obstacles());
    }

    private CraftingExecutionResult pending(String reason) {
        return new CraftingExecutionResult(State.PENDING, reason, stepIndex, confirmed, 0,
                consumed, products, byproducts, List.of());
    }

    private CraftingExecutionResult stop(State state, String reason) {
        dev.stowling.v2.runtime.TaskTrace.event(state == State.FAILED ? "CAUSE" : "OUTCOME", "craft.stop",
                reason + "，目标=" + request.plan().targetKey() + "，已完成步骤=" + stepIndex
                        + "，已确认制作次数=" + confirmed + "，累计产出=" + products, 0, false);
        terminal = new CraftingExecutionResult(state, reason, stepIndex, confirmed, 0,
                consumed, products, byproducts, List.of());
        return terminal;
    }
}
