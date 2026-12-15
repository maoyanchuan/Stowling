package dev.stowling.client.automation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.ItemStack;

/** PICKUP waits for full contents. A stonecutter button can also be answered by a result-slot packet. */
public final class WorkstationSyncObserver {
    private static final Map<AbstractContainerMenu, WorkstationSyncObserver> MENUS = new WeakHashMap<>();
    record Snapshot(List<ItemStack> slots, ItemStack cursor) {}

    Snapshot latest;
    // A full menu reply may overwrite the separate crafting preview. Diagnostic only.
    ItemStack lastPreviewPacket;
    Consumer<Snapshot> nextFull;
    Consumer<Snapshot> nextResult;

    private WorkstationSyncObserver() {}

    static WorkstationSyncObserver forMenu(AbstractContainerMenu menu) {
        return MENUS.computeIfAbsent(menu, ignored -> new WorkstationSyncObserver());
    }

    // Each stale-state click produces one ordered full reply. Slot deltas never drain the batch.
    void awaitFullBatch(int clicks, BiConsumer<Snapshot, Boolean> listener) {
        nextFull = new Consumer<>() {
            int remaining = clicks;

            @Override
            public void accept(Snapshot snapshot) {
                boolean last = --remaining == 0;
                if (!last) nextFull = this;
                listener.accept(snapshot, last);
            }
        };
    }

    public static void contents(AbstractContainerMenu menu, List<ItemStack> slots, ItemStack cursor) {
        if (!(menu instanceof CraftingMenu || menu instanceof StonecutterMenu)) return;
        var observer = forMenu(menu);
        observer.latest = new Snapshot(slots.stream().map(ItemStack::copy).toList(), cursor.copy());
        var listener = observer.nextFull;
        if (listener != null) {
            observer.nextFull = null;
            listener.accept(observer.latest);
        } else observer.resultUpdated();
    }

    public static void slot(AbstractContainerMenu menu, int slot, ItemStack item) {
        var observer = MENUS.get(menu);
        if (observer == null || observer.latest == null) return;
        var slots = new ArrayList<>(observer.latest.slots());
        var previous = slots.set(slot, item.copy());
        if (menu instanceof CraftingMenu table && slot == table.getResultSlot().index) {
            observer.lastPreviewPacket = slots.get(slot);
        }
        observer.latest = new Snapshot(List.copyOf(slots), observer.latest.cursor());
        if (menu instanceof StonecutterMenu && (slot == StonecutterMenu.RESULT_SLOT
                || slot == StonecutterMenu.INPUT_SLOT && !ItemStack.matches(previous, item))) observer.resultUpdated();
    }

    private void resultUpdated() {
        var listener = nextResult;
        nextResult = null;
        if (listener != null) listener.accept(latest);
    }

    public static void cursor(AbstractContainerMenu menu, ItemStack item) {
        var observer = MENUS.get(menu);
        if (observer != null && observer.latest != null) {
            var previous = observer.latest.cursor();
            observer.latest = new Snapshot(observer.latest.slots(), item.copy());
            if (menu instanceof StonecutterMenu && !ItemStack.matches(previous, item)) observer.resultUpdated();
        }
    }
}
