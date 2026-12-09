package dev.stowling.client.automation;

import dev.stowling.automation.ContainerClickPlan;
import dev.stowling.automation.ContainerSyncTracker;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.v2.runtime.TaskTrace;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** Live slot selection, server snapshots and menu-bound clicks for container visits. */
public final class MinecraftContainerInteractions {
    private static final ContainerSyncTracker SYNC = new ContainerSyncTracker();

    private static Supplier<Set<Integer>> locks = Set::of;
    private static Runnable containerChanged;

    public static void onContainerCacheChange(Runnable listener) {
        containerChanged = listener;
    }

    private static boolean observedContainer(AbstractContainerMenu menu) {
        if (containerChanged == null) return false;
        var player = Minecraft.getInstance().player;
        return player != null && menu == player.containerMenu && menu != player.inventoryMenu;
    }

    private static boolean changedStack(ItemStack before, ItemStack after) {
        return before.getCount() != after.getCount() || !ItemStack.isSameItemSameComponents(before, after);
    }
    private record Snapshot(List<ItemStack> slots, boolean cursorEmpty) {}

    private static final Map<AbstractContainerMenu, Snapshot> SERVER =
            new WeakHashMap<>();

    public static void configureLocks(Supplier<Set<Integer>> source) {
        locks = source;
    }

    public static boolean locked(int inventoryIndex) {
        return locks.get().contains(inventoryIndex);
    }

    public static int inventoryIndex(AbstractContainerMenu menu, int index) {
        if (index < 0 || index >= menu.slots.size()) return -1;
        var player = Minecraft.getInstance().player;
        return player == null ? -1 : inventoryIndex(menu.getSlot(index), player.getInventory());
    }

    private static int inventoryIndex(Slot slot, Inventory inventory) {
        if (slot.container != inventory) return -1;
        int inventoryIndex = slot.getContainerSlot();
        return inventoryIndex >= 0 && inventoryIndex < 36 ? inventoryIndex : -1;
    }

    public static boolean movable(AbstractContainerMenu menu, int index) {
        int inventoryIndex = inventoryIndex(menu, index);
        return inventoryIndex >= 0 && !locked(inventoryIndex);
    }

    public static List<Integer> transferSlots(AbstractContainerMenu menu, boolean player) {
        return slots(menu, player).stream()
                .filter(index -> !player || movable(menu, index)).toList();
    }

    static Set<String> itemIds(AbstractContainerMenu menu) {
        var result = new LinkedHashSet<String>();
        for (int index : slots(menu, false)) {
            var stack = menu.getSlot(index).getItem();
            if (!stack.isEmpty()) result.add(MinecraftItemIdentity.base(stack));
        }
        return result;
    }

    static long generation(AbstractContainerMenu menu) {
        return SYNC.generation(menu);
    }

    public static Map<String, Integer> serverCounts(AbstractContainerMenu menu,
            List<Integer> indices) {
        var stacks = SERVER.get(menu).slots();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int index : indices) {
            var stack = stacks.get(index);
            if (!stack.isEmpty()) {
                counts.merge(MinecraftItemIdentity.key(stack), stack.getCount(), Math::addExact);
            }
        }
        return counts;
    }

    static int capacity(Slot slot, ItemStack stack) {
        ItemStack current = slot.getItem();
        if (!slot.mayPlace(stack) || !current.isEmpty()
                && !ItemStack.isSameItemSameComponents(current, stack)) return 0;
        return Math.max(0, slot.getMaxStackSize(stack) - current.getCount());
    }

    record WithdrawalSlot(int menuSlot, int amount) {}

    static List<WithdrawalSlot> planWithdrawal(AbstractContainerMenu menu, Inventory inventory,
            ItemStack stack, int wanted, WithdrawalPlacement placement) {
        var lockedSlots = locks.get();
        List<Slot> candidates = new ArrayList<>();
        for (Slot slot : menu.slots) {
            int index = inventoryIndex(slot, inventory);
            if (index < 0 || lockedSlots.contains(index)
                    || placement == WithdrawalPlacement.CARGO && index < 9) continue;
            if (capacity(slot, stack) > 0) candidates.add(slot);
        }
        candidates.sort(Comparator.comparing((Slot slot) -> slot.getContainerSlot() >= 9)
                .thenComparing(slot -> slot.getItem().isEmpty()));
        List<WithdrawalSlot> plan = new ArrayList<>();
        int left = Math.min(wanted, stack.getCount());
        for (Slot slot : candidates) {
            if (left <= 0) break;
            int amount = Math.min(left, capacity(slot, stack));
            plan.add(new WithdrawalSlot(slot.index, amount));
            left -= amount;
        }
        return plan;
    }

    static List<ItemStack> contents(AbstractContainerMenu menu) {
        return slots(menu, false).stream().map(i -> menu.getSlot(i).getItem().copy()).toList();
    }

    static dev.stowling.automation.ContainerStockSnapshot stockSnapshot(AbstractContainerMenu menu) {
        return CacheSnapshot.from(serverContents(menu));
    }

    static List<ItemStack> serverContents(AbstractContainerMenu menu) {
        var stacks = SERVER.get(menu).slots();
        return slots(menu, false).stream().map(i -> stacks.get(i).copy()).toList();
    }

    static int serverCount(AbstractContainerMenu menu, List<Integer> indices, String key) {
        var stacks = SERVER.get(menu).slots();
        int count = 0;
        for (int index : indices) {
            var stack = stacks.get(index);
            if (!stack.isEmpty() && MinecraftItemIdentity.key(stack).equals(key)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    static boolean serverCursorEmpty(AbstractContainerMenu menu) {
        return SERVER.get(menu).cursorEmpty();
    }

    /** Each click in one synchronous wave requests one ordered, complete server snapshot. */
    static final class Batch {
        private final Minecraft minecraft;
        final AbstractContainerMenu menu;
        private final ContainerSyncTracker.Batch responses;

        Batch(Minecraft minecraft, AbstractContainerMenu menu) {
            this.minecraft = minecraft;
            this.menu = menu;
            responses = new ContainerSyncTracker.Batch(menu, generation(menu));
        }

        boolean hasResponse() {
            return responses.hasResponse(menu, generation(menu));
        }

        boolean answered() {
            return responses.answered(menu, generation(menu));
        }

        void click(int slot, int button, ContainerInput input) {
            MinecraftContainerInteractions.click(minecraft, menu, slot, button, input, this);
        }

        void moveExact(int source, int destination, int amount) {
            MinecraftContainerInteractions.moveExact(minecraft, menu, source, destination, amount, this);
        }

        private void send(int slot, int button, ContainerInput input) {
            TaskTrace.event("CALL", "game.handleContainerInput", "menu=" + menu.containerId
                    + "; slot=" + slot + "; button=" + button + "; input=" + input
                    + "; generation=" + generation(menu), 0, false);
            // Vanilla handles the click, then sends full state for the mismatched state ID.
            menu.clicked(slot, button, input, minecraft.player);
            minecraft.player.connection.send(
                    new ServerboundContainerClickPacket(
                            menu.containerId, -1, (short) slot, (byte) button, input,
                            new Int2ObjectOpenHashMap<>(),
                            HashedStack.EMPTY));
            responses.expect(1);
        }
    }

    private static void requireSession(Minecraft minecraft, AbstractContainerMenu menu) {
        if (minecraft.player == null || minecraft.gameMode == null
                || minecraft.player.containerMenu != menu
                || menu != minecraft.player.inventoryMenu && MinecraftVisitMenu.displayed(minecraft) != menu) {
            throw new IllegalStateException("容器交互会话已失效");
        }
    }

    private MinecraftContainerInteractions() {
    }

    public static void contentsInitialized(AbstractContainerMenu menu, List<ItemStack> stacks, ItemStack carried) {
        var previous = SERVER.put(menu, new Snapshot(new ArrayList<>(stacks.stream().map(ItemStack::copy).toList()),
                carried.isEmpty()));
        SYNC.initialized(menu);
        if (observedContainer(menu)) {
            for (int index = 0; index < stacks.size(); index++) {
                if (!(menu.getSlot(index).container instanceof Inventory) && (previous == null
                        || index >= previous.slots().size()
                        || changedStack(previous.slots().get(index), stacks.get(index)))) {
                    containerChanged.run();
                    break;
                }
            }
        }
    }

    public static void slotUpdated(AbstractContainerMenu menu, int index, ItemStack stack) {
        var snapshot = SERVER.get(menu);
        if (snapshot != null && index >= 0 && index < snapshot.slots().size()) {
            var before = snapshot.slots().set(index, stack.copy());
            if (observedContainer(menu) && !(menu.getSlot(index).container instanceof Inventory)
                    && changedStack(before, stack)) containerChanged.run();
        }
    }

    public static boolean ready(AbstractContainerMenu menu) {
        return SYNC.ready(menu);
    }

    public static List<Integer> slots(AbstractContainerMenu menu, boolean player) {
        List<Integer> result = new ArrayList<>();
        for (int index = 0; index < menu.slots.size(); index++) {
            if ((menu.getSlot(index).container instanceof Inventory) == player) result.add(index);
        }
        return List.copyOf(result);
    }

    public static void click(Minecraft minecraft, AbstractContainerMenu menu, int slot,
            int button, ContainerInput input) {
        click(minecraft, menu, slot, button, input, null);
    }

    private static void click(Minecraft minecraft, AbstractContainerMenu menu, int slot,
            int button, ContainerInput input, Batch batch) {
        requireSession(minecraft, menu);
        int inventoryIndex = inventoryIndex(menu, slot);
        if (inventoryIndex >= 0 && locked(inventoryIndex)
                || input == ContainerInput.SWAP && locked(button)) {
            throw new IllegalStateException("自动搬运不能操作锁定栏位");
        }
        if (slot >= 0 && menu.getSlot(slot).container instanceof Inventory
                && inventoryIndex < 0) {
            throw new IllegalStateException("装备与副手不属于自动搬运来源");
        }
        if (input == ContainerInput.SWAP && (button < 0 || button >= 9)) {
            throw new IllegalStateException("自动换手目标必须为快捷栏");
        }
        if (input == ContainerInput.QUICK_MOVE && inventoryIndex < 0) {
            var stack = menu.getSlot(slot).getItem();
            for (var to : planWithdrawal(menu, minecraft.player.getInventory(), stack,
                    stack.getCount(), WithdrawalPlacement.CARGO)) {
                moveExact(minecraft, menu, slot, to.menuSlot(), to.amount(), batch);
            }
            return;
        }
        if (batch != null) batch.send(slot, button, input);
        else clickForUse(minecraft, menu, slot, button, input);
    }

    /** Consumption may temporarily equip locked food and must restore its original position. */
    public static void clickForUse(Minecraft minecraft, AbstractContainerMenu menu, int slot,
            int button, ContainerInput input) {
        requireSession(minecraft, menu);
        TaskTrace.event("CALL", "game.handleContainerInput", "menu=" + menu.containerId
                + "; state=" + menu.getStateId() + "; slot=" + slot + "; button=" + button
                + "; input=" + input + "; source=" + (slot >= 0 && slot < menu.slots.size()
                        ? MinecraftItemIdentity.key(menu.getSlot(slot).getItem()) + " x"
                                + menu.getSlot(slot).getItem().getCount() + "; stackLimit="
                                + menu.getSlot(slot).getItem().getMaxStackSize() : "outside"),
                0, false);
        try {
            minecraft.gameMode.handleContainerInput(menu.containerId, slot, button, input,
                    minecraft.player);
            TaskTrace.event("RETURN", "game.handleContainerInput", "cursorCount="
                    + menu.getCarried().getCount() + "; state=" + menu.getStateId(), 0, false);
        } catch (RuntimeException failure) {
            TaskTrace.event("ERROR", "game.handleContainerInput",
                    failure.getClass().getSimpleName(), 0, false);
            throw failure;
        }
    }

    private static void moveExact(Minecraft minecraft, AbstractContainerMenu menu,
            int source, int destination, int amount, Batch batch) {
        if (inventoryIndex(menu, source) >= 0 && !movable(menu, source)
                || inventoryIndex(menu, destination) >= 0 && !movable(menu, destination)) {
            throw new IllegalStateException("自动搬运不能操作锁定栏位");
        }
        var from = menu.getSlot(source);
        var to = menu.getSlot(destination);
        ItemStack stack = from.getItem();
        if (!menu.getCarried().isEmpty() || stack.isEmpty() || amount > stack.getCount()
                || !from.mayPickup(minecraft.player) || capacity(to, stack) < amount
                || amount < stack.getCount() && !from.mayPlace(stack)) {
            throw new IllegalStateException("当前槽位不能执行精确搬运");
        }
        var plan = ContainerClickPlan.exact(stack.getCount(), amount);
        for (var step : plan) {
            click(minecraft, menu, step.source() ? source : destination, step.button(),
                    ContainerInput.PICKUP, batch);
        }
    }
}
