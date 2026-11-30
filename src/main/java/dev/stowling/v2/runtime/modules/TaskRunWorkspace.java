package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ClassificationRoutePlanner;
import dev.stowling.automation.ClassificationLayoutEntry;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class TaskRunWorkspace {
    private boolean classificationTask;
    private boolean shulkerRecoveryStandingRangeEnabled;
    private boolean classificationDeliveryActive;

    private Set<String> classificationDemand = Set.of();
    private final Map<String, Set<String>> classificationBoxContents = new LinkedHashMap<>();
    private final Map<BlockPosition, Set<String>> confirmedFullStorage = new LinkedHashMap<>();
    private dev.stowling.v2.runtime.TaskAnomalyLog anomalies;
    private UUID anomalyTaskId;
    private String anomalyTaskName = "";
    private UUID anomalyRunId;
    private String anomalyDimension = "";
    private java.time.Clock anomalyClock = java.time.Clock.systemUTC();

    private boolean errorSkipCooldownEnabled;
    private UUID inlineRecoveryOwner;

    public synchronized void configureErrorSkipCooldown(boolean enabled) {
        errorSkipCooldownEnabled = enabled;
    }

    public synchronized boolean errorSkipCooldownEnabled() {
        return errorSkipCooldownEnabled;
    }

    synchronized TaskRunWorkspace beginInlineClassification() {
        TaskRunWorkspace sorting = new TaskRunWorkspace();
        sorting.inventoryAccount().setRecoveryInputTask(inventoryAccount.recoveryInputTask());
        sorting.configureCleanup(cleanupPolicy);
        sorting.setDiagnostics(diagnostics);
        if (errorSkipCooldownEnabled) {
            sorting.configureErrorSkipCooldown(true);
            sorting.configureAnomalies(anomalies, anomalyTaskId, anomalyTaskName, anomalyRunId,
                    anomalyDimension, anomalyClock);
            inlineRecoveryOwner = sorting.inventoryAccount().ownerId();
        }
        return sorting;
    }

    public synchronized UUID currentRecoveryOwner() {
        return inlineRecoveryOwner == null ? inventoryAccount.ownerId() : inlineRecoveryOwner;
    }

    synchronized void endInlineClassification() {
        inlineRecoveryOwner = null;
    }

    /** Identifies an independent classification run, never a persisted execution switch. */
    public synchronized void configureClassificationTask(boolean classification) {
        configureClassificationTask(classification, false);
    }

    public synchronized void configureClassificationTask(boolean classification, boolean recoveryStandingRange) {
        classificationTask = classification;
        shulkerRecoveryStandingRangeEnabled = classification && recoveryStandingRange;
    }

    public synchronized boolean shulkerRecoveryStandingRangeEnabled() {
        return shulkerRecoveryStandingRangeEnabled;
    }

    public synchronized boolean isEmptyBox(String key) {
        return ItemIdentity.isEmptyBox(key, classificationTask);
    }

    public synchronized boolean classificationTask() {
        return classificationTask;
    }

    public synchronized String classificationCategory(String key) {
        return ItemIdentity.classificationCategory(key, classificationTask);
    }

    public synchronized boolean matchesClassificationItem(String key, Set<String> categories) {
        return ItemIdentity.matches(key, categories, classificationTask);
    }

    public synchronized boolean isMixedClassificationBox(String key) {
        return ItemIdentity.isBox(key)
                && ItemIdentity.MIXED_BOX_CATEGORY.equals(classificationCategory(key));
    }

    public synchronized void configureAnomalies(
            dev.stowling.v2.runtime.TaskAnomalyLog log,
            UUID taskId,
            String taskName,
            UUID runId,
            String dimension,
            java.time.Clock clock
    ) {
        anomalies = log;
        anomalyTaskId = taskId;
        anomalyTaskName = taskName == null ? "" : taskName;
        anomalyRunId = runId;
        anomalyDimension = dimension == null ? "" : dimension;
        anomalyClock = clock == null ? java.time.Clock.systemUTC() : clock;
    }

    public synchronized void recordAnomaly(BlockPosition position, String stage, String reason) {
        recordAnomaly(position, stage, reason, "WARNING");
    }

    public synchronized void recordAnomaly(BlockPosition position, String stage, String reason,
            String severity) {
        if ((!classificationTask && !errorSkipCooldownEnabled) || anomalies == null) return;
        anomalies.record(anomalyTaskId, anomalyTaskName, anomalyRunId, position, anomalyDimension,
                stage, reason, anomalyClock.instant(), severity, errorSkipCooldownEnabled);
    }

    public synchronized void endClassificationDelivery() {
        classificationDeliveryActive = false;
    }

    public synchronized void recordClassificationBoxContents(String key, Set<String> contents) {
        classificationBoxContents.put(key, Set.copyOf(contents));
    }

    public synchronized Set<String> classificationDemand(List<ContainerTarget> sources,
            Set<String> categories) {
        Set<String> stock = new LinkedHashSet<>(inventoryAccount.managedItems().keySet());
        sources.forEach(source -> stock.addAll(cacheInventory
                .getOrDefault(source.position(), Map.of()).keySet()));
        Set<String> result = new LinkedHashSet<>();
        for (String category : categories) {
            if (stock.stream().anyMatch(key -> matchesClassificationItem(key, Set.of(category))
                    || classificationBoxContents.getOrDefault(key, Set.of()).stream()
                            .anyMatch(item -> matchesClassificationItem(item, Set.of(category))))) {
                result.add(category);
            }
        }
        return Set.copyOf(result);
    }

    public synchronized void setClassificationDemand(Set<String> categories) {
        classificationDemand = Set.copyOf(categories);
    }

    public synchronized void recordConfirmedFullStorage(ContainerTarget target,
            Set<String> categories) {
        if (classificationTask) {
            confirmedFullStorage.put(target.position(), Set.copyOf(categories));
        }
    }

    private Map<String, Integer> activeClassificationItems(Map<String, Integer> items) {
        if (!classificationTask || !classificationDeliveryActive) return items;
        Map<String, Integer> active = new LinkedHashMap<>(items);
        active.keySet().removeIf(key -> {
            if (zoneOwnsUnstackable(key)) return true;
            List<ContainerTarget> targets = resolvedStorageTargets(key);
            return !targets.isEmpty() && targets.stream().allMatch(target ->
                    matchesClassificationItem(key, confirmedFullStorage
                            .getOrDefault(target.position(), Set.of())));
        });
        return Map.copyOf(active);
    }

    private boolean retainPickupCargo;
    private final Set<BlockPosition> fullPickupCacheEntrances = new LinkedHashSet<>();
    private boolean onlyFullPickupCleanupTargets;

    synchronized void recordFullPickupCaches(Set<ContainerTarget> fullCaches) {
        fullCaches.forEach(target -> fullPickupCacheEntrances.addAll(target.entrances()));
        onlyFullPickupCleanupTargets = true;
    }

    /** Applied to each configured destination, including overflow, in this run's cleanup. */
    public synchronized List<ContainerTarget> pickupCleanupTargets(List<ContainerTarget> candidates) {
        if (fullPickupCacheEntrances.isEmpty()) return candidates;
        var available = candidates.stream().filter(target -> target.entrances().stream()
                .noneMatch(fullPickupCacheEntrances::contains)).toList();
        if (candidates.isEmpty() || !available.isEmpty()) onlyFullPickupCleanupTargets = false;
        return available;
    }

    public synchronized boolean retainPickupCargoIfOnlyFullTargets() {
        if (onlyFullPickupCleanupTargets) retainPickupCargo = true;
        return onlyFullPickupCleanupTargets;
    }

    public synchronized void retainPickupCargoOnFailure() {
        retainPickupCargo = true;
    }

    public synchronized boolean retainsPickupCargoOnFailure() {
        return retainPickupCargo;
    }

    private dev.stowling.v2.runtime.TaskDiagnosticLog diagnostics;

    public synchronized void setDiagnostics(dev.stowling.v2.runtime.TaskDiagnosticLog value) {
        diagnostics = value;
    }

    public synchronized dev.stowling.v2.runtime.TaskDiagnosticLog diagnostics() {
        return diagnostics;
    }
    private final PlayerInventoryAccount inventoryAccount;
    private dev.stowling.v2.model.TaskCleanupPolicy cleanupPolicy =
            dev.stowling.v2.model.TaskCleanupPolicy.DEFAULT;
    private final TaskProgress progress = new TaskProgress();
    private Map<UUID, dev.stowling.v2.model.TaskDefinition> knownTasks = Map.of();
    private final Map<BlockPosition, int[]> cacheCapacity = new LinkedHashMap<>();

    public synchronized void configureTasks(
            Map<UUID, dev.stowling.v2.model.TaskDefinition> tasks) {
        knownTasks = Map.copyOf(tasks);
    }

    public synchronized dev.stowling.v2.model.TaskDefinition task(UUID id) {
        return knownTasks.get(id);
    }

    public synchronized void recordCacheCapacity(ContainerTarget target, int slots, int occupied) {
        if (slots <= 0 || occupied < 0 || occupied > slots) {
            throw new IllegalArgumentException("invalid cache capacity");
        }
        cacheCapacity.put(target.position(), new int[] {slots, occupied});
    }

    public synchronized boolean hasCacheCapacity(ContainerTarget target) {
        return cacheCapacity.containsKey(target.position());
    }

    public synchronized void invalidateCacheCapacity(List<ContainerTarget> targets) {
        targets.forEach(target -> cacheCapacity.remove(target.position()));
    }

    public synchronized boolean cacheAtThreshold(List<ContainerTarget> targets, int percent) {
        long slots = 0;
        long occupied = 0;
        for (ContainerTarget target : targets) {
            int[] capacity = cacheCapacity.get(target.position());
            if (capacity == null) throw new IllegalStateException("缓存容量尚未完成盘点");
            slots += capacity[0];
            occupied += capacity[1];
        }
        return slots > 0 && occupied * 100 >= slots * percent;
    }
    private final Map<UUID, Integer> cacheUpdates = new LinkedHashMap<>();
    private final Map<ContainerTarget, Set<String>> acceptedItemsByContainer =
            new LinkedHashMap<>();
    private final List<ContainerTarget> targetContainers = new ArrayList<>();
    private final Map<ContainerTarget, Set<String>> resolvedStorage = new LinkedHashMap<>();
    private List<ClassificationLayoutEntry> classificationLayout = List.of();
    private boolean unstackableClassification;
    private final Set<String> zoneOwnedUnstackableItems = new LinkedHashSet<>();
    private Set<String> activeUnstackableRemainders = Set.of();

    public synchronized void beginUnstackableRemainders(Set<String> keys) {
        if (classificationTask) {
            activeUnstackableRemainders = Set.copyOf(keys);
            return;
        }
        // A manually composed task retains ownership of items claimed by this module.
        Set<String> pending = new LinkedHashSet<>(keys);
        pending.removeAll(zoneOwnedUnstackableItems);
        activeUnstackableRemainders = Set.copyOf(pending);
        zoneOwnedUnstackableItems.addAll(pending);
    }

    public synchronized boolean zoneOwnsUnstackable(String key) {
        return zoneOwnedUnstackableItems.contains(key);
    }

    public synchronized boolean activeUnstackableRemainder(String key) {
        return activeUnstackableRemainders.contains(key);
    }

    public synchronized List<ContainerTarget> currentZoneStorageTargets(String key) {
        return acceptedItemsByContainer.entrySet().stream()
                .filter(entry -> matchesClassificationItem(key, entry.getValue()))
                .map(Map.Entry::getKey).toList();
    }

    private final List<ContainerTarget> containerCandidates = new ArrayList<>();
    private final List<ContainerTarget> cacheContainers = new ArrayList<>();
    private Set<BlockPosition> partialBoxStoragePositions = Set.of();
    private final Set<ContainerTarget> unavailableTargets =
            new LinkedHashSet<>();
    private String storageFailureReason = "";
    private Set<String> classifiedItemIds = Set.of();
    private final List<MarkerContainerScanAction.Target> markerTargets =
            new ArrayList<>();
    private ContainerScanResult containerScan;
    private Map<BlockPosition, Map<String, Integer>> cacheInventory = Map.of();
    private UUID containerScanRegionId;
    private PlayerInventorySnapshot initialInventory;
    private Map<UUID, Map<BlockPosition, Set<String>>> markerCache = Map.of();
    private ContainerTarget selectedContainer;
    private ContainerTarget selectedStorageTarget;
    private ContainerTarget selectedMarkerContainer;
    private boolean storageUsesCacheFallback;
    private int containerCursor;
    private final Set<BlockPosition> triedStorage = new LinkedHashSet<>();
    private final List<ContainerTarget> storageRoute = new ArrayList<>();
    private final Set<String> deferredCacheCategories = new LinkedHashSet<>();
    private int markerCursor;
    private UUID markerZoneId;
    private final Set<BlockPosition> readMarkerPositions =
            new LinkedHashSet<>();
    private boolean cacheHasMore;
    private String lastContainerRead = "";

    public TaskRunWorkspace() {
        this(new PlayerInventoryAccount(UUID.randomUUID()));
    }

    public TaskRunWorkspace(PlayerInventoryAccount inventoryAccount) {
        this.inventoryAccount = java.util.Objects.requireNonNull(inventoryAccount);
    }

    public PlayerInventoryAccount inventoryAccount() {
        return inventoryAccount;
    }

    public synchronized void configureCleanup(dev.stowling.v2.model.TaskCleanupPolicy policy) {
        cleanupPolicy = policy;
    }

    public synchronized dev.stowling.v2.model.TaskCleanupPolicy cleanupPolicy() {
        return cleanupPolicy;
    }

    public TaskProgress progress() {
        return progress;
    }

    public synchronized void invalidateCacheInventory() {
        cacheInventory = Map.of();
        deferredCacheCategories.clear();
    }

    public synchronized void recordCollected(String itemId, int count) {
        inventoryAccount.recordCollected(itemId, count);
    }

    public synchronized Map<String, Integer> collectedItems() {
        return inventoryAccount.itemsForSource("collected");
    }

    public synchronized void captureInitialInventory(
            Map<String, Integer> itemCounts
    ) {
        if (initialInventory == null) {
            initialInventory = new PlayerInventorySnapshot(itemCounts);
        }
    }

    public synchronized Optional<PlayerInventorySnapshot> initialInventory() {
        return Optional.ofNullable(initialInventory);
    }

    public synchronized void removeCollected(String itemId, int count) {
        inventoryAccount.removeCollected(itemId, count);
    }

    public synchronized void recordWithdrawn(String itemId, int count) {
        inventoryAccount.recordWithdrawn(itemId, count);
    }

    public synchronized void recordManagedAcquired(String itemId, int count) {
        inventoryAccount.recordManagedAcquired(itemId, count);
    }

    public synchronized void consumeManaged(String itemId, int count) {
        inventoryAccount.consumeManaged(itemId, count);
    }

    public synchronized Map<String, Integer> carriedItems() {
        return activeClassificationItems(inventoryAccount.itemsForSource("carried"));
    }

    public synchronized Map<String, Integer> managedItems() {
        return inventoryAccount.managedItems();
    }

    public synchronized int managedItemCount() {
        return total(inventoryAccount.managedItems());
    }

    public synchronized boolean hasManagedItems() {
        return !inventoryAccount.managedItems().isEmpty();
    }

    public synchronized boolean hasCarriedItems() {
        return !carriedItems().isEmpty();
    }

    public synchronized Map<String, Integer> itemsForSource(String source) {
        return "carried".equals(source) ? carriedItems() : inventoryAccount.itemsForSource(source);
    }

    public synchronized void consumeDeposit(
            String source,
            Map<String, Integer> requested,
            Map<String, Integer> remaining
    ) {
        inventoryAccount.confirmDeposit(source, requested, remaining);
    }

    public synchronized void setContainerScan(ContainerScanResult scan) {
        setContainerScan(null, scan);
    }

    public synchronized void setContainerScan(
            UUID regionId,
            ContainerScanResult scan
    ) {
        containerScanRegionId = regionId;
        containerScan = scan;
        classificationLayout = List.of();
        unstackableClassification = false;
        cacheInventory = Map.of();
        cacheContainers.clear();
        unavailableTargets.clear();
        containerCandidates.clear();
        if (scan != null) {
            containerCandidates.addAll(scan.containers());
        }
        containerCursor = 0;
        triedStorage.clear();
        storageRoute.clear();
        selectedContainer = null;
        selectedStorageTarget = null;
        storageUsesCacheFallback = false;
        cacheHasMore = false;
        deferredCacheCategories.clear();
    }

    public synchronized Optional<ContainerScanResult> containerScan() {
        return Optional.ofNullable(containerScan);
    }

    public synchronized void refreshContainerScan(UUID regionId, ContainerScanResult scan) {
        Map<BlockPosition, Map<String, Integer>> known = new LinkedHashMap<>();
        if (regionId.equals(containerScanRegionId) && scan.succeeded() && containerScan != null
                && containerScan.succeeded()) {
            for (ContainerTarget target : scan.containers()) {
                if (containerScan.containers().contains(target)
                        && cacheInventory.containsKey(target.position())) {
                    known.put(target.position(), cacheInventory.get(target.position()));
                }
            }
        }
        setContainerScan(regionId, scan);
        recordCacheInventory(known);
    }

    public synchronized Optional<Map<String, Integer>> cacheContents(ContainerTarget target) {
        return Optional.ofNullable(cacheInventory.get(target.position()));
    }

    public synchronized void recordCacheTransfer(ContainerTarget target, Map<String, Integer> moved,
            boolean withdraw) {
        Map<String, Integer> previous = cacheInventory.get(target.position());
        if (previous == null) return;
        if (withdraw && moved.entrySet().stream().anyMatch(entry ->
                entry.getValue() > previous.getOrDefault(entry.getKey(), 0))) {
            Map<BlockPosition, Map<String, Integer>> remaining = new LinkedHashMap<>(cacheInventory);
            remaining.remove(target.position());
            cacheInventory = Map.copyOf(remaining);
            return;
        }
        Map<String, Integer> items = new LinkedHashMap<>(previous);
        for (var entry : moved.entrySet()) {
            int count = items.getOrDefault(entry.getKey(), 0)
                    + (withdraw ? -entry.getValue() : entry.getValue());
            if (count > 0) items.put(entry.getKey(), count);
            else items.remove(entry.getKey());
        }
        recordCacheContents(target, items);
    }

    public synchronized Optional<UUID> containerScanRegionId() {
        return Optional.ofNullable(containerScanRegionId);
    }

    public synchronized void recordCacheInventory(
            Map<BlockPosition, Map<String, Integer>> contents) {
        Map<BlockPosition, Map<String, Integer>> copy = new LinkedHashMap<>();
        contents.forEach((position, items) -> copy.put(position, Map.copyOf(items)));
        cacheInventory = Map.copyOf(copy);
    }

    public synchronized boolean hasRecordedClassifiableStock(ContainerTarget target,
            Set<String> categories) {
        Set<String> usable = new LinkedHashSet<>(categories);
        if (classificationTask) usable.retainAll(classificationDemand);
        if (classificationTask) usable.removeIf(this::confirmedFullCategory);
        if (classificationTask && usable.isEmpty()) return false;
        Map<String, Integer> items = cacheInventory.get(target.position());
        boolean exactItems = usable.stream().anyMatch(key -> key.startsWith("="));
        return items == null || items.keySet().stream()
                .anyMatch(key -> (exactItems
                            ? ItemIdentity.isBox(key) && !isEmptyBox(key)
                            : isMixedClassificationBox(key))
                        || matchesClassificationItem(key, usable));
    }

    private boolean confirmedFullCategory(String category) {
        List<ContainerTarget> targets = targetContainers.stream().filter(target ->
                acceptedItemsByContainer.getOrDefault(target, Set.of()).contains(category)).toList();
        return !targets.isEmpty() && targets.stream().allMatch(target -> confirmedFullStorage
                .getOrDefault(target.position(), Set.of()).contains(category));
    }

    public synchronized boolean hasMixedCacheStock(ContainerTarget target) {
        return cacheInventory.getOrDefault(target.position(), Map.of()).keySet().stream()
                .anyMatch(this::isMixedClassificationBox);
    }

    public synchronized void recordCacheContents(ContainerTarget target,
            Map<String, Integer> items) {
        Map<BlockPosition, Map<String, Integer>> copy = new LinkedHashMap<>(cacheInventory);
        copy.put(target.position(), Map.copyOf(items));
        cacheInventory = Map.copyOf(copy);
    }

    public synchronized void setCategoryMatch(
            List<ContainerTarget> targets,
            Map<ContainerTarget, Set<String>> accepted
    ) {
        classificationLayout = List.of();
        unstackableClassification = false;
        partialBoxStoragePositions = Set.of();
        targetContainers.clear();
        targetContainers.addAll(targets);
        acceptedItemsByContainer.clear();
        Set<String> itemIds = new LinkedHashSet<>();
        for (Map.Entry<ContainerTarget, Set<String>> entry : accepted.entrySet()) {
            acceptedItemsByContainer.put(
                    entry.getKey(),
                    Set.copyOf(entry.getValue())
            );
            itemIds.addAll(entry.getValue());
        }
        classifiedItemIds = Set.copyOf(itemIds);
        unavailableTargets.clear();
        triedStorage.clear();
        storageRoute.clear();
        selectedStorageTarget = null;
        storageUsesCacheFallback = false;
    }

    public synchronized void setResolvedCategories(
            List<ContainerTarget> targets,
            Map<ContainerTarget, Set<String>> accepted,
            List<ContainerTarget> cacheTargets
    ) {
        setResolvedCategories(targets, accepted, cacheTargets, List.of());
    }

    public synchronized void setResolvedCategories(
            List<ContainerTarget> targets,
            Map<ContainerTarget, Set<String>> accepted,
            List<ContainerTarget> cacheTargets,
            List<ClassificationLayoutEntry> layout
    ) {
        setResolvedCategories(targets, accepted, cacheTargets, layout, Set.of());
    }

    public synchronized void setResolvedCategories(
            List<ContainerTarget> targets,
            Map<ContainerTarget, Set<String>> accepted,
            List<ContainerTarget> cacheTargets,
            List<ClassificationLayoutEntry> layout,
            Set<BlockPosition> partialBoxStoragePositions
    ) {
        classificationDeliveryActive = classificationTask;
        classificationLayout = List.copyOf(layout);
        unstackableClassification = false;
        this.partialBoxStoragePositions = Set.copyOf(partialBoxStoragePositions);
        targetContainers.clear();
        targetContainers.addAll(targets);
        containerCandidates.clear();
        containerCandidates.addAll(cacheTargets);
        cacheContainers.clear();
        cacheContainers.addAll(cacheTargets);
        acceptedItemsByContainer.clear();
        Set<String> itemIds = new LinkedHashSet<>();
        for (Map.Entry<ContainerTarget, Set<String>> entry : accepted.entrySet()) {
            acceptedItemsByContainer.put(
                    entry.getKey(),
                    Set.copyOf(entry.getValue())
            );
            itemIds.addAll(entry.getValue());
        }
        classifiedItemIds = Set.copyOf(itemIds);
        unavailableTargets.clear();
        containerCursor = 0;
        triedStorage.clear();
        storageRoute.clear();
        selectedContainer = classificationTask && containerScan != null
                ? containerScan.containers().stream().findFirst().orElse(null) : null;
        selectedStorageTarget = null;
        storageUsesCacheFallback = false;
        cacheHasMore = false;
        deferredCacheCategories.clear();
        for (ContainerTarget target : targets) {
            Set<String> categories = accepted.getOrDefault(target, Set.of());
            if (!categories.isEmpty()) {
                resolvedStorage.computeIfAbsent(target, ignored -> new LinkedHashSet<>())
                        .addAll(categories);
            }
        }
    }

    public synchronized List<ContainerTarget> resolvedStorageTargets(String itemKey) {
        return resolvedStorage.entrySet().stream()
                .filter(entry -> matchesClassificationItem(itemKey, entry.getValue()))
                .map(Map.Entry::getKey).toList();
    }

    public synchronized void setUnstackableClassification(List<ContainerTarget> targets,
            Map<ContainerTarget, Set<String>> accepted, List<ContainerTarget> cacheTargets) {
        setResolvedCategories(targets, accepted, cacheTargets);
        unstackableClassification = true;
    }

    public synchronized boolean unstackableClassification() {
        return unstackableClassification;
    }

    public synchronized boolean hasExactClassifications() {
        return classifiedItemIds.stream().anyMatch(key -> key.startsWith("="));
    }

    public synchronized boolean hasExactClassification(String key) {
        return classifiedItemIds.contains(ItemIdentity.exact(key));
    }

    public synchronized List<String> classificationItemOrder(Set<String> items) {
        Set<String> result = new LinkedHashSet<>();
        for (ClassificationLayoutEntry entry : classificationLayout) {
            boolean available = entry.containers().stream().anyMatch(target ->
                    !isUnavailable(target) && (selectedContainer == null
                            || !target.position().equals(selectedContainer.position())));
            if (!available) continue;
            items.stream().filter(key -> matchesClassificationItem(key, Set.of(entry.itemId())))
                    .forEach(result::add);
        }
        return List.copyOf(result);
    }

    public synchronized Map<ContainerTarget, Set<String>> acceptedItemsByContainer() {
        Map<ContainerTarget, Set<String>> result = new LinkedHashMap<>();
        for (Map.Entry<ContainerTarget, Set<String>> entry
                : acceptedItemsByContainer.entrySet()) {
            result.put(entry.getKey(), Set.copyOf(entry.getValue()));
        }
        return Map.copyOf(result);
    }

    public synchronized List<ContainerTarget> classificationTargets(String itemId) {
        Set<ContainerTarget> ordered = new LinkedHashSet<>();
        for (ClassificationLayoutEntry entry : classificationLayout) {
            if (matchesClassificationItem(itemId, Set.of(entry.itemId()))) {
                ordered.addAll(entry.containers());
            }
        }
        ordered.addAll(targetContainers);
        return ordered.stream().filter(target -> !isUnavailable(target))
                .filter(target -> matchesClassificationItem(itemId,
                        acceptedItemsByContainer.getOrDefault(target, Set.of())))
                .filter(target -> selectedContainer == null
                        || target.entrances().stream()
                                .noneMatch(selectedContainer.entrances()::contains)).toList();
    }

    public synchronized List<ContainerTarget> cacheContainers() {
        return List.copyOf(cacheContainers);
    }

    public synchronized Set<BlockPosition> partialBoxStoragePositions() {
        return partialBoxStoragePositions;
    }

    public synchronized boolean hasContainers() {
        while (!cacheContainers.isEmpty() && containerCursor < containerCandidates.size()
                && !hasRecordedClassifiableStock(containerCandidates.get(containerCursor),
                        classifiedItemIds)) {
            containerCursor++;
        }
        return containerCursor < containerCandidates.size();
    }

    public synchronized Optional<ContainerTarget> selectNextContainer() {
        if (!hasContainers()) {
            selectedContainer = null;
            storageUsesCacheFallback = false;
            return Optional.empty();
        }
        selectedContainer = containerCandidates.get(containerCursor++);
        storageFailureReason = "";
        deferredCacheCategories.clear();
        triedStorage.clear();
        storageRoute.clear();
        selectedStorageTarget = null;
        storageUsesCacheFallback = false;
        cacheHasMore = true;
        return Optional.of(selectedContainer);
    }

    public synchronized Optional<ContainerTarget> selectedContainer() {
        return Optional.ofNullable(selectedContainer);
    }

    public synchronized Set<String> selectedContainerItemIds() {
        if (selectedContainer == null) {
            return Set.of();
        }
        return withdrawItemIdsFor(selectedContainer);
    }

    public synchronized Set<String> withdrawItemIdsFor(
            ContainerTarget target
    ) {
        for (Map.Entry<ContainerTarget, Set<String>> entry
                : acceptedItemsByContainer.entrySet()) {
            if (entry.getKey().position().equals(target.position())) {
                return Set.copyOf(entry.getValue());
            }
        }
        for (ContainerTarget candidate : containerCandidates) {
            if (candidate.position().equals(target.position())) {
                return classifiedItemIds;
            }
        }
        return Set.of();
    }

    public synchronized Set<String> remainingCacheCategories(ContainerTarget target) {
        Set<String> categories = new LinkedHashSet<>(withdrawItemIdsFor(target));
        categories.removeIf(selector -> zoneOwnedUnstackableItems.stream()
                .anyMatch(key -> matchesClassificationItem(key, Set.of(selector))));
        if (classificationTask) categories.retainAll(classificationDemand);
        if (classificationTask) categories.removeIf(this::confirmedFullCategory);
        if (selectedContainer != null && selectedContainer.position().equals(target.position())) {
            categories.removeIf(key ->
                    deferredCacheCategories.contains(key.startsWith("=")
                            ? key : classificationCategory(key)));
        }
        return Set.copyOf(categories);
    }

    public synchronized Set<String> mixedBoxWithdrawalItems(ContainerTarget cache,
            Set<String> contents) {
        Set<String> categories = remainingCacheCategories(cache);
        Set<String> selected = new LinkedHashSet<>();
        for (String key : contents) {
            if (!matchesClassificationItem(key, categories)) {
                continue;
            }
            boolean available = targetContainers.stream()
                    .filter(target -> !target.position().equals(cache.position()))
                    .filter(target -> !isUnavailable(target))
                    .anyMatch(target -> matchesClassificationItem(key,
                            acceptedItemsByContainer.getOrDefault(target, Set.of())));
            if (available) {
                selected.add(key);
            }
        }
        return Set.copyOf(selected);
    }

    public synchronized void deferReturnedCacheItems(Map<String, Integer> requested,
            Map<String, Integer> remaining) {
        requested.forEach((key, count) -> {
            if (count > remaining.getOrDefault(key, 0)) {
                if (hasExactClassification(key)) {
                    deferredCacheCategories.add(ItemIdentity.exact(key));
                }
                if (!hasExactClassification(key)
                        || classifiedItemIds.contains(classificationCategory(key))) {
                    deferredCacheCategories.add(classificationCategory(key));
                }
            }
        });
    }

    public synchronized void setCacheHasMore(boolean value) {
        cacheHasMore = value;
    }

    public synchronized boolean cacheHasMore() {
        if (classificationTask && classificationDeliveryActive && selectedContainer != null
                && !hasRecordedClassifiableStock(selectedContainer,
                        remainingCacheCategories(selectedContainer))) return false;
        return cacheHasMore;
    }

    public synchronized void deferCacheCategory(String category) {
        deferredCacheCategories.add(category);
    }

    public synchronized Optional<ContainerTarget> selectStorageTarget() {
        return selectStorageTarget("carried");
    }

    public synchronized Optional<ContainerTarget> selectStorageTarget(
            String itemSource
    ) {
        return selectStorageTarget(itemSource, false);
    }

    public synchronized Optional<ContainerTarget> selectStorageTarget(
            String itemSource,
            boolean allowCacheFallback
    ) {
        return selectStorageTarget(itemSource, allowCacheFallback, (first, second) -> 0);
    }

    public synchronized Optional<ContainerTarget> selectStorageTarget(String itemSource,
            boolean allowCacheFallback, Comparator<ContainerTarget> order) {
        Map<String, Integer> items = itemsForSource(itemSource);
        if (items.isEmpty()) {
            selectedStorageTarget = null;
            storageUsesCacheFallback = false;
            return Optional.empty();
        }
        List<ContainerTarget> candidates = targetContainers.stream()
                .filter(candidate -> !triedStorage.contains(candidate.position()))
                .filter(candidate -> !isUnavailable(candidate))
                .filter(candidate -> selectedContainer == null
                        || !selectedContainer.position().equals(candidate.position()))
                .filter(candidate -> items.keySet().stream().anyMatch(itemId ->
                        matchesClassificationItem(itemId,
                                acceptedItemsByContainer.getOrDefault(candidate, Set.of()))))
                .toList();
        Optional<ContainerTarget> next;
        if (!classificationLayout.isEmpty()) {
            next = ClassificationRoutePlanner.planLayout(classificationLayout, candidates,
                    acceptedItemsByContainer, items.keySet(), order, classificationTask)
                    .stream().findFirst();
        } else if ("carried".equals(itemSource) && selectedContainer != null
                && !cacheContainers.isEmpty()) {
            storageRoute.removeIf(target -> !candidates.contains(target));
            if (storageRoute.isEmpty()) {
                BlockPosition start = selectedStorageTarget == null
                        ? selectedContainer.position() : selectedStorageTarget.position();
                storageRoute.addAll(ClassificationRoutePlanner.plan(start,
                        selectedContainer.position(), candidates, acceptedItemsByContainer,
                        items.keySet(), order, classificationTask));
            }
            next = storageRoute.isEmpty() ? Optional.empty()
                    : Optional.of(storageRoute.removeFirst());
        } else {
            next = candidates.stream().min(order);
        }
        if (next.isPresent()) {
            selectedStorageTarget = next.orElseThrow();
            triedStorage.add(selectedStorageTarget.position());
            storageUsesCacheFallback = false;
            return next;
        }
        if (allowCacheFallback
                && selectedContainer != null
                && !isUnavailable(selectedContainer)
                && cacheContainers.stream().anyMatch(target ->
                        target.position().equals(selectedContainer.position())
                )) {
            selectedStorageTarget = selectedContainer;
            storageUsesCacheFallback = true;
            return Optional.of(selectedContainer);
        }
        selectedStorageTarget = null;
        storageUsesCacheFallback = false;
        return Optional.empty();
    }

    public synchronized Optional<ContainerTarget> selectedStorageTarget() {
        return Optional.ofNullable(selectedStorageTarget);
    }

    public synchronized boolean selectedStorageUsesCacheFallback() {
        return storageUsesCacheFallback;
    }

    public synchronized boolean isClassificationStorage(ContainerTarget target) {
        return !storageUsesCacheFallback && target.equals(selectedStorageTarget)
                && selectedContainer != null && !cacheContainers.isEmpty();
    }

    public synchronized void resetStorageSelection() {
        storageFailureReason = "";
        triedStorage.clear();
        storageRoute.clear();
        selectedStorageTarget = null;
        storageUsesCacheFallback = false;
    }

    public synchronized void markTargetUnavailable(ContainerTarget target) {
        markTargetUnavailable(target, "目标容器已满或不可用");
    }

    public synchronized void markTargetUnavailable(ContainerTarget target, String reason) {
        if (target != null) {
            unavailableTargets.add(target);
            storageFailureReason = target.position() + "：" + reason;
        }
    }

    public synchronized String storageFailureReason() {
        return storageFailureReason;
    }

    public synchronized boolean isRejectedStorage(ContainerTarget target) {
        return target.equals(selectedStorageTarget) && isUnavailable(target);
    }

    private boolean isUnavailable(ContainerTarget target) {
        return unavailableTargets.stream().anyMatch(unavailable ->
                unavailable.position().equals(target.position())
        );
    }

    public synchronized void setMarkerPlan(
            UUID zoneId,
            MarkerContainerScanAction.Plan plan
    ) {
        markerZoneId = zoneId;
        markerTargets.clear();
        markerTargets.addAll(plan.targets());
        markerCache = copyMarkerCache(plan.cache());
        markerCursor = 0;
        selectedMarkerContainer = null;
        readMarkerPositions.clear();
    }

    public synchronized Optional<UUID> markerZoneId() {
        return Optional.ofNullable(markerZoneId);
    }

    public synchronized int markerTargetCount() {
        return markerTargets.size();
    }

    public synchronized int markerReadCount() {
        return readMarkerPositions.size();
    }

    public synchronized boolean allMarkerContainersRead() {
        for (MarkerContainerScanAction.Target target : markerTargets) {
            if (!readMarkerPositions.contains(target.target().position())) {
                return false;
            }
        }
        return !markerTargets.isEmpty();
    }

    public synchronized boolean hasMarkerContainers() {
        return markerCursor < markerTargets.size();
    }

    public synchronized Optional<MarkerContainerScanAction.Target> selectMarker() {
        if (!hasMarkerContainers()) {
            selectedMarkerContainer = null;
            return Optional.empty();
        }
        MarkerContainerScanAction.Target target = markerTargets.get(markerCursor++);
        selectedMarkerContainer = target.target();
        return Optional.of(target);
    }

    public synchronized Optional<ContainerTarget> selectedMarkerContainer() {
        return Optional.ofNullable(selectedMarkerContainer);
    }

    public synchronized void recordContainerRead(
            ContainerTarget target,
            Set<String> itemIds
    ) {
        MarkerContainerScanAction.Target marker = markerTargets.stream()
                .filter(candidate -> candidate.target().equals(target))
                .findFirst()
                .orElse(null);
        if (marker != null) {
            for (UUID bindingId : marker.bindingIds()) {
                markerCache.computeIfAbsent(
                        bindingId,
                        ignored -> new LinkedHashMap<>()
                ).put(target.position(), java.util.Collections.unmodifiableSet(
                        new LinkedHashSet<>(itemIds)));
            }
            readMarkerPositions.add(target.position());
        }
        lastContainerRead = String.join(",", itemIds);
    }

    public synchronized String lastContainerRead() {
        return lastContainerRead;
    }

    public synchronized void saveMarkerCache() {
        markerCache = copyMarkerCache(markerCache);
    }

    public synchronized Map<UUID, Map<BlockPosition, Set<String>>> markerCache() {
        return copyMarkerCache(markerCache);
    }

    public synchronized void recordCacheUpdate(UUID regionId, int itemCount) {
        if (regionId == null || itemCount <= 0) {
            return;
        }
        cacheUpdates.merge(regionId, itemCount, Math::addExact);
    }

    public synchronized Map<UUID, Integer> consumeCacheUpdates() {
        Map<UUID, Integer> result = Map.copyOf(cacheUpdates);
        cacheUpdates.clear();
        return result;
    }

    public synchronized Map<String, Integer> copyLedger(String source) {
        return itemsForSource(source);
    }

    private static int total(Map<String, Integer> ledger) {
        int result = 0;
        for (int count : ledger.values()) {
            result = Math.addExact(result, count);
        }
        return result;
    }

    private static Map<UUID, Map<BlockPosition, Set<String>>> copyMarkerCache(
            Map<UUID, Map<BlockPosition, Set<String>>> source
    ) {
        Map<UUID, Map<BlockPosition, Set<String>>> result = new LinkedHashMap<>();
        for (Map.Entry<UUID, Map<BlockPosition, Set<String>>> entry
                : source.entrySet()) {
            result.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        }
        return result;
    }
}



