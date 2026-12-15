package dev.stowling.client.automation;

import dev.stowling.automation.ContainerClickPlan;
import dev.stowling.automation.WorkstationInteractionResult;
import dev.stowling.client.automation.WorkstationSyncObserver.Snapshot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** A bounded, ordered run of an already verified fixed recipe. All simulated stacks are copy-on-write. */
final class WorkstationBurst {
    interface Sender {
        void click(int slot, int button, ContainerInput action, boolean finalClick);
        void select(int option);
    }

    private record Action(int slot, int button, ContainerInput type) {}
    private record Counts(int crafts, int packed) {}
    private final AbstractContainerMenu menu;
    private final Inventory inventory;
    private final Set<Integer> locked;
    private final int result;
    private final int firstBagSlot;
    private final int option;
    private final ItemStack product;
    private final Map<Integer, String> cells;
    private final Map<String, Integer> demand = new LinkedHashMap<>();
    private final List<Action> actions = new ArrayList<>();
    private final Map<String, Integer> before;
    private final int beforePacked;
    private List<ItemStack> slots;
    int requested;
    int confirmed;
    int packed;
    boolean complete;
    String difference = "等待服务端确认";

    private WorkstationBurst(AbstractContainerMenu menu, Inventory inventory, Set<Integer> locked,
            Snapshot start, Map<Integer, String> cells, int result, int firstBagSlot, int option) {
        this.menu = menu;
        this.inventory = inventory;
        this.locked = Set.copyOf(locked);
        this.cells = cells;
        this.result = result;
        this.firstBagSlot = firstBagSlot;
        this.option = option;
        slots = new ArrayList<>(start.slots());
        product = slots.get(result);
        cells.values().forEach(key -> demand.merge(key, 1, Integer::sum));
        before = totals(start);
        beforePacked = cargoCount(start);
    }

    static WorkstationBurst plan(AbstractContainerMenu menu, Inventory inventory, Set<Integer> locked,
            Snapshot start, Map<Integer, String> cells, int result, int firstBagSlot, int option,
            int remaining, int batches) {
        var run = new WorkstationBurst(menu, inventory, locked, start, cells, result, firstBagSlot, option);
        if (!start.cursor().isEmpty() || run.product.isEmpty()
                || run.demand.containsKey(MinecraftItemIdentity.key(run.product))) return null;
        int count = start.slots().get(cells.keySet().iterator().next()).getCount();
        for (var cell : cells.entrySet()) {
            var input = start.slots().get(cell.getKey());
            if (input.isEmpty() || input.getCount() != count || !MinecraftItemIdentity.key(input).equals(cell.getValue())
                    || input.getItem().getCraftingRemainder() != null) return null;
        }
        if (count > remaining) return null;
        for (int batch = 0; batch < batches && run.requested < remaining; batch++) {
            var previous = new ArrayList<>(run.slots);
            int cut = run.actions.size();
            if (batch > 0) count = run.refill(remaining - run.requested);
            if (count == 0 || !run.collect(count) || run.actions.size() > 256) {
                run.slots = previous;
                run.actions.subList(cut, run.actions.size()).clear();
                break;
            }
            run.requested += count;
        }
        return run.requested == 0 ? null : run;
    }

    private int refill(int remaining) {
        int count = remaining;
        Map<String, Integer> stock = new HashMap<>();
        for (Slot slot : menu.slots) {
            if (!WorkstationCargo.available(slot, inventory, locked, 0)) continue;
            var stack = slots.get(slot.index);
            if (!stack.isEmpty()) stock.merge(MinecraftItemIdentity.key(stack), stack.getCount(), Integer::sum);
        }
        for (var entry : demand.entrySet())
            count = Math.min(count, stock.getOrDefault(entry.getKey(), 0) / entry.getValue());
        for (int cell : cells.keySet())
            count = Math.min(count, menu.getSlot(cell).getMaxStackSize(menu.getSlot(cell).getItem()));
        if (count == 0) return 0;
        for (var cell : cells.entrySet()) {
            int needed = count;
            for (Slot source : menu.slots) {
                if (!WorkstationCargo.available(source, inventory, locked, 0)) continue;
                var stack = slots.get(source.index);
                if (stack.isEmpty() || !MinecraftItemIdentity.key(stack).equals(cell.getValue())) continue;
                if (needed < count && !ItemStack.isSameItemSameComponents(slots.get(cell.getKey()), stack)) continue;
                int move = Math.min(needed, stack.getCount());
                for (var part : ContainerClickPlan.exact(stack.getCount(), move))
                    pickup(part.source() ? source.index : cell.getKey(), part.button());
                slots.set(source.index, stack.copyWithCount(stack.getCount() - move));
                slots.set(cell.getKey(), stack.copyWithCount(count - needed + move));
                needed -= move;
                if (needed == 0) break;
            }
            if (needed != 0) return 0;
        }
        if (option >= 0) actions.add(new Action(-1, option, null));
        return count;
    }

    private void pickup(int slot, int button) {
        actions.add(new Action(slot, button, ContainerInput.PICKUP));
    }

    private boolean collect(int count) {
        int left = count;
        // Seed only as many empty main-inventory stacks as will make the reverse vanilla merge safe.
        while (left > 0) {
            var merged = new ArrayList<>(slots);
            if (quickMove(menu, inventory, locked, firstBagSlot, merged, product, left)) {
                actions.add(new Action(result, 0, ContainerInput.QUICK_MOVE));
                slots = merged;
                break;
            }
            if (!product.isStackable()) return false;
            Slot destination = null;
            for (Slot slot : menu.slots) {
                if (WorkstationCargo.available(slot, inventory, locked, 9) && slots.get(slot.index).isEmpty()
                        && slot.mayPlace(product) && slot.getMaxStackSize(product) >= product.getCount()) {
                    destination = slot;
                    break;
                }
            }
            if (destination == null || left == 1 && count > 1) return false;
            pickup(result, 0);
            pickup(destination.index, 0);
            slots.set(destination.index, product.copy());
            left--;
        }
        for (int cell : cells.keySet()) slots.set(cell, ItemStack.EMPTY);
        slots.set(result, ItemStack.EMPTY);
        return true;
    }

    static boolean simulateQuickMove(AbstractContainerMenu menu, Inventory inventory, Set<Integer> locked,
            int firstBagSlot, List<ItemStack> slots, ItemStack product, int count) {
        for (int i = firstBagSlot; i < firstBagSlot + 36; i++) {
            var slot = menu.getSlot(i);
            int index = slot.getContainerSlot();
            var stack = slots.get(i);
            if (index < 9 && stack.isEmpty() || locked.contains(index)
                    && ItemStack.isSameItemSameComponents(stack, product)
                    && stack.getCount() < slot.getMaxStackSize(product)) return false;
        }
        return quickMove(menu, inventory, locked, firstBagSlot, slots, product, count);
    }

    private static boolean quickMove(AbstractContainerMenu menu, Inventory inventory, Set<Integer> locked,
            int firstBagSlot, List<ItemStack> expected, ItemStack product, int count) {
        // Vanilla merges existing stacks in reverse slot order before considering the first empty slot.
        for (int craft = 0; craft < count; craft++) {
            int left = product.getCount();
            for (int pass = 0; pass < 2 && left > 0; pass++) {
                for (int i = firstBagSlot + 35; i >= firstBagSlot && left > 0; i--) {
                    Slot slot = menu.getSlot(i);
                    var stack = expected.get(i);
                    if (pass == 0 && (!product.isStackable() || stack.isEmpty()
                            || !ItemStack.isSameItemSameComponents(stack, product))) continue;
                    if (pass == 1 && (!stack.isEmpty() || !slot.mayPlace(product))) continue;
                    int moved = Math.min(left, slot.getMaxStackSize(product) - stack.getCount());
                    if (moved <= 0) continue;
                    if (!WorkstationCargo.available(slot, inventory, locked, 9)) return false;
                    expected.set(i, product.copyWithCount(stack.getCount() + moved));
                    left -= moved;
                    if (pass == 1) break;
                }
            }
            if (left != 0) return false;
        }
        return true;
    }

    void send(Sender sender, WorkstationSyncObserver sync) {
        sync.nextFull = snapshot -> observe(snapshot, sync);
        for (int i = 0; i < actions.size(); i++) {
            var action = actions.get(i);
            if (action.type() == null) sender.select(action.button());
            else sender.click(action.slot(), action.button(), action.type(), i + 1 == actions.size());
        }
    }

    private void observe(Snapshot after, WorkstationSyncObserver sync) {
        var counts = measured(after);
        if (counts != null && counts.crafts >= confirmed && counts.packed >= packed) {
            confirmed = counts.crafts;
            packed = counts.packed;
        }
        difference = mismatch(after);
        complete = difference.isEmpty() && confirmed == requested && packed == requested * product.getCount();
        if (!complete) sync.nextFull = snapshot -> observe(snapshot, sync);
    }

    String mismatch(Snapshot after) {
        for (int i = 0; i < slots.size(); i++) {
            if (i != result && !ItemStack.matches(slots.get(i), after.slots().get(i)))
                return "格 " + i + " 预期 " + slots.get(i) + "，实际 " + after.slots().get(i);
        }
        return after.cursor().isEmpty() ? "" : "光标仍有 " + after.cursor();
    }

    private Counts measured(Snapshot snapshot) {
        var actual = totals(snapshot);
        int used = -1;
        for (var ingredient : demand.entrySet()) {
            int delta = before.getOrDefault(ingredient.getKey(), 0) - actual.getOrDefault(ingredient.getKey(), 0);
            int crafts = delta / ingredient.getValue();
            if (crafts < 0 || crafts > requested || delta % ingredient.getValue() != 0
                    || used >= 0 && crafts != used) return null;
            used = crafts;
        }
        int gained = cargoCount(snapshot) - beforePacked;
        int cursor = ItemStack.isSameItemSameComponents(snapshot.cursor(), product) ? snapshot.cursor().getCount() : 0;
        return gained >= 0 && gained + cursor == used * product.getCount() ? new Counts(used, gained) : null;
    }

    private Map<String, Integer> totals(Snapshot snapshot) {
        var totals = new HashMap<String, Integer>();
        for (int i = 0; i < snapshot.slots().size(); i++)
            if (i != result) addMaterial(totals, snapshot.slots().get(i));
        addMaterial(totals, snapshot.cursor());
        return totals;
    }

    private void addMaterial(Map<String, Integer> totals, ItemStack stack) {
        if (!stack.isEmpty()) {
            var key = MinecraftItemIdentity.key(stack);
            if (demand.containsKey(key)) totals.merge(key, stack.getCount(), Integer::sum);
        }
    }

    private int cargoCount(Snapshot snapshot) {
        int total = 0;
        for (Slot slot : menu.slots) {
            var stack = snapshot.slots().get(slot.index);
            if (WorkstationCargo.available(slot, inventory, locked, 9)
                    && ItemStack.isSameItemSameComponents(stack, product)) total += stack.getCount();
        }
        return total;
    }

    WorkstationInteractionResult include(WorkstationInteractionResult previous) {
        var consumed = new LinkedHashMap<>(previous.consumed());
        var products = new LinkedHashMap<>(previous.products());
        if (confirmed > 0) demand.forEach((key, per) -> consumed.merge(key, per * confirmed, Math::addExact));
        if (packed > 0) products.merge(MinecraftItemIdentity.key(product), packed, Math::addExact);
        return new WorkstationInteractionResult(previous.state(), previous.reason(), previous.requestedCrafts(),
                previous.confirmedCrafts() + confirmed, previous.remainingCrafts() - requested,
                previous.unconfirmedCrafts() + requested - confirmed, consumed, products, previous.byproducts(), previous.residues());
    }
}
