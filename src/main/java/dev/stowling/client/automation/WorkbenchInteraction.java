package dev.stowling.client.automation;

import dev.stowling.automation.WorkstationInteractionPort;
import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationInteractionResult;
import dev.stowling.automation.WorkstationInteractionResult.Residue;
import dev.stowling.automation.WorkstationInteractionResult.State;
import dev.stowling.client.automation.WorkstationSyncObserver.Snapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** One acknowledged PICKUP at a time. Each occupied input cell holds exactly one ingredient
 * when the result is taken, so vanilla leaves its crafting remainder in that cell. */
final class WorkbenchInteraction implements WorkstationInteractionPort.Batch {
    static final int TIMEOUT_TICKS = 100;
    private static final int CLICK_INTERVAL = 4;
    private enum Step { SOURCE, PLACE_ONE, RETURN_SOURCE, TAKE_RESULT, STORE_RESULT, LIFT_REMAINDER, STORE_REMAINDER }
    interface Click { void pickup(int slot, int button); }

    private final WorkstationInteractionRequest request;
    private final CraftingMenu menu;
    private final Inventory inventory;
    private final Supplier<Set<Integer>> locks;
    private final LongSupplier tick;
    private final Click click;
    private final WorkstationSyncObserver sync;
    private final List<Slot> grid;
    private final Map<String, Integer> consumed = new LinkedHashMap<>();
    private final Map<String, Integer> products = new LinkedHashMap<>();
    private final Map<String, Integer> byproducts = new LinkedHashMap<>();
    private Snapshot settled;
    private Step step = Step.SOURCE;
    private int source;
    private int cell;
    private int confirmed;
    private int pendingSlot = -1;
    private long deadline;
    private long nextClick;
    private WorkstationInteractionResult terminal;

    WorkbenchInteraction(WorkstationInteractionRequest request, CraftingMenu menu, Inventory inventory,
            Supplier<Set<Integer>> locks, LongSupplier tick, Click click) {
        this.request = request;
        this.menu = menu;
        this.inventory = inventory;
        this.locks = locks;
        this.tick = tick;
        this.click = click;
        sync = WorkstationSyncObserver.forMenu(menu);
        grid = menu.getInputGridSlots();
        deadline = tick.getAsLong() + TIMEOUT_TICKS;
    }

    @Override
    public WorkstationInteractionResult poll() {
        if (terminal != null) return terminal;
        long now = tick.getAsLong();
        if ((pendingSlot >= 0 || settled == null) && now >= deadline) {
            return stop(State.FAILED, "工作台服务端同步超时");
        }
        if (pendingSlot >= 0 || sync.latest == null) {
            return receipt(State.PENDING, "等待工作台回包");
        }
        var current = sync.latest;
        if (settled == null) {
            if (!current.cursor().isEmpty()) return stop(State.FAILED, "鼠标上已有物品");
            if (firstOccupied(current) != null) return stop(State.FAILED, "工作台输入格已有物品");
            settled = current;
        }
        if (settled != current && (!ItemStack.matches(settled.cursor(), current.cursor())
                || !ItemStack.listMatches(settled.slots(), current.slots())) || !matchesDisplayed(current)) {
            return stop(State.FAILED, "工作台、背包或鼠标内容发生变化");
        }
        if (now >= nextClick) advance(current);
        return terminal != null ? terminal : receipt(State.PENDING, "正在工作台合成");
    }

    private void advance(Snapshot current) {
        var cursor = current.cursor();
        var locked = locks.get();
        if (step == Step.LIFT_REMAINDER) {
            var slot = firstOccupied(current);
            if (slot != null) {
                send(slot.index, 0);
                return;
            }
            cell = 0;
            step = Step.SOURCE;
            if (confirmed == request.requestedCrafts()) {
                stop(State.SUCCEEDED, "合成完成，成品与返还物已入包");
                return;
            }
        }
        if (step == Step.SOURCE) {
            while (cell < grid.size() && !request.inputs().containsKey(cell)) cell++;
            if (cell == grid.size()) {
                step = Step.TAKE_RESULT;
            } else {
                String key = request.inputs().get(cell);
                for (Slot slot : menu.slots) {
                    if (available(slot, locked, 0) && matches(current.slots().get(slot.index), key)) {
                        source = slot.index;
                        send(source, 0);
                        return;
                    }
                }
                stop(State.FAILED, "未锁定背包格中缺少原料 " + key);
                return;
            }
        }
        switch (step) {
            case PLACE_ONE -> send(grid.get(cell).index, cursor.getCount() == 1 ? 0 : 1);
            case RETURN_SOURCE -> {
                if (available(menu.getSlot(source), locked, 0)) send(source, 0);
                else stop(State.FAILED, "原料来源格已锁定");
            }
            case TAKE_RESULT -> {
                int slot = menu.getResultSlot().index;
                var result = current.slots().get(slot);
                if (!matches(result, request.resultKey())) stop(State.FAILED, "工作台结果与请求不符");
                else if (room(current, result, locked) < result.getCount()) stop(State.FAILED, "主背包放不下成品");
                else send(slot, 0);
            }
            case STORE_RESULT, STORE_REMAINDER -> {
                Slot empty = null;
                for (Slot slot : menu.slots) {
                    if (!available(slot, locked, 9) || capacity(current, slot, cursor) == 0) continue;
                    if (!current.slots().get(slot.index).isEmpty()) {
                        send(slot.index, 0);
                        return;
                    }
                    if (empty == null) empty = slot;
                }
                if (empty != null) send(empty.index, 0);
                else stop(State.FAILED, "未锁定的主背包空间不足");
            }
            default -> throw new IllegalStateException(step.name());
        }
    }

    private boolean available(Slot slot, Set<Integer> locked, int lower) {
        int index = slot.getContainerSlot();
        return slot.container == inventory && index >= lower && index < 36 && !locked.contains(index);
    }

    private int room(Snapshot current, ItemStack item, Set<Integer> locked) {
        return menu.slots.stream().filter(slot -> available(slot, locked, 9))
                .mapToInt(slot -> capacity(current, slot, item)).sum();
    }

    private static int capacity(Snapshot current, Slot slot, ItemStack item) {
        var target = current.slots().get(slot.index);
        if (!slot.mayPlace(item) || !target.isEmpty() && !ItemStack.isSameItemSameComponents(target, item)) return 0;
        return Math.max(0, slot.getMaxStackSize(item) - target.getCount());
    }

    private void send(int slot, int button) {
        pendingSlot = slot;
        long now = tick.getAsLong();
        deadline = now + TIMEOUT_TICKS;
        nextClick = now + CLICK_INTERVAL;
        sync.nextFull = this::answered;
        click.pickup(slot, button);
    }

    private void answered(Snapshot after) {
        if (tick.getAsLong() >= deadline) {
            stop(State.FAILED, "工作台回包超时");
            return;
        }
        var before = settled;
        var from = before.slots().get(pendingSlot);
        var cursor = before.cursor();
        Step sent = step;
        if (!otherSlotsMatch(sent, before, after)) {
            stop(State.FAILED, "回包中其他栏位也发生了变化");
            return;
        }
        boolean verified;
        switch (sent) {
            case SOURCE, LIFT_REMAINDER -> {
                verified = after.slots().get(pendingSlot).isEmpty() && ItemStack.matches(after.cursor(), from);
                step = sent == Step.SOURCE ? Step.PLACE_ONE : Step.STORE_REMAINDER;
            }
            case PLACE_ONE, RETURN_SOURCE, STORE_RESULT, STORE_REMAINDER -> {
                int amount = sent == Step.PLACE_ONE ? 1
                        : Math.min(cursor.getCount(), capacity(before, menu.getSlot(pendingSlot), cursor));
                verified = amount > 0 && ItemStack.matches(after.slots().get(pendingSlot),
                        cursor.copyWithCount(from.getCount() + amount))
                        && ItemStack.matches(after.cursor(), cursor.copyWithCount(cursor.getCount() - amount));
                if (verified) {
                    if (sent == Step.PLACE_ONE) {
                        cell++;
                        step = after.cursor().isEmpty() ? Step.SOURCE : Step.RETURN_SOURCE;
                    } else if (sent == Step.RETURN_SOURCE) {
                        step = Step.SOURCE;
                    } else {
                        (sent == Step.STORE_RESULT ? products : byproducts)
                                .merge(MinecraftItemIdentity.key(cursor), amount, Math::addExact);
                        if (after.cursor().isEmpty()) step = Step.LIFT_REMAINDER;
                    }
                }
            }
            case TAKE_RESULT -> {
                // A matching cursor alone does not prove that the server used the inputs.
                boolean gridChanged = grid.stream().anyMatch(slot -> !ItemStack.matches(
                        before.slots().get(slot.index), after.slots().get(slot.index)));
                verified = gridChanged && ItemStack.matches(after.cursor(), from)
                        && (firstOccupied(after) != null || after.slots().get(pendingSlot).isEmpty());
                if (verified) {
                    for (var input : grid) {
                        var item = before.slots().get(input.index);
                        if (!item.isEmpty()) consumed.merge(MinecraftItemIdentity.key(item), 1, Math::addExact);
                    }
                    confirmed++;
                    step = Step.STORE_RESULT;
                }
            }
            default -> throw new IllegalStateException(sent.name());
        }
        if (!verified) {
            // A result click without matching evidence remains in flight in the final receipt.
            step = sent;
            stop(State.FAILED, "工作台回包与点击不符");
            return;
        }
        pendingSlot = -1;
        settled = after;
    }

    private boolean otherSlotsMatch(Step sent, Snapshot before, Snapshot after) {
        // Input changes recompute the result preview. Taking a result may return items
        // to its occupied cells. Every other slot must agree with the pre-click snapshot.
        for (Slot slot : menu.slots) {
            if (slot.index == pendingSlot || slot == menu.getResultSlot()
                    && (sent == Step.PLACE_ONE || sent == Step.LIFT_REMAINDER)
                    || sent == Step.TAKE_RESULT && grid.contains(slot)
                    && !before.slots().get(slot.index).isEmpty()) continue;
            if (!ItemStack.matches(before.slots().get(slot.index), after.slots().get(slot.index))) return false;
        }
        return true;
    }

    private boolean matchesDisplayed(Snapshot current) {
        if (!ItemStack.matches(menu.getCarried(), current.cursor())) return false;
        return menu.slots.stream().allMatch(s -> ItemStack.matches(s.getItem(), current.slots().get(s.index)));
    }

    private Slot firstOccupied(Snapshot snapshot) {
        return grid.stream().filter(s -> !snapshot.slots().get(s.index).isEmpty()).findFirst().orElse(null);
    }

    private static boolean matches(ItemStack item, String key) {
        return !item.isEmpty() && MinecraftItemIdentity.key(item).equals(key);
    }

    @Override
    public WorkstationInteractionResult cancel() {
        return stop(State.CANCELLED, "已取消工作站操作");
    }

    WorkstationInteractionResult stop(State state, String reason) {
        if (terminal == null) {
            sync.nextFull = null;
            terminal = receipt(state, reason);
        }
        return terminal;
    }

    private WorkstationInteractionResult receipt(State state, String reason) {
        var residues = new ArrayList<Residue>();
        if (sync.latest != null) {
            for (int i = 0; i < grid.size(); i++) {
                addResidue(residues, i, sync.latest.slots().get(grid.get(i).index));
            }
            addResidue(residues, Residue.CURSOR, sync.latest.cursor());
        }
        int uncertain = pendingSlot >= 0 && step == Step.TAKE_RESULT ? 1 : 0;
        int requested = request.requestedCrafts();
        return new WorkstationInteractionResult(state, reason, requested, confirmed,
                requested - confirmed - uncertain, uncertain, consumed, products, byproducts, residues);
    }

    private static void addResidue(List<Residue> residues, int cell, ItemStack item) {
        if (!item.isEmpty()) residues.add(new Residue(cell, MinecraftItemIdentity.key(item), item.getCount()));
    }
}
