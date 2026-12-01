package dev.stowling.automation;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** A recovery acknowledgement survives replacement of the action during interruption cleanup. */
public final class ContainerRecoveryReceipt {
    private boolean confirmed;
    private Map<String, Integer> before;
    private Set<String> compatibleBefore = Set.of();
    private Set<String> shellKeysBefore = Set.of();
    private Set<UUID> existingDrops = Set.of();
    private UUID trackedDrop;
    private int matchingBefore;
    private Integer shellCountBefore;

    public void begin(Map<String, Integer> inventory, Set<String> compatibleKeys,
            Set<UUID> nearbyDrops) {
        begin(inventory, compatibleKeys, null, nearbyDrops);
    }

    public void begin(Map<String, Integer> inventory, Set<String> compatibleKeys,
            Set<String> shellKeys, Set<UUID> nearbyDrops) {
        if (before != null) return;
        before = new LinkedHashMap<>(inventory);
        compatibleBefore = Set.copyOf(compatibleKeys);
        existingDrops = Set.copyOf(nearbyDrops);
        matchingBefore = total(inventory, compatibleKeys);
        if (shellKeys != null) {
            shellKeysBefore = Set.copyOf(shellKeys);
            shellCountBefore = total(inventory, shellKeys);
        }
    }

    public boolean begun() {
        return before != null;
    }

    public Optional<String> acquiredKey(Map<String, Integer> inventory, Set<String> compatibleKeys) {
        return increasedKeys(inventory, compatibleKeys, matchingBefore).findFirst();
    }

    public Optional<String> uniqueShellIncrease(Map<String, Integer> inventory, Set<String> shellKeys) {
        if (shellCountBefore == null) return Optional.empty();
        var candidates = increasedKeys(inventory, shellKeys, shellCountBefore).limit(2).toList();
        return candidates.size() == 1 ? Optional.of(candidates.getFirst()) : Optional.empty();
    }

    private Stream<String> increasedKeys(Map<String, Integer> inventory, Set<String> keys,
            int totalBefore) {
        if (confirmed || before == null || total(inventory, keys) <= totalBefore) {
            return Stream.empty();
        }
        return keys.stream().filter(key -> inventory.getOrDefault(key, 0) > before.getOrDefault(key, 0));
    }

    private static int total(Map<String, Integer> inventory, Set<String> keys) {
        return keys.stream().mapToInt(key -> inventory.getOrDefault(key, 0)).sum();
    }

    public boolean acceptsDrop(UUID id) {
        return before != null && !existingDrops.contains(id)
                && (trackedDrop == null || trackedDrop.equals(id));
    }

    public boolean increased(String key, int count) {
        return !confirmed && before != null && count > before.getOrDefault(key, 0);
    }

    public void trackDrop(UUID id) {
        if (acceptsDrop(id)) trackedDrop = id;
    }

    public boolean tracksDrop(UUID id) {
        return id.equals(trackedDrop);
    }

    public void recordRemoval(String key, int count) {
        if (before == null) return;
        int removed = Math.min(Math.max(0, count), before.getOrDefault(key, 0));
        before.computeIfPresent(key, (ignored, value) -> value - removed);
        if (compatibleBefore.contains(key)) matchingBefore -= removed;
        if (shellKeysBefore.contains(key)) shellCountBefore -= removed;
    }

    public boolean confirmed() {
        return confirmed;
    }

    public void confirm(Runnable recordAcquired) {
        if (!confirmed) {
            recordAcquired.run();
            confirmed = true;
        }
    }
}
