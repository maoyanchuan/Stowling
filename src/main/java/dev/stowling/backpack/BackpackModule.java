package dev.stowling.backpack;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.PlayerInventorySnapshot.Stack;
import dev.stowling.automation.PlayerInventorySnapshot.StackLock;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/** Whole-stack protection and inspection of the player's main inventory and hotbar. */
public final class BackpackModule {
    private PlayerInventorySnapshot protection;
    private final Consumer<PlayerInventorySnapshot> save;
    private Map<Integer, Set<String>> sourcesBySlot;
    private Map<Integer, Stack> previousStacks = Map.of();
    private PlayerInventorySnapshot observed;

    public BackpackModule(PlayerInventorySnapshot protection,
            Consumer<PlayerInventorySnapshot> save) {
        this.protection = Objects.requireNonNull(protection);
        this.save = Objects.requireNonNull(save);
        sourcesBySlot = visibleSources(protection);
    }

    public synchronized Set<Integer> lockedSlots() {
        return sourcesBySlot.keySet();
    }

    public synchronized Map<Integer, Set<String>> lockSources() {
        return sourcesBySlot;
    }

    private static Map<Integer, Set<String>> visibleSources(PlayerInventorySnapshot protection) {
        Map<Integer, Set<String>> result = new LinkedHashMap<>();
        protection.stackLocks().forEach((index, lock) -> {
            if (index != PlayerInventorySnapshot.CURSOR) {
                result.put(index, lock.sources());
            }
        });
        return Map.copyOf(result);
    }

    public synchronized void setLocked(Set<Integer> positions, boolean locked, String source) {
        if (observed == null) {
            throw new IllegalStateException("等待完整背包同步后修改锁定");
        }
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("请指定锁定物品的任务或接口");
        }
        if (positions.stream().anyMatch(index -> index < 0 || index >= 36)) {
            throw new IllegalArgumentException("栏位索引必须在 0 到 35 之间");
        }
        Map<Integer, StackLock> updated = new LinkedHashMap<>(protection.stackLocks());
        for (int index : positions) {
            Stack stack = previousStacks.get(index);
            if (stack == null) {
                throw new IllegalArgumentException("请选择一组物品，空格无法锁定");
            }
            if (locked) {
                addLock(updated, index, stack, Set.of(source));
            } else {
                updated.remove(index);
            }
        }
        persist(updated);
    }

    /** Reconcile only complete observations, including stacks in transit on the cursor. */
    public synchronized void restoreLocks(PlayerInventorySnapshot snapshot) {
        if (snapshot.slots().isEmpty()) {
            observed = null;
            return;
        }
        if (snapshot.equals(observed)) {
            return;
        }
        Map<Integer, Stack> current = new LinkedHashMap<>();
        for (var slot : snapshot.slots()) {
            if (slot.count() > 0) {
                String key = snapshot.pickaxeIdentities().getOrDefault(slot.key(),
                        snapshot.persistentKey(slot.key()));
                current.put(slot.index(), new Stack(key, slot.count()));
            }
        }
        if (snapshot.heldByCursor() != null) {
            current.put(PlayerInventorySnapshot.CURSOR, snapshot.heldByCursor());
        }
        Map<Integer, StackLock> locks = new LinkedHashMap<>();
        if (protection.schemaVersion() < 3) {
            for (var slot : snapshot.slots()) {
                if (slot.count() == 0) continue;
                boolean selected = protection.schemaVersion() == 2
                        ? protection.lockedSlots().contains(slot.index())
                        : protection.itemCounts().keySet().stream()
                                .anyMatch(old -> matchesSavedItem(old, slot.key(), snapshot));
                if (selected) addLock(locks, slot.index(), current.get(slot.index()),
                        Set.of("旧配置（来源未知）"));
            }
        } else {
            locks = followStacks(current);
        }
        persist(locks);
        previousStacks = current;
        observed = snapshot;
    }

    private Map<Integer, StackLock> followStacks(Map<Integer, Stack> current) {
        Map<Integer, StackLock> next = new LinkedHashMap<>();
        Map<Integer, StackLock> moving = new java.util.TreeMap<>(protection.stackLocks());
        // Unchanged neighbours are never candidates for a consumed or removed stack.
        Map<Integer, Stack> arrivals = new LinkedHashMap<>(current);
        arrivals.entrySet().removeIf(e -> e.getValue().equals(previousStacks.get(e.getKey())));
        for (var entry : protection.stackLocks().entrySet()) {
            int from = entry.getKey();
            if (entry.getValue().stack().equals(current.get(from))) {
                next.put(from, entry.getValue());
                moving.remove(from);
                arrivals.remove(from);
            }
        }
        // A stack that lost one item stays put even if another full stack arrived elsewhere.
        for (var entry : new LinkedHashMap<>(moving).entrySet()) {
            int from = entry.getKey();
            Stack here = arrivals.get(from);
            Stack old = entry.getValue().stack();
            if (here == null || !here.identity().equals(old.identity())) continue;
            boolean swapped = arrivals.entrySet().stream().anyMatch(candidate ->
                    old.equals(candidate.getValue())
                            && here.equals(previousStacks.get(candidate.getKey())));
            if (!swapped) {
                addLock(next, from, here, entry.getValue().sources());
                arrivals.remove(from);
                moving.remove(from);
            }
        }
        for (var entry : new LinkedHashMap<>(moving).entrySet()) {
            var old = entry.getValue();
            var target = arrivals.entrySet().stream().filter(e -> old.stack().equals(e.getValue()))
                    .findFirst();
            if (target.isPresent()) {
                int index = target.get().getKey();
                next.put(index, old);
                arrivals.remove(index);
                moving.remove(entry.getKey());
            }
        }
        // A merge transfers the lock to the entire receiving stack, including its other sources.
        for (var old : moving.values()) {
            for (var arrival : current.entrySet()) {
                var stack = arrival.getValue();
                if (!stack.identity().equals(old.stack().identity())) continue;
                var before = previousStacks.get(arrival.getKey());
                int priorCount = before != null && before.identity().equals(stack.identity())
                        ? before.count() : 0;
                if (stack.count() - priorCount >= old.stack().count()) {
                    addLock(next, arrival.getKey(), stack, old.sources());
                    break;
                }
            }
        }
        return next;
    }

    private static void addLock(Map<Integer, StackLock> locks, int index, Stack stack,
            Set<String> sources) {
        Set<String> combined = new LinkedHashSet<>(sources);
        if (locks.containsKey(index)) combined.addAll(locks.get(index).sources());
        locks.put(index, new StackLock(stack, combined));
    }

    private boolean matchesSavedItem(String old, String key, PlayerInventorySnapshot snapshot) {
        if (old.equals(key) || old.equals(snapshot.persistentKey(key))) {
            return true;
        }
        String wear = protection.pickaxeIdentities().get(old);
        String currentWear = snapshot.pickaxeIdentities().get(key);
        if (wear != null && wear.equals(currentWear)) {
            return true;
        }
        // Older session keys retained type and category, but no component fingerprint.
        return isSessionKey(old) && snapshot.persistentIdentities().containsKey(key)
                && ItemIdentity.base(old).equals(ItemIdentity.base(key))
                && ItemIdentity.category(old).equals(ItemIdentity.category(key))
                && (wear == null || currentWear != null && isSessionKey(wear));
    }

    private static boolean isSessionKey(String key) {
        return key.startsWith("#s", ItemIdentity.base(key).length());
    }

    private void persist(Map<Integer, StackLock> locks) {
        if (protection.schemaVersion() == 3 && protection.stackLocks().equals(locks)) return;
        var next = PlayerInventorySnapshot.protection(locks);
        save.accept(next);
        protection = next;
        sourcesBySlot = visibleSources(next);
    }

    public synchronized Optional<Contents> inspect(PlayerInventorySnapshot snapshot) {
        if (!snapshot.equals(observed)) {
            dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "backpack.unavailable", "背包快照与当前栏位记录不一致");
            return Optional.empty();
        }
        var view = new Contents(snapshot.slots(), lockedSlots());
        if (dev.stowling.v2.runtime.TaskTrace.active()) {
            dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "backpack.space",
                    "主背包空格=" + view.cargoFreeSlots() + "，快捷栏空格=" + view.hotbarFreeSlots()
                            + "，拾取可用格=" + view.pickupFreeSlots() + "，锁定格=" + lockedSlots()
                            + "，保护物品=" + view.protectedItems());
        }
        return Optional.of(view);
    }

    /** Contents are per box, including when identical boxes share one slot. */
    public record Box(int slot, String key, int count, boolean locked,
            Optional<Map<String, Integer>> contents) {}

    /** The observed slots and their locks at the same point in time. */
    public static final class Contents {
        private static final int HOTBAR_SIZE = 9;
        private static final int CARGO_SIZE = 27;
        private static final int INVENTORY_SIZE = HOTBAR_SIZE + CARGO_SIZE;

        private final List<PlayerInventorySlot> slots;
        private final Set<Integer> locks;

        private Contents(List<PlayerInventorySlot> slots, Set<Integer> locks) {
            this.slots = slots;
            this.locks = locks;
        }

        public Map<String, Integer> unlockedItems() {
            return countItems(false);
        }

        public Map<String, Integer> protectedItems() {
            return countItems(true);
        }

        public List<Box> boxes() {
            return slots.stream().filter(slot -> slot.count() > 0 && ItemIdentity.isBox(slot.key()))
                    .map(slot -> new Box(slot.index(), slot.key(), slot.count(),
                            locks.contains(slot.index()), Optional.ofNullable(slot.boxContents())))
                    .toList();
        }

        /** Limits a caller's item list to the quantities in unlocked slots. */
        public Map<String, Integer> availableFrom(Map<String, Integer> requested) {
            Map<String, Integer> available = new LinkedHashMap<>();
            unlockedItems().forEach((key, count) -> {
                int amount = Math.min(count, requested.getOrDefault(key, 0));
                if (amount > 0) {
                    available.put(key, amount);
                }
            });
            return Map.copyOf(available);
        }

        private Map<String, Integer> countItems(boolean locked) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (var slot : slots) {
                if (slot.count() > 0 && locks.contains(slot.index()) == locked) {
                    counts.merge(slot.key(), slot.count(), Math::addExact);
                }
            }
            return Map.copyOf(counts);
        }

        public int freeSlots() {
            return freeSlots(0, INVENTORY_SIZE);
        }

        public int cargoFreeSlots() {
            return freeSlots(HOTBAR_SIZE, INVENTORY_SIZE);
        }

        public int hotbarFreeSlots() {
            return freeSlots(0, HOTBAR_SIZE);
        }

        private int freeSlots(int start, int end) {
            return (int) slots.stream()
                    .filter(slot -> slot.index() >= start && slot.index() < end)
                    .filter(slot -> slot.count() == 0 && !locks.contains(slot.index())).count();
        }

        /** Ground items may land in either region, so every unlocked stack uses one cargo slot. */
        public int pickupFreeSlots() {
            int unlockedOccupiedSlots = (int) slots.stream()
                    .filter(slot -> slot.count() > 0 && !locks.contains(slot.index())).count();
            return Math.max(0, Math.min(freeSlots(), CARGO_SIZE - unlockedOccupiedSlots));
        }

        public int remainingCapacity(String itemKey, int maxStackSize) {
            return remainingCapacity(itemKey, maxStackSize, freeSlots(), 0, "全背包");
        }

        public int cargoRemainingCapacity(String itemKey, int maxStackSize) {
            return remainingCapacity(itemKey, maxStackSize, cargoFreeSlots(), HOTBAR_SIZE, "主背包");
        }

        public int pickupRemainingCapacity(String itemKey, int maxStackSize) {
            return remainingCapacity(itemKey, maxStackSize, pickupFreeSlots(), 0, "地面拾取");
        }

        private int remainingCapacity(String itemKey, int maxStackSize, int emptySlots,
                int firstStackSlot, String purpose) {
            if (itemKey == null || itemKey.isBlank() || maxStackSize <= 0) {
                throw new IllegalArgumentException("请提供物品的完整标识和每组上限");
            }
            int capacity = Math.multiplyExact(emptySlots, maxStackSize);
            for (var slot : slots) {
                if (slot.index() >= firstStackSlot && slot.count() > 0 && slot.key().equals(itemKey)
                        && !locks.contains(slot.index())) {
                    int limit = Math.min(slot.maxCount(), maxStackSize);
                    capacity = Math.addExact(capacity, Math.max(0, limit - slot.count()));
                }
            }
            if (capacity < maxStackSize && dev.stowling.v2.runtime.TaskTrace.active()) {
                dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "backpack.capacity",
                        purpose + "不足一组，物品=" + itemKey + "，还能装=" + capacity + "，每组=" + maxStackSize
                                + "，可用空格=" + emptySlots + "，锁定格=" + locks);
            }
            return capacity;
        }
    }
}
