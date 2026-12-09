package dev.stowling.v2.runtime.modules;

import dev.stowling.backpack.BackpackLedger;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class PlayerInventoryAccount {
    private final UUID ownerId;
    private Runnable managedChanged = () -> {};

    synchronized void onManagedChange(Runnable listener) {
        managedChanged = listener;
    }

    private void removeManaged(String key, int count) {
        if (managed.recordRemoved(key, count) > 0) managedChanged.run();
    }
    private final BackpackLedger collected = new BackpackLedger();
    private final BackpackLedger carried = new BackpackLedger();
    private final BackpackLedger managed = new BackpackLedger();
    private final Set<String> collectionFilters = new java.util.LinkedHashSet<>();
    private final Set<String> collectedItemIds = new java.util.LinkedHashSet<>();
    private boolean collectionStarted;
    private boolean collectAll;
    private UUID collectionTask;
    private UUID recoveryInputTask;
    private boolean acceptsClassification = true;

    public synchronized void setAcceptsClassification(boolean accepts) {
        acceptsClassification = accepts;
    }

    synchronized boolean acceptsClassification() {
        return acceptsClassification;
    }

    public synchronized void usePickupReceipts(UUID taskId) {
        collectionTask = Objects.requireNonNull(taskId);
    }

    synchronized UUID collectionTask() {
        return collectionTask;
    }

    public synchronized void setRecoveryInputTask(UUID taskId) {
        recoveryInputTask = taskId;
    }

    synchronized UUID recoveryInputTask() {
        return collectionTask == null ? recoveryInputTask : collectionTask;
    }

    public PlayerInventoryAccount(UUID ownerId) {
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
    }

    public UUID ownerId() {
        return ownerId;
    }

    public synchronized Map<String, Integer> managedItems() {
        return managed.items();
    }

    public synchronized void beginCollection(Set<String> itemFilter) {
        collectionStarted = true;
        collectAll |= itemFilter.isEmpty();
        collectionFilters.addAll(itemFilter);
    }

    public synchronized boolean acceptsCollectionItem(String itemId) {
        return collectionStarted && (collectAll
                || TaskModuleSupport.itemMatches(itemId, collectionFilters));
    }

    public synchronized boolean collecting() {
        return collectionStarted;
    }

    public synchronized Set<String> collectedItemIds() {
        return Set.copyOf(collectedItemIds);
    }

    public synchronized Map<String, Integer> itemsForSource(String source) {
        return switch (source) {
            case "collected" -> collected.items();
            case "carried" -> carried.items();
            case "managed" -> managed.items();
            default -> Map.of();
        };
    }

    public synchronized void recordCollected(String itemId, int count) {
        managed.recordReceived(itemId, count);
        managedChanged.run();
        collected.recordReceived(itemId, count);
        if (collectionTask == null) collectedItemIds.add(itemId);
    }

    public synchronized void recordWithdrawn(String itemId, int count) {
        managed.recordReceived(itemId, count);
        managedChanged.run();
        carried.recordReceived(itemId, count);
    }

    public synchronized void recordManagedAcquired(String itemId, int count) {
        managed.recordReceived(itemId, count);
        managedChanged.run();
    }

    public synchronized void consumeManaged(String itemId, int count) {
        if (count <= 0) {
            throw new IllegalArgumentException("count must be positive");
        }
        removeManaged(itemId, count);
    }

    public synchronized void removeCollected(String itemId, int count) {
        if (count <= 0) {
            throw new IllegalArgumentException("count must be positive");
        }
        collected.recordRemoved(itemId, count);
    }

    public synchronized void confirmDeposit(
            String source,
            Map<String, Integer> requested,
            Map<String, Integer> remaining
    ) {
        if (!Set.of("collected", "carried", "managed", "inventory").contains(source)) {
            throw new IllegalArgumentException("unsupported item source: " + source);
        }
        for (Map.Entry<String, Integer> entry : requested.entrySet()) {
            String itemId = entry.getKey();
            int count = Math.max(0, entry.getValue() - remaining.getOrDefault(itemId, 0));
            switch (source) {
                case "collected" -> {
                    collected.recordRemoved(itemId, count);
                    removeManaged(itemId, count);
                }
                case "carried" -> {
                    carried.recordRemoved(itemId, count);
                    removeManaged(itemId, count);
                }
                case "managed" -> {
                    removeManaged(itemId, count);
                    int fromCarried = carried.recordRemoved(itemId, count);
                    collected.recordRemoved(itemId, count - fromCarried);
                }
                case "inventory" -> {
                }
                default -> throw new IllegalArgumentException("unsupported item source: " + source);
            }
        }
    }
}
