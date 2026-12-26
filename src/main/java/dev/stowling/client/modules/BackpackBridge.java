package dev.stowling.client.modules;

import com.stowling.modules.inventory.InventoryController;
import com.stowling.modules.inventory.InventoryResult;
import com.stowling.modules.inventory.InventorySlot;
import com.stowling.modules.shulker.ShulkerController;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.client.automation.AutoEatFoodCatalog;
import dev.stowling.v2.config.V2RevisionConflictException;
import dev.stowling.v2.control.PlayerInventoryResponse;
import dev.stowling.v2.control.SyncVersionTracker;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;

public final class BackpackBridge {
    private static final String LOCK_SOURCE_PLAYER = "玩家锁定";
    private static final String LOCK_SOURCE_AUTO_EAT = "玩家锁定（允许自动进食）";
    private static final String LOCK_SOURCE_SHULKER = "玩家锁定（允许挖潜影盒）";
    private final Minecraft minecraft;
    private final InventoryController inventory;
    private final BooleanSupplier busy;
    private final SyncVersionTracker versions;
    private final BackpackLockStore lockStore;
    private Object restoredSession;
    private String lastSignature = "";
    private long revisionCounter;
    private String currentRevision = "";

    public BackpackBridge(Minecraft minecraft, InventoryController inventory,
            BooleanSupplier busy, SyncVersionTracker versions, BackpackLockStore lockStore) {
        this.minecraft = Objects.requireNonNull(minecraft, "minecraft");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.busy = Objects.requireNonNull(busy, "busy");
        this.versions = Objects.requireNonNull(versions, "versions");
        this.lockStore = lockStore;
    }

    public void tick() {
        restoreSavedLocksIfNeeded();
        String signature = computeSignature();
        if (!signature.equals(lastSignature)) {
            lastSignature = signature;
            revisionCounter++;
            currentRevision = "inv-" + revisionCounter;
            versions.changed(SyncVersionTracker.Domain.BACKPACK);
        }
    }

    public void recordAutoLock(int slotIndex, String itemId, Set<String> actors) {
        if (lockStore == null || minecraft.player == null) {
            return;
        }
        lockStore.saveSlot(minecraft.player.getUUID().toString(), slotIndex, itemId, actors);
    }

    private void restoreSavedLocksIfNeeded() {
        if (minecraft.level == null || minecraft.player == null) {
            restoredSession = null;
            return;
        }
        Object session = minecraft.getConnection();
        if (session == null || session == restoredSession) {
            return;
        }
        restoredSession = session;
        if (lockStore == null) {
            return;
        }
        String playerId = minecraft.player.getUUID().toString();
        Map<Integer, BackpackLockStore.SavedLock> saved = lockStore.locksFor(playerId);
        if (saved.isEmpty()) {
            return;
        }
        for (var entry : saved.entrySet()) {
            int index = entry.getKey();
            if (index < 0 || index >= InventoryController.SIZE) {
                continue;
            }
            InventorySlot current = inventory.slot(index);
            if (current.isEmpty() || !entry.getValue().itemId().equals(current.itemId())) {
                continue;
            }
            Set<String> actors = entry.getValue().allowedActors();
            ItemStack live = minecraft.player.getInventory().getItem(index);
            if (actors.isEmpty()) {
                actors = defaultActorsFor(live);
                if (!actors.isEmpty()) {
                    lockStore.saveSlot(playerId, index, entry.getValue().itemId(), actors);
                }
            }
            inventory.lock(index, current.revision(), actors);
        }
    }

    public PlayerInventoryResponse snapshot() {
        return onClientThread(this::readSnapshot);
    }

    public PlayerInventoryResponse setLocked(String revision, int slotIndex, boolean locked) {
        return onClientThread(() -> updateLock(revision, slotIndex, locked));
    }

    private PlayerInventoryResponse readSnapshot() {
        if (minecraft.level == null || minecraft.player == null) {
            return unavailable();
        }
        String signature = computeSignature();
        if (!signature.equals(lastSignature) || currentRevision.isEmpty()) {
            lastSignature = signature;
            revisionCounter++;
            currentRevision = "inv-" + revisionCounter;
        }
        List<InventorySlot> moduleSlots = inventory.slots();
        var playerInventory = minecraft.player.getInventory();
        var slots = new ArrayList<PlayerInventorySlot>(InventoryController.SIZE);
        var lockedSlots = new LinkedHashSet<Integer>();
        var lockSources = new LinkedHashMap<Integer, Set<String>>();
        var items = new LinkedHashMap<String, ItemAggregate>();

        for (InventorySlot slot : moduleSlots) {
            int index = slot.index();
            ItemStack live = playerInventory.getItem(index);
            if (slot.isEmpty() || live.isEmpty()) {
                slots.add(PlayerInventorySlot.empty(index));
                continue;
            }
            String itemId = slot.itemId();
            if (itemId == null || itemId.isBlank()) {
                itemId = BuiltInRegistries.ITEM.getKey(live.getItem()).toString();
            }
            String name = live.getHoverName().getString();
            int maxDurability = live.isDamageableItem() ? live.getMaxDamage() : 0;
            int remainingDurability = live.isDamageableItem()
                    ? Math.max(0, live.getMaxDamage() - live.getDamageValue()) : 0;
            Map<String, Integer> boxContents = readBoxContents(itemId, live);
            var tooltip = new ArrayList<String>();
            tooltip.add(name);
            slots.add(new PlayerInventorySlot(index, itemId, itemId, live.getCount(),
                    live.getMaxStackSize(), tooltip, remainingDurability, maxDurability,
                    boxContents));

            ItemAggregate aggregate = items.computeIfAbsent(itemId,
                    key -> new ItemAggregate(key, key, name));
            aggregate.count += live.getCount();
            if (slot.locked()) {
                lockedSlots.add(index);
                aggregate.protectedCount += live.getCount();
                lockSources.put(index, lockSourcesFor(slot.allowedActors()));
            }
        }
        var responseItems = items.values().stream()
                .map(value -> new PlayerInventoryResponse.Item(value.key, value.itemId,
                        value.name, value.count, value.protectedCount, 0, 0))
                .toList();
        return new PlayerInventoryResponse(currentRevision, true, busy.getAsBoolean(), false,
                responseItems, slots, lockedSlots, lockSources);
    }

    private PlayerInventoryResponse updateLock(String revision, int slotIndex, boolean locked) {
        if (minecraft.level == null || minecraft.player == null) {
            throw new IllegalStateException("请先进入游戏世界后再调整背包锁定");
        }
        if (busy.getAsBoolean()) {
            throw new IllegalStateException("请等待任务和收尾结束后调整物品锁定");
        }
        if (slotIndex < 0 || slotIndex >= InventoryController.SIZE) {
            throw new IllegalArgumentException("请选择有效的背包栏位");
        }
        String signature = computeSignature();
        if (!signature.equals(lastSignature) || currentRevision.isEmpty()) {
            lastSignature = signature;
            revisionCounter++;
            currentRevision = "inv-" + revisionCounter;
        }
        if (revision == null || revision.isBlank() || !revision.equals(currentRevision)) {
            throw new V2RevisionConflictException();
        }
        InventorySlot slot = inventory.slot(slotIndex);
        if (slot.isEmpty()) {
            throw new IllegalArgumentException("请选择一组物品");
        }
        ItemStack live = minecraft.player.getInventory().getItem(slotIndex);
        Set<String> actors = locked ? defaultActorsFor(live) : Set.of();
        InventoryResult result;
        if (locked) {
            result = inventory.lock(slotIndex, slot.revision(), actors);
        } else {
            result = inventory.unlock(slotIndex, slot.revision());
        }
        if (result == InventoryResult.STALE_REVISION) {
            throw new V2RevisionConflictException();
        }
        if (result != InventoryResult.SUCCESS) {
            throw new IllegalStateException("调整物品锁定失败：" + result);
        }
        if (lockStore != null) {
            String playerId = minecraft.player.getUUID().toString();
            if (locked) {
                String itemId = BuiltInRegistries.ITEM.getKey(live.getItem()).toString();
                lockStore.saveSlot(playerId, slotIndex, itemId, actors);
            } else {
                lockStore.removeSlot(playerId, slotIndex);
            }
        }
        lastSignature = computeSignature();
        revisionCounter++;
        currentRevision = "inv-" + revisionCounter;
        versions.changed(SyncVersionTracker.Domain.BACKPACK);
        return readSnapshot();
    }

    private String computeSignature() {
        if (minecraft.level == null || minecraft.player == null) {
            return "offline";
        }
        var builder = new StringBuilder(256);
        builder.append(busy.getAsBoolean() ? '1' : '0');
        var slots = inventory.slots();
        for (InventorySlot slot : slots) {
            builder.append('|').append(slot.index()).append(':')
                    .append(slot.itemId() == null ? "" : slot.itemId()).append(':')
                    .append(slot.count()).append(':')
                    .append(slot.remainingDurability()).append(':')
                    .append(slot.locked() ? 'L' : 'U').append(':')
                    .append(slot.allowedActors().size());
        }
        return builder.toString();
    }

    private static Map<String, Integer> readBoxContents(String itemId, ItemStack stack) {
        if (!ItemIdentity.isBox(itemId)) {
            return null;
        }
        if (stack.has(DataComponents.CONTAINER_LOOT)) {
            return null;
        }
        var contents = new LinkedHashMap<String, Integer>();
        var data = stack.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
        for (var entry : data.nonEmptyItems()) {
            ItemStack inner = entry.create();
            String innerId = BuiltInRegistries.ITEM.getKey(inner.getItem()).toString();
            contents.merge(innerId, inner.getCount(), Integer::sum);
        }
        return contents;
    }

    private <T> T onClientThread(Supplier<T> supplier) {
        if (minecraft.isSameThread()) {
            return supplier.get();
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        minecraft.execute(() -> {
            try {
                future.complete(supplier.get());
            } catch (Throwable failure) {
                future.completeExceptionally(failure);
            }
        });
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("读取背包状态被中断", interrupted);
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("读取背包状态超时，请重试", timeout);
        } catch (ExecutionException execution) {
            Throwable cause = execution.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("读取背包状态失败", cause);
        }
    }

    static Set<String> defaultActorsFor(ItemStack live) {
        if (live == null || live.isEmpty()) {
            return Set.of();
        }
        var actors = new LinkedHashSet<String>();
        if (AutoEatFoodCatalog.edible(live)) {
            actors.add(AutoEatSchedulerTask.ACTOR);
        }
        if (isPickaxe(live)) {
            actors.add(ShulkerController.ACTOR);
        }
        return actors.isEmpty() ? Set.of() : Set.copyOf(actors);
    }

    static boolean isPickaxe(ItemStack live) {
        if (live == null || live.isEmpty()) {
            return false;
        }
        if (live.is(ItemTags.PICKAXES)) {
            return true;
        }
        String path = BuiltInRegistries.ITEM.getKey(live.getItem()).getPath();
        return path.endsWith("_pickaxe");
    }

    static Set<String> lockSourcesFor(Set<String> allowedActors) {
        if (allowedActors == null || allowedActors.isEmpty()) {
            return Set.of(LOCK_SOURCE_PLAYER);
        }
        var sources = new LinkedHashSet<String>();
        if (allowedActors.contains(AutoEatSchedulerTask.ACTOR)) {
            sources.add(LOCK_SOURCE_AUTO_EAT);
        }
        if (allowedActors.contains(ShulkerController.ACTOR)) {
            sources.add(LOCK_SOURCE_SHULKER);
        }
        return sources.isEmpty() ? Set.of(LOCK_SOURCE_PLAYER) : Set.copyOf(sources);
    }

    private static PlayerInventoryResponse unavailable() {
        return new PlayerInventoryResponse("", false, false, false,
                List.of(), List.of(), Set.of(), Map.of());
    }

    private static final class ItemAggregate {
        private final String key;
        private final String itemId;
        private final String name;
        private int count;
        private int protectedCount;

        private ItemAggregate(String key, String itemId, String name) {
            this.key = key;
            this.itemId = itemId;
            this.name = name;
        }
    }
}
