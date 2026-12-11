package dev.stowling.client.automation;

import static net.minecraft.world.inventory.StonecutterMenu.INPUT_SLOT;
import static net.minecraft.world.inventory.StonecutterMenu.RESULT_SLOT;

import dev.stowling.automation.ContainerClickPlan;
import dev.stowling.automation.WorkstationInteractionPort;
import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationInteractionResult;
import dev.stowling.automation.WorkstationInteractionResult.Residue;
import dev.stowling.automation.WorkstationInteractionResult.State;
import dev.stowling.client.automation.WorkstationSyncObserver.Snapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.ItemStack;

final class StonecutterInteraction implements WorkstationInteractionPort.Batch {
    interface Click {
        void send(int slot, int button, ContainerInput input);
    }

    private record Pickup(int slot, int button) {}
    private enum Step { LOAD, SELECT, TAKE }
    private static final int MAX_CLICKS = 64;
    private static final int CLICK_INTERVAL = 4;
    private final WorkstationInteractionRequest request;
    private final StonecutterMenu menu;
    private final Inventory inventory;
    private final Supplier<Set<Integer>> locks;
    private final ContextMap displayContext;
    private final LongSupplier tick;
    private final Click click;
    private final IntConsumer buttonClick;
    private final WorkstationSyncObserver sync;
    private Step step = Step.LOAD;
    private Snapshot settled;
    private boolean waiting;
    private long nextClick;
    private long deadline;
    private int confirmed;
    private int deposited;
    // Counts in the current output wave, always relative to its pre-click snapshot.
    private int inFlightMaxCrafts;
    private int proved;
    private int stored;
    private String activity = "等待切石机初始同步";
    private WorkstationBurst.Sender sender;
    private WorkstationBurst burst;
    private long nextRound;
    private int selectedOption;
    private WorkstationInteractionResult terminal;

    void production(WorkstationBurst.Sender sender) {
        this.sender = sender;
    }

    StonecutterInteraction(WorkstationInteractionRequest request, StonecutterMenu menu, Inventory inventory,
            Supplier<Set<Integer>> locks, ContextMap displayContext, LongSupplier tick,
            Click click, IntConsumer buttonClick) {
        this.request = request;
        this.menu = menu;
        this.inventory = inventory;
        this.locks = locks;
        this.displayContext = displayContext;
        this.tick = tick;
        this.click = click;
        this.buttonClick = buttonClick;
        sync = WorkstationSyncObserver.forMenu(menu);
        deadline = tick.getAsLong() + WorkbenchInteraction.TIMEOUT_TICKS;
    }

    @Override
    public WorkstationInteractionResult poll() {
        if (terminal != null) return terminal;
        long now = tick.getAsLong();
        if (burst != null) {
            if (!burst.complete) {
                if (now >= deadline) return stop(State.FAILED, "切石批量取货未确认：" + burst.difference);
                return receipt(State.PENDING, "切石机整批制作中");
            }
            confirmed += burst.confirmed;
            deposited += burst.packed;
            String changed = burst.mismatch(sync.latest);
            burst = null;
            if (!changed.isEmpty()) return stop(State.FAILED, "入包确认后内容变化：" + changed);
            settled = sync.latest;
            step = Step.LOAD;
            if (remaining() == 0) return stop(State.SUCCEEDED, "切石完成，成品已入包");
        }
        if ((waiting || settled == null) && now >= deadline) return stop(State.FAILED, "切石机服务端同步超时");
        var current = sync.latest;
        if (waiting || current == null) return receipt(State.PENDING, activity);
        if (settled == null) {
            if (!current.cursor().isEmpty()) return stop(State.FAILED, "鼠标上已有物品");
            if (!current.slots().get(INPUT_SLOT).isEmpty()) return stop(State.FAILED, "切石机输入格已有物品");
            settled = current;
        }
        if (!sameContents(settled, current) || !ItemStack.matches(menu.getCarried(), current.cursor())
                || menu.slots.stream().anyMatch(s -> !ItemStack.matches(s.getItem(), current.slots().get(s.index)))) {
            return stop(State.FAILED, "切石机、背包或鼠标内容发生变化");
        }
        if (now >= nextClick) {
            switch (step) {
                case LOAD -> { if (now >= nextRound) load(locks.get()); }
                case SELECT -> selectRecipe();
                case TAKE -> take(locks.get());
            }
        }
        return terminal == null ? receipt(State.PENDING, activity) : terminal;
    }

    private void load(Set<Integer> locked) {
        var sources = menu.slots.stream().filter(s -> WorkstationCargo.available(s, inventory, locked, 0)
                && matches(item(s.index), request.inputs().get(0))).toList();
        var input = item(INPUT_SLOT);
        if (sources.isEmpty() && input.isEmpty()) {
            stop(State.FAILED, "未锁定背包格中缺少切石原料");
            return;
        }
        var material = input.isEmpty() ? item(sources.getFirst().index) : input;
        // Resolve the output stack limit before loading, then re-query the visible button after the reply.
        var options = inventory.player.level().recipeAccess().stonecutterRecipes().selectByInput(material);
        var product = options.entries().stream()
                .map(e -> e.recipe().optionDisplay().resolveForFirstStack(displayContext))
                .filter(this::expectedResult).findFirst().orElse(ItemStack.EMPTY);
        if (product.isEmpty()) {
            stop(State.FAILED, "切石选项中没有匹配的成品和单次产量");
            return;
        }
        int capacity = new WorkstationCargo(menu, inventory, locked, settled, product).capacity();
        int available = input.getCount();
        for (Slot source : sources) {
            if (ItemStack.isSameItemSameComponents(material, item(source.index))) available += item(source.index).getCount();
        }
        int goal = Math.min(Math.min(remaining(), menu.getSlot(INPUT_SLOT).getMaxStackSize(material)), available);
        while (goal > capacity / request.resultPerCraft() && goal >= input.getCount()) {
            int freed = WorkstationCargo.releasedSlots(menu, inventory, locked, settled,
                    Map.of(request.inputs().get(0), goal - input.getCount()));
            if (!request.inputs().get(0).equals(request.resultKey())
                    && goal * request.resultPerCraft() <= capacity + freed * product.getMaxStackSize()) break;
            goal--;
        }
        if (goal == 0 || goal < input.getCount()) {
            stop(State.FAILED, "未锁定主背包空间不足");
            return;
        }
        var clicks = new ArrayList<Pickup>();
        var slots = new ArrayList<>(settled.slots());
        int loaded = input.getCount();
        for (Slot source : sources) {
            if (loaded == goal) break;
            var stack = item(source.index);
            if (!ItemStack.isSameItemSameComponents(material, stack)) continue;
            int move = Math.min(stack.getCount(), goal - loaded);
            var plan = ContainerClickPlan.exact(stack.getCount(), move);
            if (clicks.size() + plan.size() > MAX_CLICKS) break;
            for (var part : plan) clicks.add(new Pickup(part.source() ? source.index : INPUT_SLOT, part.button()));
            loaded += move;
            slots.set(source.index, stack.copyWithCount(stack.getCount() - move));
        }
        if (clicks.isEmpty()) {
            selectRecipe();
            return;
        }
        slots.set(INPUT_SLOT, material.copyWithCount(loaded));
        activity = "放料，等待格0=" + describe(slots.get(INPUT_SLOT));
        sendWave(clicks, false, new Snapshot(slots, ItemStack.EMPTY), loaded == goal ? Step.SELECT : Step.LOAD, null);
    }

    private void selectRecipe() {
        var entries = menu.getVisibleRecipes().entries();
        for (int i = 0; i < entries.size(); i++) {
            var option = entries.get(i).recipe().optionDisplay().resolveForFirstStack(displayContext);
            if (expectedResult(option)) {
                activity = "选配方，按钮号=" + i + "，可见选项数=" + entries.size() + "，期望格1=" + describe(option);
                beginWave();
                sync.nextResult = this::recipeReply;
                selectedOption = i;
                buttonClick.accept(i);
                return;
            }
        }
        stop(State.FAILED, "选配方，可见选项数=" + entries.size() + "，找不到 " + request.resultKey() + " ×" + request.resultPerCraft());
    }

    private void recipeReply(Snapshot after) {
        if (timedOut()) return;
        if (!ItemStack.matches(item(INPUT_SLOT), after.slots().get(INPUT_SLOT)) || !after.cursor().isEmpty()) {
            stop(State.FAILED, "选方期间原料或光标变化，期望格0=" + describe(item(INPUT_SLOT)) + "、光标=空");
            return;
        }
        var result = after.slots().get(RESULT_SLOT);
        if (result.isEmpty()) {
            // Loading the input can clear the result. Keep the original button deadline.
            sync.nextResult = this::recipeReply;
            return;
        }
        if (!expectedResult(result)) {
            stop(State.FAILED, "结果物品或单次产量不符");
            return;
        }
        var slots = new ArrayList<>(settled.slots());
        slots.set(RESULT_SLOT, result);
        acknowledge(new Snapshot(slots, settled.cursor()), after, Step.TAKE);
    }

    private void take(Set<Integer> locked) {
        var product = item(RESULT_SLOT);
        if (!expectedResult(product)) {
            stop(State.FAILED, "切石机结果格与预期成品或数量不符");
            return;
        }
        if (sender != null) {
            var speed = WorkstationSpeed.current;
            burst = WorkstationBurst.plan(menu, inventory, locked, settled, request.inputs(), RESULT_SLOT, 2,
                    selectedOption, remaining(), speed.batches());
            if (burst != null) {
                activity = "整批切石";
                nextRound = tick.getAsLong() + speed.interval();
                deadline = tick.getAsLong() + WorkbenchInteraction.TIMEOUT_TICKS;
                burst.send(sender, sync);
                return;
            }
        }
        int inputs = item(INPUT_SLOT).getCount();
        int yield = product.getCount();
        var cargo = new WorkstationCargo(menu, inventory, locked, settled, product);
        int possible = Math.min(Math.min(inputs, remaining()), cargo.capacity() / yield);
        if (possible == 0) {
            stop(State.FAILED, "未锁定主背包空间不足或输入格缺料");
            return;
        }
        var slots = new ArrayList<>(settled.slots());
        boolean quick = possible == inputs && simulateQuickMove(slots, product, inputs, locked);
        var clicks = new ArrayList<Pickup>();
        int crafts = inputs;
        if (quick) {
            clicks.add(new Pickup(RESULT_SLOT, 0));
        } else {
            slots = new ArrayList<>(settled.slots());
            crafts = Math.min(possible, product.getMaxStackSize() / yield);
            var placements = cargo.placements(crafts * yield);
            while (crafts + placements.size() > MAX_CLICKS) placements = cargo.placements(--crafts * yield);
            for (int i = 0; i < crafts; i++) clicks.add(new Pickup(RESULT_SLOT, 0));
            for (var to : placements) {
                clicks.add(new Pickup(to.slot(), 0));
                slots.set(to.slot(), product.copyWithCount(item(to.slot()).getCount() + to.amount()));
            }
        }
        slots.set(INPUT_SLOT, item(INPUT_SLOT).copyWithCount(inputs - crafts));
        if (inputs == crafts) slots.set(RESULT_SLOT, ItemStack.EMPTY);
        activity = quick ? "取成品，快取1次，共" + crafts + "份" : "取成品，连取" + crafts + "次";
        sendWave(clicks, quick, new Snapshot(slots, ItemStack.EMPTY), inputs == crafts ? Step.LOAD : Step.TAKE, cargo);
    }

    // StonecutterMenu moves each yield to [2,38) in reverse, merging first, then filling ONE empty slot.
    private boolean simulateQuickMove(List<ItemStack> slots, ItemStack product, int crafts, Set<Integer> locked) {
        for (int i = 2; i < 38; i++) {
            int index = menu.getSlot(i).getContainerSlot();
            var stack = slots.get(i);
            if (index < 9 && stack.isEmpty() || locked.contains(index)
                    && ItemStack.isSameItemSameComponents(stack, product)
                    && stack.getCount() < menu.getSlot(i).getMaxStackSize(product)) return false;
        }
        for (int craft = 0; craft < crafts; craft++) {
            int left = product.getCount();
            for (int pass = 0; pass < 2 && left > 0; pass++) {
                for (int i = 37; i >= 2 && left > 0; i--) {
                    var slot = menu.getSlot(i);
                    var stack = slots.get(i);
                    if (pass == 0) {
                        if (!product.isStackable() || stack.isEmpty()
                                || !ItemStack.isSameItemSameComponents(stack, product)) continue;
                    } else if (!stack.isEmpty() || !slot.mayPlace(product)) continue;
                    int moved = Math.min(left, slot.getMaxStackSize(product) - stack.getCount());
                    if (moved <= 0) continue;
                    if (!WorkstationCargo.available(slot, inventory, locked, 9)) return false;
                    slots.set(i, product.copyWithCount(stack.getCount() + moved));
                    left -= moved;
                    if (pass == 1) break;
                }
            }
            if (left != 0) return false;
        }
        return true;
    }

    private void sendWave(List<Pickup> clicks, boolean quick, Snapshot expected, Step next, WorkstationCargo cargo) {
        beginWave();
        sync.awaitFullBatch(clicks.size(), (after, last) -> {
            if (cargo != null && !recordOutput(after, cargo)) {
                stop(State.FAILED, "切石实耗与成品回包不符");
                return;
            }
            if (!timedOut() && last) acknowledge(expected, after, next);
        });
        for (var action : clicks) {
            if (terminal != null) return;
            if (action.slot() == RESULT_SLOT) inFlightMaxCrafts += quick ? item(INPUT_SLOT).getCount() : 1;
            click.send(action.slot(), action.button(), quick ? ContainerInput.QUICK_MOVE : ContainerInput.PICKUP);
        }
    }

    private boolean recordOutput(Snapshot after, WorkstationCargo cargo) {
        var input = after.slots().get(INPUT_SLOT);
        var product = item(RESULT_SLOT);
        if (!input.isEmpty() && !ItemStack.isSameItemSameComponents(item(INPUT_SLOT), input)
                || !after.cursor().isEmpty() && !ItemStack.isSameItemSameComponents(product, after.cursor())) return false;
        int used = item(INPUT_SLOT).getCount() - input.getCount();
        int gained = cargo.count(after) - cargo.count(settled);
        if (used < proved || used > inFlightMaxCrafts || gained < stored
                || gained + after.cursor().getCount() != used * product.getCount()) return false;
        proved = used;
        stored = gained;
        return true;
    }

    private void beginWave() {
        waiting = true;
        long now = tick.getAsLong();
        deadline = now + WorkbenchInteraction.TIMEOUT_TICKS;
        nextClick = now + (sender == null ? CLICK_INTERVAL : 0);
    }

    private boolean timedOut() {
        if (tick.getAsLong() < deadline) return false;
        stop(State.FAILED, "切石机回包超时");
        return true;
    }

    private void acknowledge(Snapshot expected, Snapshot after, Step next) {
        if (!sameContents(expected, after)) {
            stop(State.FAILED, "切石机回包与整批点击不符");
            return;
        }
        confirmed += proved;
        deposited += stored;
        inFlightMaxCrafts = proved = stored = 0;
        settled = after;
        waiting = false;
        if (step == Step.LOAD) activity = "放料确认，格0=" + describe(item(INPUT_SLOT));
        step = next;
        if (remaining() == 0) stop(State.SUCCEEDED, "切石完成，成品已入包");
    }

    private static boolean sameContents(Snapshot a, Snapshot b) {
        return a == b || ItemStack.matches(a.cursor(), b.cursor()) && ItemStack.listMatches(a.slots(), b.slots());
    }

    private boolean expectedResult(ItemStack stack) {
        return matches(stack, request.resultKey()) && stack.getCount() == request.resultPerCraft();
    }

    private static boolean matches(ItemStack stack, String key) {
        return !stack.isEmpty() && MinecraftItemIdentity.key(stack).equals(key);
    }

    private int remaining() {
        return request.requestedCrafts() - confirmed;
    }

    private ItemStack item(int slot) {
        return settled.slots().get(slot);
    }

    @Override
    public WorkstationInteractionResult cancel() {
        return stop(State.CANCELLED, "已取消切石操作");
    }

    WorkstationInteractionResult stop(State state, String reason) {
        if (terminal == null) {
            sync.nextFull = null;
            sync.nextResult = null;
            if (state == State.FAILED) {
                reason = activity + "；" + reason;
                var actual = sync.latest;
                if (actual != null) reason += "，实际格0=" + describe(actual.slots().get(INPUT_SLOT))
                        + "、格1=" + describe(actual.slots().get(RESULT_SLOT)) + "、光标=" + describe(actual.cursor());
            }
            terminal = receipt(state, reason);
        }
        return terminal;
    }

    private static String describe(ItemStack stack) {
        return stack.isEmpty() ? "空" : MinecraftItemIdentity.key(stack) + " ×" + stack.getCount();
    }

    private WorkstationInteractionResult receipt(State state, String reason) {
        var residues = new ArrayList<Residue>();
        if (sync.latest != null) {
            addResidue(residues, 0, sync.latest.slots().get(INPUT_SLOT));
            addResidue(residues, Residue.CURSOR, sync.latest.cursor());
        }
        int counted = confirmed + proved;
        int packed = deposited + stored;
        var result = new WorkstationInteractionResult(state, reason, request.requestedCrafts(), counted,
                remaining() - inFlightMaxCrafts, inFlightMaxCrafts - proved,
                counted == 0 ? Map.of() : Map.of(request.inputs().get(0), counted),
                packed == 0 ? Map.of() : Map.of(request.resultKey(), packed), Map.of(), residues);
        return burst == null ? result : burst.include(result);
    }

    private static void addResidue(List<Residue> residues, int cell, ItemStack item) {
        if (!item.isEmpty()) residues.add(new Residue(cell, MinecraftItemIdentity.key(item), item.getCount()));
    }
}
