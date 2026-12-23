package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.v2.cache.RobotWarehouseCache;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import dev.stowling.v2.runtime.modules.WarehouseAccess;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import dev.stowling.v2.runtime.modules.WarehouseModule.ItemUse;
import dev.stowling.v2.runtime.modules.ContainerInteractionReceipt;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.CraftingExecutionRequest;
import dev.stowling.v2.runtime.modules.CraftingExecutionResult;
import dev.stowling.v2.runtime.modules.TransportPlanner;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import java.util.function.Consumer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.Function;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerTransferPlanner;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.model.ResourceReference;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.item.ItemStack;

/** Historical candidate queries and request-scoped access to physical stock. */
public final class MinecraftWarehouseManagement {
    private final Minecraft minecraft;
    private final Supplier<WarehouseInventory> history;
    private final Supplier<WarehouseInventory> material;
    private final Supplier<WarehouseInventory> display;
    private final RobotWarehouseCache robotBoxes;
    private ClientLevel level;
    private WarehouseStock stock;

    public MinecraftWarehouseManagement(Minecraft minecraft, Supplier<WarehouseInventory> history,
            Supplier<WarehouseInventory> material, Supplier<WarehouseInventory> display) {
        this.minecraft = minecraft;
        this.history = history;
        this.material = material;
        this.display = display;
        robotBoxes = new RobotWarehouseCache(FabricLoader.getInstance().getConfigDir()
                .resolve("stowling-robot-warehouse-cache.json"));
    }

    /** Creates a lazy delivery. Scanning and inventory changes begin only when the caller starts it. */
    WarehouseDelivery delivery(Minecraft client, TaskExecutionContext context, WarehouseDelivery.Request request,
            MinecraftContainerModule containers, ShulkerOperationsPort boxes,
            Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> placement) {
        return new WarehouseDelivery(client, context, request, this, containers, boxes, placement);
    }

    WarehouseStockOrder stockOrder(TaskExecutionContext context, WarehouseStockOrder.Request request,
            MinecraftContainerModule containers, ShulkerOperationsPort boxes,
            Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> sites) {
        var stock = context.workspace().warehouse();
        var access = storage(context, containers, false);
        var operations = new WarehouseStockOrder.Operations() {
            public BlockPosition here() {
                var p = minecraft.player.blockPosition();
                return new BlockPosition(p.getX(), p.getY(), p.getZ());
            }

            public TransportPlanner.Space space() {
                return WarehouseTrips.space(context.inventory().backpackContents().orElseThrow());
            }

            public Supplier<TaskModuleResult> visit(WarehouseStockOrder.Access kind, ContainerTarget target,
                    Map<String, Integer> items, Consumer<Map<String, Integer>> receipt) {
                var operation = switch (kind) {
                    case READ -> access.read(target, null);
                    case STORE -> access.depositInOrder(target, items);
                    case TAKE -> access.transfer(target, items, true, null,
                            items.keySet().stream().anyMatch(ItemIdentity::isBox)
                                    ? WithdrawalPlacement.HOTBAR_FIRST : WithdrawalPlacement.CARGO);
                };
                var visit = new WarehouseVisit(context.navigation(), target,
                        () -> observeRequest(stock, operation, null));
                return () -> {
                    var result = visit.tick();
                    if (!ClassificationTransfers.pending(result)) {
                        receipt.accept(operation.transferred());
                        if (!operation.hasFinalObservation()) stock.recheck(target);
                    }
                    return result;
                };
            }

            public Supplier<CraftingExecutionResult> craft(CraftingExecutionRequest execution) {
                return context.crafting().start(execution)::poll;
            }
        };
        return new WarehouseStockOrder(request, stock, operations, context.crafting(),
                context.workspace().inventoryAccount(), boxes, sites);
    }

    WarehouseModule requests(TaskExecutionContext context, MinecraftContainerModule containers,
            ShulkerOperationsPort shulkers, Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> sites,
            Function<ResourceReference, List<ContainerTarget>> sources) {
        return requests(context, containers, shulkers, sites, sources, null);
    }

    WarehouseModule requests(TaskExecutionContext context, MinecraftContainerModule containers,
            ShulkerOperationsPort shulkers, Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> sites,
            Function<ResourceReference, List<ContainerTarget>> sources,
            WarehouseModule.OrganizationInspector organizationInspector) {
        var stock = context.workspace().warehouse();
        var origin = minecraft.level;
        WarehouseModule.BoxInteraction boxes = (target, key, withdraw, placement) -> {
            var access = storage(context, containers, false).transfer(target, Map.of(key, 1), withdraw, null, placement);
            return observeRequest(stock, access, key);
        };
        var requests = containers.storage(context, ignored -> null);
        return WarehouseModule.forContext(context, (target, request, use) -> switch (request.operation()) {
            case OPEN -> stockRead(requests.read(target, null));
            case DEPOSIT -> deposit(context, target, request, use);
            case WITHDRAW -> {
                var access = requests.collect(target, stacks ->
                        withdrawalPlan(stacks, request.itemId(), request.count(), context, use, false), request.placement());
                yield observeRequest(stock, access, null, request);
            }
        },
                boxes, new WarehouseModule.PackedStock() {
                    public List<WarehouseModule.StoredBox> boxesAt(ContainerTarget target) {
                        var counts = stock.contents(target).orElse(Map.of());
                        return lastSlotRead(context, target).map(snapshot -> storedBoxes(snapshot, counts))
                                .orElse(List.of());
                    }

                    public TaskModuleExecutor unpack(ContainerTarget source, String key, WarehouseModule.Item item, int wanted,
                            ItemUse use) {
                        return unpack(source, key, List.of(new WarehouseModule.Item(item.itemId(), wanted, item.stackLimit())), use);
                    }

                    public TaskModuleExecutor unpack(ContainerTarget source, String key, List<WarehouseModule.Item> items,
                            ItemUse use) {
                        var demand = new LinkedHashMap<String, Integer>();
                        items.forEach(item -> demand.put(item.itemId(), item.count()));
                        return new WarehouseBoxWithdrawal(context, source, key, demand, shulkers,
                                () -> sites.apply(source), () -> origin != null && origin == minecraft.level,
                                boxes, target -> requests.collect(target, stacks ->
                                        withdrawalPlan(stacks, demand, context, use, true),
                                        WithdrawalPlacement.CARGO));
                    }
                }, sources, ref -> WarehouseLocations.classifiedSources(context, ref),
                request -> delivery(minecraft, context, WarehouseDelivery.Request.toRange(request),
                        containers, shulkers, sites), organizationInspector);
    }

    static List<WarehouseModule.StoredBox> storedBoxes(CacheSnapshot snapshot, Map<String, Integer> counts) {
        Map<String, WarehouseModule.StoredBox> boxes = new LinkedHashMap<>();
        for (ItemStack stack : snapshot.stacks()) {
            if (!MinecraftItemIdentity.isBox(stack)) continue;
            String key = MinecraftItemIdentity.key(stack);
            int copies = counts.getOrDefault(key, 0);
            if (copies > 0) boxes.computeIfAbsent(key, ignored -> {
                Map<String, Integer> inside = new LinkedHashMap<>();
                MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().forEach(item ->
                        inside.merge(MinecraftItemIdentity.key(item), item.getCount(), Math::addExact));
                return new WarehouseModule.StoredBox(key, copies, inside);
            });
        }
        return List.copyOf(boxes.values());
    }

    static Map<String, Integer> withdrawalPlan(List<ItemStack> contents, String id, int wanted,
            TaskExecutionContext context, ItemUse use, boolean recoverBox) {
        return withdrawalPlan(contents, Map.of(use.requestId(id), wanted), context, use, recoverBox);
    }

    private static Map<String, Integer> withdrawalPlan(List<ItemStack> contents, Map<String, Integer> demand,
            TaskExecutionContext context, ItemUse use, boolean recoverBox) {
        var observation = context.inventory().observe();
        var pack = context.inventory().backpackContents();
        if (observation.isEmpty() || pack.isEmpty()) return Map.of();
        boolean cargo = recoverBox || use.withdrawalPlacement() == WithdrawalPlacement.CARGO;
        int free = cargo ? pack.get().cargoFreeSlots() : pack.get().freeSlots();
        if (recoverBox && pack.get().hotbarFreeSlots() == 0) {
            if (free == 0) return Map.of();
            free--;
        }
        var locked = context.inventory().lockedSlots();
        var occupied = observation.get().snapshot().slots().stream()
                .filter(slot -> slot.index() >= (cargo ? 9 : 0) && slot.index() < 36)
                .filter(slot -> slot.count() > 0 && !locked.contains(slot.index()))
                .map(slot -> new ShulkerTransferPlanner.Slot(slot.key(), slot.count(), slot.maxCount())).toList();
        var stock = new LinkedHashMap<String, Map<String, Integer>>();
        Map<String, Integer> limits = new LinkedHashMap<>();
        for (var stack : contents) {
            if (stack.isEmpty()) continue;
            String key = MinecraftItemIdentity.key(stack);
            var id = use.stockId(key);
            if (id == null || !demand.containsKey(id)) continue;
            stock.computeIfAbsent(id, ignored -> new LinkedHashMap<>()).merge(key, stack.getCount(), Math::addExact);
            limits.put(key, stack.getMaxStackSize());
        }
        var offer = new LinkedHashMap<String, Integer>();
        for (var need : demand.entrySet()) {
            var variants = stock.get(need.getKey());
            if (variants == null) continue;
            var fitting = ShulkerTransferPlanner.fittingInventory(occupied, occupied.size() + free, variants, limits);
            offer.putAll(limited(fitting, need.getValue()));
        }
        // All requested materials share one set of cargo slots and one reserved recovery space.
        return ShulkerTransferPlanner.fittingInventory(occupied, occupied.size() + free, offer, limits);
    }

    private static Map<String, Integer> limited(Map<String, Integer> available, int wanted) {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (var entry : available.entrySet()) {
            if (wanted == 0) break;
            int amount = Math.min(wanted, entry.getValue());
            result.put(entry.getKey(), amount);
            wanted -= amount;
        }
        return result;
    }

    static TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
            ContainerInteraction request, ItemUse use) {
        var port = context.containerTransfers();
        return new TaskModuleExecutor() {
            private final Map<String, Integer> moved = new LinkedHashMap<>();
            private Map<String, Integer> candidates;
            private ContainerStockSnapshot lastObservation;
            private int needed = request.count();
            private boolean pending;
            private boolean stopping;

            public TaskModuleResult start() {
                context.inventory().observe();
                candidates = use.depositItems(context.inventory().unlockedItems(), request.itemId());
                return tick();
            }

            public TaskModuleResult tick() {
                if (pending) return settle(port.pollDeposit());
                if (stopping) return finish(TaskModuleResult.failed("存入已停止"), Map.of());
                var plan = limited(candidates, needed);
                candidates.keySet().removeAll(plan.keySet());
                return settle(port.startDeposit(target, plan));
            }

            private TaskModuleResult settle(ContainerTransferResult result) {
                pending = result.state() == ContainerTransferState.PENDING;
                if (pending) return TaskModuleResult.waiting(result.message());
                result.transferred().forEach((key, count) -> moved.merge(key, count, Math::addExact));
                needed -= result.transferred().values().stream().mapToInt(Integer::intValue).sum();
                lastObservation = result.observedStock().orElse(null);
                // Another variant may fit a partial stack even when the first variant had no room.
                if (!stopping && result.state() == ContainerTransferState.SUCCEEDED && result.unconfirmed().isEmpty()
                        && needed > 0 && !candidates.isEmpty()) return TaskModuleResult.running("继续存入其余符合条件的物品");
                var outcome = result.state() == ContainerTransferState.SUCCEEDED
                        ? TaskModuleResult.succeeded(result.message()) : TaskModuleResult.failed(result.message());
                return finish(outcome, result.unconfirmed());
            }

            private TaskModuleResult finish(TaskModuleResult outcome, Map<String, Integer> unknown) {
                if (lastObservation != null && unknown.isEmpty()) context.workspace().warehouse().observe(target, lastObservation);
                return new ContainerInteractionReceipt(request, target, moved, unknown).finish(outcome);
            }
            public boolean safeToStop() { return !pending; }
            public void cancel() {
                stopping = true;
                if (pending) port.cancelDeposit();
            }
        };
    }

    static WarehouseModule.StockRead stockRead(MinecraftContainerModule.StorageRequest access) {
        return new WarehouseModule.StockRead() {
            public TaskModuleResult start() { return access.start(); }
            public TaskModuleResult tick() { return access.tick(); }
            public Optional<ContainerStockSnapshot> snapshot() {
                return access.hasFinalObservation() ? Optional.of(CacheSnapshot.from(access.contents())) : Optional.empty();
            }
            public void requestStop() { access.requestStop(); }
            public boolean safeToStop() { return access.safeToStop(); }
            public void cancel() { access.cancel(); }
        };
    }

    static TaskModuleExecutor observeRequest(WarehouseStock stock,
            MinecraftContainerModule.StorageRequest access, String expectedBox) {
        return observeRequest(stock, access, expectedBox, null);
    }

    private static TaskModuleExecutor observeRequest(WarehouseStock stock,
            MinecraftContainerModule.StorageRequest access, String expectedBox, ContainerInteraction request) {
        return new TaskModuleExecutor() {
            public TaskModuleResult start() { return tick(); }

            public TaskModuleResult tick() {
                var result = access.tick();
                if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
                if (!result.unconfirmed().isEmpty()) stock.forget(access.target());
                else if (access.hasFinalObservation()) {
                    stock.observe(access.target(), CacheSnapshot.from(access.contents()));
                }
                if (expectedBox != null && result.unconfirmed().isEmpty()
                        && (result.state() == TaskModuleState.SUCCEEDED || result.state() == TaskModuleState.FAILED)) {
                    if (access.transferred().getOrDefault(expectedBox, 0) == 1) {
                        return TaskModuleResult.succeeded("已确认搬运指定潜影盒");
                    }
                    if (result.state() == TaskModuleState.SUCCEEDED) return TaskModuleResult.failed("指定的潜影盒未完成搬运");
                }
                return request == null ? result : new ContainerInteractionReceipt(request, access.target(),
                        access.transferred(), result.unconfirmed()).finish(result);
            }

            public void requestStop() { access.requestStop(); }
            public boolean safeToStop() { return access.safeToStop(); }
            public void cancel() { access.cancel(); }
        };
    }

    private static Map<String, Integer> materialCounts(dev.stowling.automation.ContainerStockSnapshot read) {
        if (!(read instanceof CacheSnapshot cache)) return read.counts();
        var counts = new LinkedHashMap<String, Integer>();
        for (var stack : cache.stacks()) {
            var key = MinecraftItemIdentity.key(stack);
            if (dev.stowling.automation.ItemIdentity.isBox(key)) {
                MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().forEach(inner ->
                        counts.merge(MinecraftItemIdentity.base(inner), inner.getCount() * stack.getCount(), Integer::sum));
            }
            counts.merge(MinecraftItemIdentity.base(stack), stack.getCount(), Integer::sum);
        }
        return counts;
    }

    WarehouseStock stock(TaskRunWorkspace workspace) {
        var current = minecraft.level;
        if (current == null) return workspace.warehouse();
        if (current != level) {
            level = current;
            var scope = MinecraftWorldScope.identify(minecraft);
            var file = scope == null ? null : FabricLoader.getInstance().getConfigDir()
                    .resolve("stowling-refresh").resolve(scope + ".json");
            stock = new WarehouseStock(target -> MinecraftContainerRegionScanner.physicalPosition(current, target),
                    target -> minecraft.level == current
                            ? ChestTrackerInventorySource.recorded(current, target) : Optional.empty(),
                    new dev.stowling.v2.runtime.modules.AdaptiveCache(java.time.Clock.systemDefaultZone(), file),
                    MinecraftWarehouseManagement::materialCounts);
        }
        return stock;
    }

    public WarehouseInventory display() {
        return display.get();
    }

    WarehouseInventory history() {
        return history.get();
    }

    Map<BlockPosition, WarehouseInventory.Container> currentDimensionIndex(WarehouseInventory snapshot) {
        Map<BlockPosition, WarehouseInventory.Container> records = new LinkedHashMap<>();
        if (snapshot != null) {
            for (WarehouseInventory.Container stock : snapshot.containers()) {
                if (stock.dimension().equals(snapshot.currentDimension())) {
                    stock.positions().forEach(position -> records.put(position, stock));
                }
            }
        }
        return records;
    }

    WarehouseInventory materialHistory() {
        return material.get();
    }

    void prepareRobotBoxes() {
        robotBoxes.prepare();
    }

    List<ItemStack> observeRobotBoxes(String scope, TaskExecutionContext context, ContainerTarget target,
            List<ItemStack> contents) {
        var boxes = contents.stream().filter(MinecraftItemIdentity::isBox).toList();
        Map<String, RobotWarehouseCache.Box> observed = new LinkedHashMap<>();
        for (var box : boxes) {
            var fingerprint = MinecraftItemIdentity.persistentKey(box, minecraft.level.registryAccess());
            var previous = observed.get(fingerprint);
            int count = box.getCount() + (previous == null ? 0 : previous.count());
            observed.put(fingerprint, new RobotWarehouseCache.Box(boxContents(box), count));
        }
        robotBoxes.observed(new RobotWarehouseCache.Location(scope, context.workspace().warehouse().position(target)), observed);
        return boxes;
    }

    MinecraftContainerModule.StorageRequest transferRobotBox(String scope, TaskExecutionContext context,
            MinecraftContainerModule.Storage containers, ContainerTarget target, ItemStack box, boolean withdraw) {
        var location = new RobotWarehouseCache.Location(scope, context.workspace().warehouse().position(target));
        var fingerprint = MinecraftItemIdentity.persistentKey(box, minecraft.level.registryAccess());
        var contents = boxContents(box);
        return containers.warehouseBox(target, MinecraftItemIdentity.key(box), withdraw, WithdrawalPlacement.HOTBAR_FIRST, () -> {
            if (withdraw) robotBoxes.withdrawn(location, fingerprint);
            else robotBoxes.stored(location, fingerprint, contents);
        });
    }

    private static Map<String, Integer> boxContents(ItemStack box) {
        Map<String, Integer> contents = new LinkedHashMap<>();
        MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().forEach(item ->
                contents.merge(MinecraftItemIdentity.category(item), item.getCount(), Math::addExact));
        return contents;
    }

    MinecraftContainerModule.Storage storage(TaskExecutionContext context, MinecraftContainerModule containers) {
        return storage(context, containers, true);
    }

    MinecraftContainerModule.Storage storage(TaskExecutionContext context, MinecraftContainerModule containers,
            boolean delivery) {
        return containers.storage(context, target -> {
            var visit = new WarehouseAccess(context, target);
            return (withdraw, cumulative) -> {
                if (withdraw) visit.withdraw(cumulative, Map.of());
                else visit.deposit("managed", cumulative, delivery);
            };
        });
    }

    java.util.Optional<CacheSnapshot> lastSlotRead(TaskExecutionContext context, ContainerTarget target) {
        return context.workspace().warehouse().lastSlotRead(target).map(CacheSnapshot.class::cast);
    }

    List<MaterialSource> materialSources(WarehouseInventory stock, String dimension, List<AreaBounds> sourceAreas,
            boolean restricted, List<ContainerTarget> destinations, AreaBounds destinationBounds,
            List<BlockPosition> excluded, Set<String> needed) {
        return stock.containers().stream()
                    .filter(container -> dimension.equals(container.dimension()))
                    .filter(container -> !restricted
                            || ChestTrackerInventorySource.inAreas(
                                    container.positions(), sourceAreas))
                    .filter(container -> container.positions().stream().noneMatch(
                            excluded::contains))
                    .filter(container -> destinationBounds == null
                            || container.positions().stream()
                                    .noneMatch(destinationBounds::contains))
                    .map(MaterialSource::from)
                    .filter(source -> needed.stream().anyMatch(source::has))
                    .filter(source -> destinations.stream().noneMatch(
                            target -> source.target().entrances().stream().anyMatch(target.entrances()::contains)))
                    .toList();
    }

    record MaterialSource(ContainerTarget target, Set<String> items) {
        static MaterialSource from(WarehouseInventory.Container container) {
            var positions = container.positions();
            var target = new ContainerTarget(positions.getFirst(), "container", null, null,
                    positions.size() > 1 ? positions.get(1) : null);
            var items = container.items().stream()
                    .filter(entry -> !ItemIdentity.isNamedLooseSelector(entry.key()))
                    .map(WarehouseInventory.Entry::itemId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            return new MaterialSource(target, items);
        }

        boolean has(String material) {
            return items.contains(material) || MaterialRequirements.WATER_BOTTLE.equals(material)
                    && items.contains("minecraft:potion");
        }
    }

}
