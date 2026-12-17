package dev.stowling.client.automation;

import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.automation.ClassificationOverflowCapacity;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.MaterialBatch;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.automation.ContainerVisitPlan;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.PickupReceipt;
import dev.stowling.automation.EmptyBoxSupplyPlan;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.ShulkerTransferPlanner;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerOperationsPort.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletableFuture;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.automation.CachePackingBatchPlan;
import dev.stowling.automation.PartialBoxSourcePlan;
import dev.stowling.automation.RobotWarehousePackingPlan;
import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.RecordedStorageCapacity;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.v2.config.StorageSettingsStore;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.StorageAutomationSettings;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.ClassificationRouting;
import dev.stowling.v2.model.TaskCleanupRouting;
import dev.stowling.v2.runtime.modules.ContainerBatchWithdrawal;
import dev.stowling.v2.runtime.modules.CountedWithdrawal;
import dev.stowling.v2.runtime.modules.StorageAutomationPort;
import dev.stowling.v2.runtime.modules.WarehouseAccess;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import dev.stowling.v2.runtime.modules.WarehouseRoute;
import dev.stowling.v2.runtime.modules.WarehouseWithdrawal;
import dev.stowling.v2.runtime.modules.WarehouseDepositRange;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.CacheLocations;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/** Shared packing and cleanup coordinator. One active task owns the client's interaction slot. */
public final class MinecraftStorageAutomation implements StorageAutomationPort {
    private final Minecraft minecraft;
    private final MinecraftWarehouseManagement warehouses;

    @Override
    public WarehouseStock warehouse(TaskRunWorkspace workspace) {
        return warehouses.stock(workspace);
    }

    @Override
    public WarehouseModule warehouseManagement(TaskExecutionContext context) {
        return warehouses.requests(context, containerAccess, shulkerOperations(context), target ->
                placementConstraints(context, target, target.storagePolicy().packingArea(),
                        locations.taskStorage(context).fallbackPackingPosition()),
                ref -> locations.materialSources(context, ref));
    }

    private PlacementConstraints placementConstraints(TaskExecutionContext context, ContainerTarget target,
            AreaBounds area, BlockPosition fallback) {
        var forbidden = new LinkedHashSet<BlockPosition>();
        var reservedStands = new LinkedHashSet<BlockPosition>();
        context.categoryZones().values().forEach(zone -> zone.bindings().forEach(binding -> {
            addPositions(forbidden, binding.markerArea());
            addPositions(forbidden, binding.storageArea());
            if (binding.standingArea() != null) addPositions(reservedStands, binding.standingArea());
        }));
        return constraints(context.shulkerPolicy(), minecraft.level.dimension().identifier().toString(),
                target, area, fallback, reservedStands, forbidden);
    }

    @Override
    public TaskModuleExecutor interact(TaskExecutionContext context, ContainerTarget target,
            ContainerInteraction request) {
        return containerAccess.interact(context, target, request);
    }

    @Override
    public TaskModuleExecutor withdrawUpTo(TaskExecutionContext context, ContainerTarget target,
            CountedWithdrawal request, Consumer<CountedWithdrawal.Receipt> settled) {
        return containerAccess.withdrawUpTo(context, target, request, settled);
    }

    private final MinecraftShulkerOperations shulkers;

    private ShulkerOperationsPort shulkerOperations(TaskExecutionContext context) {
        return shulkers.forAccount(context);
    }

    @Override
    public TaskModuleExecutor recoverShulkers(TaskExecutionContext context,
            RecoverRequest request, List<ContainerTarget> depositRange,
            Consumer<BatchRecoveryResult> settled) {
        var range = ContainerTarget.distinct(depositRange);
        return recoverShulkers(context, request, () -> range, settled);
    }

    private TaskModuleExecutor recoverShulkers(TaskExecutionContext context, RecoverRequest request,
            Supplier<List<ContainerTarget>> depositRange, Consumer<BatchRecoveryResult> settled) {
        var operations = shulkerOperations(context);
        return new WarehouseShulkerRecovery(request, operations::recover,
                () -> shulkers.shulkerControl().takeOver(context.workspace().inventoryAccount().ownerId()),
                need -> new RecoverySpaceDeposit(minecraft, containerAccess, context, depositRange.get(),
                        need.remainingHandles().getFirst().dimensionId(), request.excludeLockedSlots(),
                        need.requiredFreeSlots()), settled);
    }

    private final StorageSettingsStore settings;
    private final dev.stowling.automation.ContainerRegionPort containerRegions;
    private final MinecraftContainerModule containerAccess;
    static final class IntakeStash {
        final ContainerTarget supply;
        final PlacementConstraints constraints;
        final String withdrawnBox;
        Map<String, Integer> remaining;
        Map<String, Integer> unconfirmed = Map.of();
        PlacedBox placed;
        boolean placementUnconfirmed;

        IntakeStash(ContainerTarget supply, PlacementConstraints constraints, Map<String, Integer> deposited,
                Map<String, Integer> withdrawn) {
            this.supply = supply;
            this.constraints = constraints;
            this.remaining = Map.copyOf(deposited);
            this.withdrawnBox = withdrawn.keySet().stream().findFirst().orElse(null);
        }

        CompletionStage<PlaceResult> trackPlacement(CompletionStage<PlaceResult> placement) {
            return placement.thenApply(result -> {
                if (!result.placed().isEmpty()) placed = result.placed().getFirst();
                placementUnconfirmed = result.unconfirmed() != null;
                return result;
            });
        }

        void makeRestoreSpace(Consumer<PlacedBox> usePlaced, Consumer<String> placeWithdrawn) {
            if (placed != null) usePlaced.accept(placed);
            else if (withdrawnBox != null && !placementUnconfirmed) placeWithdrawn.accept(withdrawnBox);
            else throw new IllegalStateException("暂存物仍在供应箱，请腾出一格后继续收尾");
        }

        void settleWithdrawal(Map<String, Integer> requested, Map<String, Integer> confirmed) {
            var left = new LinkedHashMap<>(requested);
            confirmed.forEach((key, count) -> left.compute(key, (ignored, wanted) -> wanted - count));
            left.values().removeIf(count -> count == 0);
            remaining = Map.copyOf(left);
        }
    }

    private final Map<UUID, List<IntakeStash>> intakeStashes = new LinkedHashMap<>();
    private final WarehouseLocations locations;

    public MinecraftStorageAutomation(Minecraft minecraft, StorageSettingsStore settings) {
        this(minecraft, settings, (region, types, volume) ->
                dev.stowling.automation.ContainerScanResult.failure("区域扫描组件不可用"));
    }

    public MinecraftStorageAutomation(Minecraft minecraft, StorageSettingsStore settings,
            dev.stowling.automation.ContainerRegionPort containerRegions) {
        this(minecraft, settings, containerRegions, () -> null);
    }

    public MinecraftStorageAutomation(Minecraft minecraft, StorageSettingsStore settings,
            dev.stowling.automation.ContainerRegionPort containerRegions,
            Supplier<WarehouseInventory> warehouse) {
        this(minecraft, settings, containerRegions, warehouse, warehouse);
    }

    public MinecraftStorageAutomation(Minecraft minecraft, StorageSettingsStore settings,
            dev.stowling.automation.ContainerRegionPort containerRegions,
            Supplier<WarehouseInventory> warehouse, Supplier<WarehouseInventory> materialWarehouse) {
        this(minecraft, settings, containerRegions, warehouse, materialWarehouse,
                new MinecraftContainerModule(minecraft));
    }

    public MinecraftStorageAutomation(Minecraft minecraft, StorageSettingsStore settings,
            dev.stowling.automation.ContainerRegionPort containerRegions,
            Supplier<WarehouseInventory> warehouse, Supplier<WarehouseInventory> materialWarehouse,
            MinecraftContainerModule containerAccess) {
        this(minecraft, settings, containerRegions, new MinecraftWarehouseManagement(minecraft,
                warehouse, materialWarehouse, warehouse), containerAccess);
    }

    public MinecraftStorageAutomation(Minecraft minecraft, StorageSettingsStore settings,
            dev.stowling.automation.ContainerRegionPort containerRegions,
            MinecraftWarehouseManagement warehouses, MinecraftContainerModule containerAccess) {
        this(minecraft, settings, containerRegions, warehouses, containerAccess,
                new MinecraftShulkerOperations(minecraft, containerAccess));
    }

    public MinecraftStorageAutomation(Minecraft minecraft, StorageSettingsStore settings,
            dev.stowling.automation.ContainerRegionPort containerRegions,
            MinecraftWarehouseManagement warehouses, MinecraftContainerModule containerAccess,
            MinecraftShulkerOperations shulkers) {
        this.containerAccess = containerAccess;
        this.shulkers = shulkers;
        this.minecraft = minecraft;
        this.settings = settings;
        this.containerRegions = containerRegions;
        this.warehouses = warehouses;
        locations = new WarehouseLocations(minecraft, settings, containerRegions);
    }

    @Override
    public boolean cleanupEnabled() {
        return settings.resolved().cleanupEnabled();
    }

    @Override
    public boolean hasTemporaryResources(UUID owner) {
        return shulkers.shulkerControl().hasTemporaryResources(owner) || intakeStashes.containsKey(owner);
    }

    @Override
    public void releaseTemporaryResources(UUID owner) {
        shulkers.shulkerControl().release(owner, Set.of());
        intakeStashes.remove(owner);
    }

    @Override
    public void adoptTemporaryResources(UUID previousOwner, UUID nextOwner) {
        shulkers.shulkerControl().transfer(previousOwner, nextOwner);
        var stashes = intakeStashes.remove(previousOwner);
        if (stashes != null) intakeStashes.computeIfAbsent(nextOwner, ignored -> new ArrayList<>()).addAll(stashes);
    }

    @Override
    public boolean isRecoveryDrop(DroppedItem item) {
        return minecraft.level != null && shulkers.shulkerControl().isRecoveryDrop(
                minecraft.level.dimension().identifier().toString(), item);
    }

    @Override
    public boolean receivedPickup(PickupReceipt receipt) {
        return shulkers.shulkerControl().receivedPickup(receipt);
    }

    @Override
    public List<ContainerTarget> temporaryContainers() {
        return locations.resolve(settings.resolved().temporaryContainers(), settings.temporaryRegions(),
                Set.copyOf(settings.resolved().emptyBoxContainers()), "暂存");
    }

    @Override
    public TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
            Map<String, Integer> items) {
        if (target.storagePolicy().mode() == StorageMode.NORMAL) {
            return new PlainDeposit(context, target, items);
        }
        return new Packing(context, target, items);
    }

    private final class PlainDeposit extends Session {
        private final ContainerTarget target;
        private final Map<String, Integer> items;

        PlainDeposit(TaskExecutionContext context, ContainerTarget target,
                Map<String, Integer> items) {
            super(context, null, true);
            this.target = target;
            this.items = Map.copyOf(items);
        }

        @Override
        void initialize() {
            transfer(target, items, false, (contents, moved) -> {
                if (!moved.equals(items)) {
                    context.workspace().markTargetUnavailable(target, "分类目标未能接收全部余量");
                }
            });
        }
    }

    @Override
    public TaskModuleExecutor craftRestock(TaskExecutionContext context,
            dev.stowling.v2.model.CraftRestockConfig config,
            Consumer<dev.stowling.v2.model.CraftRestockResult> save) {
        var game = new MinecraftRestockWork(minecraft, context, config,
                containerAccess, shulkerOperations(context),
                (anchor, area) -> placementConstraints(context, anchor, area, null));
        return new CraftRestockRound(context.workspace().runId(), config, game, save);
    }

    @Override
    public TaskModuleExecutor organize(TaskExecutionContext context, List<ContainerTarget> targets,
            List<ContainerTarget> overflow, List<ContainerTarget> emptyBoxes) {
        return new OrganizationModule(context, containerAccess, containerAccess::rearrange, shulkerOperations(context),
                target -> placementConstraints(context, target, target.storagePolicy().packingArea(),
                        locations.taskStorage(context).fallbackPackingPosition()),
                targets, overflow, emptyBoxes);
    }

    @Override
    public TaskModuleExecutor restoreQuota(TaskExecutionContext context, ContainerTarget target,
            List<ContainerTarget> overflow, List<ContainerTarget> emptyBoxes) {
        return restoreQuota(context, target, overflow, emptyBoxes, null);
    }

    @Override
    public TaskModuleExecutor restoreQuota(TaskExecutionContext context, ContainerTarget target,
            List<ContainerTarget> overflow, List<ContainerTarget> emptyBoxes, QuotaDelivery delivery) {
        return new OrganizationModule(context, containerAccess, containerAccess::rearrange,
                shulkerOperations(context), bin -> placementConstraints(context, bin,
                        bin.storagePolicy().packingArea(), locations.taskStorage(context).fallbackPackingPosition()),
                List.of(target), overflow, emptyBoxes).restoreQuotaOnly(delivery);
    }

    @Override
    public TaskModuleExecutor classifyItems(TaskExecutionContext context, TaskStep step) {
        return new IndependentClassification(minecraft, context, step,
                ClassificationRouting.fromParameters(step.parameters()), warehouses, containerAccess,
                shulkerOperations(context), target -> placementConstraints(context, target,
                        target.storagePolicy().packingArea(), locations.taskStorage(context).fallbackPackingPosition()));
    }

    @Override
    public TaskModuleExecutor collectMaterials(TaskExecutionContext context, TaskStep step) {
        return new MaterialCollection(context, step);
    }

    @Override
    public TaskModuleExecutor withdrawItems(TaskExecutionContext context, WithdrawalRequest request,
            Consumer<WithdrawalBatchResult> settled) {
        return new WarehouseWithdrawal(context, request, () -> unpackMixedBox(context, request.target()), settled);
    }

    private Optional<TaskModuleExecutor> unpackMixedBox(TaskExecutionContext context,
            ContainerTarget cache) {
        if (context.workspace().cacheContents(cache).isEmpty()) {
            return Optional.of(new Session(context) {
                @Override
                void initialize() {
                    readCache(cache, contents -> {
                        unpackMixedBox(context, cache).ifPresent(action ->
                                steps.add(new Step(action, () -> {})));
                    });
                }
            });
        }
        Set<String> present = context.workspace().cacheContents(cache)
                .map(Map::keySet).orElse(Set.of());
        if (context.workspace().unstackableClassification()) {
            boolean hasFilledBox = present.stream().anyMatch(key ->
                    ItemIdentity.isBox(key) && !context.workspace().isEmptyBox(key));
            return hasFilledBox && !context.workspace().remainingCacheCategories(cache).isEmpty()
                    ? Optional.of(new CacheBoxBatch(context, cache)) : Optional.empty();
        }
        Set<String> keys = context.workspace().mixedBoxWithdrawalItems(cache, present);
        List<String> ordered = new ArrayList<>(context.workspace().classificationItemOrder(keys));
        keys.stream().filter(key -> !ordered.contains(key)).forEach(ordered::add);
        for (String key : ordered) {
            if (context.workspace().isEmptyBox(key)
                    || context.workspace().isMixedClassificationBox(key)) continue;
            String category = context.workspace().classificationCategory(key);
            List<ContainerTarget> targets = context.workspace().classificationTargets(category);
            if (targets.isEmpty()) continue;
            ContainerTarget destination = targets.getFirst();
            if (packsAtCache(destination.storagePolicy())) {
                return Optional.of(new CachePackingBatch(context, cache, category, destination));
            }
        }
        return keys.stream().anyMatch(key -> ItemIdentity.isBox(key) && !context.workspace().isEmptyBox(key))
                || present.stream().anyMatch(context.workspace()::isMixedClassificationBox)
                || context.workspace().hasExactClassifications() && present.stream()
                        .anyMatch(key -> ItemIdentity.isBox(key) && !context.workspace().isEmptyBox(key))
                ? Optional.of(new CacheBoxBatch(context, cache)) : Optional.empty();
    }

    private static boolean packsAtCache(StoragePolicy policy) {
        return policy.mode() == StorageMode.MIXED || policy.mode() == StorageMode.BOX_ONLY;
    }

    @Override
    public Comparator<ContainerTarget> storageOrder(Map<String, Integer> items) {
        if (minecraft.player == null || items.isEmpty()) {
            return StorageAutomationPort.super.storageOrder(items);
        }
        WarehouseInventory snapshot = warehouses.history();
        Map<BlockPosition, WarehouseInventory.Container> records = warehouses.currentDimensionIndex(snapshot);
        Map<String, Integer> stackSizes = new LinkedHashMap<>();
        for (ItemStack stack : inventoryStacks()) {
            stackSizes.put(MinecraftItemIdentity.key(stack), stack.getMaxStackSize());
        }
        return Comparator.<ContainerTarget>comparingInt(target -> RecordedStorageCapacity.rank(
                        records.get(target.position()), target.storagePolicy(), items, stackSizes))
                .thenComparingDouble(this::storageDistance)
                .thenComparingDouble(target -> target.entrances().stream()
                        .mapToDouble(this::distance).min().orElseThrow());
    }

    private double storageDistance(ContainerTarget target) {
        AreaBounds area = target.standingArea();
        if (area == null) {
            return target.entrances().stream().mapToDouble(this::distance).min().orElseThrow();
        }
        BlockPos feet = minecraft.player.blockPosition();
        return distance(new BlockPosition(Math.clamp(feet.getX(), area.minX(), area.maxX()),
                Math.clamp(feet.getY(), area.minY(), area.maxY()),
                Math.clamp(feet.getZ(), area.minZ(), area.maxZ())));
    }

    @Override
    public Comparator<ContainerTarget> pickupCacheOrder() {
        return Comparator.comparingDouble(this::storageDistance);
    }

    @Override
    public TaskModuleExecutor cleanup(TaskExecutionContext context) {
        return cleanup(context, false);
    }

    @Override
    public TaskModuleExecutor storeCacheIntake(TaskExecutionContext context,
            List<ContainerTarget> containers, boolean pack) {
        return new CacheIntake(context, containers, pack);
    }

    @Override
    public TaskModuleExecutor cleanup(TaskExecutionContext context, boolean overflowEnabled) {
        return cleanup(context, new TaskCleanupRouting(overflowEnabled, null, null, true));
    }

    @Override
    public TaskModuleExecutor cleanup(TaskExecutionContext context, TaskCleanupRouting routing) {
        return new Cleanup(context, routing);
    }

    @Override
    public TaskModuleExecutor overflow(TaskExecutionContext context, RegionDefinition cacheRegion) {
        return new Overflow(context, cacheRegion == null ? null
                : ResourceReference.of(ResourceType.REGION, cacheRegion.id()), false, null);
    }

    @Override
    public TaskModuleExecutor robotWarehouse(TaskExecutionContext context,
            RegionDefinition cacheRegion) {
        return robotWarehouse(context, cacheRegion, null);
    }

    @Override
    public TaskModuleExecutor robotWarehouse(TaskExecutionContext context,
            RegionDefinition cacheRegion, ResourceReference destination) {
        return robotWarehouseForCache(context, cacheRegion == null ? null
                : ResourceReference.of(ResourceType.REGION, cacheRegion.id()), destination);
    }

    @Override
    public TaskModuleExecutor robotWarehouseForCache(TaskExecutionContext context,
            ResourceReference cache, ResourceReference destination) {
        return robotWarehouseForCache(context, cache, destination, true);
    }

    @Override
    public TaskModuleExecutor robotWarehouseForCache(TaskExecutionContext context,
            ResourceReference cache, ResourceReference destination, boolean mixedBoxes) {
        return new Overflow(context, cache, true, destination, null, mixedBoxes);
    }

    @Override
    public TaskModuleExecutor routeClassificationRemainders(TaskExecutionContext context,
            ResourceReference cache, ResourceReference destination, String kind) {
        return new Overflow(context, cache, false, destination, kind);
    }

    @Override
    public TaskModuleExecutor routeClassificationRemainders(TaskExecutionContext context,
            ResourceReference cache, ResourceReference destination, String kind, boolean pack) {
        if (pack && !Set.of("OVERFLOW", "UNCLASSIFIABLE",
                dev.stowling.v2.model.ClassificationRemainderPolicy
                        .OVERFLOW_AND_UNCLASSIFIABLE).contains(kind)) {
            throw new IllegalArgumentException("该余物分流类型不支持打包");
        }
        return new Overflow(context, cache, pack, destination, kind);
    }

    @Override
    public TaskModuleExecutor settleEmptyBoxes(TaskExecutionContext context) {
        return new EmptyBoxSettlement(context);
    }

    @Override
    public TaskModuleExecutor refreshContainerCache(TaskExecutionContext context, TaskStep step) {
        var options = ContainerCacheRefresh.from(step.parameters());
        if (!options.markerOnly()) {
            String dimension = minecraft.level == null ? null : minecraft.level.dimension().identifier().toString();
            return new ContainerInventoryRefresh(context, options.targets(), dimension,
                    new WorldScanModule(minecraft)::scan, warehouseManagement(context), System::nanoTime,
                    options.smartRefresh());
        }
        if (!(containerRegions instanceof MinecraftContainerRegionScanner scanner)) {
            throw new IllegalStateException("区域扫描组件不可用");
        }
        return new MinecraftContainerCacheRefresh(minecraft, scanner, context, options);
    }

    @Override
    public boolean hasCacheInspection(TaskExecutionContext context, ContainerTarget target) {
        return confirmedCacheSnapshot(context, target).isPresent();
    }

    @Override
    public TaskModuleExecutor scanCacheContents(TaskExecutionContext context,
            List<ContainerTarget> containers) {
        return new CacheInventoryScan(context, containers);
    }

    @Override
    public Set<String> unstackableItems(TaskExecutionContext context, ContainerTarget cache) {
        CacheSnapshot snapshot = warehouses.lastSlotRead(context, cache)
                .orElseThrow(() -> new IllegalStateException("请先盘点缓存容器库存"));
        var present = context.workspace().warehouse().contents(cache).orElseThrow();
        return unstackableKeys(snapshot.stacks().stream()
                .filter(stack -> present.containsKey(MinecraftItemIdentity.key(stack))));
    }

    @Override
    public Set<String> carriedUnstackableItems(TaskExecutionContext context) {
        Set<String> owned = context.workspace().managedItems().keySet();
        return unstackableKeys(inventoryStacks().stream()
                .filter(stack -> owned.contains(MinecraftItemIdentity.key(stack))));
    }

    static Set<String> unstackableKeys(java.util.stream.Stream<ItemStack> stacks) {
        return stacks.flatMap(stack -> MinecraftItemIdentity.isBox(stack)
                        ? MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream()
                        : java.util.stream.Stream.of(stack))
                .filter(MinecraftStorageAutomation::isUnstackableItem)
                .map(MinecraftItemIdentity::key)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static boolean isUnstackableItem(ItemStack stack) {
        return !stack.isEmpty() && !MinecraftItemIdentity.isBox(stack)
                && stack.getMaxStackSize() == 1;
    }

    @Override
    public List<ContainerTarget> recoveryContainers(TaskExecutionContext context) {
        return locations.taskCleanupContainers(context, locations.taskStorage(context));
    }

    private static boolean sameContainer(ContainerTarget first, ContainerTarget second) {
        return first.entrances().stream().anyMatch(second.entrances()::contains);
    }

    private CacheSnapshot recordCacheContents(TaskExecutionContext context, ContainerTarget target,
            List<ItemStack> stacks) {
        List<ItemStack> occupied = stacks.stream().filter(stack -> !stack.isEmpty()).toList();
        occupied.stream().filter(MinecraftItemIdentity::isBox)
                .forEach(stack ->
                        context.workspace().recordClassificationBoxContents(
                                MinecraftItemIdentity.key(stack),
                                MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream()
                                        .map(MinecraftItemIdentity::key)
                                        .collect(java.util.stream.Collectors.toSet())));
        CacheSnapshot snapshot = CacheSnapshot.from(stacks.size(), occupied);
        context.workspace().recordCacheContents(target, snapshot);
        return snapshot;
    }

    private void rememberStorageCapacity(TaskExecutionContext context, ContainerTarget target,
            List<ItemStack> contents) {
        Set<String> full = new LinkedHashSet<>();
        StoragePolicy policy = target.storagePolicy();
        if (!contents.isEmpty() && policy.partialBoxDestinationRef() == null) {
            for (String category : context.workspace().acceptedItemsByContainer()
                    .getOrDefault(target, Set.of())) {
                String key = category.startsWith("=") ? category.substring(1) : category;
                int size = java.util.stream.Stream.concat(
                        contents.stream(), inventoryStacks().stream())
                        .filter(stack -> !stack.isEmpty())
                        .flatMap(stack -> MinecraftItemIdentity.isBox(stack)
                                ? MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream()
                                : java.util.stream.Stream.of(stack))
                        .filter(stack -> context.workspace().matchesClassificationItem(
                                MinecraftItemIdentity.key(stack),
                                Set.of(category)))
                        .findFirst().map(ItemStack::getMaxStackSize).orElse(64);
                boolean boxSpace = policy.mode() != StorageMode.NORMAL
                        && containsFittingStorageBox(contents, key, size);
                if (!ClassificationOverflowCapacity.hasSpace(policy, transferSlots(contents),
                        contents.size(), key, size, boxSpace)) full.add(category);
            }
        }
        context.workspace().recordConfirmedFullStorage(target, full);
    }

    private static boolean containsFittingStorageBox(List<ItemStack> contents, String key,
            int stackSize) {
        return contents.stream().filter(MinecraftItemIdentity::isBox)
                .filter(stack -> ItemIdentity.category(key).equals(MinecraftItemIdentity.boxCategory(stack)))
                .anyMatch(stack -> !ShulkerTransferPlanner.fitting(boxSlots(stack),
                        StoragePackingPlanner.BOX_SLOTS, Map.of(key, 1),
                        Map.of(key, stackSize)).isEmpty());
    }

    private Optional<List<ItemStack>> confirmedStorageContents(TaskExecutionContext context,
            ContainerTarget target) {
        return confirmedCacheSnapshot(context, target).map(snapshot -> {
            List<ItemStack> contents = new ArrayList<>(snapshot.stacks());
            while (contents.size() < snapshot.slots()) contents.add(ItemStack.EMPTY);
            return List.copyOf(contents);
        });
    }

    private Optional<List<ItemStack>> confirmedCacheContents(TaskExecutionContext context,
            ContainerTarget target) {
        return confirmedCacheSnapshot(context, target).map(CacheSnapshot::stacks);
    }

    private Optional<CacheSnapshot> confirmedCacheSnapshot(TaskExecutionContext context,
            ContainerTarget target) {
        return warehouses.lastSlotRead(context, target).filter(snapshot ->
                context.workspace().cacheContents(target).filter(snapshot.counts()::equals).isPresent());
    }

    @Override
    public List<ContainerTarget> partialBoxSources(TaskExecutionContext context,
            List<ContainerTarget> targets) {
        List<ContainerTarget> sources = new ArrayList<>();
        Set<String> visited = new java.util.HashSet<>();
        for (ContainerTarget target : targets) {
            StoragePolicy policy = target.storagePolicy();
            if (policy.mode() != StorageMode.NORMAL && policy.partialBoxDestinationRef() != null
                    && visited.add(policy.partialBoxDestinationRef())) {
                sources.addAll(locations.partialBoxContainers(context, policy, locations.taskStorage(context)));
            }
        }
        return EmptyBoxSupplyPlan.sources(sources, null, List.of());
    }

    @FunctionalInterface
    private interface BoxPlacement {
        void place(ItemStack box, Consumer<PlacedBox> after);
    }

    private abstract class Session implements TaskModuleExecutor {
        final TaskExecutionContext context;
        final StorageAutomationSettings configuration;
        final Deque<Step> steps = new ArrayDeque<>();
        Step current;
        private WarehouseVisit containerVisit;
        private ContainerTarget previousTarget;
        boolean stopping;
        TaskModuleResult terminal;
        final Map<BlockPosition, CacheSnapshot> cacheSnapshots;
        private boolean initialized;
        private final MinecraftStorageSession containerSession;
        final MinecraftContainerModule.Storage containerRequests;

        Session(TaskExecutionContext context) {
            this(context, null);
        }

        Session(TaskExecutionContext context, Map<BlockPosition, CacheSnapshot> cacheSnapshots) {
            this(context, cacheSnapshots, false);
        }

        Session(TaskExecutionContext context, Map<BlockPosition, CacheSnapshot> cacheSnapshots,
                boolean reuseContainers) {
            this.context = context;
            this.configuration = locations.taskStorage(context);
            this.cacheSnapshots = cacheSnapshots;
            containerRequests = warehouses.storage(context, containerAccess);
            containerSession = reuseContainers
                    ? containerAccess.storageSession() : null;
        }

        final PlacementConstraints placementConstraints(ContainerTarget target, AreaBounds area) {
            return MinecraftStorageAutomation.this.placementConstraints(context, target, area,
                    configuration.fallbackPackingPosition());
        }

        final BoxPlacement planPlacement(ContainerTarget target, AreaBounds allowed) {
            var constraints = placementConstraints(target, allowed);
            return (box, after) -> placeAt(constraints, MinecraftItemIdentity.key(box), null, after);
        }

        final void placeAt(PlacementConstraints constraints, String key, IntakeStash stash, Consumer<PlacedBox> after) {
            var request = new PlaceRequest(owner(), PlacementMode.TEMPORARY, List.of(key), constraints);
            awaitOperation(() -> {
                var placement = shulkerOperations(context).place(request);
                return stash == null ? placement : stash.trackPlacement(placement);
            }, result -> switch (result.status()) {
                case PLACED -> TaskModuleResult.succeeded("临时潜影盒已放置");
                case FAILED -> TaskModuleResult.failed("潜影盒放置失败：" + result.reason());
                case UNCONFIRMED, STOPPED -> result.unconfirmed() != null
                        ? TaskModuleResult.unconfirmed("潜影盒放置点击未确认", Map.of(key, 1))
                        : TaskModuleResult.failed("潜影盒放置已停止");
            }, result -> after.accept(result.placed().getFirst()));
        }

        // The runtime advances the operation. Sessions only submit, observe its receipt, or ask it to stop.
        final <T> void awaitOperation(Supplier<CompletionStage<T>> submit, Function<T, TaskModuleResult> settle,
                Consumer<T> after) {
            var operation = new TaskModuleExecutor() {
                private CompletableFuture<T> pending;
                private TaskModuleResult result;
                public TaskModuleResult start() { return tick(); }
                public TaskModuleResult tick() {
                    if (result != null) return result;
                    if (pending == null) pending = submit.get().toCompletableFuture();
                    if (!pending.isDone()) return TaskModuleResult.waiting("等待潜影盒作业回执");
                    return result = settle.apply(pending.join());
                }
                public boolean safeToStop() { return pending == null || pending.isCompletedExceptionally() || result != null; }
                public void cancel() { shulkers.shulkerControl().takeOver(owner()); }
                void advance() { after.accept(pending.join()); }
            };
            steps.add(new Step(operation, operation::advance));
        }

        abstract void initialize();

        final String classificationCategory(String key) {
            return context.workspace().classificationCategory(key);
        }

        final String classificationCategory(ItemStack stack) {
            return MinecraftItemIdentity.category(stack);
        }

        final String classificationBoxCategory(ItemStack stack) {
            return MinecraftItemIdentity.boxCategory(stack);
        }

        final boolean isMixedClassificationBox(String key) {
            return context.workspace().isMixedClassificationBox(key);
        }

        final boolean isEmptyBox(ItemStack stack) {
            return MinecraftItemIdentity.isBox(stack)
                    && context.workspace().isEmptyBox(MinecraftItemIdentity.key(stack));
        }

        final ItemStack ownedEmptyBox(Map<String, Integer> owned) {
            return inventoryStacks().stream().filter(this::isEmptyBox)
                    .filter(stack -> owned.getOrDefault(MinecraftItemIdentity.key(stack), 0) > 0)
                    .findFirst().orElse(ItemStack.EMPTY);
        }

        final int emptyCount(Map<String, Integer> counts) {
            return EmptyBoxSupplyPlan.emptyCount(counts);
        }

        final boolean cleanupAvailable() {
            return configuration.cleanupEnabled()
                    || context.workspace().cleanupPolicy().destinationRef() != null;
        }

        TaskModuleResult completionResult() {
            return TaskModuleResult.succeeded(completionMessage());
        }

        String completionMessage() {
            return "储存操作完成";
        }

        @Override
        public TaskModuleResult start() {
            if (initialized) return tick();
            initialized = true;
            try {
                initialize();
                return tick();
            } catch (RuntimeException exception) {
                closeContainerSession();
                terminal = TaskModuleResult.failed(exception.getMessage());
                return terminal;
            }
        }

        @Override
        public TaskModuleResult tick() {
            if (!initialized) return start();
            if (terminal != null) {
                return terminal;
            }
            try {
                if (stopping && safeToStop()) {
                    closeContainerSession();
                    return TaskModuleResult.succeeded("操作已确认，交给全局收尾");
                }
                if (current == null) {
                    current = steps.pollFirst();
                    if (current == null) {
                        closeContainerSession();
                        terminal = completionResult();
                        return terminal;
                    }
                }
                if (!(current.action instanceof MinecraftContainerModule.StorageRequest)) {
                    closeContainerSession();
                }
                TaskModuleResult result;
                if (current.action instanceof MinecraftContainerModule.StorageRequest access) {
                    if (containerVisit == null) {
                        prepareContainerVisit(access.target());
                        containerVisit = new WarehouseVisit(context.navigation(), access.target(), () -> access);
                    }
                    result = containerVisit.tick();
                    if (result.state() != TaskModuleState.WAITING && result.state() != TaskModuleState.RUNNING) {
                        containerVisit = null;
                    }
                } else {
                    result = current.action.tick();
                }
                if (terminal != null) return terminal;
                if (current.action instanceof MinecraftContainerModule.StorageRequest access) {
                    observeVisit(access, result);
                }
                if (result.state() == TaskModuleState.SUCCEEDED) {
                    Runnable after = current.after;
                    current = null;
                    if (!stopping) {
                        after.run();
                    }
                    return terminal != null ? terminal : TaskModuleResult.waiting("正在确认储存流程");
                }
                if (result.state() == TaskModuleState.SKIPPED) {
                    if (this instanceof Cleanup cleanup) {
                        cleanup.skippedRecovery = result;
                        Runnable after = current.after;
                        current = null;
                        if (!stopping) after.run();
                        return TaskModuleResult.waiting("已结束本次回收，继续存回其余物品");
                    }
                    closeContainerSession();
                    terminal = result;
                    return result;
                }
                if (result.state() == TaskModuleState.FAILED) {
                    if (result.unconfirmed().isEmpty() && current.failed != null && current.action.safeToStop()) {
                        Runnable failed = current.failed;
                        current = null;
                        failed.run();
                        return terminal != null ? terminal : TaskModuleResult.waiting("正在确认储存流程");
                    }
                    closeContainerSession();
                    terminal = result;
                }
                return result;
            } catch (RuntimeException exception) {
                closeContainerSession();
                terminal = TaskModuleResult.failed("储存操作失败：" + exception.getMessage());
                return terminal;
            }
        }

        private void observeVisit(MinecraftContainerModule.StorageRequest access, TaskModuleResult result) {
            if (restoringStash != null && result.state() != TaskModuleState.WAITING && result.state() != TaskModuleState.RUNNING) {
                restoringStash.unconfirmed = result.unconfirmed();
                restoringStash = null;
            }
            if (!result.unconfirmed().isEmpty()) context.workspace().warehouse().forget(access.target());
            else if (access.hasFinalObservation()) refreshCacheSnapshot(access);
        }

        final void depositRange(List<ContainerTarget> targets, Map<String, Integer> items, boolean skipFailed,
                Consumer<WarehouseDepositRange<MinecraftContainerModule.StorageRequest>> after) {
            var range = new WarehouseDepositRange<>(context.navigation(), targets, items, skipFailed,
                    (target, requested) -> {
                        prepareContainerVisit(target);
                        if (this instanceof Cleanup && context.workspace().restrictedCleanup()) {
                            return new CheckedDeposit(minecraft, context.workspace(), containerRequests, target, requested);
                        }
                        return containerRequests.transfer(target, requested, false, containerSession);
                    },
                    this::observeVisit);
            steps.add(new Step(range, () -> after.accept(range)));
        }

        private void refreshCacheSnapshot(MinecraftContainerModule.StorageRequest access) {
            ContainerTarget target = access.target();
            boolean inPackingPlan = cacheSnapshots != null
                    && cacheSnapshots.containsKey(target.position());
            List<ItemStack> contents = access.contents();
            boolean classificationTarget = context.workspace().acceptedItemsByContainer().containsKey(target);
            if (classificationTarget) rememberStorageCapacity(context, target, contents);
            if (!inPackingPlan && !classificationTarget && context.workspace().cacheContents(target).isEmpty()
                    && context.workspace().containerScan().stream()
                            .flatMap(scan -> scan.containers().stream())
                            .noneMatch(cache -> sameContainer(cache, target))) {
                context.workspace().warehouse().observe(target, CacheSnapshot.from(contents));
                return;
            }
            CacheSnapshot snapshot = recordCacheContents(context, target, contents);
            if (inPackingPlan) cacheSnapshots.put(target.position(), snapshot);
        }

        private void prepareContainerVisit(ContainerTarget target) {
            if (!target.equals(previousTarget)) closeContainerSession();
            previousTarget = target;
        }

        private void closeContainerSession() {
            if (containerSession != null) containerSession.close();
        }

        final void read(ContainerTarget target, Consumer<List<ItemStack>> after) {
            read(target, after, null);
        }

        final void read(ContainerTarget target, Consumer<List<ItemStack>> after, Runnable failed) {
            MinecraftContainerModule.StorageRequest access = containerRequests.read(target, containerSession);
            steps.add(new Step(access, () -> after.accept(access.contents()), failed));
        }

        final void readCache(ContainerTarget target, Consumer<List<ItemStack>> after) {
            read(target, contents -> {
                if (confirmedCacheContents(context, target).isEmpty()) {
                    recordCacheContents(context, target, contents);
                }
                after.accept(contents);
            });
        }

        final void transfer(ContainerTarget target, Map<String, Integer> items, boolean withdraw,
                Runnable after) {
            transfer(target, items, withdraw, contents -> after.run());
        }

        final void transfer(ContainerTarget target, Map<String, Integer> items, boolean withdraw,
                Consumer<List<ItemStack>> after) {
            transfer(target, items, withdraw, (contents, moved) -> after.accept(contents));
        }

        final void transfer(ContainerTarget target, Map<String, Integer> items, boolean withdraw,
                java.util.function.BiConsumer<List<ItemStack>, Map<String, Integer>> after) {
            if (items.isEmpty()) {
                after.accept(List.of(), Map.of());
                return;
            }
            var access = containerRequests.transfer(target, items, withdraw, containerSession);
            steps.add(new Step(access, () -> after.accept(access.contents(), access.transferred())));
        }

        final void withdrawEmptyBox(int index, Consumer<ItemStack> after) {
            List<ContainerTarget> supplies = locations.emptyBoxSources(context);
            if (index >= supplies.size()) {
                throw new IllegalStateException("空潜影盒供应不足，剩余物品等待收尾");
            }
            ContainerTarget supply = supplies.get(index);
            if (context.workspace().cacheContents(supply)
                    .map(items -> items.keySet().stream().noneMatch(context.workspace()::isEmptyBox))
                    .orElse(false)) {
                withdrawEmptyBox(index + 1, after);
                return;
            }
            read(supply, contents -> {
                ItemStack emptyBox = contents.stream()
                        .filter(this::isEmptyBox)
                        .findFirst().map(ItemStack::copy).orElse(ItemStack.EMPTY);
                if (emptyBox.isEmpty()) {
                    withdrawEmptyBox(index + 1, after);
                    return;
                }
                String key = MinecraftItemIdentity.key(emptyBox);
                MinecraftContainerModule.StorageRequest access = containerRequests.withdrawEmptyBox(supply, key);
                Runnable confirmed = () -> {
                    if (access.transferred().getOrDefault(key, 0) == 1) {
                        after.accept(emptyBox);
                    } else {
                        withdrawEmptyBox(index + 1, after);
                    }
                };
                steps.add(new Step(access, confirmed, confirmed));
            }, () -> withdrawEmptyBox(index + 1, after));
        }

        final void findPartialBox(List<ContainerTarget> sources, int index, String category,
                Set<String> skipped,
                java.util.function.BiConsumer<ContainerTarget, ItemStack> after) {
            if (index >= sources.size()) {
                after.accept(null, ItemStack.EMPTY);
                return;
            }
            ContainerTarget source = sources.get(index);
            Consumer<List<ItemStack>> select = contents -> {
                ItemStack found = contents.stream().filter(stack ->
                        MinecraftItemIdentity.isBox(stack)
                                && category.equals(classificationBoxCategory(stack))
                                && !MinecraftItemIdentity.full(stack)
                                && !skipped.contains(MinecraftItemIdentity.key(stack)))
                        .max(Comparator.comparingInt(MinecraftStorageAutomation::insideCount))
                        .map(ItemStack::copy).orElse(ItemStack.EMPTY);
                if (found.isEmpty()) {
                    findPartialBox(sources, index + 1, category, skipped, after);
                } else {
                    after.accept(source, found);
                }
            };
            confirmedCacheContents(context, source).ifPresentOrElse(select,
                    () -> read(source, select,
                            () -> findPartialBox(sources, index + 1, category, skipped, after)));
        }

        final void storePackedBox(ContainerTarget target, ItemStack box,
                Consumer<List<ItemStack>> after) {
            storePackedBox(target, box, List.of(), after);
        }

        final void storePackedBoxOrConfirmFull(ContainerTarget target, ItemStack box,
                String category, Consumer<List<ItemStack>> after, Runnable onConfirmedFull) {
            if (isEmptyBox(box)) {
                storePackedBox(target, box, List.of(), after);
                return;
            }
            List<ContainerTarget> destinations = MinecraftItemIdentity.full(box)
                    || target.storagePolicy().partialBoxDestinationRef() == null
                    ? List.of(target)
                    : locations.partialBoxContainers(context, target.storagePolicy(), configuration);
            storePackedBox(target, box, destinations, 0, after, () -> {
                context.workspace().recordConfirmedFullStorage(target, Set.of(category));
                onConfirmedFull.run();
            });
        }

        final void storePackedBox(ContainerTarget target, ItemStack box,
                List<ContainerTarget> stagingFallbacks, Consumer<List<ItemStack>> after) {
            if (isEmptyBox(box)) {
                storeEmptyBox(box, emptyBoxReturns(null), 0, () -> {
                    if (target.storagePolicy().mode() == StorageMode.BOX_ONLY) {
                        after.accept(List.of());
                    } else {
                        read(target, after);
                    }
                });
                return;
            }
            List<ContainerTarget> destinations = MinecraftItemIdentity.full(box)
                    || target.storagePolicy().partialBoxDestinationRef() == null
                    ? List.of(target)
                    : locations.partialBoxContainers(context, target.storagePolicy(), configuration);
            if (!stagingFallbacks.isEmpty()) {
                List<ContainerTarget> candidates = new ArrayList<>(destinations);
                candidates.addAll(stagingFallbacks);
                destinations = EmptyBoxSupplyPlan.sources(candidates, null, List.of());
            }
            storePackedBox(target, box, destinations, 0, after, null);
        }

        private void storePackedBox(ContainerTarget target, ItemStack box,
                List<ContainerTarget> destinations, int index, Consumer<List<ItemStack>> after,
                Runnable onFull) {
            if (index >= destinations.size()) {
                if (onFull != null) {
                    onFull.run();
                    return;
                }
                throw new IllegalStateException("所选储存位置无法接收潜影盒，等待全局收尾");
            }
            ContainerTarget destination = destinations.get(index);
            String key = MinecraftItemIdentity.key(box);
            MinecraftContainerModule.StorageRequest access = containerRequests.transfer(destination, Map.of(key, 1), false, null);
            Runnable confirmed = () -> {
                int moved = access.transferred().getOrDefault(key, 0);
                if (moved == 1) {
                    if (sameContainer(target, destination)) after.accept(access.contents());
                    else if (target.storagePolicy().mode() == StorageMode.BOX_ONLY) {
                        after.accept(List.of());
                    } else {
                        read(target, after);
                    }
                } else if (moved == 0) {
                    storePackedBox(target, box, destinations, index + 1, after, onFull);
                } else {
                    throw new IllegalStateException("潜影盒存入数量未确认，等待全局收尾");
                }
            };
            steps.add(new Step(access, confirmed, confirmed));
        }

        final int usableFreeSlots() {
            context.inventory().observe();
            return context.inventory().backpackContents().orElseThrow(
                    () -> new IllegalStateException("无法读取背包可用栏位")).freeSlots();
        }

        final List<ShulkerTransferPlanner.Slot> usableStacks() {
            var observed = context.inventory().observe().orElseThrow(
                    () -> new IllegalStateException("无法读取背包可用栏位"));
            var slots = observed.snapshot().slots();
            if (slots.isEmpty()) throw new IllegalStateException("无法读取背包可用栏位");
            var locked = context.inventory().lockedSlots();
            return slots.stream().filter(slot -> slot.count() > 0 && !locked.contains(slot.index()))
                    .map(slot -> new ShulkerTransferPlanner.Slot(slot.key(), slot.count(), slot.maxCount()))
                    .toList();
        }

        final int remainingBatchSlots() {
            Map<String, Integer> carried = owned();
            if (carried.isEmpty()) return StoragePackingPlanner.BOX_SLOTS;
            return ShulkerTransferPlanner.remainingBatchSlots(carried, inventoryStackSizes(),
                    StoragePackingPlanner.BOX_SLOTS);
        }

        final List<ContainerTarget> emptyBoxReturns(ContainerTarget preferred) {
            return emptyBoxReturnsForSources(preferred == null ? List.of() : List.of(preferred));
        }

        final List<ContainerTarget> emptyBoxReturnsForSources(List<ContainerTarget> preferred) {
            Set<BlockPosition> storagePositions = context.workspace().acceptedItemsByContainer()
                    .keySet().stream().flatMap(target -> target.entrances().stream())
                    .collect(java.util.stream.Collectors.toSet());
            List<ContainerTarget> sources = new ArrayList<>(preferred);
            var policy = context.workspace().cleanupPolicy().emptyBoxWarehouse();
            if (policy != null) {
                sources.clear();
                var caches = locations.classificationCaches(context);
                int existing = caches.stream().mapToInt(target -> context.workspace()
                        .cacheContents(target).map(this::emptyCount).orElse(0)).sum();
                sources.addAll(EmptyBoxSupplyPlan.classificationReturns(caches,
                        locations.emptyBoxWarehouse(context), policy.enabled(), existing,
                        policy.retainedLimit()));
                return EmptyBoxSupplyPlan.returns(null, sources, List.of(), storagePositions,
                        context.workspace().partialBoxStoragePositions());
            }
            sources.addAll(locations.emptyBoxSources(context));
            return EmptyBoxSupplyPlan.returns(null, sources,
                    locations.taskCleanupContainers(context, configuration), storagePositions,
                    context.workspace().partialBoxStoragePositions());
        }

        final void returnEmptyBoxes(Runnable after) {
            returnEmptyBoxes(emptyBoxReturns(null), after);
        }

        final void returnEmptyBoxes(List<ContainerTarget> destinations, Runnable after) {
            returnEmptyBoxBatch(destinations, 0, after);
        }

        private void returnEmptyBoxBatch(List<ContainerTarget> destinations, int index,
                Runnable after) {
            if (emptyCount(owned()) == 0) {
                after.run();
                return;
            }
            var policy = context.workspace().cleanupPolicy().emptyBoxWarehouse();
            if (policy != null && index == 0) destinations = emptyBoxReturns(null);
            if (index >= destinations.size()) {
                throw new IllegalStateException("配置的空盒存放位置无法接收空潜影盒，等待收尾");
            }
            var candidates = destinations;
            var target = candidates.get(index);
            int maximum = Integer.MAX_VALUE;
            if (policy != null && policy.enabled() && locations.classificationCaches(context).stream()
                    .anyMatch(cache -> sameContainer(cache, target))) {
                int cached = locations.classificationCaches(context).stream().mapToInt(cache -> context
                        .workspace().cacheContents(cache).map(this::emptyCount)
                        .orElse(0)).sum();
                maximum = Math.max(0, policy.retainedLimit() - cached);
            }
            var batch = EmptyBoxSupplyPlan.surplus(owned(), 0, maximum);
            if (batch.isEmpty()) {
                returnEmptyBoxBatch(candidates, index + 1, after);
                return;
            }
            var access = containerRequests.returnEmptyBoxes(target, batch);
            Runnable confirmed = () -> {
                boolean progress = !access.transferred().isEmpty();
                boolean complete = access.remaining().values().stream().allMatch(count -> count == 0);
                returnEmptyBoxBatch(candidates, progress && complete ? 0 : index + 1, after);
            };
            steps.add(new Step(access, confirmed, confirmed));
        }

        final void storeEmptyBox(ItemStack empty, List<ContainerTarget> destinations, int index,
                Runnable after) {
            var policy = context.workspace().cleanupPolicy().emptyBoxWarehouse();
            if (policy != null && index == 0) destinations = emptyBoxReturns(null);
            if (index >= destinations.size()) {
                throw new IllegalStateException("配置的空盒存放位置无法接收空潜影盒，等待收尾");
            }
            final List<ContainerTarget> candidates = destinations;
            String key = MinecraftItemIdentity.key(empty);
            var access = containerRequests.returnEmptyBoxes(destinations.get(index), Map.of(key, 1));
            Runnable confirmed = () -> {
                if (access.transferred().getOrDefault(key, 0) == 1) after.run();
                else storeEmptyBox(empty, candidates, index + 1, after);
            };
            steps.add(new Step(access, confirmed, confirmed));
        }

        final UUID owner() {
            return context.workspace().inventoryAccount().ownerId();
        }

        final void recover(PlacedBox placed, Consumer<RecoveredBox> after) {
            recoverHandles(List.of(placed.handle()), result -> after.accept(result.getFirst()));
        }

        final void recoverHandles(List<ShulkerHandle> handles, Consumer<List<RecoveredBox>> after) {
            if (handles.isEmpty()) {
                after.accept(List.of());
                return;
            }
            Supplier<List<ContainerTarget>> range = () -> locations.taskCleanupContainers(context, configuration).stream().filter(target ->
                    handles.stream().noneMatch(h -> target.entrances().contains(h.position()))).toList();
            var receipt = new CompletableFuture<BatchRecoveryResult>();
            var recovery = recoverShulkers(context, new RecoverRequest(handles, context.shulkerPolicy().excludeLockedSlots()), range, receipt::complete);
            Runnable settled = () -> {
                var result = receipt.join();
                if (result.status() == BatchRecoveryStatus.ALL_RECOVERED) {
                    after.accept(result.recoveredItems());
                } else if (result.status() == BatchRecoveryStatus.UNCONFIRMED
                        && shulkers.shulkerControl().retireSkipped(result.unconfirmedHandle(), result.reason())) {
                    var skipped = TaskModuleResult.skipped(result.reason() == RecoveryFailureReason.PICKUP_SLOT_UNUSABLE
                            ? "已确认回收的潜影盒在副手，结束本轮并结算其余物品"
                            : "已挖掉的潜影盒掉落物已消失，已跳过本次回收");
                    if (this instanceof Cleanup cleanup) {
                        cleanup.skippedRecovery = skipped;
                        recoverHandles(result.remainingHandles(), after);
                    } else terminal = skipped;
                } else if (result.status() == BatchRecoveryStatus.STOPPED) {
                    terminal = TaskModuleResult.failed("潜影盒回收已停止");
                } else {
                    terminal = recovery.tick();
                }
            };
            steps.add(new Step(recovery, settled, settled));
        }

        final void restoreIntakeStash(IntakeStash stash, Runnable after) {
            if (!stash.unconfirmed.isEmpty()) {
                terminal = TaskModuleResult.unconfirmed("暂存物取回数量待核对", stash.unconfirmed);
                return;
            }
            if (minecraft.level == null || !stash.constraints.dimensionId().equals(
                    minecraft.level.dimension().identifier().toString())) {
                throw new IllegalStateException("请回到空盒交换所在维度取回暂存物");
            }
            boolean full = usableFreeSlots() == 0;
            if (full) {
                stash.makeRestoreSpace(placed -> {
                    var target = placedTarget(placed);
                    read(target, contents -> {
                        Map<String, Integer> raw = new LinkedHashMap<>(owned());
                        raw.keySet().removeIf(ItemIdentity::isBox);
                        var fitting = ShulkerTransferPlanner.fitting(transferSlots(contents), contents.size(),
                                raw, inventoryStackSizes());
                        if (fitting.isEmpty()) throw new IllegalStateException("暂存物仍在供应箱，请腾出一格后继续收尾");
                        transfer(placedTarget(placed), fitting, false, (updated, moved) -> {
                            if (moved.isEmpty()) throw new IllegalStateException("潜影盒未接收投料，暂存物仍在供应箱");
                            restoreIntakeStash(stash, after);
                        });
                        restoringStash = stash;
                    });
                }, key -> placeAt(stash.constraints, key, stash, placed -> restoreIntakeStash(stash, after)));
                return;
            }
            var requested = stash.remaining;
            var visit = new WarehouseAccess(context, stash.supply);
            var storage = containerAccess.storage(context, target -> (withdraw, confirmed) -> {
                visit.withdraw(confirmed, Map.of());
                stash.settleWithdrawal(requested, confirmed);
            });
            var access = storage.transfer(stash.supply, requested, true, null);
            steps.add(new Step(access, () -> {
                if (!stash.remaining.isEmpty()) throw new IllegalStateException("供应箱中的暂存物尚未全部取回");
                forgetStash(stash);
                after.run();
            }));
            restoringStash = stash;
        }

        private IntakeStash restoringStash;

        final void forgetStash(IntakeStash stash) {
            var stashes = intakeStashes.get(owner());
            stashes.remove(stash);
            if (stashes.isEmpty()) intakeStashes.remove(owner());
        }

        final Map<String, Integer> owned() {
            return context.workspace().managedItems();
        }

        @Override
        public void requestStop() {
            stopping = true;
            if (containerVisit != null) {
                containerVisit.requestStop();
            } else if (current != null) {
                current.action.requestStop();
            }
        }

        @Override
        public boolean safeToStop() {
            return containerVisit == null && (current == null || current.action.safeToStop());
        }

        @Override
        public void cancel() {
            stopping = true;
            if (containerVisit != null) {
                containerVisit.cancel();
                if (containerVisit.safeToStop()) {
                    var result = containerVisit.tick();
                    if (result.state() != TaskModuleState.RUNNING && result.state() != TaskModuleState.WAITING) {
                        observeVisit((MinecraftContainerModule.StorageRequest) current.action, result);
                        containerVisit = null;
                        current = null;
                    }
                }
            } else if (current != null) {
                current.action.cancel();
            }
            if (safeToStop()) closeContainerSession();
        }
    }

    private record Step(TaskModuleExecutor action, Runnable after, Runnable failed) {
        Step(TaskModuleExecutor action, Runnable after) {
            this(action, after, null);
        }
    }

    /** Experimental intake packing; ordinary collection never creates this session. */
    private final class CacheIntake extends Session {
        private final List<ContainerTarget> caches;
        private final boolean pack;
        private ContainerVisitPlan deposits;
        private int compressionCursor;
        private boolean exchanging;
        private boolean exchangeMoved;
        private boolean stopAfterExchange;
        private PlacementConstraints placement;
        private IntakeStash exchangeStash;

        CacheIntake(TaskExecutionContext context, List<ContainerTarget> caches, boolean pack) {
            super(context);
            this.caches = List.copyOf(caches);
            this.pack = pack;
        }

        @Override
        void initialize() {
            if (caches.isEmpty()) throw new IllegalStateException("缓存区域没有可用容器");
            if (hasTemporaryResources(owner())) {
                throw new IllegalStateException("缓存装盒前请先完成上次潜影盒收尾");
            }
            if (pack) packNext();
            else beginDeposit();
        }

        private Map<String, Integer> rawOwned() {
            Map<String, Integer> result = new LinkedHashMap<>();
            owned().forEach((key, count) -> {
                if (!ItemIdentity.isBox(key)) result.put(key, count);
            });
            return result;
        }

        private void packNext() {
            if (rawOwned().isEmpty()) {
                beginDeposit();
                return;
            }
            placement = placementConstraints(caches.getFirst(), null);
            exchangeStash = null;
            ItemStack empty = ownedEmptyBox(owned());
            if (!empty.isEmpty()) place(empty);
            else if (usableFreeSlots() > 0) {
                withdrawEmptyBox(0, this::place);
            } else {
                exchangeEmptyBox(0);
            }
        }

        private void exchangeEmptyBox(int index) {
            List<ContainerTarget> supplies = locations.emptyBoxSources(context);
            if (index >= supplies.size()) {
                throw new IllegalStateException("空盒供应不足，无法为满背包打包，请补充空潜影盒");
            }
            ContainerTarget supply = supplies.get(index);
            var visit = new WarehouseAccess(context, supply);
            exchanging = true;
            exchangeMoved = false;
            var exchange = containerRequests.exchangeEmptyBox(supply, settlement -> {
                var stashed = settlement.deposit().transferred();
                var withdrawn = settlement.withdrawal().transferred();
                if (!stashed.isEmpty()) {
                    visit.deposit("managed", stashed, false);
                    exchangeStash = new IntakeStash(supply, placement, stashed, withdrawn);
                    intakeStashes.computeIfAbsent(owner(), ignored -> new ArrayList<>()).add(exchangeStash);
                }
                visit.withdraw(withdrawn, settlement.withdrawal().unconfirmed());
                if (!settlement.deposit().unconfirmed().isEmpty()) context.workspace().warehouse().forget(supply);
                exchangeMoved = !stashed.isEmpty() || !withdrawn.isEmpty();
                exchanging = false;
            });
            var approach = new WarehouseVisit(context.navigation(), supply, () -> exchange);
            steps.add(new Step(approach, () -> {
                exchanging = false;
                place(exchange.box());
                if (stopAfterExchange) super.requestStop();
            }, () -> {
                exchanging = false;
                if (stopAfterExchange) super.requestStop();
                else if (exchangeMoved) {
                    throw new IllegalStateException("空盒交换部分成交，交给收尾结算");
                } else exchangeEmptyBox(index + 1);
            }));
        }

        private void place(ItemStack empty) {
            placeAt(placement, MinecraftItemIdentity.key(empty), exchangeStash, placed -> {
                var target = placedTarget(placed);
                read(target, contents -> {
                        Map<String, Integer> fitting = ShulkerTransferPlanner.fitting(
                                transferSlots(contents), contents.size(), rawOwned(),
                                inventoryStackSizes());
                        if (fitting.isEmpty()) {
                            throw new IllegalStateException("潜影盒无法接收当前投料");
                        }
                        transfer(target, fitting, false, (updated, confirmed) -> {
                            if (confirmed.isEmpty()) {
                                throw new IllegalStateException("投料装盒未确认，等待收尾");
                            }
                            Runnable collect = () -> recover(placed, recovered -> packNext());
                            if (exchangeStash == null) collect.run();
                            else restoreIntakeStash(exchangeStash, collect);
                        });
                    });
            });
        }

        private void beginDeposit() {
            deposits = new ContainerVisitPlan(caches);
            depositNext();
        }

        private void depositNext() {
            if (owned().isEmpty()) return;
            BlockPos feet = minecraft.player.blockPosition();
            Map<String, Integer> incoming = owned();
            Map<String, Integer> sizes = inventoryStackSizes();
            ContainerTarget cache = deposits.next(new BlockPosition(feet.getX(), feet.getY(),
                    feet.getZ()), candidate -> intakeSnapshot(candidate)
                            .map(snapshot -> !ShulkerTransferPlanner.fittingInventory(
                                    transferSlots(snapshot.stacks()), snapshot.slots(),
                                    incoming, sizes).isEmpty()).orElse(true)).orElse(null);
            if (cache == null) {
                if (pack && compressionCursor < caches.size()) loadCacheRaw();
                return;
            }
            var access = containerRequests.transfer(cache, incoming,
                    false, null);
            steps.add(new Step(access, this::depositNext, this::depositNext));
        }

        private Optional<CacheSnapshot> intakeSnapshot(ContainerTarget cache) {
            // Classification invalidates capacity before returning to the intake workspace.
            return context.workspace().hasCacheCapacity(cache)
                    ? confirmedCacheSnapshot(context, cache) : Optional.empty();
        }

        private void loadCacheRaw() {
            if (compressionCursor >= caches.size() || compressionSlots() == 0) {
                if (!rawOwned().isEmpty()) packNext();
                return;
            }
            ContainerTarget cache = caches.get(compressionCursor++);
            Consumer<List<ItemStack>> compress = contents -> {
                Set<String> raw = contents.stream().filter(stack -> !stack.isEmpty()
                        && !MinecraftItemIdentity.isBox(stack))
                        .map(MinecraftItemIdentity::key).map(ItemIdentity::exact)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
                if (raw.isEmpty()) {
                    loadCacheRaw();
                } else {
                    var withdrawal = new ContainerBatchWithdrawal(context, cache, raw,
                            compressionSlots());
                    steps.add(new Step(withdrawal, this::loadCacheRaw));
                }
            };
            intakeSnapshot(cache).map(CacheSnapshot::stacks).ifPresentOrElse(compress,
                    () -> readCache(cache, compress));
        }

        private int compressionSlots() {
            return Math.min(remainingBatchSlots(), Math.max(0, usableFreeSlots() - 1));
        }

        @Override
        public void requestStop() {
            stopAfterExchange = true;
            if (!exchanging) super.requestStop();
            else if (current != null) {
                current.action.requestStop();
            }
        }

        @Override
        public boolean safeToStop() {
            return terminal != null || !exchanging && super.safeToStop();
        }

        @Override
        String completionMessage() {
            return owned().isEmpty() ? "投料已存入缓存" : "缓存无法接收更多物品，需要先分类腾出空间";
        }
    }

    final class MaterialCollection implements TaskModuleExecutor.Yieldable {
        private boolean yieldRequested, paused, cancelledTake;
        private int resumeDelay;
        private WarehouseModule.Transfer withdrawal;

        public void requestYield(boolean immediate) { yieldRequested = true; }
        public boolean yielded() { return paused; }
        public int delayTicks() { return resumeDelay; }
        public boolean restartOnResume() { return true; }
        public void resumeTurn() { /* A fresh preparation reads the same delivery ledger. */ }

        private final TaskExecutionContext context;
        private final MaterialCollectionPreparation preparation;
        private final String dimension;
        private MaterialCollectionPreparation.Result plan;
        private WarehouseModule warehouse;
        private List<ContainerTarget> sources;
        private final Set<BlockPosition> preferredSources = new LinkedHashSet<>();
        private boolean firstRegion = true;
        private final Deque<ResourceReference> remainingSources = new ArrayDeque<>();
        private final List<ContainerTarget> candidates = new ArrayList<>();
        private final List<AreaBounds> sampleAreas = new ArrayList<>();
        private List<ContainerTarget> supplies;
        private final Set<BlockPosition> excluded = new LinkedHashSet<>();
        private CompletableFuture<WorldScanResult> scan;
        private final Set<String> exhausted = new LinkedHashSet<>();
        private final Deque<String> pending = new ArrayDeque<>();
        private final Map<String, Integer> loose = new LinkedHashMap<>();
        private final Map<String, Integer> acquired = new LinkedHashMap<>();
        private final Map<String, Map<String, Integer>> boxContents;
        private List<ContainerTarget> deliveryTargets;
        private final boolean restrictCleanup;
        private int spaceWait;
        private Runnable retryDelivery;
        private MaterialDeliveryDemand demand;
        private ItemStack box = ItemStack.EMPTY;
        private IntakeStash packingStash;
        private String shortage = "取货范围内材料不足";
        private String stopReason;
        private TaskModuleExecutor action;
        private Consumer<TaskModuleResult> settled;
        private boolean started;
        private TaskModuleResult terminal;

        MaterialCollection(TaskExecutionContext context, TaskStep step) {
            this.context = context;
            dimension = minecraft.level == null ? null : minecraft.level.dimension().identifier().toString();
            boxContents = MaterialBatch.of(context.workspace().progress()).boxContents;
            restrictCleanup = MaterialRequirements.deliveryMode(step.parameters()) == MaterialRequirements.DeliveryMode.INDEPENDENT
                    && step.parameters().get("targetRef") != null
                    && step.parameters().get("targetRef").equals(context.workspace().cleanupPolicy().destinationRef());
            if (restrictCleanup) context.workspace().restrictCleanupTo(List.of());
            preparation = MaterialCollectionPreparation.create(minecraft, context, step, locations);
            run(preparation, this::prepared);
        }

        private void run(TaskModuleExecutor next, Consumer<TaskModuleResult> after) {
            action = next;
            settled = after;
            started = false;
        }

        public TaskModuleResult start() { return tick(); }

        public TaskModuleResult tick() {
            if (terminal != null) return terminal;
            try {
                if (plan != null && stopReason == null && !context.navigation().isInDimension(dimension)) {
                    stop("已离开材料收集所在维度");
                }
                if (stopReason != null && (action == null || !started)) {
                    return finish(TaskModuleResult.failed("已停止后续操作"));
                }
                if (retryDelivery != null) {
                    if (--spaceWait > 0) return TaskModuleResult.waiting(MaterialCollectionPreparation.WAIT_FOR_SPACE);
                    var resume = retryDelivery;
                    retryDelivery = null;
                    deliveryTargets = plan.deliveryArea();
                    if (restrictCleanup) context.workspace().restrictCleanupTo(deliveryTargets);
                    resume.run();
                }
                if (scan != null) {
                    if (!scan.isDone()) return TaskModuleResult.waiting("正在扫描取货区域");
                    var regionBins = MaterialCollectionPreparation.containers(scan.join(), excluded);
                    if (firstRegion) {
                        for (var target : regionBins) {
                            preferredSources.add(context.workspace().warehouse().position(target));
                        }
                        firstRegion = false;
                    }
                    candidates.addAll(regionBins);
                    scan = null;
                    resolveNextSource();
                } else if (!remainingSources.isEmpty()) {
                    resolveNextSource();
                } else if (action != null) {
                    // Stop only between visits, after the warehouse has returned any borrowed box.
                    if (yieldRequested && withdrawal != null && !cancelledTake && withdrawal.safeToStop()
                            && (!loose.isEmpty() || !withdrawal.quantities().confirmed().isEmpty())) {
                        cancelledTake = true;
                        withdrawal.requestStop();
                    }
                    var result = started ? action.tick() : action.start();
                    if (action == preparation && preparation.waitingForSpace()
                            && !context.workspace().hasManagedItems()) {
                        paused = true;
                        resumeDelay = 600;
                        return TaskModuleResult.waiting(MaterialCollectionPreparation.WAIT_FOR_SPACE);
                    }
                    started = true;
                    if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) {
                        return result;
                    }
                    action = null;
                    settled.accept(result);
                }
                if (paused) return TaskModuleResult.waiting("已交付本批材料，等待继续");
                return terminal == null ? TaskModuleResult.running("正在收集材料") : terminal;
            } catch (RuntimeException e) {
                return finish(TaskModuleResult.failed(e.getMessage() == null ? "材料收集失败" : e.getMessage()));
            }
        }

        private void prepared(TaskModuleResult result) {
            if (!proceed(result)) return;
            plan = preparation.result();
            demand = new MaterialDeliveryDemand(plan.remaining(), context.workspace().progress());
            if (plan.remaining().isEmpty()) {
                finish(result);
                return;
            }
            warehouse = context.storageAutomation().warehouseManagement(context).forUse(WarehouseModule.ItemUse.MATERIAL);
            deliveryTargets = plan.destinations();
            if (restrictCleanup) context.workspace().restrictCleanupTo(deliveryTargets);
            plan.deliveryArea().forEach(target -> {
                excluded.addAll(target.entrances());
                demand.begin(context.workspace().warehouse().position(target));
            });
            supplies = locations.emptyBoxSources(context);
            supplies.forEach(target -> excluded.addAll(target.entrances()));
            excluded.addAll(locations.taskStorage(context).emptyBoxContainers());
            remainingSources.addAll(plan.sources());
            resolveNextSource();
        }

        private void resolveNextSource() {
            // Resolve at most one new area per tick, even when every scan is synchronous.
            if (!remainingSources.isEmpty()) {
                var ref = remainingSources.removeFirst();
                if (ref.type() == ResourceType.REGION) {
                    var region = context.regions().get(ref.uuid());
                    if (region == null) throw new IllegalStateException("取货区域不存在");
                    scan = MaterialCollectionPreparation.scanRegion(
                            new WorldScanModule(minecraft)::scan, dimension, region);
                    return;
                }
                candidates.addAll(warehouse.sources(ref, excluded));
                var zone = context.categoryZones().get(ref.uuid());
                if (zone != null) {
                    zone.bindings().forEach(binding -> sampleAreas.add(binding.markerArea()));
                }
                if (!remainingSources.isEmpty()) return;
            }
            // A region may include the sample chest of a different selected zone.
            sources = ContainerTarget.distinct(candidates.stream().filter(target ->
                    target.entrances().stream().noneMatch(p -> sampleAreas.stream().anyMatch(a -> a.contains(p))))
                    .toList());
            nextBatch();
        }

        private void nextBatch() {
            if (demand.remaining().isEmpty()) {
                finish(TaskModuleResult.succeeded("材料已备齐"));
                return;
            }
            if (yieldRequested && !acquired.isEmpty() && loose.isEmpty() && box.isEmpty() && packingStash == null) {
                paused = true;
                return;
            }
            pending.clear();
            demand.remaining().keySet().stream().filter(id -> !exhausted.contains(id) && stillToTake(id) > 0)
                    .forEach(pending::add);
            if (sources.isEmpty() || pending.isEmpty()) {
                finish(TaskModuleResult.failed(shortage));
            } else {
                takeNext();
            }
        }

        private int stillToTake(String id) {
            return Math.min(demand.remaining().get(id),
                    plan.remaining().get(id) - acquired.getOrDefault(id, 0));
        }

        private void emptyBox(Runnable after) {
            context.inventory().observe();
            if (context.inventory().backpackContents().orElseThrow().freeSlots() == 0) {
                supplies = WarehouseRoute.order(context, supplies, t -> t);
                exchangePackingBox(0);
                return;
            }
            var before = context.workspace().managedItems();
            var packing = warehouse.forUse(WarehouseModule.ItemUse.PACKING);
            var take = packing.withdraw(supplies, List.of(new WarehouseModule.Item("minecraft:shulker_box", 1, 1)));
            run(take, result -> {
                if (result.state() != TaskModuleState.SUCCEEDED) {
                    finish(new TaskModuleResult(TaskModuleState.FAILED, "未能取得打包空盒：" + result.message(),
                            result.unconfirmed()));
                    return;
                }
                if (!proceed(result)) return;
                var owned = context.workspace().managedItems();
                box = inventoryStacks().stream().filter(MinecraftItemIdentity::isBox)
                        .filter(stack -> {
                            String key = MinecraftItemIdentity.key(stack);
                            return ItemIdentity.isEmptyBox(key) && owned.getOrDefault(key, 0) > before.getOrDefault(key, 0);
                        }).findFirst().orElseThrow(() -> new IllegalStateException("已取空盒未在可用背包内确认"));
                after.run();
            });
        }

        private void exchangePackingBox(int supplyIndex) {
            if (supplyIndex >= supplies.size()) {
                finish(TaskModuleResult.failed("未能取得打包空盒：满背包无法交换任务物品"));
                return;
            }
            var supply = supplies.get(supplyIndex);
            var account = new WarehouseAccess(context, supply);
            var before = context.workspace().managedItems();
            var site = placementConstraints(context, deliveryRoute().getFirst(), null,
                    locations.taskStorage(context).fallbackPackingPosition());
            var exchange = warehouses.storage(context, containerAccess).exchangeEmptyBox(supply, receipt -> {
                var stored = account.deposit("managed", receipt.deposit().transferred(), false);
                var taken = account.withdraw(receipt.withdrawal().transferred(), receipt.withdrawal().unconfirmed());
                if (!receipt.deposit().unconfirmed().isEmpty()) context.workspace().warehouse().forget(supply);
                if (!stored.isEmpty()) {
                    packingStash = new IntakeStash(supply, site, stored, taken);
                    var owner = context.workspace().inventoryAccount().ownerId();
                    intakeStashes.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(packingStash);
                }
            });
            run(new WarehouseVisit(context.navigation(), supply, () -> exchange), result -> {
                if (result.state() != TaskModuleState.SUCCEEDED && result.unconfirmed().isEmpty()
                        && stopReason == null && before.equals(context.workspace().managedItems())) {
                    exchangePackingBox(supplyIndex + 1);
                } else if (proceed(result)) {
                    box = exchange.box();
                    packLoose();
                }
            });
        }

        private void takeNext() {
            context.inventory().observe();
            var pack = context.inventory().backpackContents().orElseThrow();
            if (!loose.isEmpty() && pack.cargoFreeSlots() == 0) {
                // The next batch rebuilds pending. Keep only materials that can still top up a cargo stack.
                var keys = pack.unlockedItems().keySet();
                pending.removeIf(id -> keys.stream().noneMatch(key -> WarehouseModule.ItemUse.MATERIAL.matches(id, key)
                        && pack.cargoRemainingCapacity(key, stackLimit(id)) > 0));
            }
            if (yieldRequested && !loose.isEmpty()) pending.clear();
            if (pending.isEmpty() || plan.singleMaterialBoxes() && !loose.isEmpty()) {
                if (loose.isEmpty()) finish(TaskModuleResult.failed(shortage));
                else if (plan.boxedDelivery() && box.isEmpty()) emptyBox(this::packLoose);
                else if (plan.boxedDelivery()) packLoose();
                else deliver(Map.copyOf(loose), () -> { loose.clear(); nextBatch(); });
                return;
            }
            String id = pending.removeFirst();
            int wanted = stillToTake(id);
            // Cargo cannot consume an empty hotbar slot. Without one, secure the shell
            // before distinct component variants could fill the last available cargo slot.
            if (plan.boxedDelivery() && box.isEmpty() && pack.hotbarFreeSlots() == 0
                    && pack.freeSlots() > 0 && wanted >= pack.cargoFreeSlots()) {
                pending.addFirst(id);
                emptyBox(this::takeNext);
                return;
            }
            var item = new WarehouseModule.Item(id, wanted, stackLimit(id));
            var before = context.workspace().managedItems();
            var take = warehouse.withdrawPreferred(sources, preferredSources, List.of(item));
            withdrawal = take;
            run(take, result -> {
                withdrawal = null;
                int count = take.quantities().confirmed().getOrDefault(id, 0);
                if (count > 0) acquired.merge(id, count, Math::addExact);
                if (!result.unconfirmed().isEmpty() || stopReason != null) {
                    finish(result);
                    return;
                }
                if (!cancelledTake && result.state() != TaskModuleState.SUCCEEDED) {
                    // Transfer reports ordinary range/capacity exhaustion per item. A failed
                    // borrow or return must leave this loop even if some material was taken.
                    boolean rangeEnded = result.message().endsWith(id + " 候选容器已用尽");
                    boolean capacityEnded = result.message().endsWith(id + " 背包没有可用容量");
                    if (!rangeEnded && !capacityEnded) {
                        finish(result);
                        return;
                    }
                    shortage = result.message();
                    context.inventory().observe();
                    var current = context.inventory().backpackContents().orElseThrow();
                    int reserve = current.hotbarFreeSlots() == 0 ? 1 : 0;
                    if ((rangeEnded && current.cargoFreeSlots() > reserve) || (count == 0 && loose.isEmpty())) exhausted.add(id);
                }
                int received = 0;
                for (var entry : context.workspace().managedItems().entrySet()) {
                    if (!WarehouseModule.ItemUse.MATERIAL.matches(id, entry.getKey())) continue;
                    int added = entry.getValue() - before.getOrDefault(entry.getKey(), 0);
                    if (added > 0) {
                        loose.merge(entry.getKey(), added, Math::addExact);
                        received = Math.addExact(received, added);
                    }
                }
                if (received != count) {
                    finish(TaskModuleResult.unconfirmed("取料回执与本轮背包记录不一致",
                            Map.of(id, Math.abs(received - count))));
                    return;
                }
                takeNext();
            });
        }

        private int stackLimit(String id) {
            return net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getOptional(net.minecraft.resources.Identifier.parse(id))
                    .map(item -> item.getDefaultInstance().getMaxStackSize()).orElse(64);
        }

        private void packLoose() {
            var fits = fittingBoxItems(box, loose);
            if (fits.isEmpty() && packingStash == null) {
                String key = MinecraftItemIdentity.key(box);
                if (!boxContents.containsKey(key)) throw new IllegalStateException("打包盒无法接收本批材料");
                deliver(Map.of(key, 1), () -> {
                    box = ItemStack.EMPTY;
                    if (loose.isEmpty()) nextBatch();
                    else emptyBox(this::packLoose);
                });
                return;
            }
            var packing = new Session(context) {
                void initialize() {
                    var site = placementConstraints(deliveryRoute().getFirst(), null);
                    placeAt(site, MinecraftItemIdentity.key(box), packingStash, placed -> {
                        if (packingStash == null && stopReason != null) recover(placed, recovered -> {});
                        else if (packingStash == null) fill(placed, fits);
                        else restoreIntakeStash(packingStash, () -> {
                            packingStash = null;
                            fill(placed, fittingBoxItems(box, loose));
                        });
                    });
                }

                private void fill(PlacedBox placed, Map<String, Integer> items) {
                    transfer(placedTarget(placed), items, false, (contents, moved) -> {
                        moved.forEach((key, count) -> loose.compute(key, (k, left) ->
                                left.equals(count) ? null : left - count));
                        recover(placed, recovered -> {
                            var expected = materialsInBox(box);
                            moved.forEach((key, count) -> expected.merge(ItemIdentity.base(key), count, Math::addExact));
                            box = recoveredStack(recovered);
                            var actual = materialsInBox(box);
                            actual.forEach((id, count) -> expected.merge(id, -count, Integer::sum));
                            expected.values().removeIf(count -> count == 0);
                            if (!expected.isEmpty()) {
                                expected.replaceAll((id, count) -> Math.abs(count));
                                terminal = TaskModuleResult.unconfirmed("回收盒内容与装盒回执不符", expected);
                                return;
                            }
                            recordPackedBox(recovered, box, boxContents);
                            if (moved.isEmpty()) throw new IllegalStateException("打包盒没有收下材料");
                        });
                    });
                }
            };
            run(packing, result -> { if (proceed(result)) packLoose(); });
        }

        static Map<String, Integer> materialsInBox(ItemStack box) {
            Map<String, Integer> contents = new LinkedHashMap<>();
            MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().forEach(stack -> {
                String id = WarehouseModule.ItemUse.MATERIAL.stockId(MinecraftItemIdentity.key(stack));
                if (id != null) contents.merge(id, stack.getCount(), Math::addExact);
            });
            return contents;
        }

        static String recordPackedBox(RecoveredBox recovered, ItemStack actual,
                Map<String, Map<String, Integer>> boxes) {
            var contents = materialsInBox(actual);
            if (contents.isEmpty()) throw new IllegalStateException("已回收的交付盒内没有材料");
            boxes.put(recovered.actualBoxItemKey(), contents);
            return MinecraftItemIdentity.full(actual) ? null : recovered.actualBoxItemKey();
        }

        private List<ContainerTarget> deliveryRoute() {
            return WarehouseRoute.order(context, deliveryTargets, t -> t);
        }

        private void deliver(Map<String, Integer> items, Runnable after) {
            var requests = warehouses.storage(context, containerAccess);
            if (plan.mode() == MaterialRequirements.DeliveryMode.INDEPENDENT) {
                var range = new WarehouseDepositRange<>(context.navigation(), deliveryRoute(), items, true,
                        (target, wanted) -> new CheckedDeposit(minecraft, context.workspace(), requests, target, wanted),
                        this::observeDelivery);
                run(range, result -> {
                    creditDeliveries();
                    if (!proceed(result)) return;
                    if (range.remaining().isEmpty()) {
                        after.run();
                    } else {
                        spaceWait = 600;
                        retryDelivery = () -> deliver(range.remaining(), after);
                    }
                });
            } else if (plan.destinations().size() == 1) {
                var target = plan.destinations().getFirst();
                var access = requests.transfer(target, items, false, null);
                run(new WarehouseVisit(context.navigation(), target, () -> access), result -> {
                    observeDelivery(access, result);
                    delivered(result, items, access.transferred(), after);
                });
            } else {
                var range = new WarehouseDepositRange<>(context.navigation(), deliveryRoute(), items, true,
                        (target, wanted) -> requests.transfer(target, wanted, false, null),
                        this::observeDelivery);
                run(range, result -> delivered(result, items, range.confirmed(), after));
            }
        }

        private void observeDelivery(MinecraftContainerModule.StorageRequest access, TaskModuleResult result) {
            var stock = context.workspace().warehouse();
            if (!result.unconfirmed().isEmpty()) stock.forget(access.target());
            else if (access.hasFinalObservation()) stock.observe(access.target(), CacheSnapshot.from(access.contents()));
        }

        private void delivered(TaskModuleResult result, Map<String, Integer> requested,
                Map<String, Integer> moved, Runnable after) {
            creditDeliveries();
            if (!proceed(result)) return;
            if (!requested.equals(moved)) {
                finish(TaskModuleResult.failed("交付容器已满或不可用"));
                return;
            }
            after.run();
        }

        private void creditDeliveries() {
            long before = demand.remaining().values().stream().mapToLong(Integer::longValue).sum();
            if (demand.creditNewDeliveries((key, count) -> {
                var contents = boxContents.get(key);
                if (contents == null) demand.credit(ItemIdentity.base(key), count);
                else contents.forEach((id, amount) -> demand.credit(id, Math.multiplyExact(amount, count)));
            })) {
                long count = before - demand.remaining().values().stream().mapToLong(Integer::longValue).sum();
                if (count > 0) dev.stowling.v2.runtime.TaskTrace.milestone("本批已交付材料 " + count + " 件");
            }
        }

        private boolean proceed(TaskModuleResult result) {
            if (stopReason == null && result.state() == TaskModuleState.SUCCEEDED && result.unconfirmed().isEmpty()) {
                return true;
            }
            finish(result);
            return false;
        }

        private TaskModuleResult finish(TaskModuleResult result) {
            String reason = result.message();
            if (stopReason != null) reason = stopReason + "。" + reason;
            if (demand != null) {
                creditDeliveries();
                var delivered = new LinkedHashMap<String, Integer>();
                plan.remaining().forEach((id, initial) -> {
                    int count = initial - demand.remaining().getOrDefault(id, 0);
                    if (count > 0) delivered.put(id, count);
                });
                var existing = new LinkedHashMap<>(plan.existing());
                existing.values().removeIf(count -> count == 0);
                if (!existing.isEmpty()) reason += "。盘点已有 " + existing;
                reason += "。本次已取 " + acquired + "，已交 " + delivered
                        + (result.unconfirmed().isEmpty() ? "，未交 " : "，尚未确认交付 ") + demand.remaining();
            }
            if (!result.unconfirmed().isEmpty()) reason += "，待核实 " + result.unconfirmed();
            return terminal = new TaskModuleResult(stopReason == null && result.state() == TaskModuleState.SUCCEEDED
                    && result.unconfirmed().isEmpty() ? TaskModuleState.SUCCEEDED : TaskModuleState.FAILED,
                    reason, result.unconfirmed());
        }

        private void stop(String reason) {
            if (terminal != null || stopReason != null) return;
            stopReason = reason;
            // A placed delivery box must finish its in-flight transfer and recovery.
            if (started && action != null && !(action instanceof Session)) action.requestStop();
        }

        public void requestStop() { stop("已取消材料收集"); }
        public void cancel() { requestStop(); }
        public boolean safeToStop() { return terminal != null; }
    }

    private final class CacheInventoryScan extends Session {
        private final ContainerVisitPlan visits;
        private int scanned;

        CacheInventoryScan(TaskExecutionContext context, List<ContainerTarget> containers) {
            super(context, null, true);
            visits = new ContainerVisitPlan(containers);
        }

        @Override
        void initialize() {
            visitNext();
        }

        private void visitNext() {
            if (minecraft.player == null) {
                throw new IllegalStateException("缓存盘点中止：当前世界不可用");
            }
            BlockPos feet = minecraft.player.blockPosition();
            ContainerTarget next = visits.next(new BlockPosition(feet.getX(), feet.getY(),
                    feet.getZ())).orElse(null);
            if (next == null) return;
            readCache(next, contents -> {
                scanned++;
                visitNext();
            });
        }

        @Override
        String completionMessage() {
            return "已完成缓存库存盘点，共读取 " + scanned + " 个容器";
        }
    }

    /** Consolidates at the cache, then hands a completed payload to the normal delivery route. */
    private final class CachePackingBatch extends Session {
        private static final int RESERVED_INVENTORY_SLOTS = 2;

        private final ContainerTarget initialCache;
        private final Set<String> preparedCategories = new LinkedHashSet<>();
        private String category;
        private ContainerTarget destination;
        private StoragePolicy policy;
        private List<ContainerTarget> sources;
        private List<ContainerTarget> partialSources = List.of();
        private int stackSize;
        private int looseDeficit;
        private int existingBoxSpace;
        private CachePackingBatchPlan plan;
        private boolean directBatchAttempted;

        CachePackingBatch(TaskExecutionContext context, ContainerTarget cache, String category,
                ContainerTarget destination) {
            super(context, new LinkedHashMap<>(), true);
            initialCache = cache;
            this.category = category;
            this.destination = destination;
            policy = destination.storagePolicy();
        }

        @Override
        void initialize() {
            startCategory(locations.partialBoxContainers(context, policy, configuration));
        }

        private void startCategory(List<ContainerTarget> configuredPartials) {
            preparedCategories.add(category);
            plan = null;
            List<ContainerTarget> candidates = new ArrayList<>();
            candidates.add(initialCache);
            candidates.addAll(context.workspace().cacheContainers());
            partialSources = PartialBoxSourcePlan.combine(List.of(), configuredPartials,
                    List.copyOf(context.workspace().acceptedItemsByContainer().keySet()));
            candidates.addAll(partialSources);
            sources = EmptyBoxSupplyPlan.sources(candidates, null, List.of());
            cacheSnapshots.clear();
            sources.forEach(source -> cacheSnapshots.put(source.position(), CacheSnapshot.EMPTY));
            scan(0, 0);
        }

        private void scan(int index, int scannedFullBoxes) {
            int fullBoxes = scannedFullBoxes;
            for (int cursor = index; cursor < sources.size()
                    && fullBoxes < StoragePackingPlanner.BOX_SLOTS; cursor++) {
                ContainerTarget source = sources.get(cursor);
                Optional<CacheSnapshot> confirmed = confirmedCacheSnapshot(context, source);
                if (confirmed.isEmpty()) {
                    int next = cursor + 1;
                    int fullBeforeRead = fullBoxes;
                    read(source, contents -> {
                        tracePackingSource(source, contents);
                        CacheSnapshot snapshot = cacheSnapshots.get(source.position());
                        scan(next, fullBeforeRead + fullCount(snapshot));
                    });
                    return;
                }
                CacheSnapshot snapshot = confirmed.orElseThrow();
                cacheSnapshots.put(source.position(), snapshot);
                fullBoxes += fullCount(snapshot);
            }
            stackSize = snapshots().stream().flatMap(stack -> MinecraftItemIdentity.isBox(stack)
                    ? MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream()
                    : java.util.stream.Stream.of(stack))
                    .filter(stack -> category.equals(classificationCategory(stack)))
                    .findFirst().map(ItemStack::getMaxStackSize).orElse(64);
            looseDeficit = targetLooseDeficit();
            existingBoxSpace = recordedBoxSpace();
            prepareRound();
        }

        private void tracePackingSource(ContainerTarget source, List<ItemStack> contents) {
            dev.stowling.v2.runtime.TaskTrace.event("INVENTORY", "cache.packingSource",
                    "category=" + category + "; source=" + source.position()
                            + "; loose=" + sum(raw(contents)) + "; boxItems="
                            + contents.stream().filter(MinecraftItemIdentity::isBox)
                                    .filter(stack -> category.equals(
                                            classificationBoxCategory(stack)))
                                    .map(MinecraftStorageAutomation::insideCount).toList(),
                    0, false);
        }

        private List<ItemStack> snapshots() {
            return cacheSnapshots.values().stream()
                    .flatMap(snapshot -> snapshot.stacks().stream())
                    .filter(stack -> !MinecraftItemIdentity.excludedByCustomName(stack)).toList();
        }

        private int fullCount() {
            return cacheSnapshots.values().stream().mapToInt(this::fullCount).sum();
        }

        private int fullCount(CacheSnapshot snapshot) {
            return snapshot.fullBoxKeys().stream()
                    .filter(key -> category.equals(classificationCategory(key)))
                    .mapToInt(snapshot.counts()::get).sum();
        }

        private Map<String, Integer> raw(List<ItemStack> contents) {
            Map<String, Integer> items = new LinkedHashMap<>();
            contents.stream().filter(stack -> !stack.isEmpty() && !MinecraftItemIdentity.isBox(stack)
                    && category.equals(classificationCategory(stack))).forEach(stack ->
                            items.merge(MinecraftItemIdentity.key(stack), stack.getCount(),
                                    Math::addExact));
            return items;
        }

        private Map<String, Integer> rawOwned() {
            Map<String, Integer> items = new LinkedHashMap<>();
            owned().forEach((key, count) -> {
                if (!ItemIdentity.isBox(key) && category.equals(classificationCategory(key))) {
                    items.put(key, count);
                }
            });
            return items;
        }

        private CachePackingRound packingRound(List<ItemStack> stock, List<ItemStack> partials,
                int looseItems, int partialItems, int fullBoxes, int largestPartial) {
            CachePackingBatchPlan fallback = calculatePlan(looseItems, partialItems, 0, fullBoxes);
            Map<String, Integer> loose = take(raw(stock), fallback.loosePackingBudget(looseItems));
            Map<String, Integer> available = new LinkedHashMap<>(loose);
            Map<String, Integer> withoutKeeper = new LinkedHashMap<>(loose);
            Map<String, Integer> sizes = new LinkedHashMap<>();
            stock.stream().filter(stack -> category.equals(classificationCategory(stack)))
                    .forEach(stack -> sizes.put(MinecraftItemIdentity.key(stack),
                            stack.getMaxStackSize()));
            for (ItemStack box : partials) {
                boolean mixed = isMixedClassificationBox(MinecraftItemIdentity.key(box));
                MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().forEach(stack -> {
                    if (!category.equals(classificationCategory(stack))) return;
                    String key = MinecraftItemIdentity.key(stack);
                    available.merge(key, stack.getCount() * box.getCount(), Math::addExact);
                    sizes.put(key, stack.getMaxStackSize());
                    if (mixed) {
                        withoutKeeper.merge(key, stack.getCount() * box.getCount(), Math::addExact);
                    }
                });
            }
            CachePackingRound best = null;
            int bestFill = 0;
            int bestInside = 0;
            for (ContainerTarget source : sources) {
                for (ItemStack stack : cacheSnapshots.get(source.position()).stacks()) {
                    if (!MinecraftItemIdentity.isBox(stack) || MinecraftItemIdentity.full(stack)
                            || !category.equals(classificationBoxCategory(stack))) continue;
                    int inside = insideCount(stack);
                    CachePackingBatchPlan candidate = calculatePlan(looseItems, partialItems,
                            inside, fullBoxes);
                    var load = candidate.compatibleLoad(boxSlots(stack), available, sizes,
                            largestPartial);
                    int fill = inside + sum(load);
                    if (!load.isEmpty() && (fill > bestFill
                            || fill == bestFill && inside > bestInside)) {
                        best = new CachePackingRound(new CachedBox(source, stack.copy()),
                                candidate, load, loose);
                        bestFill = fill;
                        bestInside = inside;
                    }
                }
            }
            if (best != null) return best;
            // With no compatible keeper, leave single-category partials in their boxes.
            return new CachePackingRound(null, fallback,
                    fallback.compatibleLoad(List.of(), withoutKeeper, sizes, largestPartial),
                    loose);
        }

        private CachePackingBatchPlan calculatePlan(int loose, int partial, int inside, int full) {
            return CachePackingBatchPlan.calculate(policy, loose, partial, inside, stackSize,
                    looseDeficit, full, existingBoxSpace, existingBoxSpace == 0, refillLoose(policy));
        }

        private int largestPartial(List<ItemStack> stock) {
            return stock.stream().filter(stack -> MinecraftItemIdentity.isBox(stack)
                    && !MinecraftItemIdentity.full(stack)
                    && category.equals(classificationBoxCategory(stack)))
                    .mapToInt(MinecraftStorageAutomation::insideCount).max().orElse(0);
        }

        private void prepareRound() {
            if (!directBatchAttempted) {
                directBatchAttempted = true;
                if (prepareDirectLooseBatch()) return;
            }
            int fullBoxes = fullCount();
            List<ItemStack> stock = snapshots();
            List<ItemStack> partials = stock.stream().filter(MinecraftItemIdentity::isBox)
                    .filter(stack -> !MinecraftItemIdentity.full(stack)
                            || isMixedClassificationBox(MinecraftItemIdentity.key(stack))).toList();
            int partialItems = partials.stream()
                    .mapToInt(stack -> sum(raw(MinecraftItemIdentity.contents(stack)
                            .nonEmptyItemCopyStream().toList())) * stack.getCount()).sum();
            int looseItems = sum(raw(stock));
            int largestBefore = largestPartial(partials);
            CachePackingRound round = packingRound(stock, partials, looseItems, partialItems,
                    fullBoxes, largestBefore);
            plan = round.plan();
            dev.stowling.v2.runtime.TaskTrace.event("DECISION", "cache.packBatch",
                    "category=" + category + "; looseReserved=" + plan.looseReserved()
                            + "; materialToPack=" + plan.materialToPack()
                            + "; boxes=" + plan.plannedBoxes()
                            + "; nextLoad=" + sum(round.load())
                            + "; batching=same-category");
            if (fullBoxes >= remainingBatchSlots()
                    || round.load().isEmpty() || !cleanupAvailable()) {
                prepareReservedLoose();
                return;
            }
            CachedBox keeper = round.keeper();
            ContainerTarget staging = keeper == null ? initialCache : keeper.source();
            String keeperKey = keeper == null ? "" : MinecraftItemIdentity.key(keeper.box());
            int before = sum(rawOwned());
            var load = new CacheBoxBatch(context, staging, category,
                    keeper == null ? null : keeper.source(), keeperKey, sum(round.load()),
                    cacheSnapshots, sources, round.load(), round.loose());
            steps.add(new Step(load, () -> {
                if (sum(rawOwned()) <= before) {
                    prepareReservedLoose();
                    return;
                }
                StoragePolicy stagingPolicy = new StoragePolicy(StorageMode.BOX_ONLY, 0,
                        true, null, false, 0, null);
                ContainerTarget target = new ContainerTarget(staging.position(), staging.type(),
                        staging.standingArea(), stagingPolicy, staging.partner(),
                        staging.classificationStanding());
                ItemStack plannedKeeper = keeper == null ? ItemStack.EMPTY : keeper.box();
                var pack = new Packing(context, target, rawOwned(), plannedKeeper, cacheSnapshots);
                steps.add(new Step(pack, () -> {
                    if (!rawOwned().isEmpty()) {
                        returnUnusedRaw(0);
                    } else if (fullCount() > fullBoxes
                            || largestPartial(snapshots()) > largestBefore) {
                        prepareRound();
                    } else {
                        prepareReservedLoose();
                    }
                }));
            }));
        }

        private void returnUnusedRaw(int index) {
            if (rawOwned().isEmpty()) {
                prepareReservedLoose();
                return;
            }
            if (index >= sources.size()) {
                throw new IllegalStateException("打包余料无法归还缓存，交给任务收尾");
            }
            transfer(sources.get(index), rawOwned(), false, () -> returnUnusedRaw(index + 1));
        }

        private void prepareReservedLoose() {
            gather(0);
        }

        private boolean prepareDirectLooseBatch() {
            Map<ContainerTarget, Map<String, Integer>> stock = new LinkedHashMap<>();
            Map<String, Integer> sizes = new LinkedHashMap<>();
            Set<String> categories = new LinkedHashSet<>();
            for (ContainerTarget source : sources) {
                CacheSnapshot snapshot = cacheSnapshots.get(source.position());
                Set<String> keys = context.workspace().mixedBoxWithdrawalItems(source,
                        snapshot.counts().keySet());
                Map<String, Integer> items = new LinkedHashMap<>();
                snapshot.counts().forEach((key, count) -> {
                    if (keys.contains(key)) {
                        items.put(key, count);
                        categories.add(classificationCategory(key));
                    }
                });
                stock.put(source, items);
                sizes.putAll(snapshot.stackSizes());
            }
            Map<String, Integer> limits = new LinkedHashMap<>();
            String firstCategory = category;
            ContainerTarget firstDestination = destination;
            StoragePolicy firstPolicy = policy;
            int firstStackSize = stackSize;
            try {
                for (String next : categories) {
                    List<ContainerTarget> targets = context.workspace().classificationTargets(next);
                    if (targets.isEmpty()) return false;
                    category = next;
                    destination = targets.getFirst();
                    policy = destination.storagePolicy();
                    stackSize = sizes.entrySet().stream().filter(entry ->
                            next.equals(classificationCategory(entry.getKey())))
                            .mapToInt(Map.Entry::getValue).findFirst().orElse(64);
                    if (policy.mode() == StorageMode.BOX_ONLY
                            || policy.mode() == StorageMode.PER_ITEM_MIXED
                            || recordedBoxSpace() > 0) return false;
                    limits.put(next, policy.mode() == StorageMode.NORMAL ? Integer.MAX_VALUE
                            : Math.max(0, targetLooseDeficit() - sum(rawOwned())));
                }
            } finally {
                category = firstCategory;
                destination = firstDestination;
                policy = firstPolicy;
                stackSize = firstStackSize;
            }
            var inventory = usableStacks();
            var planned = dev.stowling.automation.ClassificationLooseBatchPlan.plan(stock, limits,
                    inventory, inventory.size() + usableFreeSlots() - RESERVED_INVENTORY_SLOTS,
                    sizes, remainingBatchSlots());
            if (planned.isEmpty()) return false;
            preparedCategories.addAll(categories);
            gatherDirectLoose(new ArrayDeque<>(planned.entrySet()));
            return true;
        }

        private void gatherDirectLoose(Deque<Map.Entry<ContainerTarget, Map<String, Integer>>> plan) {
            var next = plan.pollFirst();
            if (next == null) return;
            transfer(next.getKey(), next.getValue(), true, () -> gatherDirectLoose(plan));
        }

        private int rawDeliveryLimit() {
            if (existingBoxSpace > 0) {
                return Math.addExact(sum(raw(snapshots())), snapshots().stream()
                        .filter(stack -> MinecraftItemIdentity.isBox(stack)
                                && (!MinecraftItemIdentity.full(stack)
                                        || isMixedClassificationBox(MinecraftItemIdentity.key(stack))))
                        .mapToInt(stack -> sum(raw(MinecraftItemIdentity.contents(stack)
                                .nonEmptyItemCopyStream().toList()))).sum());
            }
            return plan == null ? 0 : plan.looseReserved();
        }

        private void prepareLoosePayload(int wanted) {
            if ((existingBoxSpace > 0 || refillLoose(policy))
                    && sum(rawOwned()) < wanted) {
                var load = new CacheBoxBatch(context, initialCache, category, null, "",
                        wanted - sum(rawOwned()), cacheSnapshots, sources, Map.of(), Map.of());
                steps.add(new Step(load, this::finishCategoryLoad));
            } else {
                finishCategoryLoad();
            }
        }

        private void gather(int index) {
            if (index >= sources.size()) {
                gatherLoose(0, rawDeliveryLimit());
                return;
            }
            ContainerTarget source = sources.get(index);
            CacheSnapshot snapshot = cacheSnapshots.get(source.position());
            Map<String, Integer> wanted = new LinkedHashMap<>();
            int slots = remainingBatchSlots();
            boolean unpackPartialsAtCache = (existingBoxSpace > 0
                    || refillLoose(policy))
                    && rawDeliveryLimit() > sum(raw(snapshots()));
            for (ItemStack stack : snapshot.stacks()) {
                if (slots == 0) break;
                if (!MinecraftItemIdentity.isBox(stack)
                        || !category.equals(classificationBoxCategory(stack))
                        || (!policy.allowPartialBoxes() || existingBoxSpace > 0
                                || unpackPartialsAtCache
                                || isRetainedPartialSource(source, partialSources))
                                && !MinecraftItemIdentity.full(stack)) continue;
                String key = MinecraftItemIdentity.key(stack);
                int amount = Math.min(stack.getCount(), slots);
                wanted.merge(key, amount, Math::addExact);
                slots -= amount;
            }
            transfer(source, inventoryFitting(wanted, snapshot), true, () -> gather(index + 1));
        }

        private void gatherLoose(int index, int wanted) {
            if (index >= sources.size() || sum(rawOwned()) >= wanted) {
                prepareLoosePayload(wanted);
                return;
            }
            ContainerTarget source = sources.get(index);
            CacheSnapshot snapshot = cacheSnapshots.get(source.position());
            var requested = raw(snapshot.stacks());
            var fitting = inventoryFitting(requested, snapshot);
            transfer(source, take(fitting, wanted - sum(rawOwned())), true,
                    () -> gatherLoose(index + 1, wanted));
        }

        private void finishCategoryLoad() {
            boolean cargo = owned().keySet().stream().anyMatch(key ->
                    !context.workspace().isEmptyBox(key) && category.equals(classificationCategory(key)));
            if (!cargo) context.workspace().deferCacheCategory(category);
            int tail = Math.max(0, sum(rawOwned()) - looseDeficit - existingBoxSpace);
            if (tail > 0 && ownedEmptyBox(owned()).isEmpty() && cleanupAvailable()) {
                withdrawEmptyBox(0, ignored -> loadCompanionCategories());
            } else {
                loadCompanionCategories();
            }
        }

        private void loadCompanionCategories() {
            if (remainingBatchSlots() > 0
                    && usableFreeSlots() > RESERVED_INVENTORY_SLOTS) {
                Map<String, Set<ContainerTarget>> partialStock = companionPartialSources();
                Set<String> looseStock = companionLooseCategories();
                Set<String> candidates = new LinkedHashSet<>(partialStock.keySet());
                candidates.addAll(looseStock);
                Set<String> ordered = new LinkedHashSet<>(
                        context.workspace().classificationItemOrder(candidates));
                ordered.addAll(candidates);
                Map<String, List<ContainerTarget>> retainedByDestination = new LinkedHashMap<>();
                for (String next : ordered) {
                    List<ContainerTarget> targets = context.workspace().classificationTargets(next);
                    if (targets.isEmpty()) continue;
                    ContainerTarget target = targets.getFirst();
                    StoragePolicy nextPolicy = target.storagePolicy();
                    if (!packsAtCache(nextPolicy)) continue;
                    List<ContainerTarget> retained = retainedByDestination.computeIfAbsent(
                            nextPolicy.partialBoxDestinationRef(),
                            ignored -> locations.partialBoxContainers(context, nextPolicy, configuration));
                    if (!looseStock.contains(next) && partialStock.get(next).stream()
                            .allMatch(source -> isRetainedPartialSource(source, retained))) {
                        continue;
                    }
                    category = next;
                    destination = target;
                    policy = nextPolicy;
                    startCategory(retained);
                    return;
                }
            }
            gatherOtherCategories(0);
        }

        private Set<String> companionLooseCategories() {
            Set<String> remaining = context.workspace().remainingCacheCategories(initialCache);
            Set<String> categories = new LinkedHashSet<>();
            for (CacheSnapshot snapshot : cacheSnapshots.values()) {
                snapshot.counts().keySet().stream().filter(key -> !ItemIdentity.isBox(key))
                        .map(this::classificationCategory)
                        .filter(next -> isCompanionCategory(next, remaining))
                        .forEach(categories::add);
            }
            return categories;
        }

        private boolean isCompanionCategory(String next, Set<String> remaining) {
            return !preparedCategories.contains(next) && context.workspace().matchesClassificationItem(next, remaining)
                    && !next.isEmpty() && !ItemIdentity.MIXED_BOX_CATEGORY.equals(next);
        }

        private boolean isRetainedPartialSource(ContainerTarget source,
                List<ContainerTarget> retained) {
            return retained.stream().anyMatch(container -> sameContainer(source, container));
        }

        private Map<String, Set<ContainerTarget>> companionPartialSources() {
            Set<String> remaining = context.workspace().remainingCacheCategories(initialCache);
            Map<String, Set<ContainerTarget>> partialStock = new LinkedHashMap<>();
            for (ContainerTarget source : sources) {
                for (ItemStack stack : cacheSnapshots.get(source.position()).stacks()) {
                    if (!MinecraftItemIdentity.isBox(stack) || MinecraftItemIdentity.full(stack)) {
                        continue;
                    }
                    String next = classificationBoxCategory(stack);
                    if (isCompanionCategory(next, remaining)) {
                        partialStock.computeIfAbsent(next, ignored -> new LinkedHashSet<>())
                                .add(source);
                    }
                }
            }
            return partialStock;
        }

        private Map<String, Integer> inventoryFitting(Map<String, Integer> wanted,
                CacheSnapshot snapshot) {
            if (wanted.isEmpty()) return Map.of();
            var slots = usableStacks();
            return ShulkerTransferPlanner.fittingInventory(slots,
                    slots.size() + usableFreeSlots() - RESERVED_INVENTORY_SLOTS,
                    wanted, snapshot.stackSizes());
        }

        private void gatherOtherCategories(int index) {
            if (index >= sources.size() || remainingBatchSlots() == 0) {
                if (EmptyBoxSupplyPlan.canReturnUnusedBoxes(owned(),
                        inventoryStacks().stream().filter(this::isEmptyBox)
                                .map(MinecraftItemIdentity::key)
                                .collect(java.util.stream.Collectors.toSet()))) {
                    returnEmptyBoxes(emptyBoxReturnsForSources(sources), () -> {});
                }
                return;
            }
            ContainerTarget source = sources.get(index);
            CacheSnapshot snapshot = cacheSnapshots.get(source.position());
            Set<String> present = snapshot.counts().keySet();
            Set<String> keys = context.workspace().mixedBoxWithdrawalItems(source, present).stream()
                    .filter(key -> !preparedCategories.contains(classificationCategory(key)))
                    .filter(key -> CachePackingBatchPlan.canShareUnpreparedBatch(
                            context.workspace().classificationTargets(classificationCategory(key))
                                    .stream().findFirst().map(target -> target.storagePolicy().mode())
                                    .orElse(StorageMode.BOX_ONLY),
                            snapshot.fullBoxKeys().contains(key)))
                    .collect(java.util.stream.Collectors.toSet());
            if (keys.isEmpty()) {
                gatherOtherCategories(index + 1);
                return;
            }
            var load = new ContainerBatchWithdrawal(context, source, keys, remainingBatchSlots());
            steps.add(new Step(load, () -> gatherOtherCategories(index + 1)));
        }

        private int targetLooseDeficit() {
            if (policy.mode() != StorageMode.MIXED) return 0;
            WarehouseInventory inventory = warehouses.history();
            WarehouseInventory.Container stock = inventory == null ? null
                    : inventory.containers().stream().filter(container -> container.recordedAt() != null
                            && container.dimension().equals(inventory.currentDimension())
                            && container.positions().stream().anyMatch(destination.entrances()::contains))
                    .findFirst().orElse(null);
            int slots = stock == null || stock.slots() <= 0 ? 54 : stock.slots();
            long present = stock == null ? 0 : stock.items().stream()
                    .filter(item -> category.equals(classificationCategory(item.key())))
                    .mapToLong(WarehouseInventory.Entry::loose).sum();
            long otherSlots = stock == null ? 0 : stock.items().stream()
                    .filter(item -> !category.equals(classificationCategory(item.key()))
                            && item.loose() > 0)
                    .mapToLong(item -> (item.loose() + Math.max(1, item.stackSize()) - 1)
                            / Math.max(1, item.stackSize())).sum();
            return Math.toIntExact(Math.max(0,
                    StoragePackingPlanner.looseLimit(policy, slots, stackSize)
                    - present - otherSlots * stackSize));
        }

        private int recordedBoxSpace() {
            if (policy.mode() == StorageMode.BOX_ONLY && policy.partialBoxDestinationRef() != null) {
                return 0;
            }
            WarehouseInventory inventory = warehouses.history();
            if (inventory == null) return 0;
            List<WarehouseInventory.Box> boxes = new ArrayList<>();
            inventory.containers().stream().filter(container -> container.recordedAt() != null
                    && container.dimension().equals(inventory.currentDimension())
                    && container.positions().stream().anyMatch(destination.entrances()::contains)
                    && sources.stream().noneMatch(source -> container.positions().stream()
                            .anyMatch(source.entrances()::contains)))
                    .forEach(container -> boxes.addAll(container.boxes()));
            long space = boxes.stream().filter(box -> category.equals(box.category()))
                    .mapToLong(box -> Math.max(0, (long) StoragePackingPlanner.BOX_SLOTS * stackSize
                            - box.items().stream().mapToLong(WarehouseInventory.Entry::loose).sum()))
                    .sum();
            return Math.toIntExact(Math.min(Integer.MAX_VALUE, space));
        }

        @Override
        String completionMessage() {
            return "散货与未满盒已在缓存端合并打包，整批物品按仓储排版运输";
        }
    }

    private record CachedBox(ContainerTarget source, ItemStack box) {
    }

    private record CachePackingRound(CachedBox keeper, CachePackingBatchPlan plan,
            Map<String, Integer> load, Map<String, Integer> loose) {
    }

    final class CacheBoxBatch extends Session {
        private final ContainerTarget cache;
        private List<ContainerTarget> sources;
        private int sourceCursor;
        private ContainerTarget currentSource;
        private ItemStack box;
        private ContainerBatchWithdrawal drain;
        private final Set<String> skippedBoxes = new java.util.HashSet<>();
        private final String packingCategory;
        private final ContainerTarget keeperSource;
        private final String keeperKey;
        private final int rawBudget;
        private final List<ContainerTarget> packingSources;
        private final Map<String, Integer> packingLoad;
        private final Map<String, Integer> loosePackingLoad = new LinkedHashMap<>();
        private Map<String, Integer> managedBefore;
        private int rawBefore;
        private boolean donorProgress;

        CacheBoxBatch(TaskExecutionContext context, ContainerTarget cache) {
            this(context, cache, null, null, "", Integer.MAX_VALUE, null, List.of(), Map.of(),
                    Map.of());
        }

        CacheBoxBatch(TaskExecutionContext context, ContainerTarget cache, String category,
                ContainerTarget keeperSource, String keeperKey, int rawBudget,
                Map<BlockPosition, CacheSnapshot> snapshots,
                List<ContainerTarget> packingSources, Map<String, Integer> packingLoad,
                Map<String, Integer> loosePackingStock) {
            super(context, snapshots, true);
            this.cache = cache;
            this.packingCategory = category;
            this.keeperSource = keeperSource;
            this.keeperKey = keeperKey;
            this.rawBudget = rawBudget;
            this.packingSources = List.copyOf(packingSources);
            this.packingLoad = Map.copyOf(packingLoad);
            packingLoad.forEach((key, count) -> {
                int loose = Math.min(count, loosePackingStock.getOrDefault(key, 0));
                if (loose > 0) {
                    loosePackingLoad.put(key, loose);
                }
            });
        }

        @Override
        void initialize() {
            rawBefore = packingRawCount();
            managedBefore = owned();
            List<ContainerTarget> candidates = new ArrayList<>();
            candidates.add(cache);
            if (!context.workspace().unstackableClassification()) {
                candidates.addAll(context.workspace().cacheContainers());
            }
            candidates.addAll(packingSources);
            sources = EmptyBoxSupplyPlan.sources(candidates, null, List.of());
            loadPackingLoose(0);
        }

        private void loadPackingLoose(int index) {
            for (int cursor = index; cursor < sources.size() && !loosePackingLoad.isEmpty()
                    && budgetLeft() > 0 && batchSlots() > 0; cursor++) {
                ContainerTarget source = sources.get(cursor);
                List<ItemStack> contents = cacheSnapshots.getOrDefault(source.position(),
                        CacheSnapshot.EMPTY).stacks();
                Map<String, Integer> requested = packingRequest(contents, loosePackingLoad);
                if (requested.isEmpty()) continue;
                int next = cursor + 1;
                transfer(source, requested, true, () -> loadPackingLoose(next));
                return;
            }
            visitNext();
        }

        private void visitNext() {
            while (sourceCursor < sources.size() && batchSlots() > 0 && budgetLeft() > 0) {
                currentSource = sources.get(sourceCursor++);
                if (queueSourceWork()) return;
            }
        }

        private void inspectSource() {
            if (batchSlots() > 0 && budgetLeft() > 0 && !queueSourceWork()) visitNext();
        }

        private boolean queueSourceWork() {
            Optional<List<ItemStack>> confirmed = confirmedCacheContents(context, currentSource);
            if (confirmed.isPresent()) return prepareSource(confirmed.orElseThrow());
            readCache(currentSource, contents -> {
                if (!prepareSource(contents)) visitNext();
            });
            return true;
        }

        private boolean prepareSource(List<ItemStack> contents) {
            box = contents.stream().filter(stack -> MinecraftItemIdentity.isBox(stack)
                    && !isEmptyBox(stack) && shouldUnpack(stack))
                    .filter(stack -> packingLoad.isEmpty() || keeperSource != null
                            || isMixedClassificationBox(MinecraftItemIdentity.key(stack)))
                    .filter(stack -> keeperSource == null
                            || !sameContainer(currentSource, keeperSource)
                            || !MinecraftItemIdentity.key(stack).equals(keeperKey)
                            || contents.stream().filter(other -> !other.isEmpty()
                                    && MinecraftItemIdentity.key(other).equals(keeperKey)).count() > 1)
                    .filter(stack -> !skippedBoxes.contains(
                            currentSource.position() + ":" + MinecraftItemIdentity.key(stack)))
                    .filter(stack -> !eligibleItems(stack).isEmpty())
                    .filter(stack -> packingCategory == null || !packingRequest(
                            MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream()
                                    .toList()).isEmpty())
                    .min(Comparator.comparingInt(this::layoutPriority))
                    .map(ItemStack::copy).orElse(ItemStack.EMPTY);
            if (box.isEmpty()) {
                if (packingCategory != null) return false;
                Set<String> keys = contents.stream().filter(stack -> !stack.isEmpty()
                        && !MinecraftItemIdentity.isBox(stack))
                        .map(MinecraftItemIdentity::key).collect(java.util.stream.Collectors.toSet());
                keys = context.workspace().mixedBoxWithdrawalItems(currentSource, keys);
                if (keys.isEmpty()) return false;
                var loose = new ContainerBatchWithdrawal(context, currentSource, selectors(keys),
                        remainingBatchSlots());
                steps.add(new Step(loose, this::visitNext));
                return true;
            }
            if (!cleanupAvailable()) {
                throw new IllegalStateException("拆盒分类前请配置任务中断存放位置");
            }
            if (hasTemporaryResources(owner())) {
                throw new IllegalStateException("上次潜影盒尚未回收，请先执行全局收尾");
            }
            BoxPlacement placement = planPlacement(currentSource, null);
            String key = MinecraftItemIdentity.key(box);
            Set<String> innerKeys = eligibleItems(box);
            transfer(currentSource, Map.of(key, 1), true, (sourceContents, moved) -> {
                if (moved.getOrDefault(key, 0) != 1) {
                    throw new IllegalStateException("缓存潜影盒取出未确认，已停止拆盒");
                }
                if (packingCategory != null) {
                    donorProgress = false;
                }
                placement.place(box, resource -> {
                    var source = placedTarget(resource);
                    if (packingCategory != null) {
                        Map<String, Integer> requested = packingRequest(
                                MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().toList());
                        transfer(source, requested, true, (updated, acquired) -> {
                            donorProgress = !acquired.isEmpty();
                            recoverBox(resource);
                        });
                    } else {
                        drain = new ContainerBatchWithdrawal(context, source, selectors(innerKeys),
                                Math.min(StoragePackingPlanner.BOX_SLOTS, remainingBatchSlots() + 1));
                        steps.add(new Step(drain, () -> recoverBox(resource)));
                    }
                });
            });
            return true;
        }

        private Set<String> eligibleItems(ItemStack candidate) {
            Set<String> contents = MinecraftItemIdentity.contents(candidate).nonEmptyItemCopyStream()
                    .map(MinecraftItemIdentity::key).collect(java.util.stream.Collectors.toSet());
            Set<String> selected = context.workspace()
                    .mixedBoxWithdrawalItems(currentSource, contents);
            return packingCategory == null ? selected : selected.stream()
                    .filter(key -> classificationCategory(key).equals(packingCategory))
                    .collect(java.util.stream.Collectors.toSet());
        }

        private Set<String> selectors(Set<String> keys) {
            return keys.stream()
                    .map(key -> context.workspace().hasExactClassification(key)
                            ? ItemIdentity.exact(key) : key)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }

        private boolean shouldUnpack(ItemStack candidate) {
            if (context.workspace().unstackableClassification()) return true;
            if (packingCategory == null && MinecraftItemIdentity.contents(candidate)
                    .nonEmptyItemCopyStream().map(MinecraftItemIdentity::key)
                    .anyMatch(context.workspace()::hasExactClassification)) return true;
            if (packingCategory != null) {
                return isMixedClassificationBox(MinecraftItemIdentity.key(candidate))
                        || !MinecraftItemIdentity.full(candidate)
                                && packingCategory.equals(classificationBoxCategory(candidate));
            }
            boolean mixed = isMixedClassificationBox(MinecraftItemIdentity.key(candidate));
            if (mixed) return true;
            String category = classificationBoxCategory(candidate);
            List<ContainerTarget> targets = context.workspace().classificationTargets(category);
            if (!targets.isEmpty()) {
                StoragePolicy policy = targets.getFirst().storagePolicy();
                // Let the category's packing plan decide if its retained partials need merging.
                if (policy.mode() == StorageMode.BOX_ONLY
                        && policy.partialBoxDestinationRef() != null) return false;
                if (policy.mode() == StorageMode.MIXED) return false;
            }
            return context.workspace().acceptedItemsByContainer().entrySet().stream()
                    .filter(entry -> entry.getValue().contains(category))
                    .anyMatch(entry -> StoragePackingPlanner.unpackIncomingBox(false,
                            MinecraftItemIdentity.full(candidate), entry.getKey().storagePolicy()));
        }

        private int layoutPriority(ItemStack candidate) {
            List<String> order = context.workspace().classificationItemOrder(
                    context.workspace().remainingCacheCategories(currentSource));
            Set<String> contents = eligibleItems(candidate);
            for (int index = 0; index < order.size(); index++) {
                Set<String> category = Set.of(order.get(index));
                if (contents.stream().anyMatch(key -> context.workspace().matchesClassificationItem(key, category))) {
                    return index;
                }
            }
            return Integer.MAX_VALUE;
        }

        private void recoverBox(PlacedBox placed) {
            recover(placed, recovered -> {
                box = recoveredStack(recovered);
                if (packingCategory == null ? drain.withdrawn().isEmpty() : !donorProgress) {
                    skippedBoxes.add(currentSource.position() + ":"
                            + MinecraftItemIdentity.key(box));
                }
                if (isEmptyBox(box)) {
                    long emptyCount = inventoryStacks().stream()
                            .filter(this::isEmptyBox)
                            .mapToInt(stack -> Math.min(stack.getCount(), owned().getOrDefault(
                                    MinecraftItemIdentity.key(stack), 0))).sum();
                    boolean packingNeeded = context.workspace().acceptedItemsByContainer()
                            .entrySet().stream().anyMatch(entry ->
                                    entry.getKey().storagePolicy().mode() != StorageMode.NORMAL
                                            && owned().keySet().stream().anyMatch(key ->
                                                    !ItemIdentity.isBox(key)
                                                            && context.workspace().matchesClassificationItem(key,
                                                                    entry.getValue())));
                    if (emptyCount <= 1 && packingNeeded) {
                        inspectSource();
                    } else {
                        storeEmptyBox(box, emptyBoxReturns(currentSource), 0, this::inspectSource);
                    }
                } else {
                    returnBox(0);
                }
            });
        }

        private void returnBox(int index) {
            List<ContainerTarget> destinations = List.of(currentSource);
            if (index >= destinations.size()) {
                throw new IllegalStateException("拆盒后的潜影盒无法归还，交给全局收尾");
            }
            String key = MinecraftItemIdentity.key(box);
            ContainerTarget destination = destinations.get(index);
            MinecraftContainerModule.StorageRequest access = containerRequests.transfer(destination, Map.of(key, 1), false, null);
            Runnable after = () -> {
                if (access.transferred().getOrDefault(key, 0) == 1) {
                    inspectSource();
                } else {
                    returnBox(index + 1);
                }
            };
            steps.add(new Step(access, after, after));
        }

        private int packingRawCount() {
            return owned().entrySet().stream().filter(entry -> !ItemIdentity.isBox(entry.getKey())
                    && (packingCategory == null || classificationCategory(entry.getKey())
                            .equals(packingCategory))).mapToInt(Map.Entry::getValue).sum();
        }

        private int budgetLeft() {
            return Math.max(0, rawBudget - Math.max(0, packingRawCount() - rawBefore));
        }

        private int batchSlots() {
            if (packingCategory == null) return remainingBatchSlots();
            int free = usableFreeSlots() - 2;
            boolean slack = usableStacks().stream().anyMatch(slot -> !ItemIdentity.isBox(slot.key())
                    && packingCategory.equals(classificationCategory(slot.key()))
                    && slot.count() < slot.stackSize());
            return Math.max(slack ? 1 : 0, free);
        }

        private Map<String, Integer> packingRequest(List<ItemStack> contents) {
            return packingRequest(contents, packingLoad);
        }

        private Map<String, Integer> packingRequest(List<ItemStack> contents,
                Map<String, Integer> limits) {
            Map<String, Integer> remaining = new LinkedHashMap<>(limits);
            if (!remaining.isEmpty()) {
                var managed = owned();
                remaining.replaceAll((key, limit) -> limit - Math.max(0,
                        managed.getOrDefault(key, 0) - managedBefore.getOrDefault(key, 0)));
            }
            var slots = usableStacks();
            int capacity = slots.size() + Math.min(usableFreeSlots() - 2, batchSlots());
            return packingRequest(packingCategory, contents, remaining, slots, capacity, budgetLeft());
        }

        static Map<String, Integer> packingRequest(String packingCategory, List<ItemStack> contents,
                Map<String, Integer> limits, List<ShulkerTransferPlanner.Slot> slots,
                int capacity, int budget) {
            Map<String, Integer> items = new LinkedHashMap<>();
            Map<String, Integer> sizes = new LinkedHashMap<>();
            for (ItemStack stack : contents) {
                if (stack.isEmpty() || MinecraftItemIdentity.isBox(stack)
                        || !packingCategory.equals(MinecraftItemIdentity.category(stack))) continue;
                String key = MinecraftItemIdentity.key(stack);
                items.merge(key, stack.getCount(), Math::addExact);
                sizes.put(key, stack.getMaxStackSize());
            }
            if (!limits.isEmpty()) {
                items.replaceAll((key, count) -> Math.min(count, limits.getOrDefault(key, 0)));
                items.values().removeIf(count -> count <= 0);
            }
            return take(ShulkerTransferPlanner.fitting(slots, Math.max(0, capacity), items, sizes), budget);
        }

        @Override
        String completionMessage() {
            return "缓存中的未满盒与混杂盒已合并为分类批次，放置的潜影盒已回收";
        }
    }

    private final class PrepareBox extends Session {
        private final ContainerTarget target;
        private final Map<String, Integer> items;

        PrepareBox(TaskExecutionContext context, ContainerTarget target,
                Map<String, Integer> items) {
            super(context);
            this.target = target;
            this.items = items;
        }

        @Override
        void initialize() {
            // Pure-box packing first reuses carried or stored partial boxes at the current site.
            if (target.storagePolicy().mode() == StorageMode.BOX_ONLY) return;
            if (cleanupAvailable() && ownedEmptyBox(owned()).isEmpty()
                    && needsBox()) {
                withdrawEmptyBox(0, box -> { });
            }
        }

        private boolean needsBox() {
            WarehouseInventory inventory = warehouses.history();
            WarehouseInventory.Container stock = inventory == null ? null
                    : inventory.containers().stream().filter(container -> container.slots() > 0
                            && container.dimension().equals(inventory.currentDimension())
                            && container.positions().contains(target.position()))
                    .findFirst().orElse(null);
            Map<String, Integer> stackSizes = new LinkedHashMap<>();
            for (ItemStack stack : inventoryStacks()) {
                stackSizes.put(MinecraftItemIdentity.key(stack), stack.getMaxStackSize());
            }
            return RecordedStorageCapacity.shouldReserveBox(stock, target.storagePolicy(),
                    items, stackSizes, recordedPartialBoxes(inventory));
        }

        private List<WarehouseInventory.Box> recordedPartialBoxes(WarehouseInventory inventory) {
            String encoded = target.storagePolicy().partialBoxDestinationRef();
            if (inventory == null || encoded == null) return List.of();
            var ref = dev.stowling.v2.model.ResourceReference.parse(encoded);
            java.util.function.Predicate<BlockPosition> contains;
            if (ref.type() == dev.stowling.v2.model.ResourceType.COORDINATE) {
                var point = context.coordinates().get(ref.uuid());
                if (point == null) return List.of();
                var position = new BlockPosition(point.x(), point.y(), point.z());
                contains = position::equals;
            } else {
                var region = context.regions().get(ref.uuid());
                if (region == null) return List.of();
                var bounds = new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                        region.secondX(), region.secondY(), region.secondZ());
                contains = bounds::contains;
            }
            return inventory.containers().stream()
                    .filter(container -> container.recordedAt() != null
                            && container.dimension().equals(inventory.currentDimension())
                            && container.positions().stream().anyMatch(contains)
                            && container.positions().stream()
                                    .noneMatch(target.entrances()::contains))
                    .flatMap(container -> container.boxes().stream()).toList();
        }
    }

    private static boolean refillLoose(StoragePolicy policy) {
        return policy.mode() == StorageMode.MIXED && policy.refillLoose();
    }

    private final class Packing extends Session {
        private final ContainerTarget target;
        private final StoragePolicy policy;
        private final Deque<String> categories;
        private String category;
        private int stackSize;
        private int looseLimit;
        private List<ItemStack> targetContents = List.of();
        private ItemStack box;
        private PlacedBox placedBox;
        private boolean requestedBox;
        private boolean checkedPartial;
        private ContainerTarget boxSource;
        private final Set<String> packedBoxes = new java.util.HashSet<>();
        private List<ContainerTarget> partialSources = List.of();
        private boolean skipLooseDeposit;
        private boolean existingPartialRefillChecked;
        private boolean existingFullRefillChecked;
        private int targetExcessRemaining;
        private int carriedPackingRemaining;
        private BoxPlacement placement;
        private final boolean cacheStaging;
        private final ItemStack plannedKeeper;
        private final Map<String, Integer> incoming;

        Packing(TaskExecutionContext context, ContainerTarget target, Map<String, Integer> items) {
            this(context, target, items, ItemStack.EMPTY, null);
        }

        Packing(TaskExecutionContext context, ContainerTarget target, Map<String, Integer> items,
                ItemStack plannedKeeper, Map<BlockPosition, CacheSnapshot> snapshots) {
            super(context, snapshots, true);
            this.cacheStaging = snapshots != null;
            this.plannedKeeper = plannedKeeper;
            this.incoming = Map.copyOf(items);
            this.target = target;
            this.policy = target.storagePolicy();
            Set<String> orderedItems = new java.util.LinkedHashSet<>(
                    context.workspace().classificationItemOrder(items.keySet()));
            orderedItems.addAll(items.keySet());
            this.categories = new ArrayDeque<>(orderedItems.stream()
                    .map(this::classificationCategory).distinct().toList());
        }

        @Override
        void initialize() {
            if (policy.mode() != StorageMode.PER_ITEM_MIXED
                    && (!cleanupAvailable() || locations.emptyBoxSources(context).isEmpty())) {
                throw new IllegalStateException("请配置任务中断存放位置，并在缓存或任务空盒仓库准备空盒");
            }
            if (ItemIdentity.isBox(target.type())) {
                throw new IllegalStateException("潜影盒储存模式需要普通箱子或木桶作为目标");
            }
            if (hasTemporaryResources(owner())) {
                throw new IllegalStateException("上次潜影盒尚未回收，请先执行全局收尾");
            }
            List<ContainerTarget> configuredPartials =
                    locations.partialBoxContainers(context, policy, configuration);
            if (policy.mode() == StorageMode.BOX_ONLY) {
                partialSources = policy.partialBoxDestinationRef() == null
                        ? List.of(target) : configuredPartials;
            } else {
                partialSources = configuredPartials.stream()
                        .filter(source -> !sameContainer(source, target)).toList();
            }
            if (!cacheStaging && policy.mode() == StorageMode.MIXED) {
                steps.add(new Step(new PrepareBox(context, target, incoming), this::nextCategory));
            } else {
                nextCategory();
            }
        }

        private void nextCategory() {
            category = categories.pollFirst();
            if (category != null) {
                skipLooseDeposit = false;
                existingPartialRefillChecked = false;
                existingFullRefillChecked = false;
                checkedPartial = false;
                packedBoxes.clear();
                if (policy.mode() == StorageMode.BOX_ONLY) packBoxesOnly();
                else inspectTarget();
            } else if (!cacheStaging && context.workspace().isClassificationStorage(target)
                    && EmptyBoxSupplyPlan.canReturnUnusedBoxes(owned(), inventoryStacks().stream()
                            .filter(this::isEmptyBox)
                            .map(MinecraftItemIdentity::key)
                            .collect(java.util.stream.Collectors.toSet()))) {
                returnEmptyBoxes(() -> {});
            }
        }

        private void inspectTarget() {
            read(target, this::inspectContents);
        }

        private void packBoxesOnly() {
            targetContents = List.of();
            looseLimit = 0;
            List<ItemStack> inventory = inventoryStacks();
            List<ItemStack> carriedBoxes = inventory.stream().filter(stack ->
                    MinecraftItemIdentity.isBox(stack)
                            && category.equals(classificationBoxCategory(stack))
                            && owned().getOrDefault(MinecraftItemIdentity.key(stack), 0) > 0)
                    .toList();
            Map<String, Integer> full = fullBoxes(carriedBoxes);
            if (!full.isEmpty()) {
                transferFullBoxes(full, ignored -> packBoxesOnly());
                return;
            }
            ItemStack representative = inventory.stream().filter(stack ->
                    !MinecraftItemIdentity.isBox(stack)
                            && category.equals(classificationCategory(stack)))
                    .findFirst().orElseGet(() -> carriedBoxes.stream()
                            .flatMap(stack -> MinecraftItemIdentity.contents(stack)
                                    .nonEmptyItemCopyStream())
                            .findFirst().orElse(ItemStack.EMPTY));
            stackSize = representative.isEmpty() ? 64 : representative.getMaxStackSize();
            if (rawOwned().isEmpty() && carriedBoxes.isEmpty()) {
                finishCategory();
            } else {
                chooseBox();
            }
        }

        private void inspectContents(List<ItemStack> contents) {
            targetContents = contents;
            ItemStack representative = inventoryStacks().stream()
                    .filter(stack -> !MinecraftItemIdentity.isBox(stack) && classificationCategory(stack).equals(category))
                    .findFirst().orElseGet(() -> contents.stream()
                            .filter(stack -> !stack.isEmpty() && !MinecraftItemIdentity.isBox(stack)
                                    && classificationCategory(stack).equals(category))
                            .findFirst().orElse(ItemStack.EMPTY));
            stackSize = representative.isEmpty() ? 64 : representative.getMaxStackSize();
            looseLimit = StoragePackingPlanner.looseLimit(policy, contents.size(), stackSize);
            if (policy.mode() == StorageMode.MIXED) {
                long otherSlots = contents.stream().filter(stack -> !stack.isEmpty()
                        && !MinecraftItemIdentity.isBox(stack)
                        && !classificationCategory(stack).equals(category)).count();
                looseLimit = Math.max(0, looseLimit - Math.toIntExact(otherSlots) * stackSize);
            }
            List<ItemStack> boxes = inventoryStacks().stream().filter(stack ->
                    MinecraftItemIdentity.isBox(stack)
                            && category.equals(classificationBoxCategory(stack))
                            && owned().getOrDefault(MinecraftItemIdentity.key(stack), 0) > 0)
                    .toList();
            Map<String, Integer> full = fullBoxes(boxes);
            int loose = rawCount(contents);
            Map<String, Integer> carried = rawOwned();
            int amount = Math.min(sum(carried), Math.max(0, looseLimit - loose));
            int physicalSpace = contents.stream().mapToInt(stack -> stack.isEmpty()
                    ? stackSize : carried.containsKey(MinecraftItemIdentity.key(stack))
                            ? stack.getMaxStackSize() - stack.getCount() : 0).sum();
            boolean fullBoxFirst = !policy.allowPartialBoxes()
                    && StoragePackingPlanner.shouldBringBox(policy, sum(carried),
                            Math.min(Math.max(0, looseLimit - loose), physicalSpace),
                            stackSize, Math.max(0, loose - looseLimit), 0, loose);
            if (!cacheStaging && refillLoose(policy)
                    && looseLimit > 0 && loose < looseLimit) {
                if (amount > 0 && !skipLooseDeposit && !fullBoxFirst) {
                    transfer(target, take(carried, amount), false, (updated, moved) -> {
                        if (moved.isEmpty()) skipLooseDeposit = true;
                        inspectContents(updated);
                    });
                    return;
                }
                ItemStack carriedPartial = boxes.stream()
                        .filter(stack -> category.equals(classificationBoxCategory(stack)))
                        .filter(stack -> !MinecraftItemIdentity.full(stack))
                        .findFirst().orElse(ItemStack.EMPTY);
                if (!carriedPartial.isEmpty()) {
                    runRefillStep(contents, carriedPartial, false);
                    return;
                }
                if (!existingPartialRefillChecked) {
                    existingPartialRefillChecked = true;
                    runRefillStep(contents, ItemStack.EMPTY, false);
                    return;
                }
                if (policy.refillLooseFullBoxes()) {
                    ItemStack carriedFull = boxes.stream()
                            .filter(stack -> category.equals(classificationBoxCategory(stack)))
                            .filter(MinecraftItemIdentity::full)
                            .findFirst().orElse(ItemStack.EMPTY);
                    if (!carriedFull.isEmpty()) {
                        runRefillStep(contents, carriedFull, true);
                        return;
                    }
                    if (!existingFullRefillChecked) {
                        existingFullRefillChecked = true;
                        runRefillStep(contents, ItemStack.EMPTY, true);
                        return;
                    }
                }
            }
            if (!full.isEmpty() && (policy.mode() != StorageMode.PER_ITEM_MIXED
                    || amount == 0 || skipLooseDeposit)) {
                if (contents.stream().noneMatch(ItemStack::isEmpty)) {
                    context.workspace().recordConfirmedFullStorage(target, Set.of(category));
                    finishCategory();
                    return;
                }
                transferFullBoxes(full, this::inspectContents);
                return;
            }
            if (amount > 0 && !skipLooseDeposit && !fullBoxFirst) {
                transfer(target, take(carried, amount), false, (updated, moved) -> {
                    if (moved.isEmpty()) skipLooseDeposit = true;
                    inspectContents(updated);
                });
            } else if (carried.isEmpty() && loose <= looseLimit && boxes.isEmpty()) {
                finishCategory();
            } else {
                chooseBox();
            }
        }

        private void runRefillStep(List<ItemStack> contents, ItemStack carriedBox,
                boolean allowFullBoxes) {
            RefillLoose refill = new RefillLoose(context, target, category, contents,
                    carriedBox, allowFullBoxes);
            steps.add(new Step(refill, () -> {
                if (refill.confirmedFull) {
                    finishCategory();
                } else if (refill.madeProgress) {
                    inspectTarget();
                } else {
                    inspectContents(contents);
                }
            }));
        }

        private void chooseBox() {
            if (policy.mode() == StorageMode.PER_ITEM_MIXED && !rawOwned().isEmpty()
                    && StoragePackingPlanner.perItemPackingAmount(
                            sum(rawOwned()), rawCount(targetContents), looseLimit) == 0) {
                context.workspace().recordConfirmedFullStorage(target, Set.of(category));
                finishCategory();
                return;
            }
            if (cacheStaging) {
                box = plannedKeeper;
                boxSource = target;
                requestedBox = false;
                continueBoxChoice();
                return;
            }
            box = inventoryStacks().stream().filter(stack -> MinecraftItemIdentity.isBox(stack)
                    && category.equals(classificationBoxCategory(stack))
                    && !MinecraftItemIdentity.full(stack)
                    && owned().getOrDefault(MinecraftItemIdentity.key(stack), 0) > 0)
                    .findFirst().map(ItemStack::copy).orElse(ItemStack.EMPTY);
            requestedBox = !box.isEmpty();
            boxSource = target;
            if (box.isEmpty()) {
                box = targetContents.stream().filter(stack -> MinecraftItemIdentity.isBox(stack)
                        && category.equals(classificationBoxCategory(stack))
                        && !MinecraftItemIdentity.full(stack)
                        && !packedBoxes.contains(MinecraftItemIdentity.key(stack)))
                        .max(Comparator.comparingInt(MinecraftStorageAutomation::insideCount))
                        .map(ItemStack::copy).orElse(ItemStack.EMPTY);
            }
            if (box.isEmpty() && !checkedPartial && !partialSources.isEmpty()) {
                checkedPartial = true;
                findPartialBox(partialSources, 0, category, packedBoxes, (source, found) -> {
                    boxSource = source;
                    box = found;
                    continueBoxChoice();
                });
            } else {
                continueBoxChoice();
            }
        }

        private Map<String, Integer> fullBoxes(List<ItemStack> boxes) {
            Map<String, Integer> result = new LinkedHashMap<>();
            boxes.stream().filter(MinecraftItemIdentity::full).forEach(stack -> {
                String key = MinecraftItemIdentity.key(stack);
                result.merge(key, stack.getCount(), Math::addExact);
            });
            result.replaceAll((key, count) -> Math.min(count, owned().getOrDefault(key, 0)));
            result.values().removeIf(count -> count <= 0);
            return result;
        }

        private void transferFullBoxes(Map<String, Integer> boxes, Consumer<List<ItemStack>> after) {
            transfer(target, boxes, false, (updated, moved) -> {
                if (moved.isEmpty()) {
                    throw new IllegalStateException("目标容器无法接收本批满盒，尝试同类下一箱");
                }
                after.accept(updated);
            });
        }

        private void continueBoxChoice() {
            ItemStack supplied = ownedEmptyBox(owned());
            if (box.isEmpty() && !supplied.isEmpty()) {
                box = supplied;
                requestedBox = true;
            }
            int inside = box.isEmpty() ? 0 : insideCount(box);
            int carried = sum(rawOwned());
            targetExcessRemaining = StoragePackingPlanner.targetItemsForPacking(policy, carried,
                    rawCount(targetContents), looseLimit, inside, stackSize);
            int available = carried + targetExcessRemaining;
            if (policy.mode() == StorageMode.PER_ITEM_MIXED) {
                available = StoragePackingPlanner.perItemPackingAmount(
                        carried, rawCount(targetContents), looseLimit);
                carriedPackingRemaining = available - targetExcessRemaining;
            }
            if (!StoragePackingPlanner.canPack(policy.allowPartialBoxes(), available,
                    inside, stackSize)) {
                if (requestedBox && policy.allowPartialBoxes()) {
                    storeBox();
                } else {
                    defer();
                }
                return;
            }
            if (policy.mode() == StorageMode.PER_ITEM_MIXED && !cleanupAvailable()) {
                throw new IllegalStateException("请配置任务中断存放位置");
            }
            placement = planPlacement(target, policy.packingArea());
            if (!box.isEmpty()) {
                if (requestedBox) {
                    placeBox();
                } else {
                    String key = MinecraftItemIdentity.key(box);
                    transfer(boxSource, Map.of(key, 1), true, () -> {
                        requireOwned(key);
                        placeBox();
                    });
                }
            } else {
                withdrawEmptyBox(0, suppliedBox -> {
                    box = suppliedBox;
                    placeBox();
                });
            }
        }

        private void requireOwned(String key) {
            if (owned().getOrDefault(key, 0) == 0) {
                throw new IllegalStateException("背包空间不足或指定潜影盒取出未确认");
            }
        }

        private void placeBox() {
            placement.place(box, resource -> {
                placedBox = resource;
                fillBox();
            });
        }

        private void fillBox() {
            read(placedTarget(placedBox), contents -> {
                int inside = rawCount(contents);
                int remaining = StoragePackingPlanner.BOX_SLOTS * stackSize - inside;
                Map<String, Integer> carried = rawOwned();
                boolean perItem = policy.mode() == StorageMode.PER_ITEM_MIXED;
                Map<String, Integer> incoming = cacheStaging || perItem
                        ? ShulkerTransferPlanner.fitting(transferSlots(contents), contents.size(),
                                carried, inventoryStackSizes())
                        : take(carried, remaining);
                if (perItem) incoming = take(incoming, carriedPackingRemaining);
                if (!incoming.isEmpty()) {
                    transfer(placedTarget(placedBox), incoming, false, (updated, confirmed) -> {
                        int moved = sum(confirmed);
                        if (moved == 0) {
                            finishBox();
                        } else {
                            if (perItem) carriedPackingRemaining -= moved;
                            fillBox();
                        }
                    });
                } else if (remaining <= 0 || targetExcessRemaining <= 0) {
                    finishBox();
                } else {
                    loadTargetExcess(remaining, contents);
                }
            });
        }

        private void loadTargetExcess(int wanted, List<ItemStack> boxContents) {
            read(target, contents -> {
                Map<String, Integer> raw = rawItems(contents);
                int amount = Math.min(targetExcessRemaining, sum(raw));
                boolean perItem = policy.mode() == StorageMode.PER_ITEM_MIXED;
                if (perItem) {
                    amount = Math.min(amount, StoragePackingPlanner.perItemPackingAmount(
                            0, sum(raw), looseLimit));
                    Map<String, Integer> sizes = new LinkedHashMap<>();
                    contents.stream().filter(stack -> !stack.isEmpty())
                            .forEach(stack -> sizes.put(MinecraftItemIdentity.key(stack),
                                    stack.getMaxStackSize()));
                    raw = ShulkerTransferPlanner.fitting(transferSlots(boxContents),
                            boxContents.size(), raw, sizes);
                }
                Map<String, Integer> requested = take(raw, Math.min(amount, wanted));
                if (requested.isEmpty()) {
                    finishBox();
                } else {
                    transfer(target, requested, true, (updated, confirmed) -> {
                        int withdrawn = sum(confirmed);
                        if (withdrawn <= 0) {
                            finishBox();
                        } else {
                            targetExcessRemaining -= withdrawn;
                            if (perItem) {
                                carriedPackingRemaining += withdrawn;
                            }
                            fillBox();
                        }
                    });
                }
            });
        }

        private void finishBox() {
            recover(placedBox, recovered -> {
                box = recoveredStack(recovered);
                requireOwned(MinecraftItemIdentity.key(box));
                if (!policy.allowPartialBoxes() && !MinecraftItemIdentity.full(box)) {
                    throw new IllegalStateException("物品不足或数据不同，未满盒交给全局收尾暂存");
                }
                storeBox();
            });
        }

        private void storeBox() {
            String key = MinecraftItemIdentity.key(box);
            if (cacheStaging) {
                storePackedBox(target, box, context.workspace().cacheContainers(), updated -> finishCategory());
                return;
            }
            storePackedBoxOrConfirmFull(target, box, category, updated -> {
                packedBoxes.add(key);
                checkedPartial = false;
                skipLooseDeposit = false;
                if (policy.mode() == StorageMode.BOX_ONLY) packBoxesOnly();
                else inspectContents(updated);
            }, this::finishCategory);
        }

        private void defer() {
            if (!context.workspace().isClassificationStorage(target)) {
                context.workspace().markTargetUnavailable(target);
                context.workspace().setCacheHasMore(false);
            }
            finishCategory();
        }

        private void finishCategory() {
            nextCategory();
        }

        private int rawCount(List<ItemStack> contents) {
            return sum(rawItems(contents));
        }

        private Map<String, Integer> rawItems(List<ItemStack> contents) {
            Map<String, Integer> items = new LinkedHashMap<>();
            contents.stream().filter(stack -> !stack.isEmpty()
                    && !MinecraftItemIdentity.isBox(stack)
                    && classificationCategory(stack).equals(category)).forEach(stack ->
                            items.merge(MinecraftItemIdentity.key(stack), stack.getCount(),
                                    Math::addExact));
            return items;
        }

        private Map<String, Integer> rawOwned() {
            Map<String, Integer> result = new LinkedHashMap<>();
            owned().forEach((key, count) -> {
                if (!ItemIdentity.isBox(key) && classificationCategory(key).equals(category)) {
                    result.put(key, count);
                }
            });
            return result;
        }
    }

    private final class RefillLoose extends Session {
        private final ContainerTarget target;
        private final String category;
        private final ItemStack carriedBox;
        private final boolean allowFullBoxes;
        private PlacedBox placedBox;
        private ContainerTarget boxSource;
        private List<ContainerTarget> partialSources = List.of();
        private ItemStack box;
        private int stackSize;
        private Map<String, Integer> extracted = Map.of();
        boolean madeProgress;
        boolean confirmedFull;
        private boolean initialized;
        private final List<ItemStack> initialContents;

        RefillLoose(TaskExecutionContext context, ContainerTarget target, String category,
                List<ItemStack> initialContents, ItemStack carriedBox, boolean allowFullBoxes) {
            super(context);
            this.target = target;
            this.category = category;
            this.initialContents = initialContents;
            this.carriedBox = carriedBox == null ? ItemStack.EMPTY : carriedBox;
            this.allowFullBoxes = allowFullBoxes;
        }

        @Override
        void initialize() {
            initialized = true;
            partialSources = locations.partialBoxContainers(context, target.storagePolicy(), configuration)
                    .stream()
                    .filter(source -> !sameContainer(source, target)).toList();
            inspect(initialContents);
        }

        @Override
        public TaskModuleResult tick() {
            return initialized ? super.tick() : super.start();
        }

        private void inspect(List<ItemStack> contents) {
            if (stackSize == 0) {
                stackSize = contents.stream().filter(stack -> !stack.isEmpty()
                        && !MinecraftItemIdentity.isBox(stack)
                        && category.equals(classificationCategory(stack)))
                        .findFirst().map(ItemStack::getMaxStackSize).orElse(0);
            }
            if (StoragePackingPlanner.looseLimit(target.storagePolicy(), contents.size(), 1) == 0) {
                return;
            }
            if (!carriedBox.isEmpty()) {
                boxSource = null;
                box = carriedBox.copy();
                beginRefill(contents);
                return;
            }
            if (stackSize > 0 && policyDeficit(contents) == 0) return;
            boxSource = target;
            box = contents.stream().filter(stack -> MinecraftItemIdentity.isBox(stack)
                    && category.equals(classificationBoxCategory(stack))
                    && (allowFullBoxes || !MinecraftItemIdentity.full(stack)))
                    .min(Comparator.comparingInt(MinecraftStorageAutomation::insideCount))
                    .map(ItemStack::copy).orElse(ItemStack.EMPTY);
            if (!box.isEmpty()) {
                beginRefill(contents);
            } else if (!allowFullBoxes && !partialSources.isEmpty()) {
                findPartialBox(partialSources, 0, category, Set.of(), (source, found) -> {
                    boxSource = source;
                    box = found;
                    if (!box.isEmpty()) beginRefill(contents);
                });
            }
        }

        private void beginRefill(List<ItemStack> contents) {
            stackSize = MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream()
                    .findFirst().orElseThrow().getMaxStackSize();
            boolean fromTarget = boxSource != null && sameContainer(boxSource, target);
            int planned = refillAmount(contents, insideCount(box), boxContentKeys(box),
                    fromTarget, false);
            if (planned == 0) {
                if (policyDeficit(contents) > 0) {
                    if (boxSource == null) {
                        confirmedFull = true;
                        context.workspace().recordConfirmedFullStorage(target, Set.of(category));
                    } else if (fromTarget) {
                        context.workspace().recordAnomaly(target.position(), "混合箱补散货",
                                "目标混合箱物理空位不足，跳过拆箱内旧盒补散货，留待整理仓库处理");
                    }
                }
                return;
            }
            BoxPlacement placement = planPlacement(target, target.storagePolicy().packingArea());
            if (boxSource == null) {
                placeRefillBox(placement);
                return;
            }
            String key = MinecraftItemIdentity.key(box);
            transfer(boxSource, Map.of(key, 1), true, (sourceContents, moved) -> {
                if (moved.getOrDefault(key, 0) != 1) {
                    throw new IllegalStateException("补散货用潜影盒取出未确认");
                }
                placeRefillBox(placement);
            });
        }

        private void placeRefillBox(BoxPlacement placement) {
            madeProgress = false;
            placement.place(box, resource -> {
                placedBox = resource;
                extractLoose();
            });
        }

        private void extractLoose() {
            read(placedTarget(placedBox), boxContents -> read(target, contents -> {
                Map<String, Integer> available = categoryItems(boxContents);
                boolean mustReturnToTarget = boxSource != null && sameContainer(boxSource, target);
                int limit = refillAmount(contents, sum(available), available.keySet(),
                        mustReturnToTarget, true);
                Map<String, Integer> requested = take(available, limit);
                transfer(placedTarget(placedBox), requested, true, (updated, moved) -> {
                    extracted = moved;
                    depositLoose();
                });
            }));
        }

        private void depositLoose() {
            read(target, contents -> {
                boolean mustReturnToTarget = boxSource != null && sameContainer(boxSource, target);
                int limit = refillAmount(contents, sum(extracted), extracted.keySet(),
                        mustReturnToTarget, true);
                Map<String, Integer> requested = take(extracted, limit);
                transfer(target, requested, false, (updated, moved) -> {
                    Map<String, Integer> returned = new LinkedHashMap<>(extracted);
                    if (!moved.isEmpty()) madeProgress = true;
                    moved.forEach((key, count) -> returned.compute(key, (ignored, value) -> value - count));
                    returned.values().removeIf(count -> count <= 0);
                    returnUnusedLoose(returned);
                });
            });
        }

        private void returnUnusedLoose(Map<String, Integer> returned) {
            transfer(placedTarget(placedBox), returned, false, (contents, moved) -> {
                if (!moved.equals(returned)) {
                    throw new IllegalStateException("补货余料尚未归还潜影盒，等待全局收尾");
                }
                recover(placedBox, recovered -> {
                    box = recoveredStack(recovered);
                    storeRemainder();
                });
            });
        }

        private void storeRemainder() {
            if (isEmptyBox(box)) return;
            if (boxSource == null) {
                storePackedBoxOrConfirmFull(target, box, category, contents -> {}, () -> confirmedFull = true);
            } else {
                storePackedBox(target, box, contents -> {});
            }
        }

        private int policyDeficit(List<ItemStack> contents) {
            int otherSlots = otherLooseSlots(contents);
            return StoragePackingPlanner.refillCount(target.storagePolicy(), contents.size(),
                    stackSize, sum(categoryItems(contents)), otherSlots, Integer.MAX_VALUE);
        }

        private int refillAmount(List<ItemStack> contents, int available, Set<String> keys,
                boolean fromTargetContainer, boolean alreadyWithdrawnFromTarget) {
            int otherSlots = otherLooseSlots(contents);
            int emptySlots = (int) contents.stream().filter(ItemStack::isEmpty).count();
            int slack = contents.stream().filter(stack -> !stack.isEmpty()
                    && !MinecraftItemIdentity.isBox(stack)
                    && keys.contains(MinecraftItemIdentity.key(stack)))
                    .mapToInt(stack -> Math.max(0, stack.getMaxStackSize() - stack.getCount()))
                    .sum();
            // When the box was already withdrawn from target, its slot is already counted in emptySlots.
            int effectiveEmptySlots = alreadyWithdrawnFromTarget && fromTargetContainer
                    ? Math.max(0, emptySlots - 1) : emptySlots;
            return StoragePackingPlanner.physicalRefillCount(target.storagePolicy(),
                    contents.size(), stackSize, sum(categoryItems(contents)), otherSlots,
                    effectiveEmptySlots, slack, available, fromTargetContainer,
                    target.storagePolicy().partialBoxDestinationRef() != null);
        }

        private int otherLooseSlots(List<ItemStack> contents) {
            return (int) contents.stream().filter(stack -> !stack.isEmpty()
                    && !MinecraftItemIdentity.isBox(stack)
                    && !category.equals(classificationCategory(stack))).count();
        }

        private Set<String> boxContentKeys(ItemStack shulker) {
            return MinecraftItemIdentity.contents(shulker).nonEmptyItemCopyStream()
                    .map(MinecraftItemIdentity::key)
                    .collect(java.util.stream.Collectors.toSet());
        }

        private Map<String, Integer> categoryItems(List<ItemStack> contents) {
            Map<String, Integer> items = new LinkedHashMap<>();
            contents.stream().filter(stack -> !stack.isEmpty()
                    && !MinecraftItemIdentity.isBox(stack)
                    && category.equals(classificationCategory(stack))).forEach(stack ->
                            items.merge(MinecraftItemIdentity.key(stack), stack.getCount(),
                                    Math::addExact));
            return items;
        }
    }

    private final class Overflow extends Session {
        private boolean initialized;
        private final ResourceReference cacheLocation;
        private final boolean boxedOnly;
        private final ResourceReference destination;
        private final String remainderKind;
        private final boolean mixedBoxes;
        private final boolean cleanupOnly;
        private String skipMessage;
        private boolean warehouseReady;
        private String warehouseScope;
        private List<ContainerTarget> cacheSources = List.of();
        private List<ContainerTarget> destinations;
        private RegionDefinition unstackableRegion;
        private List<ContainerTarget> unstackableDestinations;
        private final Set<BlockPosition> reservedPositions = new LinkedHashSet<>();
        private int storedUnstackable;
        private boolean unstackableFull;
        private boolean storedOrdinary;
        private ContainerVisitPlan sources;
        private ContainerTarget currentSource;
        private PlacedBox placedBox;
        private ItemStack box;
        private ContainerTarget reusedFrom;
        private final Set<String> unusableBoxes = new java.util.HashSet<>();
        private final Set<String> undrainableBoxes = new java.util.HashSet<>();
        private final Map<ContainerTarget, List<ItemStack>> checkedStorage = new LinkedHashMap<>();
        private final Map<ContainerTarget, List<ContainerTarget>> partialStorage =
                new LinkedHashMap<>();
        private Set<String> eligibleItems = Set.of();

        Overflow(TaskExecutionContext context, ResourceReference cacheLocation, boolean boxedOnly,
                ResourceReference destination) {
            this(context, cacheLocation, boxedOnly, destination, null);
        }

        Overflow(TaskExecutionContext context, ResourceReference cacheLocation, boolean boxedOnly,
                ResourceReference destination, String remainderKind) {
            this(context, cacheLocation, boxedOnly, destination, remainderKind, true);
        }

        Overflow(TaskExecutionContext context, ResourceReference cacheLocation, boolean boxedOnly,
                ResourceReference destination, String remainderKind, boolean mixedBoxes) {
            this(context, cacheLocation, boxedOnly, destination, remainderKind, mixedBoxes, false);
        }

        Overflow(TaskExecutionContext context, ResourceReference cacheLocation, boolean boxedOnly,
                ResourceReference destination, String remainderKind, boolean mixedBoxes,
                boolean cleanupOnly) {
            super(context);
            this.cacheLocation = cacheLocation;
            this.boxedOnly = boxedOnly;
            this.destination = destination;
            this.remainderKind = remainderKind;
            this.mixedBoxes = mixedBoxes;
            this.cleanupOnly = cleanupOnly;
        }

        @Override
        void initialize() {
            initialized = true;
            if (boxedOnly && destination == null) {
                skipMessage = "请选择任务的溢出仓库，物品留在缓存";
                return;
            }
            if (cacheLocation == null && owned().isEmpty()) return;
            if (remainderKind == null || boxedOnly) warehouseScope = locations.robotWarehouseScope();
            destinations = boxedOnly || remainderKind != null
                    ? locations.robotWarehouseContainers(context, destination)
                    : locations.overflowContainers(destination);
            if (destination != null && destinations.isEmpty()) {
                if (dev.stowling.v2.model.UnstackableZoneRouting.KIND.equals(remainderKind)) {
                    throw new IllegalStateException("不可堆叠溢出区没有可用容器，余物保留来源");
                }
                skipMessage = "所选仓库位置在当前维度无可用容器，溢出物品留在缓存";
                return;
            }
            unstackableRegion = boxedOnly || remainderKind != null
                    ? null : settings.unstackableOverflowRegion();
            if (unstackableRegion != null) {
                reservedPositions.addAll(configuration.emptyBoxContainers());
                destinations.forEach(target -> reservedPositions.addAll(target.entrances()));
                context.workspace().containerScan().stream()
                        .flatMap(scan -> scan.containers().stream())
                        .forEach(target -> reservedPositions.addAll(target.entrances()));
            }
            if (hasTemporaryResources(owner())) {
                throw new IllegalStateException("尚有未回收潜影盒，请先执行全局收尾");
            }
            List<ContainerTarget> caches = List.of();
            if (cacheLocation != null) {
                var scan = CacheLocations.scan(context, cacheLocation, Set.of(), 1_000_000, true);
                if (!scan.succeeded()) throw new IllegalStateException(scan.message());
                destinations = destinations.stream().filter(target -> scan.containers().stream()
                        .noneMatch(cache -> sameContainer(target, cache))).toList();
                if ((boxedOnly || remainderKind != null) && destinations.isEmpty()) {
                    skipMessage = "溢出仓库没有独立于缓存的容器，物品留在缓存";
                    return;
                }
                if (unstackableRegion != null) {
                    scan.containers().forEach(target ->
                            reservedPositions.addAll(target.entrances()));
                }
                caches = scan.containers().stream().filter(target -> destinations.stream()
                        .noneMatch(destination -> destination.entrances().stream()
                                .anyMatch(target.entrances()::contains)))
                        .filter(target -> target.entrances().stream()
                                .noneMatch(configuration.emptyBoxContainers()::contains))
                        .filter(target -> context.workspace().cacheContents(target)
                                .map(items -> items.keySet().stream().anyMatch(key ->
                                        !context.workspace().isEmptyBox(key)))
                                .orElse(true)).toList();
            }
            sources = new ContainerVisitPlan(caches);
            cacheSources = caches;
            Map<String, Integer> managed = owned();
            List<ItemStack> carried = inventoryStacks().stream()
                    .filter(stack -> managed.containsKey(MinecraftItemIdentity.key(stack)))
                    .toList();
            verifyOverflow(carried, null, this::packOwned);
        }

        private void prepareWarehouse() {
            if (remainderKind != null && !boxedOnly) return;
            if (warehouseReady) return;
            if (!cleanupAvailable()) {
                throw new IllegalStateException("溢出打包前请配置任务中断存放位置");
            }
            if (destinations.isEmpty()) {
                throw new IllegalStateException(boxedOnly ? "请选择任务的机器人仓库"
                        : "请先在公共设施配置溢出箱或溢出区域");
            }
            warehouses.prepareRobotBoxes();
            warehouseReady = true;
        }

        private void packOwned() {
            if (remainderKind != null && !boxedOnly) {
                storeRoutedItems();
                return;
            }
            if (!rawOwned().isEmpty()) {
                prepareWarehouse();
                Map<String, Integer> items = unstackableOwned();
                if (items.isEmpty()) {
                    findReusableOverflowBox(0);
                } else {
                    storeUnstackable(0, items);
                }
                return;
            }
            ItemStack filled = inventoryStacks().stream().filter(MinecraftItemIdentity::isBox)
                    .filter(stack -> !isEmptyBox(stack))
                    .filter(stack -> owned().getOrDefault(MinecraftItemIdentity.key(stack), 0) > 0)
                    .filter(this::eligibleBox)
                    .findFirst().orElse(ItemStack.EMPTY);
            if (!filled.isEmpty()) {
                prepareWarehouse();
                box = filled;
                reusedFrom = null;
                if (cleanupOnly) {
                    storeOverflowBox(0);
                    return;
                }
                if (packingToTotalOverflow() && !MinecraftItemIdentity.full(box)) {
                    Set<String> contents = MinecraftItemIdentity.contents(box)
                            .nonEmptyItemCopyStream().map(MinecraftItemIdentity::key)
                            .map(ItemIdentity::exact)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                    unpackOverflowBox(contents, true);
                    return;
                }
                if (!mixedBoxes && ItemIdentity.MIXED_BOX_CATEGORY.equals(
                        MinecraftItemIdentity.boxCategory(box))) {
                    String category = MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream()
                            .map(MinecraftItemIdentity::category).sorted().findFirst().orElseThrow();
                    Set<String> selectors = MinecraftItemIdentity.contents(box)
                            .nonEmptyItemCopyStream()
                            .filter(item -> category.equals(MinecraftItemIdentity.category(item)))
                            .map(MinecraftItemIdentity::key).map(ItemIdentity::exact)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                    unpackOverflowBox(selectors, true);
                    return;
                }
                Set<String> unstackable = unstackableRegion == null ? Set.of()
                        : MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream()
                                .filter(MinecraftStorageAutomation::isUnstackableItem)
                                .map(MinecraftItemIdentity::key).map(ItemIdentity::exact)
                                .collect(java.util.stream.Collectors.toUnmodifiableSet());
                if (!unstackable.isEmpty()) {
                    unpackOverflowBox(unstackable, true);
                } else if (boxedOnly || MinecraftItemIdentity.full(box)
                        || undrainableBoxes.contains(MinecraftItemIdentity.key(box))) {
                    storeOverflowBox(0);
                } else {
                    Set<String> contents = MinecraftItemIdentity.contents(box)
                            .nonEmptyItemCopyStream().map(MinecraftItemIdentity::key)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                    unpackOverflowBox(contents, false);
                }
                return;
            }
            if (currentSource != null) {
                drainSource();
            } else {
                visitSource();
            }
        }

        private Map<String, Integer> routedOwned() {
            Map<String, Integer> result = new LinkedHashMap<>(rawOwned());
            for (ItemStack stack : inventoryStacks()) {
                if (!MinecraftItemIdentity.isBox(stack) || isEmptyBox(stack)
                        || !eligibleBox(stack)) continue;
                String key = MinecraftItemIdentity.key(stack);
                int count = owned().getOrDefault(key, 0);
                if (count > 0) result.put(key, count);
            }
            return result;
        }

        private void storeRoutedItems() {
            Map<String, Integer> batch = routedOwned();
            depositRange(destinations, batch, false, result -> {
                storedOrdinary |= !result.confirmed().isEmpty();
                if (!result.remaining().isEmpty()) returnRoutedItems(result.remaining());
                else if (currentSource == null) visitSource();
                else drainSource();
            });
        }

        private void returnRoutedItems(Map<String, Integer> remaining) {
            List<ContainerTarget> returns = new ArrayList<>();
            if (currentSource != null) returns.add(currentSource);
            returns.addAll(cacheSources);
            depositRange(returns, remaining, false, result -> {
                if (!result.remaining().isEmpty()) {
                    throw new IllegalStateException("存放位置已满且余料无法归还物品来源，等待收尾");
                }
                currentSource = null;
                visitSource();
            });
        }

        private Map<String, Integer> unstackableOwned() {
            if (unstackableRegion == null) return Map.of();
            Map<String, Integer> managed = owned();
            Map<String, Integer> items = new LinkedHashMap<>();
            for (ItemStack stack : inventoryStacks()) {
                if (!isUnstackableItem(stack)) continue;
                String key = MinecraftItemIdentity.key(stack);
                int count = managed.getOrDefault(key, 0);
                if (count > 0 && eligibleItems.contains(key)) items.put(key, count);
            }
            return items;
        }

        private List<ContainerTarget> unstackableDestinations() {
            if (unstackableDestinations != null) return unstackableDestinations;
            var scan = containerRegions.scanComplete(unstackableRegion,
                    TemporaryContainerResolver.TYPES, 1_000_000);
            if (!scan.succeeded()) {
                throw new IllegalStateException("不可堆叠溢出区域扫描失败：" + scan.message());
            }
            if (scan.containers().isEmpty()) {
                throw new IllegalStateException("不可堆叠溢出区域没有箱子或木桶");
            }
            if (scan.containers().stream().flatMap(target -> target.entrances().stream())
                    .anyMatch(reservedPositions::contains)) {
                throw new IllegalStateException("不可堆叠溢出与缓存、普通溢出或空盒供应共用容器");
            }
            unstackableDestinations = scan.containers();
            return unstackableDestinations;
        }

        private void storeUnstackable(int index, Map<String, Integer> items) {
            List<ContainerTarget> targets = unstackableDestinations();
            if (index >= targets.size()) {
                unstackableFull = true;
                findReusableOverflowBox(0);
                return;
            }
            ContainerTarget target = targets.get(index);
            transfer(target, items, false, contents -> {
                Map<String, Integer> remaining = unstackableOwned();
                storedUnstackable += sum(items) - sum(remaining);
                if (remaining.isEmpty()) {
                    packOwned();
                } else if (!contents.isEmpty() && contents.stream().noneMatch(ItemStack::isEmpty)) {
                    storeUnstackable(index + 1, remaining);
                } else {
                    throw new IllegalStateException("不可堆叠溢出箱有空位但未能完成存放："
                            + target.position());
                }
            });
        }

        private void findReusableOverflowBox(int index) {
            if (index >= destinations.size()) {
                useOwnedOrEmptyBox();
                return;
            }
            ContainerTarget target = destinations.get(index);
            read(target, contents -> reuseWarehouseBox(target, contents, index + 1),
                    () -> findReusableOverflowBox(index + 1));
        }

        private void reuseWarehouseBox(ContainerTarget destination, List<ItemStack> contents,
                int following) {
            var warehouseBoxes = warehouses.observeRobotBoxes(warehouseScope, context, destination, contents);
            var candidates = warehouseBoxes.stream()
                    .filter(stack -> !unusableBoxes.contains(destination.position() + ":"
                            + MinecraftItemIdentity.key(stack)))
                    .map(stack -> new RobotWarehousePackingPlan.Box(MinecraftItemIdentity.key(stack),
                            boxSlots(stack))).toList();
            var selected = RobotWarehousePackingPlan.select(candidates, rawOwned(),
                    inventoryStackSizes(), mixedBoxes, packingToTotalOverflow());
            if (selected.isEmpty()) {
                findReusableOverflowBox(following);
                return;
            }
            String key = selected.orElseThrow();
            ItemStack reusable = warehouseBoxes.stream()
                    .filter(stack -> key.equals(MinecraftItemIdentity.key(stack)))
                    .findFirst().orElseThrow().copy();
            var access = warehouses.transferRobotBox(warehouseScope, context, containerRequests, destination, reusable, true);
            Runnable acquired = () -> {
                if (access.transferred().getOrDefault(key, 0) == 1) {
                    box = reusable;
                    reusedFrom = destination;
                    placeOverflowBox();
                } else {
                    unusableBoxes.add(destination.position() + ":" + key);
                    findReusableOverflowBox(following);
                }
            };
            steps.add(new Step(access, acquired, acquired));
        }

        private void useOwnedOrEmptyBox() {
            reusedFrom = null;
            box = inventoryStacks().stream().filter(MinecraftItemIdentity::isBox)
                    .filter(stack -> owned().getOrDefault(MinecraftItemIdentity.key(stack), 0) > 0)
                    .filter(stack -> !cleanupOnly || isEmptyBox(stack))
                    .filter(this::eligibleBox)
                    .filter(stack -> !RobotWarehousePackingPlan.fitting(boxSlots(stack),
                            StoragePackingPlanner.BOX_SLOTS, rawOwned(), inventoryStackSizes(),
                            mixedBoxes).isEmpty())
                    .max(Comparator.comparingInt(MinecraftStorageAutomation::insideCount))
                    .map(ItemStack::copy).orElse(ItemStack.EMPTY);
            if (!box.isEmpty()) {
                placeOverflowBox();
            } else {
                withdrawEmptyBox(0, supplied -> {
                    box = supplied;
                    placeOverflowBox();
                });
            }
        }

        private void unpackOverflowBox(Set<String> items, boolean requireItems) {
            unpackOverflowBox(items, drain -> {
                if (drain.withdrawn().isEmpty()) {
                    if (requireItems) {
                        throw new IllegalStateException("未能取出潜影盒中的目标物品");
                    }
                    undrainableBoxes.add(MinecraftItemIdentity.key(box));
                }
                packOwned();
            });
        }

        private void unpackOverflowBox(Set<String> items, Consumer<ContainerBatchWithdrawal> after) {
            var target = currentSource == null ? destinations.getFirst() : currentSource;
            planPlacement(target, null).place(box, resource -> {
                var drain = new ContainerBatchWithdrawal(context,
                        placedTarget(resource), items,
                        Math.min(StoragePackingPlanner.BOX_SLOTS, remainingBatchSlots() + 1));
                steps.add(new Step(drain, () -> recover(resource, recovered -> {
                    box = recoveredStack(recovered);
                    after.accept(drain);
                })));
            });
        }

        @Override
        public TaskModuleResult tick() {
            return initialized ? super.tick() : super.start();
        }

        private Map<String, Integer> rawOwned() {
            Map<String, Integer> items = new LinkedHashMap<>();
            owned().forEach((key, count) -> {
                if (!ItemIdentity.isBox(key) && eligibleItems.contains(key)) items.put(key, count);
            });
            return items;
        }

        private void placeOverflowBox() {
            var target = reusedFrom == null ? destinations.getFirst() : reusedFrom;
            planPlacement(target, null).place(box, resource -> {
                placedBox = resource;
                fillOverflowBox();
            });
        }

        private void fillOverflowBox() {
            read(placedTarget(placedBox), contents -> {
                List<ShulkerTransferPlanner.Slot> slots = contents.stream()
                        .filter(stack -> !stack.isEmpty()).map(stack ->
                                new ShulkerTransferPlanner.Slot(MinecraftItemIdentity.key(stack),
                                        stack.getCount(), stack.getMaxStackSize())).toList();
                Map<String, Integer> requested = RobotWarehousePackingPlan.fitting(slots,
                        contents.size(), rawOwned(), inventoryStackSizes(), mixedBoxes);
                transfer(placedTarget(placedBox), requested, false, (updated, confirmed) -> {
                    boolean progressed = !confirmed.isEmpty();
                    recover(placedBox, recovered -> {
                        box = recoveredStack(recovered);
                        if (!progressed) {
                            if (reusedFrom == null) {
                                throw new IllegalStateException("溢出盒未确认接收物品，等待收尾");
                            }
                            unusableBoxes.add(reusedFrom.position() + ":"
                                    + MinecraftItemIdentity.key(box));
                        }
                        storeOverflowBox(0);
                    });
                });
            });
        }

        private void storeOverflowBox(int index) {
            List<ContainerTarget> returns = new ArrayList<>();
            if (reusedFrom != null) returns.add(reusedFrom);
            returns.addAll(destinations);
            returns = EmptyBoxSupplyPlan.sources(returns, null, List.of());
            if (index >= returns.size()) {
                throw new IllegalStateException("溢出设施已满或不可达，打包物品已保留，等待收尾");
            }
            String key = MinecraftItemIdentity.key(box);
            ContainerTarget destination = returns.get(index);
            var access = warehouses.transferRobotBox(warehouseScope, context, containerRequests, destination, box, false);
            Runnable after = () -> {
                if (access.transferred().getOrDefault(key, 0) == 1) {
                    storedOrdinary = true;
                    reusedFrom = null;
                    packOwned();
                } else {
                    storeOverflowBox(index + 1);
                }
            };
            steps.add(new Step(access, after, after));
        }

        private void visitSource() {
            BlockPos feet = minecraft.player.blockPosition();
            currentSource = sources.next(new BlockPosition(feet.getX(), feet.getY(), feet.getZ()))
                    .orElse(null);
            if (currentSource != null) drainSource();
            else returnEmptyBoxes(emptyBoxReturnsForSources(cacheSources), () -> {});
        }

        private void drainSource() {
            read(currentSource, contents -> verifyOverflow(contents, currentSource,
                    () -> drainVerifiedSource(contents)));
        }

        private void verifyOverflow(List<ItemStack> contents, ContainerTarget source,
                Runnable after) {
            Map<String, ItemStack> candidates = new LinkedHashMap<>();
            for (ItemStack stack : contents) {
                if (stack.isEmpty()) continue;
                if (MinecraftItemIdentity.isBox(stack)) {
                    MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().forEach(item ->
                            candidates.putIfAbsent(MinecraftItemIdentity.key(item), item));
                } else {
                    candidates.putIfAbsent(MinecraftItemIdentity.key(stack), stack);
                }
            }
            if (cleanupOnly && packingToTotalOverflow()) {
                eligibleItems = Set.copyOf(candidates.keySet());
                after.run();
                return;
            }
            Map<String, List<ContainerTarget>> routes = new LinkedHashMap<>();
            Set<ContainerTarget> toCheck = new LinkedHashSet<>();
            boolean zoneRouting = dev.stowling.v2.model.UnstackableZoneRouting.KIND
                    .equals(remainderKind);
            for (String key : candidates.keySet()) {
                if (zoneRouting) {
                    if (!context.workspace().activeUnstackableRemainder(key)) continue;
                    List<ContainerTarget> local = context.workspace().currentZoneStorageTargets(key);
                    routes.put(key, local);
                    for (ContainerTarget target : local) {
                        toCheck.add(target);
                        toCheck.addAll(partialStorage.computeIfAbsent(target, ignored ->
                                target.storagePolicy().mode() == StorageMode.NORMAL ? List.of()
                                        : locations.partialBoxContainers(context, target.storagePolicy(),
                                                configuration)));
                    }
                    continue;
                }
                if (!cleanupOnly && context.workspace().zoneOwnsUnstackable(key)) continue;
                List<ContainerTarget> targets = context.workspace().resolvedStorageTargets(key);
                if ("UNCLASSIFIABLE".equals(remainderKind)) {
                    routes.put(key, targets);
                    continue;
                }
                boolean unifiedOverflow = dev.stowling.v2.model.ClassificationRemainderPolicy
                        .OVERFLOW_AND_UNCLASSIFIABLE.equals(remainderKind);
                if (targets.isEmpty()) {
                    if (unifiedOverflow) routes.put(key, targets);
                    continue;
                }
                if (source != null && targets.stream()
                        .anyMatch(target -> sameContainer(source, target))) continue;
                routes.put(key, targets);
                for (ContainerTarget target : targets) {
                    toCheck.add(target);
                    toCheck.addAll(partialStorage.computeIfAbsent(target, ignored ->
                            target.storagePolicy().mode() == StorageMode.NORMAL ? List.of()
                                    : locations.partialBoxContainers(context, target.storagePolicy(),
                                            configuration)));
                }
            }
            toCheck.removeAll(checkedStorage.keySet());
            readStorageCapacity(toCheck.iterator(), () -> {
                if (zoneRouting) {
                    eligibleItems = routes.entrySet().stream().filter(entry ->
                            dev.stowling.v2.model.UnstackableZoneRouting.eligible(entry.getValue(),
                                    target -> storageIsFull(target, entry.getKey(),
                                            candidates.get(entry.getKey()).getMaxStackSize())))
                            .map(Map.Entry::getKey)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                } else {
                    eligibleItems = dev.stowling.automation.ClassificationRemainderPlan.select(
                            routes, remainderKind,
                            (target, key) -> storageIsFull(target, key,
                                    candidates.get(key).getMaxStackSize()));
                }
                after.run();
            });
        }

        private void readStorageCapacity(java.util.Iterator<ContainerTarget> pending,
                Runnable after) {
            while (pending.hasNext()) {
                ContainerTarget target = pending.next();
                var confirmed = confirmedStorageContents(context, target);
                if (confirmed.isPresent()) {
                    checkedStorage.put(target, confirmed.orElseThrow());
                    continue;
                }
                read(target, contents -> {
                    checkedStorage.put(target, contents);
                    readStorageCapacity(pending, after);
                }, () -> {
                    checkedStorage.put(target, List.of());
                    readStorageCapacity(pending, after);
                });
                return;
            }
            after.run();
        }

        private boolean storageIsFull(ContainerTarget target, String key, int stackSize) {
            List<ItemStack> contents = checkedStorage.get(target);
            StoragePolicy policy = target.storagePolicy();
            List<ContainerTarget> partialTargets = partialStorage.get(target);
            if (contents.isEmpty() || policy.mode() != StorageMode.NORMAL
                    && policy.partialBoxDestinationRef() != null && partialTargets.isEmpty()) {
                return false;
            }
            boolean boxHasSpace = policy.mode() != StorageMode.NORMAL
                    && containsFittingBox(contents, key, stackSize);
            for (ContainerTarget partial : partialTargets) {
                List<ItemStack> stock = checkedStorage.get(partial);
                if (stock.isEmpty() || stock.stream().anyMatch(ItemStack::isEmpty)
                        || containsFittingBox(stock, key, stackSize)) return false;
            }
            return !ClassificationOverflowCapacity.hasSpace(policy, transferSlots(contents),
                    contents.size(), key, stackSize, boxHasSpace);
        }

        private boolean containsFittingBox(List<ItemStack> contents, String key, int stackSize) {
            return containsFittingStorageBox(contents, key, stackSize);
        }

        private boolean eligibleBox(ItemStack stack) {
            if (cleanupOnly && boxedOnly
                    && !RobotWarehousePackingPlan.acceptsIntact(boxSlots(stack), mixedBoxes)) {
                return false;
            }
            return MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream()
                    .map(MinecraftItemIdentity::key).allMatch(eligibleItems::contains);
        }

        private boolean packingToTotalOverflow() {
            return boxedOnly && remainderKind != null;
        }

        private void drainVerifiedSource(List<ItemStack> contents) {
            Set<String> keys = new LinkedHashSet<>();
            ItemStack mixed = ItemStack.EMPTY;
            for (ItemStack stack : contents) {
                if (stack.isEmpty()) continue;
                String key = MinecraftItemIdentity.key(stack);
                if (!ItemIdentity.isBox(key) ? eligibleItems.contains(key)
                        : !isEmptyBox(stack) && eligibleBox(stack)) {
                    keys.add(ItemIdentity.exact(key));
                } else if (mixed.isEmpty() && ItemIdentity.isBox(key) && !isEmptyBox(stack)
                        && MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream()
                                .map(MinecraftItemIdentity::key).anyMatch(eligibleItems::contains)) {
                    mixed = stack;
                }
            }
            if (!keys.isEmpty()) {
                prepareWarehouse();
                var drain = new ContainerBatchWithdrawal(context, currentSource, keys);
                steps.add(new Step(drain, () -> {
                    if (drain.withdrawn().isEmpty()) {
                        throw new IllegalStateException("背包空间不足，缓存溢出物品尚未取出");
                    }
                    packOwned();
                }));
            } else if (!mixed.isEmpty()) {
                prepareWarehouse();
                splitCacheBox(mixed);
            } else {
                currentSource = null;
                visitSource();
            }
        }

        private void splitCacheBox(ItemStack mixed) {
            String key = MinecraftItemIdentity.key(mixed);
            transfer(currentSource, Map.of(key, 1), true, (sourceContents, moved) -> {
                if (moved.getOrDefault(key, 0) != 1) {
                    throw new IllegalStateException("未能取出含有溢出物品的潜影盒");
                }
                box = mixed;
                Set<String> selectors = MinecraftItemIdentity.contents(mixed)
                        .nonEmptyItemCopyStream().map(MinecraftItemIdentity::key)
                        .filter(eligibleItems::contains).map(ItemIdentity::exact)
                        .collect(java.util.stream.Collectors.toSet());
                unpackOverflowBox(selectors, drain -> {
                    String remainder = MinecraftItemIdentity.key(box);
                    transfer(currentSource, Map.of(remainder, 1), false, (updated, returned) -> {
                        if (returned.isEmpty()) {
                            throw new IllegalStateException("混装盒未能归还原缓存，等待收尾");
                        }
                        if (drain.withdrawn().isEmpty()) {
                            throw new IllegalStateException("未能从混装盒取出溢出物品");
                        }
                        packOwned();
                    });
                });
            });
        }

        @Override
        String completionMessage() {
            if (skipMessage != null) return skipMessage;
            if (remainderKind != null) {
                boolean unified = dev.stowling.v2.model.ClassificationRemainderPolicy
                        .OVERFLOW_AND_UNCLASSIFIABLE.equals(remainderKind);
                String label = "UNCLASSIFIABLE".equals(remainderKind) ? "不可分类"
                        : unified ? "溢出&不可分类"
                                : dev.stowling.v2.model.UnstackableZoneRouting.KIND
                                        .equals(remainderKind)
                                        ? "不可堆叠区域专属溢出" : "溢出";
                if (boxedOnly) return unified ? "溢出&不可分类打包存放结束" : "总溢出打包存放结束";
                return label + "物品存放结束，未能存入的物品保留在物品来源";
            }
            if (boxedOnly) return storedOrdinary ? "储存区溢出物品已装盒存入机器人仓库"
                    : "没有确认需要存入机器人仓库的储存区溢出物品";
            if (unstackableFull && storedUnstackable == 0) {
                return "不可堆叠溢出区已满，剩余物品已打包送往普通溢出";
            }
            if (storedUnstackable > 0) {
                String stored = "已送往不可堆叠溢出区 " + storedUnstackable + " 件";
                return storedOrdinary ? stored + "，其余已打包送往普通溢出" : stored;
            }
            return storedOrdinary ? "分类目标装不下的物品已打包送往溢出设施"
                    : "没有确认需要打包的分类溢出物品";
        }
    }

    private final class EmptyBoxSettlement extends Session {
        private List<ContainerTarget> caches;
        private int limit;

        EmptyBoxSettlement(TaskExecutionContext context) {
            super(context);
        }

        @Override
        void initialize() {
            var policy = context.workspace().cleanupPolicy().emptyBoxWarehouse();
            if (policy == null || !policy.enabled()) return;
            limit = policy.retainedLimit();
            caches = locations.classificationCaches(context);
            var warehouseTargets = locations.emptyBoxWarehouse(context);
            if (caches.stream().anyMatch(cache -> warehouseTargets.stream()
                    .anyMatch(target -> sameContainer(cache, target)))) {
                throw new IllegalStateException("空盒仓库不能与物品来源重叠，请调整区域");
            }
            inspectCaches(0);
        }

        private void inspectCaches(int index) {
            if (index >= caches.size()) {
                returnEmptyBoxes(() -> settleCache(0, limit));
                return;
            }
            var cache = caches.get(index);
            read(cache, contents -> {
                recordCacheContents(context, cache, contents);
                inspectCaches(index + 1);
            });
        }

        private Map<String, Integer> emptyBoxCounts(List<ItemStack> stacks) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            stacks.stream().filter(this::isEmptyBox).forEach(stack ->
                    counts.merge(MinecraftItemIdentity.key(stack), stack.getCount(), Integer::sum));
            return counts;
        }

        private void settleCache(int index, int remainingKeep) {
            if (index >= caches.size()) return;
            var cache = caches.get(index);
            read(cache, contents -> {
                var snapshot = recordCacheContents(context, cache, contents);
                int count = emptyCount(snapshot.counts());
                int keep = Math.min(remainingKeep, count);
                if (count <= keep) {
                    settleCache(index + 1, remainingKeep - keep);
                    return;
                }
                int capacity = usableFreeSlots();
                if (capacity == 0) {
                    throw new IllegalStateException("背包没有空位搬运缓存空盒，请腾出空间后重试");
                }
                var access = containerRequests.collect(cache, current ->
                        EmptyBoxSupplyPlan.surplus(emptyBoxCounts(current),
                                keep, capacity));
                steps.add(new Step(access, () -> {
                    if (access.transferred().isEmpty()) {
                        throw new IllegalStateException("缓存空盒取出未确认，停止归还");
                    }
                    returnEmptyBoxes(() -> settleCache(index, remainingKeep));
                }));
            });
        }

        @Override
        String completionMessage() {
            return "缓存多余空盒已归还空盒仓库";
        }
    }

    private final class Cleanup extends Session {
        private TaskModuleResult skippedRecovery;

        @Override
        TaskModuleResult completionResult() {
            return skippedRecovery != null ? skippedRecovery : super.completionResult();
        }

        private List<ContainerTarget> targets;
        private List<ContainerTarget> packedOverflowTargets = List.of();
        private final TaskCleanupRouting routing;
        private final Deque<Supplier<TaskModuleExecutor>> fallbacks = new ArrayDeque<>();
        private String lastFailure = "";

        Cleanup(TaskExecutionContext context, TaskCleanupRouting routing) {
            super(context);
            this.routing = routing;
            addRobotFallback();
            if (routing.overflowDestination() != null) {
                fallbacks.add(() -> new Overflow(context, null, routing.overflowPackingEnabled(),
                        routing.overflowDestination(), "OVERFLOW", true, true));
            }
            if (routing.legacyOverflowEnabled()) {
                fallbacks.add(() -> new Overflow(context, null, false, null));
            }
        }

        private void addRobotFallback() {
            if (routing.robotWarehouse() != null) {
                fallbacks.add(() -> new Overflow(context, null, true,
                        routing.robotWarehouse(), null, routing.mixedBoxes(), true));
            }
        }

        @Override
        void initialize() {
            var control = shulkers.shulkerControl();
            awaitOperation(() -> control.takeOver(owner()), handles -> {
                var pending = control.unconfirmed(owner());
                if (!pending.isEmpty()) return TaskModuleResult.failed("潜影盒点击已发出，落位与扣账待核对：" + pending);
                return TaskModuleResult.succeeded("已接管临时潜影盒");
            }, handles -> restoreStashes());
        }

        private void restoreStashes() {
            var stashes = intakeStashes.get(owner());
            if (stashes != null) {
                var stash = stashes.getFirst();
                if (stash.remaining.isEmpty() && stash.unconfirmed.isEmpty()) {
                    forgetStash(stash);
                    restoreStashes();
                } else restoreIntakeStash(stash, this::restoreStashes);
                return;
            }
            recoverHandles(shulkers.shulkerControl().handles(owner()), recovered ->
                    steps.add(new Step(new CleanupInventorySettlement(context.inventory(),
                            context.workspace().inventoryAccount()), this::resolveDestinations)));
        }

        private void resolveDestinations() {
            if (owned().isEmpty()) return;
            if (context.workspace().cleanupPolicy().emptyBoxWarehouse() != null
                    && owned().keySet().stream().anyMatch(context.workspace()::isEmptyBox)) {
                returnEmptyBoxes(this::resolveDestinations);
                return;
            }
            List<ContainerTarget> destinations = locations.taskCleanupContainers(context, configuration);
            if (routing.overflowPackingEnabled() && routing.overflowDestination() != null) {
                packedOverflowTargets = locations.robotWarehouseContainers(context,
                        routing.overflowDestination());
            }
            targets = destinations.stream()
                    .filter(context.workspace()::allowsCleanup)
                    .sorted(Comparator.comparingDouble(target -> distance(target.position())))
                    .toList();
            if (targets.isEmpty() && !routing.enabled()) {
                throw new IllegalStateException("任务未配置可用的中断存放位置，请配置后重试");
            }
            depositAll(0);
        }

        private void depositAll(int index) {
            if (owned().isEmpty()) {
                return;
            }
            if (index >= targets.size()) {
                Supplier<TaskModuleExecutor> next = fallbacks.pollFirst();
                if (next != null) {
                    settleWith(next.get(), index);
                    return;
                }
                throw new IllegalStateException("任务指定存放位置未能接收剩余 " + sum(owned())
                        + " 件任务物品，收尾受阻"
                        + (lastFailure.isEmpty() ? "" : "；最后一次失败：" + lastFailure));
            }
            ContainerTarget target = targets.get(index);
            if (routing.packsContainer(target, packedOverflowTargets)) {
                settleWith(new Overflow(context, null, true, routing.overflowDestination(),
                        "OVERFLOW", true, true), index + 1);
                return;
            }
            Map<String, Integer> items = owned();
            if (target.entrances().stream()
                    .anyMatch(context.workspace().partialBoxStoragePositions()::contains)
                    && items.keySet().stream().anyMatch(context.workspace()::isEmptyBox)) {
                returnEmptyBoxes(() -> depositAll(index));
                return;
            }
            int end = index + 1;
            while (end < targets.size() && !routing.packsContainer(targets.get(end), packedOverflowTargets)
                    && targets.get(end).entrances().stream().noneMatch(
                            context.workspace().partialBoxStoragePositions()::contains)) end++;
            int following = end;
            depositRange(targets.subList(index, end), items, true, result -> {
                for (var visit : result.details().values()) {
                    if (visit.state() == dev.stowling.automation.ContainerTransferState.FAILED) lastFailure = visit.message();
                }
                depositAll(following);
            });
        }

        private void settleWith(TaskModuleExecutor action, int following) {
            steps.add(new Step(action, () -> depositAll(following), () -> {
                if (hasTemporaryResources(owner())) {
                    throw new IllegalStateException("收尾溢出仍有未回收潜影盒，等待恢复");
                }
                lastFailure = action.tick().message();
                depositAll(following);
            }));
        }
    }

    static PlacementConstraints constraints(ShulkerPolicy policy, String dimension, ContainerTarget target,
            AreaBounds area, BlockPosition fallback, Set<BlockPosition> stands, Set<BlockPosition> forbidden) {
        boolean approach = policy.standBeforePlace();
        var scope = area != null ? SiteSearchScope.SPECIFIED_AREA : approach ? SiteSearchScope.LAYERED : SiteSearchScope.BASELINE;
        var alternatives = fallback == null || approach && area != null ? List.<BlockPosition>of() : List.of(fallback);
        return new PlacementConstraints(dimension, target.position(), scope, area, new FallbackPolicy(alternatives),
                SiteScoreOrder.PLAYER_AND_ANCHOR, approach, policy.requireSameLevelRecoveryStand(), policy.avoidEntities(),
                policy.avoidDroppedItems(), policy.reselectOnPreClickInvalid(), stands, forbidden);
    }

    private static void addPositions(Set<BlockPosition> result, AreaBounds area) {
        for (var p : BlockPos.betweenClosed(area.minX(), area.minY(), area.minZ(), area.maxX(), area.maxY(), area.maxZ())) {
            result.add(new BlockPosition(p.getX(), p.getY(), p.getZ()));
        }
    }

    private double distance(BlockPosition position) {
        BlockPos player = minecraft.player.blockPosition();
        return squared(position, new BlockPosition(player.getX(), player.getY(), player.getZ()));
    }

    private static double squared(BlockPosition first, BlockPosition second) {
        double x = (double) first.x() - second.x();
        double y = (double) first.y() - second.y();
        double z = (double) first.z() - second.z();
        return x * x + y * y + z * z;
    }

    private ContainerTarget placedTarget(PlacedBox placed) {
        if (minecraft.level == null || !placed.dimensionId().equals(minecraft.level.dimension().identifier().toString())) {
            throw new IllegalStateException("请回到放置潜影盒的维度继续操作");
        }
        return placed.target();
    }

    private ItemStack recoveredStack(RecoveredBox recovered) {
        return inventoryStacks().stream().filter(stack -> MinecraftItemIdentity.key(stack).equals(recovered.actualBoxItemKey()))
                .findFirst().orElseThrow(() -> new IllegalStateException("实收潜影盒已离开主背包"));
    }

    private List<ItemStack> inventoryStacks() {
        return minecraft.player.getInventory().getNonEquipmentItems().stream()
                .filter(stack -> !stack.isEmpty()).map(ItemStack::copy).toList();
    }

    private Map<String, Integer> inventoryStackSizes() {
        Map<String, Integer> sizes = new LinkedHashMap<>();
        inventoryStacks().forEach(stack -> sizes.put(MinecraftItemIdentity.key(stack),
                stack.getMaxStackSize()));
        return sizes;
    }

    private Map<String, Integer> fittingBoxItems(ItemStack box, Map<String, Integer> incoming) {
        return ShulkerTransferPlanner.fitting(boxSlots(box), StoragePackingPlanner.BOX_SLOTS,
                incoming, inventoryStackSizes());
    }

    private static List<ShulkerTransferPlanner.Slot> boxSlots(ItemStack box) {
        return transferSlots(MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().toList());
    }

    private static List<ShulkerTransferPlanner.Slot> transferSlots(List<ItemStack> contents) {
        return contents.stream().filter(stack -> !stack.isEmpty())
                .map(stack -> new ShulkerTransferPlanner.Slot(
                        MinecraftItemIdentity.key(stack), stack.getCount(), stack.getMaxStackSize()))
                .toList();
    }

    private static BlockPos position(BlockPosition position) {
        return new BlockPos(position.x(), position.y(), position.z());
    }

    private static int insideCount(ItemStack box) {
        return MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream()
                .mapToInt(ItemStack::getCount).sum();
    }

    private static int sum(Map<String, Integer> items) {
        return items.values().stream().mapToInt(Integer::intValue).sum();
    }

    private static Map<String, Integer> take(Map<String, Integer> items, int limit) {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (var entry : items.entrySet()) {
            int count = Math.min(entry.getValue(), Math.max(0, limit));
            if (count > 0) {
                result.put(entry.getKey(), count);
                limit -= count;
            }
        }
        return result;
    }
}
