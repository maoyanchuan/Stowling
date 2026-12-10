package dev.stowling.client.automation;

import static net.minecraft.world.inventory.StonecutterMenu.INPUT_SLOT;
import static net.minecraft.world.inventory.StonecutterMenu.RESULT_SLOT;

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
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.ItemStack;

final class StonecutterInteraction implements WorkstationInteractionPort.Batch {
    private enum Step { SOURCE, PLACE_ONE, RETURN_SOURCE, SELECT, TAKE_RESULT, STORE_RESULT }
    private static final int CLICK_INTERVAL = 4;
    private final WorkstationInteractionRequest request;
    private final StonecutterMenu menu;
    private final Inventory inventory;
    private final Supplier<Set<Integer>> locks;
    private final ContextMap displayContext;
    private final LongSupplier tick;
    private final WorkbenchInteraction.Click click;
    private final IntConsumer buttonClick;
    private final WorkstationSyncObserver sync;
    private Step step = Step.SOURCE;
    private Snapshot settled;
    private boolean waiting;
    private Slot source;
    private long nextClick;
    private long deadline;
    private int confirmed;
    private int deposited;
    private WorkstationInteractionResult terminal;

    StonecutterInteraction(WorkstationInteractionRequest request, StonecutterMenu menu, Inventory inventory,
            Supplier<Set<Integer>> locks, ContextMap displayContext, LongSupplier tick,
            WorkbenchInteraction.Click click, IntConsumer buttonClick) {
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
        if ((waiting || settled == null) && now >= deadline) return stop(State.FAILED, "切石机服务端同步超时");
        var current = sync.latest;
        if (waiting || current == null) return receipt(State.PENDING, "等待切石机回包");
        if (settled == null) {
            if (!current.cursor().isEmpty()) return stop(State.FAILED, "鼠标上已有物品");
            if (!current.slots().get(INPUT_SLOT).isEmpty()) return stop(State.FAILED, "切石机输入格已有物品");
            settled = current;
        }
        if (!sameContents(settled, current) || !ItemStack.matches(menu.getCarried(), current.cursor())
                || menu.slots.stream().anyMatch(s -> !ItemStack.matches(s.getItem(), current.slots().get(s.index)))) {
            return stop(State.FAILED, "切石机、背包或鼠标内容发生变化");
        }
        if (now >= nextClick) advance();
        return terminal == null ? receipt(State.PENDING, "正在切石") : terminal;
    }

    private void advance() {
        var locked = locks.get();
        var cursor = settled.cursor();
        switch (step) {
            case SOURCE -> {
                for (var slot : menu.slots) {
                    if (available(slot, locked, 0) && matches(item(slot.index), request.inputs().get(0))) {
                        source = slot;
                        pickup(slot.index, 0, item(slot.index).getCount());
                        return;
                    }
                }
                stop(State.FAILED, "未锁定背包格中缺少切石原料 " + request.inputs().get(0));
            }
            case PLACE_ONE -> pickup(INPUT_SLOT, cursor.getCount() == 1 ? 0 : 1, 1);
            case RETURN_SOURCE -> {
                if (available(source, locked, 0)) pickup(source.index, 0, cursor.getCount());
                else stop(State.FAILED, "原料来源格已锁定");
            }
            case SELECT -> selectRecipe();
            case TAKE_RESULT -> {
                var result = item(RESULT_SLOT);
                if (!expectedResult(result)) {
                    stop(State.FAILED, "切石机结果格与预期成品或数量不符");
                    return;
                }
                int room = menu.slots.stream().filter(s -> available(s, locked, 9))
                        .mapToInt(s -> capacity(s, result)).sum();
                if (room < result.getCount()) stop(State.FAILED, "主背包放不下切石成品");
                else pickup(RESULT_SLOT, 0, result.getCount());
            }
            case STORE_RESULT -> {
                Slot empty = null;
                for (var slot : menu.slots) {
                    if (!available(slot, locked, 9) || capacity(slot, cursor) == 0) continue;
                    if (!item(slot.index).isEmpty()) {
                        pickup(slot.index, 0, Math.min(cursor.getCount(), capacity(slot, cursor)));
                        return;
                    }
                    if (empty == null) empty = slot;
                }
                if (empty == null) stop(State.FAILED, "未锁定主背包空间不足");
                else pickup(empty.index, 0, Math.min(cursor.getCount(), capacity(empty, cursor)));
            }
        }
    }

    private void selectRecipe() {
        var entries = menu.getVisibleRecipes().entries();
        for (int i = 0; i < entries.size(); i++) {
            var option = entries.get(i).recipe().optionDisplay().resolveForFirstStack(displayContext);
            if (expectedResult(option)) {
                beginClick();
                sync.nextResult = this::selectionAnswered;
                buttonClick.accept(i);
                return;
            }
        }
        stop(State.FAILED, "现场切石选项中没有匹配的成品和单次产量");
    }

    private void selectionAnswered(Snapshot after) {
        if (timedOut()) return;
        var result = after.slots().get(RESULT_SLOT);
        if (!expectedResult(result)) {
            stop(State.FAILED, "切石机结果格与预期成品或数量不符");
            return;
        }
        var slots = new ArrayList<>(settled.slots());
        slots.set(RESULT_SLOT, result);
        if (acknowledge(new Snapshot(slots, settled.cursor()), after)) step = Step.TAKE_RESULT;
    }

    private void pickup(int slot, int button, int amount) {
        // Predict only for comparison with the full server reply. Never mutate the displayed menu.
        var slots = new ArrayList<>(settled.slots());
        var cursor = settled.cursor();
        ItemStack carriedAfter;
        if (cursor.isEmpty()) {
            carriedAfter = item(slot);
            slots.set(slot, ItemStack.EMPTY);
            if (step == Step.TAKE_RESULT) slots.set(INPUT_SLOT, ItemStack.EMPTY);
        } else {
            carriedAfter = cursor.copyWithCount(cursor.getCount() - amount);
            slots.set(slot, cursor.copyWithCount(item(slot).getCount() + amount));
        }
        var expected = new Snapshot(slots, carriedAfter);
        beginClick();
        sync.nextFull = after -> {
            if (timedOut() || !acknowledge(expected, after)) return;
            switch (step) {
                case SOURCE -> step = Step.PLACE_ONE;
                case PLACE_ONE -> step = after.cursor().isEmpty() ? Step.SELECT : Step.RETURN_SOURCE;
                case RETURN_SOURCE -> step = Step.SELECT;
                case TAKE_RESULT -> {
                    confirmed++;
                    step = Step.STORE_RESULT;
                }
                case STORE_RESULT -> {
                    deposited = Math.addExact(deposited, amount);
                    if (after.cursor().isEmpty()) {
                        if (confirmed == request.requestedCrafts()) stop(State.SUCCEEDED, "切石完成，成品已入包");
                        else step = Step.SOURCE;
                    }
                }
                default -> throw new IllegalStateException(step.name());
            }
        };
        click.pickup(slot, button);
    }

    private void beginClick() {
        waiting = true;
        long now = tick.getAsLong();
        deadline = now + WorkbenchInteraction.TIMEOUT_TICKS;
        nextClick = now + CLICK_INTERVAL;
    }

    private boolean timedOut() {
        if (tick.getAsLong() < deadline) return false;
        stop(State.FAILED, "切石机回包超时");
        return true;
    }

    private boolean acknowledge(Snapshot expected, Snapshot after) {
        if (!sameContents(expected, after)) {
            stop(State.FAILED, "切石机回包与点击不符");
            return false;
        }
        settled = after;
        waiting = false;
        return true;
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

    private ItemStack item(int slot) {
        return settled.slots().get(slot);
    }

    private boolean available(Slot slot, Set<Integer> locked, int lower) {
        int index = slot.getContainerSlot();
        return slot.container == inventory && index >= lower && index < 36 && !locked.contains(index);
    }

    private int capacity(Slot slot, ItemStack stack) {
        var target = item(slot.index);
        if (!slot.mayPlace(stack) || !target.isEmpty() && !ItemStack.isSameItemSameComponents(target, stack)) return 0;
        return Math.max(0, slot.getMaxStackSize(stack) - target.getCount());
    }

    @Override
    public WorkstationInteractionResult cancel() {
        return stop(State.CANCELLED, "已取消切石操作");
    }

    WorkstationInteractionResult stop(State state, String reason) {
        if (terminal == null) {
            sync.nextFull = null;
            sync.nextResult = null;
            terminal = receipt(state, reason);
        }
        return terminal;
    }

    private WorkstationInteractionResult receipt(State state, String reason) {
        var residues = new ArrayList<Residue>();
        if (sync.latest != null) {
            addResidue(residues, 0, sync.latest.slots().get(INPUT_SLOT));
            addResidue(residues, Residue.CURSOR, sync.latest.cursor());
        }
        int uncertain = waiting && step == Step.TAKE_RESULT ? 1 : 0;
        int requested = request.requestedCrafts();
        return new WorkstationInteractionResult(state, reason, requested, confirmed,
                requested - confirmed - uncertain, uncertain,
                confirmed == 0 ? Map.of() : Map.of(request.inputs().get(0), confirmed),
                deposited == 0 ? Map.of() : Map.of(request.resultKey(), deposited), Map.of(), residues);
    }

    private static void addResidue(List<Residue> residues, int cell, ItemStack item) {
        if (!item.isEmpty()) residues.add(new Residue(cell, MinecraftItemIdentity.key(item), item.getCount()));
    }
}
