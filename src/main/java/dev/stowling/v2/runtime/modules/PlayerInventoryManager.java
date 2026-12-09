package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.PlayerInventoryDelta;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.backpack.BackpackModule;
import dev.stowling.v2.control.PlayerInventoryResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

public final class PlayerInventoryManager {
    @FunctionalInterface
    public interface Source {
        Optional<PlayerInventorySnapshot> snapshot();
    }

    private final Source source;
    private Optional<PlayerInventorySnapshot> previous = Optional.empty();
    private final Map<UUID, PlayerInventoryAccount> accounts = new LinkedHashMap<>();
    // Confirmed inputs belong to a collection point even between runs of its task.
    private final Map<UUID, PlayerInventoryAccount> inputs = new LinkedHashMap<>();
    private final CollectionPickupReceipts receipts;
    private Set<UUID> collectionTasks = Set.of();
    private BackpackModule backpack = new BackpackModule(
            PlayerInventorySnapshot.protection(Map.of()), snapshot -> {});
    private PlayerInventorySnapshot protectedInventory;
    private final Set<UUID> abandonedAccounts = new LinkedHashSet<>();
    private final Map<String, Integer> classificationItems = new LinkedHashMap<>();
    private long revision;
    private Runnable changed = () -> {};

    public synchronized void onChange(Runnable listener) {
        changed = listener;
        accounts.values().forEach(account -> account.onManagedChange(listener));
    }

    private void inventoryChanged() {
        revision++;
        changed.run();
    }
    private boolean available;
    private final java.time.Clock clock;
    private PlayerInventoryAccount lateCollection;
    private java.time.Instant lateCollectionUntil;

    public PlayerInventoryManager(Source source) {
        this(source, java.time.Clock.systemUTC());
    }

    PlayerInventoryManager(Source source, java.time.Clock clock) {
        this.source = Objects.requireNonNull(source, "source");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.receipts = new CollectionPickupReceipts(clock);
    }

    public synchronized void configureProtection(PlayerInventorySnapshot saved,
            Consumer<PlayerInventorySnapshot> save) {
        backpack = new BackpackModule(saved, save);
    }

    public synchronized Optional<Observation> observe() {
        Optional<PlayerInventorySnapshot> observed = source.snapshot();
        if (observed.isEmpty()) {
            dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "inventory.observe",
                    "available=false");
            if (available) {
                clearCollectionInputs();
                inventoryChanged();
            }
            available = false;
            return Optional.empty();
        }
        boolean becameAvailable = !available;
        if (becameAvailable) revision++;
        available = true;
        PlayerInventorySnapshot current = observed.orElseThrow();
        boolean snapshotChanged = !previous.equals(observed);
        if (snapshotChanged) revision++;
        if (becameAvailable || snapshotChanged) changed.run();
        backpack.restoreLocks(current);
        if (!current.slots().isEmpty()) {
            protectedInventory = lockedSnapshot(current);
        } else if (protectedInventory == null) {
            initialize(new PlayerInventorySnapshot(Map.of()));
        }
        boolean baseline = previous.isEmpty();
        PlayerInventoryDelta delta = previous
                .map(prior -> PlayerInventoryDelta.between(prior, current))
                .orElseGet(() -> new PlayerInventoryDelta(Map.of(), Map.of()));
        previous = Optional.of(current);
        settlePickupReceipts();
        dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "inventory.observe",
                "available=true; actual=" + current.itemCounts() + "; added=" + delta.added()
                        + "; removed=" + delta.removed() + "; expected="
                        + expectedInventory().orElseThrow().itemCounts());
        return Optional.of(new Observation(baseline, current, delta));
    }

    public synchronized void reset() {
        boolean hadInventory = previous.isPresent() || !accounts.isEmpty() || !classificationItems.isEmpty();
        lateCollection = null;
        lateCollectionUntil = null;
        previous = Optional.empty();
        protectedInventory = null;
        accounts.clear();
        clearCollectionInputs();
        abandonedAccounts.clear();
        classificationItems.clear();
        available = false;
        revision++;
        if (hadInventory) changed.run();
    }

    /** Records a ground pickup at an enabled collection point. */
    public synchronized void recordPickup(UUID collectionTask, String key, int count) {
        if (count <= 0) throw new IllegalArgumentException("pickup count must be positive");
        if (!collectionTasks.contains(collectionTask)) return;
        if (previous.isEmpty() && observe().isEmpty()) return;
        receipts.receive(collectionTask, key, count);
    }

    public synchronized boolean hasCollectedInput(UUID task) {
        PlayerInventoryAccount input = inputs.get(task);
        return input != null && !input.managedItems().isEmpty();
    }

    synchronized int pendingPickupCount(PlayerInventoryAccount account) {
        return receipts.pendingCount(account.collectionTask());
    }

    public synchronized void retainCollectionTasks(Set<UUID> enabled) {
        collectionTasks = Set.copyOf(enabled);
        receipts.retain(enabled);
        inputs.entrySet().removeIf(entry -> {
            if (enabled.contains(entry.getKey())) return false;
            PlayerInventoryAccount input = entry.getValue();
            if (available) {
                reconcileMissingItems(input);
                input.managedItems().forEach((key, count) ->
                        classificationItems.merge(key, count, Math::addExact));
            }
            accounts.remove(input.ownerId());
            inventoryChanged();
            return true;
        });
    }

    private void clearCollectionInputs() {
        inputs.values().forEach(input -> accounts.remove(input.ownerId()));
        inputs.clear();
        receipts.retain(Set.of());
    }

    private void settlePickupReceipts() {
        if (!receipts.hasPending()) return;
        var delta = PlayerInventoryDelta.between(expectedInventory().orElseThrow(),
                previous.orElseThrow());
        receipts.settle(delta, classificationItems, (collectionTask, key, count) -> {
            inputFor(collectionTask).recordManagedAcquired(key, count);
            inventoryChanged();
        });
    }

    private PlayerInventoryAccount inputFor(UUID task) {
        return inputs.computeIfAbsent(task, ignored -> account(UUID.randomUUID()));
    }

    public synchronized Set<Integer> lockedSlots() {
        return available && previous.isPresent() && !previous.get().slots().isEmpty()
                ? backpack.lockedSlots() : Set.of();
    }

    /** Reads the last synchronized slots without acquiring items or changing ownership. */
    public synchronized Optional<BackpackModule.Contents> backpackContents() {
        return available ? previous.flatMap(backpack::inspect) : Optional.empty();
    }

    public synchronized Map<String, Integer> unlockedItems() {
        return backpackContents().map(BackpackModule.Contents::unlockedItems).orElse(Map.of());
    }

    private PlayerInventorySnapshot lockedSnapshot(PlayerInventorySnapshot observed) {
        var contents = backpack.inspect(observed).orElseThrow();
        return protectedSnapshot(contents.protectedItems(), observed);
    }

    private PlayerInventorySnapshot protectedSnapshot(Map<String, Integer> items,
            PlayerInventorySnapshot observed) {
        Map<String, String> previousIdentities = protectedInventory == null
                ? Map.of() : protectedInventory.pickaxeIdentities();
        Map<String, String> previousPersistent = protectedInventory == null
                ? Map.of() : protectedInventory.persistentIdentities();
        Map<String, String> pickaxes = new LinkedHashMap<>();
        Map<String, String> persistent = new LinkedHashMap<>();
        for (String key : items.keySet()) {
            String identity = observed.pickaxeIdentities().getOrDefault(key,
                    previousIdentities.get(key));
            if (identity != null) pickaxes.put(key, identity);
            String stableKey = observed.persistentIdentities().getOrDefault(key,
                    previousPersistent.get(key));
            if (stableKey != null) persistent.put(key, stableKey);
        }
        return new PlayerInventorySnapshot(items, pickaxes, persistent);
    }

    synchronized void initialize(PlayerInventorySnapshot baseline) {
        if (protectedInventory == null) {
            protectedInventory = Objects.requireNonNull(baseline, "baseline");
        }
    }

    private void updateProtection(PlayerInventorySnapshot next) {
        protectedInventory = previous.filter(snapshot -> snapshot.slots().size() == 36)
                .map(this::lockedSnapshot).orElse(next);
    }

    public synchronized PlayerInventoryAccount account(UUID ownerId) {
        abandonedAccounts.remove(ownerId);
        return accounts.computeIfAbsent(ownerId, id -> {
            var account = new PlayerInventoryAccount(id);
            account.onManagedChange(changed);
            return account;
        });
    }

    public synchronized void register(PlayerInventoryAccount account) {
        if (lateCollection == account) lateCollection = null;
        PlayerInventoryAccount existing = accounts.putIfAbsent(account.ownerId(), account);
        if (existing != null && existing != account) {
            throw new IllegalArgumentException("inventory account already exists");
        }
        if (existing == null) {
            account.onManagedChange(changed);
            if (!account.managedItems().isEmpty()) changed.run();
        }
        abandonedAccounts.remove(account.ownerId());
    }

    public synchronized Set<String> protectedItemKeys() {
        return protectedInventory == null ? Set.of() : protectedInventory.itemCounts().keySet();
    }

    public synchronized Map<String, Integer> protectedItemCounts() {
        return protectedInventory == null ? Map.of() : protectedInventory.itemCounts();
    }

    public synchronized Set<String> availableProtectedFoodKeys(String itemId) {
        if (!available || protectedInventory == null) {
            return Set.of();
        }
        return protectedInventory.itemCounts().keySet().stream()
                .filter(key -> itemId.equals(ItemIdentity.base(key)))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    synchronized void reserveAcquiredFood(Set<Integer> acquiredSlots) {
        if (acquiredSlots.isEmpty()) return;
        var current = observe().orElseThrow(() -> new IllegalStateException("等待完整背包同步后锁定补给"));
        var before = backpack.lockSources();
        backpack.setLocked(acquiredSlots, true, "取食补给接口");
        protectedInventory = lockedSnapshot(current.snapshot());
        revision++;
        if (!before.equals(backpack.lockSources())) changed.run();
    }

    synchronized void consumeProtectedFood(String key, int count) {
        observe();
    }

    public synchronized Optional<PlayerInventorySnapshot> expectedInventory() {
        if (protectedInventory == null) {
            return Optional.empty();
        }
        Map<String, Integer> expected = new LinkedHashMap<>(protectedInventory.itemCounts());
        classificationItems.forEach((itemId, count) -> expected.merge(itemId, count, Math::addExact));
        for (PlayerInventoryAccount account : accounts.values()) {
            account.managedItems().forEach((itemId, count) ->
                    expected.merge(itemId, count, Math::addExact)
            );
        }
        return Optional.of(new PlayerInventorySnapshot(expected));
    }

    public synchronized Map<String, Integer> unassignedItems() {
        if (previous.isEmpty() || expectedInventory().isEmpty()) {
            return Map.of();
        }
        return PlayerInventoryDelta.between(
                expectedInventory().orElseThrow(), previous.orElseThrow()
        ).added();
    }

    /** Claims collection gains, abandoned receipts, and items queued for classification. */
    public synchronized int claimUnexpected(
            PlayerInventoryAccount account,
            Set<String> itemFilter
    ) {
        register(account);
        int claimed = claimCollectionItems(account, itemFilter);
        reconcileUnassignedItems();
        for (UUID owner : Set.copyOf(abandonedAccounts)) {
            PlayerInventoryAccount abandoned = accounts.get(owner);
            claimed += transferToCollection(abandoned, account, itemFilter);
            if (abandoned.managedItems().isEmpty()) {
                abandonedAccounts.remove(owner);
                accounts.remove(owner);
            }
        }
        if (account.acceptsClassification()) {
            for (Map.Entry<String, Integer> entry : Map.copyOf(classificationItems).entrySet()) {
                if (TaskModuleSupport.itemMatches(entry.getKey(), itemFilter)) {
                    account.recordCollected(entry.getKey(), entry.getValue());
                    classificationItems.remove(entry.getKey());
                    receipts.forgetQueuedGain(entry.getKey());
                    claimed = Math.addExact(claimed, entry.getValue());
                }
            }
        }
        if (claimed > 0) inventoryChanged();
        return claimed;
    }

    /** Collection tasks own unprotected gains within their filter, even between entity scans. */
    public synchronized int claimCollectionItems(
            PlayerInventoryAccount account,
            Set<String> itemFilter
    ) {
        if (account.collectionTask() != null) {
            PlayerInventoryAccount input = inputs.get(account.collectionTask());
            if (input == null) return 0;
            reconcileMissingItems(input);
            int claimed = transferToCollection(input, account, itemFilter);
            if (input.managedItems().isEmpty()) {
                accounts.remove(input.ownerId());
                inputs.remove(account.collectionTask());
            }
            if (claimed > 0) {
                inventoryChanged();
                dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "inventory.claim",
                        "来源=收集点拾取回执；认领=" + claimed);
            }
            return claimed;
        }
        return claimUnassigned(account, key -> account.acceptsCollectionItem(key)
                && TaskModuleSupport.itemMatches(key, itemFilter));
    }

    /** Borrows at most one requested stack from this warehouse's input to recover its placed box. */
    public synchronized int claimRecoveryInput(PlayerInventoryAccount account, String key,
            int stackCount) {
        register(account);
        PlayerInventoryAccount input = inputs.get(account.recoveryInputTask());
        if (input == null) return 0;
        reconcileMissingItems(input);
        int needed = Math.max(0, stackCount - account.managedItems().getOrDefault(key, 0));
        if (needed == 0 || input.managedItems().getOrDefault(key, 0) < needed) return 0;
        int claimed = needed;
        account.recordWithdrawn(key, claimed);
        input.confirmDeposit("managed", Map.of(key, claimed), Map.of());
        if (input.managedItems().isEmpty()) {
            accounts.remove(input.ownerId());
            inputs.remove(account.recoveryInputTask());
        }
        inventoryChanged();
        return claimed;
    }

    private static int transferToCollection(PlayerInventoryAccount from, PlayerInventoryAccount to,
            Set<String> filter) {
        int claimed = 0;
        for (var entry : from.managedItems().entrySet()) {
            if (!TaskModuleSupport.itemMatches(entry.getKey(), filter)) continue;
            int count = entry.getValue();
            to.recordCollected(entry.getKey(), count);
            from.confirmDeposit("managed", Map.of(entry.getKey(), count), Map.of());
            claimed += count;
        }
        return claimed;
    }

    /** Used after in-flight operations finish, when cleanup must store all unprotected items. */
    public synchronized int claimUnprotectedItems(PlayerInventoryAccount account) {
        if (account.collectionTask() != null) return claimCollectionItems(account, Set.of());
        return claimUnassigned(account, key -> true);
    }

    /** Pickup unloading owns every physically present unprotected item at a settled boundary. */
    synchronized int claimAllUnprotectedForCollection(PlayerInventoryAccount account) {
        register(account);
        reconcileMissingItems(account);
        int claimed = claimCollectionItems(account, Set.of());
        reconcileUnassignedItems();
        for (var entry : Map.copyOf(classificationItems).entrySet()) {
            account.recordCollected(entry.getKey(), entry.getValue());
            classificationItems.remove(entry.getKey());
            receipts.claimQueuedGain(entry.getKey(), entry.getValue());
            claimed = Math.addExact(claimed, entry.getValue());
        }
        Map<String, Integer> available = new LinkedHashMap<>();
        previous.orElseThrow().itemCounts().forEach((key, count) -> available.put(key,
                Math.max(0, count - protectedInventory.count(key)
                        - account.managedItems().getOrDefault(key, 0))));
        for (PlayerInventoryAccount other : List.copyOf(accounts.values())) {
            if (other == account) continue;
            for (var entry : other.managedItems().entrySet()) {
                String key = entry.getKey();
                int count = Math.min(entry.getValue(), available.getOrDefault(key, 0));
                if (count <= 0) continue;
                other.confirmDeposit("managed", Map.of(key, count), Map.of());
                account.recordCollected(key, count);
                available.put(key, available.get(key) - count);
                claimed = Math.addExact(claimed, count);
            }
        }
        inputs.entrySet().removeIf(entry -> {
            PlayerInventoryAccount input = entry.getValue();
            if (!input.managedItems().isEmpty()) return false;
            accounts.remove(input.ownerId(), input);
            return true;
        });
        for (UUID owner : Set.copyOf(abandonedAccounts)) {
            PlayerInventoryAccount abandoned = accounts.get(owner);
            if (abandoned != null && !abandoned.managedItems().isEmpty()) continue;
            abandonedAccounts.remove(owner);
            if (abandoned != null) accounts.remove(owner, abandoned);
        }
        if (claimed > 0) inventoryChanged();
        return claimed;
    }

    public synchronized void claimForCleanup(PlayerInventoryAccount account) {
        if (account.collectionTask() == null) claimUnprotectedItems(account);
        claimUnexpected(account, Set.of());
    }

    private int claimUnassigned(PlayerInventoryAccount account,
            java.util.function.Predicate<String> accepts) {
        register(account);
        int claimed = 0;
        for (Map.Entry<String, Integer> entry : unassignedItems().entrySet()) {
            if (accepts.test(entry.getKey())) {
                account.recordCollected(entry.getKey(), entry.getValue());
                claimed = Math.addExact(claimed, entry.getValue());
            }
        }
        if (claimed > 0) inventoryChanged();
        dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "inventory.claim",
                "claimed=" + claimed + "; managed=" + account.managedItems());
        return claimed;
    }

    /** Called while idle or after all in-flight transfers and pickups have been accounted for. */
    public synchronized void reconcileUnassignedItems() {
        if (!available || previous.isEmpty()) return;
        captureLateCollectionPickups();
        Map<String, Integer> managed = managedCounts();
        Map<String, Integer> protectedItems = new LinkedHashMap<>();
        Map<String, Integer> queuedItems = new LinkedHashMap<>();
        Map<String, Integer> actual = previous.orElseThrow().itemCounts();
        Map<String, Integer> before = protectedInventory == null
                ? Map.of() : protectedInventory.itemCounts();
        Set<String> keys = new LinkedHashSet<>(actual.keySet());
        keys.addAll(before.keySet());
        keys.addAll(classificationItems.keySet());
        for (String key : keys) {
            int count = actual.getOrDefault(key, 0);
            int owned = managed.getOrDefault(key, 0);
            // Never use protected stock to hide a missing confirmed task receipt.
            int reserved = Math.min(count, before.getOrDefault(key, 0));
            int queued = Math.max(0, count - owned - reserved);
            if (queued > 0) queuedItems.put(key, queued);
            if (reserved > 0) protectedItems.put(key, reserved);
        }
        PlayerInventorySnapshot next = protectedSnapshot(protectedItems, previous.orElseThrow());
        boolean changed = !next.equals(protectedInventory)
                || !queuedItems.equals(classificationItems);
        updateProtection(next);
        if (!collectionTasks.isEmpty()) {
            Instant now = clock.instant();
            receipts.expireQueuedGains(now);
            for (String key : keys) {
                int change = queuedItems.getOrDefault(key, 0)
                        - classificationItems.getOrDefault(key, 0);
                receipts.automaticQueueChange(key, change, now);
            }
        }
        classificationItems.clear();
        classificationItems.putAll(queuedItems);
        if (changed) inventoryChanged();
    }

    /** Preserve late arrivals of recently collected identities before queuing the remainder. */
    private void captureLateCollectionPickups() {
        if (lateCollection == null) return;
        if (clock.instant().isAfter(lateCollectionUntil)) {
            lateCollection = null;
            return;
        }
        Set<String> identities = lateCollection.collectedItemIds();
        for (Map.Entry<String, Integer> entry : unassignedItems().entrySet()) {
            if (!identities.contains(entry.getKey())) continue;
            accounts.putIfAbsent(lateCollection.ownerId(), lateCollection);
            lateCollection.recordCollected(entry.getKey(), entry.getValue());
            abandonedAccounts.add(lateCollection.ownerId());
            lateCollectionUntil = clock.instant().plusSeconds(2);
            inventoryChanged();
        }
    }

    public synchronized PlayerInventoryResponse view(boolean busy, boolean classificationAvailable,
            Map<String, String> names) {
        return view(busy, classificationAvailable, names, List.of());
    }

    public synchronized PlayerInventoryResponse view(boolean busy, boolean classificationAvailable,
            Map<String, String> names, List<PlayerInventorySlot> slots) {
        Map<String, Integer> managed = managedCounts();
        Map<String, Integer> protectedItems = protectedInventory == null
                ? Map.of() : protectedInventory.itemCounts();
        var items = previous.stream().flatMap(snapshot -> snapshot.itemCounts().entrySet().stream())
                .sorted(Map.Entry.comparingByKey()).map(entry -> {
                    String key = entry.getKey();
                    int count = entry.getValue();
                    int kept = Math.min(count, protectedItems.getOrDefault(key, 0));
                    int taskCount = Math.min(count - kept, managed.getOrDefault(key, 0));
                    int queued = Math.min(count - taskCount - kept,
                            classificationItems.getOrDefault(key, 0));
                    return new PlayerInventoryResponse.Item(key, ItemIdentity.base(key),
                            names.getOrDefault(key, ItemIdentity.base(key)), count,
                            kept, taskCount, queued);
                }).toList();
        return new PlayerInventoryResponse(Long.toString(revision), available, busy,
                classificationAvailable, items,
                available ? previous.orElseThrow().slots() : List.of(), lockedSlots(),
                lockedSlots().isEmpty() ? Map.of() : backpack.lockSources());
    }

    public synchronized void setLocked(String expectedRevision, int slotIndex, boolean locked) {
        setLocked(expectedRevision, slotIndex, locked, "背包管理接口");
    }

    public synchronized void setLocked(String expectedRevision, int slotIndex, boolean locked,
            String source) {
        if (slotIndex < 0 || slotIndex >= 36) {
            throw new IllegalArgumentException("栏位索引必须在 0 到 35 之间");
        }
        if (!Long.toString(revision).equals(expectedRevision)) {
            throw new IllegalStateException("背包已变化，请刷新后重新锁定");
        }
        if (!available || previous.isEmpty() || previous.orElseThrow().slots().size() != 36) {
            throw new IllegalStateException("等待完整背包同步后修改锁定");
        }
        var before = backpack.lockSources();
        backpack.setLocked(Set.of(slotIndex), locked, source);
        protectedInventory = lockedSnapshot(previous.orElseThrow());
        reconcileUnassignedItems();
        revision++;
        if (!before.equals(backpack.lockSources())) changed.run();
    }

    private Map<String, Integer> managedCounts() {
        Map<String, Integer> result = new LinkedHashMap<>();
        accounts.values().forEach(account -> account.managedItems().forEach((key, count) ->
                result.merge(key, count, Math::addExact)));
        return result;
    }

    public synchronized void closeAccount(PlayerInventoryAccount account) {
        UUID task = account.collectionTask();
        if (task != null && collectionTasks.contains(task)) {
            Map<String, Integer> managed = account.managedItems();
            account.itemsForSource("collected").forEach((key, count) -> {
                int remaining = Math.min(count, managed.getOrDefault(key, 0));
                if (remaining > 0) {
                    inputFor(task).recordManagedAcquired(key, remaining);
                    account.confirmDeposit("collected", Map.of(key, remaining), Map.of());
                }
            });
        }
        if (task == null && account.collecting()
                && !account.collectedItemIds().isEmpty()) {
            lateCollection = account;
            lateCollectionUntil = clock.instant().plusSeconds(2);
        }
        if (account.managedItems().isEmpty()) {
            accounts.remove(account.ownerId(), account);
        } else {
            abandonedAccounts.add(account.ownerId());
        }
        revision++;
    }

    public synchronized boolean needsRecovery() {
        return !abandonedAccounts.isEmpty() || !classificationItems.isEmpty();
    }

    public synchronized boolean hasClassificationRequests() {
        return !classificationItems.isEmpty();
    }

    public synchronized boolean hasAbandonedAccounts() {
        return !abandonedAccounts.isEmpty();
    }

    public synchronized void recordWithdrawn(
            PlayerInventoryAccount account,
            Map<String, Integer> items
    ) {
        register(account);
        Map<String, Integer> checked = new PlayerInventorySnapshot(items).itemCounts();
        checked.forEach(account::recordWithdrawn);
        revision++;
    }

    /** Returns inline classification cargo to its collecting task for shared cleanup. */
    public synchronized void transferManaged(
            PlayerInventoryAccount from, PlayerInventoryAccount to) {
        register(from);
        register(to);
        Map<String, Integer> items = from.managedItems();
        items.forEach(to::recordWithdrawn);
        from.confirmDeposit("managed", items, Map.of());
        revision++;
    }

    public synchronized Optional<PlayerInventorySnapshot> current() {
        return previous;
    }

    /** Only call at a settled boundary with no placed boxes or unconfirmed transfers. */
    public synchronized Map<String, Integer> reconcileMissingItems(PlayerInventoryAccount account) {
        if (!available || previous.isEmpty() || protectedInventory == null) {
            throw new IllegalStateException("无法读取真实背包，不能核对任务余料");
        }
        if (accounts.get(account.ownerId()) != account) {
            throw new IllegalArgumentException("inventory account is not registered");
        }
        Map<String, Integer> reserved = new LinkedHashMap<>(protectedInventory.itemCounts());
        classificationItems.forEach((key, count) -> reserved.merge(key, count, Math::addExact));
        accounts.values().stream().filter(other -> other != account).forEach(other ->
                other.managedItems().forEach((key, count) -> reserved.merge(key, count,
                        Math::addExact)));
        Map<String, Integer> missing = new LinkedHashMap<>();
        account.managedItems().forEach((key, count) -> {
            int actual = Math.max(0, previous.orElseThrow().count(key)
                    - reserved.getOrDefault(key, 0));
            if (count > actual) missing.put(key, count - actual);
        });
        if (!missing.isEmpty()) {
            account.confirmDeposit("managed", missing, Map.of());
            inventoryChanged();
            dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "inventory.missing",
                    "已核对真实背包，移除不存在的余料账目；未记为存入或交付: " + missing);
        }
        return Map.copyOf(missing);
    }

    public record Observation(
            boolean baseline,
            PlayerInventorySnapshot snapshot,
            PlayerInventoryDelta delta
    ) {
    }
}
