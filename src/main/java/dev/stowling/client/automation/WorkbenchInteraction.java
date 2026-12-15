package dev.stowling.client.automation;

import dev.stowling.automation.ContainerClickPlan;
import dev.stowling.automation.ItemIdentity;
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
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** Batch-load plain ingredients. Recipes with crafting remainders keep one item per cell. */
final class WorkbenchInteraction implements WorkstationInteractionPort.Batch {
    static final int TIMEOUT_TICKS = 100;
    private static final int CLICK_INTERVAL = 4;
    private static final int MAX_BATCH_CLICKS = 64;
    private enum Step { START, LOAD, SOURCE, PLACE_ONE, RETURN_SOURCE, TAKE_RESULT, STORE_RESULT, LIFT_REMAINDER, STORE_REMAINDER }
    private record Pickup(int slot, int button) {}
    interface Click { void send(int slot, int button, ContainerInput input); }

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
    private Step step = Step.START;
    private Map<Integer, String> inputs;
    private WorkstationBurst.Sender sender;
    private WorkbenchBookFill book;
    private boolean fillingFromBook;
    private boolean needsFreedSlot;
    private WorkstationBurst burst;
    private long nextRound;
    private int batchLeft;
    private boolean loading;
    private int inFlightMaxCrafts;
    private int proved;
    private int deposited;
    private ItemStack observedProduct = ItemStack.EMPTY;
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
        inputs = request.inputs();
        this.menu = menu;
        this.inventory = inventory;
        this.locks = locks;
        this.tick = tick;
        this.click = click;
        sync = WorkstationSyncObserver.forMenu(menu);
        grid = menu.getInputGridSlots();
        deadline = tick.getAsLong() + TIMEOUT_TICKS;
    }

    void production(WorkstationBurst.Sender sender, WorkbenchBookFill book) {
        this.sender = sender;
        this.book = book;
    }

    @Override
    public WorkstationInteractionResult poll() {
        if (terminal != null) return terminal;
        long now = tick.getAsLong();
        if (burst != null) {
            if (!burst.complete) {
                if (now >= deadline) return stop(State.FAILED, "工作台批量取货未确认：" + burst.difference);
                return receipt(State.PENDING, "工作台整批制作中");
            }
            int made = burst.confirmed;
            confirmed += made;
            inputs.values().forEach(key -> consumed.merge(key, made, Math::addExact));
            products.merge(request.resultKey(), burst.packed, Math::addExact);
            String changed = burst.mismatch(sync.latest);
            burst = null;
            if (!changed.isEmpty()) return stop(State.FAILED, "入包确认后内容变化：" + changed);
            settled = sync.latest;
            batchLeft = 0;
            step = Step.START;
            if (confirmed == request.requestedCrafts()) return stop(State.SUCCEEDED, "合成完成，成品已入包");
        }
        if (fillingFromBook) {
            var layout = book.confirmed(sync.latest);
            if (layout == null) {
                if (now >= deadline) return stop(State.FAILED, "配方书摆料未确认，请核对工位");
                return receipt(State.PENDING, "正在用配方书整批摆料");
            }
            inputs = layout;
            settled = sync.latest;
            fillingFromBook = false;
            step = Step.TAKE_RESULT;
        }
        boolean waiting = pendingSlot >= 0 || loading || inFlightMaxCrafts > 0;
        if ((waiting || settled == null) && now >= deadline) {
            return stop(State.FAILED, "工作台服务端同步超时");
        }
        if (waiting || sync.latest == null) {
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
            step = Step.START;
            if (confirmed == request.requestedCrafts()) {
                stop(State.SUCCEEDED, "合成完成，成品与返还物已入包");
                return;
            }
        }
        if (step == Step.START) {
            if (tick.getAsLong() < nextRound) return;
            sync.lastPreviewPacket = null;
            batchLeft = batchSize(current, locked);
            if (terminal != null) return;
            if (batchLeft > 0 && !needsFreedSlot && book != null && book.start(current, locked, batchLeft)) {
                fillingFromBook = true;
                deadline = tick.getAsLong() + TIMEOUT_TICKS;
                return;
            }
            step = batchLeft > 0 ? Step.LOAD : Step.SOURCE;
        }
        if (step == Step.LOAD) {
            load(current, locked);
            return;
        }
        if (step == Step.SOURCE) {
            while (cell < grid.size() && !inputs.containsKey(cell)) cell++;
            if (cell == grid.size()) {
                step = Step.TAKE_RESULT;
            } else {
                String key = inputs.get(cell);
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
                boolean wrongCount = batchLeft > 0 && request.resultPerCraft() > 0
                        && result.getCount() != request.resultPerCraft();
                if (!matches(result, request.resultKey()) || wrongCount) {
                    stop(State.FAILED, resultMismatch(result, wrongCount));
                } else if (batchLeft > 0) takeBatch(current, result, locked);
                else if (room(current, result, locked) < result.getCount()) stop(State.FAILED, "主背包放不下成品");
                else {
                    observedProduct = result;
                    send(slot, 0);
                }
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

    private String resultMismatch(ItemStack actual, boolean wrongCount) {
        String expected = request.resultKey();
        String difference;
        if (actual.isEmpty()) {
            difference = "成品格为空";
        } else {
            var reasons = new ArrayList<String>();
            if (!MinecraftItemIdentity.base(actual).equals(ItemIdentity.base(expected))) {
                reasons.add("物品种类不同");
            } else if (!matches(actual, expected)) {
                reasons.add("物品附加属性不同");
            }
            if (wrongCount) reasons.add("单次产量不同");
            difference = String.join("、", reasons);
        }
        String yield = request.resultPerCraft() > 0 ? " × " + request.resultPerCraft() : "（数量未指定）";
        return "工作台结果与请求不符（" + difference + "），预期=" + expected + yield
                + "，判定时=" + describeResult(actual)
                + "，本轮最近一次成品格单独同步=" + describeResult(sync.lastPreviewPacket)
                + "，当前摆料剩余份数=" + Math.max(1, batchLeft);
    }

    private static String describeResult(ItemStack stack) {
        if (stack == null) return "未收到";
        if (stack.isEmpty()) return "空";
        var patch = stack.getComponentsPatch();
        String item = MinecraftItemIdentity.key(stack) + " × " + stack.getCount();
        if (patch.isEmpty()) return item;
        // Only log component names, never custom text or nested item data.
        var changes = patch.entrySet().stream()
                .map(e -> (e.getValue().isPresent() ? "+" : "-")
                        + BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(e.getKey()))
                .sorted().limit(8).toList();
        return item + "，附加属性=" + changes + (patch.size() > 8 ? "等共" + patch.size() + "项" : "");
    }

    private boolean available(Slot slot, Set<Integer> locked, int lower) {
        return WorkstationCargo.available(slot, inventory, locked, lower);
    }

    // Zero selects the one-at-a-time path when any ingredient's remainder is present or unknown.
    private int batchSize(Snapshot current, Set<Integer> locked) {
        if (request.hasReturns()) return 0;
        Map<String, Integer> demand = new LinkedHashMap<>();
        inputs.values().forEach(key -> demand.merge(key, 1, Integer::sum));
        Map<String, Integer> stock = new LinkedHashMap<>();
        int crafts = request.requestedCrafts() - confirmed;
        for (Slot slot : menu.slots) {
            if (!available(slot, locked, 0)) continue;
            var stack = current.slots().get(slot.index);
            if (stack.isEmpty()) continue;
            String key = MinecraftItemIdentity.key(stack);
            if (!demand.containsKey(key)) continue;
            if (stack.getItem().getCraftingRemainder() != null) return 0;
            stock.merge(key, stack.getCount(), Integer::sum);
            crafts = Math.min(crafts, stack.getMaxStackSize());
        }
        for (var entry : demand.entrySet()) {
            if (!stock.containsKey(entry.getKey())) return 0;
            crafts = Math.min(crafts, stock.get(entry.getKey()) / entry.getValue());
        }
        if (crafts == 0) {
            stop(State.FAILED, "未锁定的原料不足一份配方");
            return 0;
        }
        int room = productCraftCapacity(current, locked, 0);
        needsFreedSlot = false;
        if (crafts > room && !demand.containsKey(request.resultKey())) {
            for (int count = crafts; count > room; count--) {
                var needed = new LinkedHashMap<String, Integer>();
                for (var entry : demand.entrySet()) needed.put(entry.getKey(), count * entry.getValue());
                int freed = WorkstationCargo.releasedSlots(menu, inventory, locked, current, needed);
                if (freed > 0 && count <= productCraftCapacity(current, locked, freed)) {
                    needsFreedSlot = true;
                    return count;
                }
            }
        }
        if (room == 0) stop(State.FAILED, "未锁定的主背包空间不足");
        return Math.min(crafts, room);
    }

    private int productCraftCapacity(Snapshot current, Set<Integer> locked, int freed) {
        var product = observedProduct;
        if (product.isEmpty()) {
            product = current.slots().stream().filter(s -> matches(s, request.resultKey()))
                    .findFirst().orElse(ItemStack.EMPTY);
        }
        if (product.isEmpty()) {
            var id = Identifier.tryParse(request.resultKey());
            if (id != null) product = BuiltInRegistries.ITEM.getOptional(id)
                    .map(item -> item.getDefaultInstance()).orElse(ItemStack.EMPTY);
        }
        if (!matches(product, request.resultKey())) {
            // A component-specific product with no sample can always fit one craft per empty cargo slot.
            return freed + (int) menu.slots.stream().filter(s -> available(s, locked, 9)
                    && current.slots().get(s.index).isEmpty()).count();
        }
        int capacity = new WorkstationCargo(menu, inventory, locked, current, product).capacity()
                + freed * product.getMaxStackSize();
        int yield = observedProduct.isEmpty() ? request.resultPerCraft() : observedProduct.getCount();
        if (yield > 0) return capacity / yield;
        // Reserve room for a full result stack until the server shows the actual yield.
        return Math.min(64, capacity / product.getMaxStackSize());
    }

    private void load(Snapshot current, Set<Integer> locked) {
        var expected = new ArrayList<>(current.slots());
        var clicks = new ArrayList<Pickup>();
        boolean complete = true;
        cells:
        for (int i = 0; i < grid.size(); i++) {
            String key = inputs.get(i);
            if (key == null) continue;
            int target = grid.get(i).index;
            int loaded = expected.get(target).getCount();
            for (Slot slot : menu.slots) {
                if (loaded == batchLeft) break;
                if (!available(slot, locked, 0)) continue;
                var stack = expected.get(slot.index);
                if (!matches(stack, key)) continue;
                int move = Math.min(stack.getCount(), batchLeft - loaded);
                var plan = ContainerClickPlan.exact(stack.getCount(), move);
                if (clicks.size() + plan.size() > MAX_BATCH_CLICKS) {
                    complete = false;
                    break cells;
                }
                for (var part : plan) clicks.add(new Pickup(part.source() ? slot.index : target, part.button()));
                loaded += move;
                expected.set(slot.index, stack.copyWithCount(stack.getCount() - move));
                expected.set(target, stack.copyWithCount(loaded));
            }
            if (loaded != batchLeft) {
                stop(State.FAILED, "未锁定背包格中缺少原料 " + key);
                return;
            }
        }
        if (clicks.isEmpty()) {
            stop(State.FAILED, "工作台摆料点击计划为空");
            return;
        }
        Step next = complete ? Step.TAKE_RESULT : Step.LOAD;
        loading = true;
        deadline = tick.getAsLong() + TIMEOUT_TICKS;
        nextClick = tick.getAsLong() + (sender == null ? CLICK_INTERVAL : 0);
        sync.awaitFullBatch(clicks.size(), (after, last) -> {
            if (terminal != null) return;
            if (tick.getAsLong() >= deadline) {
                stop(State.FAILED, "工作台摆料回包超时");
            } else if (last) {
                // The preview can change after each placement. Check it just before taking the result.
                int result = menu.getResultSlot().index;
                expected.set(result, after.slots().get(result));
                if (!after.cursor().isEmpty() || !ItemStack.listMatches(expected, after.slots())) {
                    stop(State.FAILED, "工作台批量摆料与回包不符");
                    return;
                }
                settled = after;
                loading = false;
                step = next;
            }
        });
        for (var action : clicks) {
            if (terminal != null) break;
            click.send(action.slot(), action.button(), ContainerInput.PICKUP);
        }
    }

    private void takeBatch(Snapshot before, ItemStack product, Set<Integer> locked) {
        if (sender != null) {
            var cells = new LinkedHashMap<Integer, String>();
            inputs.forEach((cell, key) -> cells.put(grid.get(cell).index, key));
            var speed = WorkstationSpeed.current;
            burst = WorkstationBurst.plan(menu, inventory, locked, before, cells, menu.getResultSlot().index,
                    10, -1, request.requestedCrafts() - confirmed, speed.batches());
            if (burst != null) {
                observedProduct = product;
                nextRound = tick.getAsLong() + speed.interval();
                deadline = tick.getAsLong() + TIMEOUT_TICKS;
                burst.send(sender, sync);
                return;
            }
        }
        // A successful load (or previous take) verified exactly batchLeft items in every recipe cell.
        int gridCrafts = batchLeft;
        int yield = product.getCount();
        var cargo = new WorkstationCargo(menu, inventory, locked, before, product);
        int possible = Math.min(gridCrafts, Math.min(request.requestedCrafts() - confirmed, cargo.capacity() / yield));
        if (possible == 0) {
            stop(State.FAILED, "未锁定的主背包空间不足");
            return;
        }
        var expected = new ArrayList<>(before.slots());
        boolean quick = possible == gridCrafts && simulateQuickMove(expected, product, gridCrafts, locked);
        var clicks = new ArrayList<Integer>();
        int resultSlot = menu.getResultSlot().index;
        int crafts = gridCrafts;
        if (quick) {
            clicks.add(resultSlot);
        } else {
            // The simulation may have found an unsafe destination partway through the grid.
            java.util.Collections.copy(expected, before.slots());
            crafts = Math.min(possible, product.getMaxStackSize() / yield);
            var placements = cargo.placements(crafts * yield);
            while (crafts + placements.size() > MAX_BATCH_CLICKS) placements = cargo.placements(--crafts * yield);
            for (int i = 0; i < crafts; i++) clicks.add(resultSlot);
            for (var placement : placements) clicks.add(placement.slot());
        }
        int left = gridCrafts - crafts;
        var replies = clicks.iterator();
        observedProduct = product;
        deadline = tick.getAsLong() + TIMEOUT_TICKS;
        nextClick = tick.getAsLong() + (sender == null ? CLICK_INTERVAL : 0);
        sync.awaitFullBatch(clicks.size(), (after, last) -> {
            if (terminal != null) return;
            if (!recordOutput(before, after, product, cargo)) {
                stop(State.FAILED, "工作台实耗与成品回包不符");
            } else if (tick.getAsLong() >= deadline) {
                stop(State.FAILED, "工作台取货回包超时");
            } else if (!matchesOutputClick(expected, after, replies.next(), quick, product)) {
                stop(State.FAILED, "工作台批量取货与回包不符");
            } else {
                settled = after;
                if (!last) return;
                inFlightMaxCrafts = proved = deposited = 0;
                batchLeft = left;
                step = left == 0 ? Step.START : Step.TAKE_RESULT;
                if (confirmed == request.requestedCrafts()) stop(State.SUCCEEDED, "合成完成，成品已入包");
            }
        });
        for (int slot : clicks) {
            if (terminal != null) break;
            if (slot == resultSlot) inFlightMaxCrafts += quick ? gridCrafts : 1;
            click.send(slot, 0, quick ? ContainerInput.QUICK_MOVE : ContainerInput.PICKUP);
        }
    }

    private boolean matchesOutputClick(List<ItemStack> expected, Snapshot after, int slot, boolean quick, ItemStack product) {
        int carried = settled.cursor().getCount();
        if (slot == menu.getResultSlot().index) {
            int takes = quick ? batchLeft : 1;
            for (int cell : inputs.keySet()) {
                int index = grid.get(cell).index;
                var ingredient = expected.get(index);
                expected.set(index, ingredient.copyWithCount(ingredient.getCount() - takes));
            }
            if (proved == batchLeft) expected.set(slot, ItemStack.EMPTY);
            if (!quick) carried += product.getCount();
        } else {
            int amount = Math.min(carried, capacity(settled, menu.getSlot(slot), product));
            expected.set(slot, product.copyWithCount(expected.get(slot).getCount() + amount));
            carried -= amount;
        }
        return ItemStack.matches(product.copyWithCount(carried), after.cursor())
                && ItemStack.listMatches(expected, after.slots());
    }

    // CraftingMenu moves each result through [10, 46) backwards, merges first, then uses one empty slot.
    private boolean simulateQuickMove(List<ItemStack> slots, ItemStack product, int crafts, Set<Integer> locked) {
        for (int i = 10; i < 46; i++) {
            var slot = menu.getSlot(i);
            int index = slot.getContainerSlot();
            var stack = slots.get(i);
            if (index < 9 && stack.isEmpty() || locked.contains(index)
                    && ItemStack.isSameItemSameComponents(stack, product)
                    && stack.getCount() < slot.getMaxStackSize(product)) return false;
        }
        for (int craft = 0; craft < crafts; craft++) {
            int left = product.getCount();
            for (int pass = 0; pass < 2 && left > 0; pass++) {
                for (int i = 45; i >= 10 && left > 0; i--) {
                    var slot = menu.getSlot(i);
                    var stack = slots.get(i);
                    if (pass == 0) {
                        if (!product.isStackable() || !ItemStack.isSameItemSameComponents(stack, product)) continue;
                    } else if (!stack.isEmpty() || !slot.mayPlace(product)) continue;
                    int moved = Math.min(left, slot.getMaxStackSize(product) - stack.getCount());
                    if (moved <= 0) continue;
                    if (!available(slot, locked, 9)) return false;
                    slots.set(i, product.copyWithCount(stack.getCount() + moved));
                    left -= moved;
                    if (pass == 1) break;
                }
            }
            if (left != 0) return false;
        }
        return true;
    }

    private boolean recordOutput(Snapshot before, Snapshot after, ItemStack product, WorkstationCargo cargo) {
        int used = -1;
        for (Slot slot : grid) {
            var stack = before.slots().get(slot.index);
            var actual = after.slots().get(slot.index);
            if (stack.isEmpty()) {
                if (!actual.isEmpty()) return false;
                continue;
            }
            int delta = stack.getCount() - actual.getCount();
            if (used >= 0 && used != delta || delta < proved || delta > inFlightMaxCrafts
                    || !actual.isEmpty() && !ItemStack.isSameItemSameComponents(stack, actual)) return false;
            used = delta;
        }
        var cursor = after.cursor();
        if (!cursor.isEmpty() && !ItemStack.isSameItemSameComponents(cursor, product)) return false;
        int gained = cargo.count(after) - cargo.count(before);
        if (gained < deposited || gained + cursor.getCount() != used * product.getCount()) return false;
        if (used > proved) {
            for (String key : inputs.values()) consumed.merge(key, used - proved, Math::addExact);
            confirmed += used - proved;
            proved = used;
        }
        if (gained > deposited) {
            products.merge(request.resultKey(), gained - deposited, Math::addExact);
            deposited = gained;
        }
        return true;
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
        nextClick = now + (sender == null ? CLICK_INTERVAL : 0);
        sync.nextFull = this::answered;
        click.send(slot, button, ContainerInput.PICKUP);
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
                verified = gridChanged
                        && ItemStack.matches(after.cursor(), from)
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
        int uncertain = inFlightMaxCrafts - proved + (pendingSlot >= 0 && step == Step.TAKE_RESULT ? 1 : 0);
        int requested = request.requestedCrafts();
        var result = new WorkstationInteractionResult(state, reason, requested, confirmed,
                requested - confirmed - uncertain, uncertain, consumed, products, byproducts, residues);
        return burst == null ? result : burst.include(result);
    }

    private static void addResidue(List<Residue> residues, int cell, ItemStack item) {
        if (!item.isEmpty()) residues.add(new Residue(cell, MinecraftItemIdentity.key(item), item.getCount()));
    }
}
