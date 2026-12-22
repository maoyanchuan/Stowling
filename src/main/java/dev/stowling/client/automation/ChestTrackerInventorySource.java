package dev.stowling.client.automation;

import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.RecordedContainerCapacity;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.cache.CategoryMarkerCacheStore;
import dev.stowling.v2.cache.CategoryMarkerCacheStore.Visibility;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.config.StorageSettingsStore;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.RegionDefinition;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import red.jackf.chesttracker.api.ClientBlockSource;
import red.jackf.chesttracker.api.providers.InteractionTracker;
import red.jackf.chesttracker.api.memory.MemoryBank;
import red.jackf.chesttracker.api.memory.CommonKeys;
import red.jackf.chesttracker.api.memory.Memory;
import red.jackf.chesttracker.api.memory.MemoryBankAccess;

/** Reads the active bank without changing Chest Tracker's settings or storage. */
public final class ChestTrackerInventorySource implements Supplier<WarehouseInventory> {
    private final Minecraft minecraft;
    private final ClientActionScheduler scheduler;
    private final ConfigStore configs;
    private final StorageSettingsStore storageSettings;
    private final CategoryMarkerCacheStore markerCache;
    private final SyncVersionTracker sync;
    private final WarehouseSnapshotCache display;
    private net.minecraft.client.multiplayer.ClientLevel activeLevel;
    private MemoryBank activeBank;
    private net.minecraft.world.inventory.AbstractContainerMenu openMenu;
    private ClientBlockSource openContainer;
    private Memory openMemory;
    private final Map<String, CachedContainer> cached = new LinkedHashMap<>();

    public ChestTrackerInventorySource(Minecraft minecraft, ClientActionScheduler scheduler,
            ConfigStore configs, StorageSettingsStore storageSettings) {
        this(minecraft, scheduler, configs, storageSettings, null);
    }

    public ChestTrackerInventorySource(Minecraft minecraft, ClientActionScheduler scheduler,
            ConfigStore configs, StorageSettingsStore storageSettings,
            CategoryMarkerCacheStore markerCache) {
        this(minecraft, scheduler, configs, storageSettings, markerCache, new SyncVersionTracker());
    }

    public ChestTrackerInventorySource(Minecraft minecraft, ClientActionScheduler scheduler,
            ConfigStore configs, StorageSettingsStore storageSettings, CategoryMarkerCacheStore markerCache,
            SyncVersionTracker sync) {
        this.sync = sync;
        display = new WarehouseSnapshotCache(() -> sync.version(SyncVersionTracker.Domain.WAREHOUSE),
                System::nanoTime, () -> scheduler.submit(() -> read(View.DISPLAY)));
        this.markerCache = markerCache;
        this.minecraft = minecraft;
        this.scheduler = scheduler;
        this.configs = configs;
        this.storageSettings = storageSettings;
    }

    @Override
    public WarehouseInventory get() {
        return get(View.RAW);
    }

    public WarehouseInventory getForDisplay() {
        return getForDisplay(false);
    }

    public WarehouseInventory getForDisplay(boolean force) {
        return await(display.get(force));
    }

    public WarehouseInventory getForMaterial() {
        return get(View.MATERIAL);
    }

    private WarehouseInventory get(View view) {
        return await(scheduler.submit(() -> read(view)));
    }

    private static WarehouseInventory await(java.util.concurrent.CompletableFuture<WarehouseInventory> result) {
        try {
            return result.get(8, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("库存读取已中断", exception);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException
                exception) {
            throw new IllegalStateException("读取 Chest Tracker 库存失败，请确认客户端仍在响应",
                    exception);
        }
    }

    /** Client thread only. Check the active bank and the one open container, never walk the bank here. */
    public void observeContext() {
        var bank = minecraft.level == null || minecraft.player == null ? null : MemoryBankAccess.INSTANCE.getLoaded().orElse(null);
        if (activeLevel != minecraft.level || activeBank != bank) {
            cached.clear();
            openMenu = null;
            openContainer = null;
            openMemory = null;
            activeLevel = minecraft.level;
            activeBank = bank;
            sync.changed(SyncVersionTracker.Domain.WAREHOUSE);
        }
        if (bank == null) return;
        var menu = minecraft.player.containerMenu;
        if (menu == openMenu) return;
        // Chest Tracker records the contents on close. Compare just that memory after the callback.
        if (openContainer != null) {
            var memory = bank.getMemory(openContainer).orElse(null);
            if (openMemory != memory) {
                sync.changed(SyncVersionTracker.Domain.WAREHOUSE);
            }
        }
        openMenu = menu;
        openContainer = menu == minecraft.player.inventoryMenu ? null
                : InteractionTracker.INSTANCE.getLastBlockSource().orElse(null);
        openMemory = openContainer == null ? null : bank.getMemory(openContainer).orElse(null);
    }

    private WarehouseInventory read(View view) {
        observeContext();
        boolean connected = minecraft.level != null && minecraft.player != null;
        String dimension = connected ? minecraft.level.dimension().identifier().toString() : "";
        var config = configs.read().config();
        Visibility current = visibility(dimension);
        var areas = inventoryAreas(config, dimension, view == View.DISPLAY ? current.visible() : Set.of());
        if (!connected) {
            return new WarehouseInventory("DISCONNECTED", "请先进入世界，库存仅读取当前连接的记忆库。", "",
                    Instant.now(), List.of(), areas.entries());
        }
        if (activeBank == null) {
            return new WarehouseInventory("NO_MEMORY_BANK", "Chest Tracker 尚未加载记忆库，请先打开一个箱子。",
                    dimension, Instant.now(), List.of(), areas.entries());
        }
        List<WarehouseInventory.Container> containers = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<AreaBounds> warehouseAreas = java.util.stream.Stream.concat(
                storageSettings.overflowRegions().stream(),
                storageSettings.robotWarehouseRegions(null).stream())
                .map(ChestTrackerInventorySource::bounds).toList();
        for (var bankEntry : activeBank.getAllMemories().entrySet()) {
            var key = bankEntry.getKey();
            if (key.equals(CommonKeys.ENDER_CHEST_KEY) || key.equals(CommonKeys.SHARE_ENDER_CHEST)) {
                continue;
            }
            String dimensionId = key.toString();
            var displayStorage = view == View.DISPLAY && dimension.equals(dimensionId)
                    ? areas.storage() : List.<AreaBounds>of();
            var warehousePoints = new HashSet<>(storageSettings.overflowPositions(dimensionId));
            warehousePoints.addAll(storageSettings.robotWarehousePositions(dimensionId, null));
            for (var entry : bankEntry.getValue().getMemories().entrySet()) {
                Memory memory = entry.getValue();
                if (memory.entityUuid() != null) {
                    continue;
                }
                List<BlockPosition> positions = new ArrayList<>();
                positions.add(position(entry.getKey()));
                memory.otherPositions().forEach(point -> positions.add(position(point)));
                if (excludedFacility(positions, warehousePoints, warehouseAreas, displayStorage)) {
                    continue;
                }
                if (positions.stream().anyMatch(point ->
                        seen.contains(dimensionId + ":" + point))) {
                    continue;
                }
                positions.forEach(point -> seen.add(dimensionId + ":" + point));
                String id = containerId(dimensionId, positions);
                CachedContainer existing = cached.get(id);
                if (existing == null || existing.memory() != memory
                        || !java.util.Objects.equals(existing.timestamp(), memory.realTimestamp())) {
                    String blockId = memory.container().map(block ->
                            BuiltInRegistries.BLOCK.getKey(block).toString()).orElse("");
                    existing = new CachedContainer(memory, memory.realTimestamp(), blockId,
                            container(dimensionId, positions, memory, blockId));
                    cached.put(id, existing);
                }
                containers.add(existing.container());
            }
        }
        containers.sort(Comparator.comparing(WarehouseInventory.Container::id));
        Set<String> retained = containers.stream().map(WarehouseInventory.Container::id)
                .collect(java.util.stream.Collectors.toSet());
        cached.keySet().retainAll(retained);
        var zones = config.categoryZones();
        List<AreaBounds> recognitionAreas = zones.stream().flatMap(zone -> zone.bindings().stream())
                .map(CategoryBindingDefinition::markerArea).toList();
        List<AreaBounds> storageAreas = zones.stream().flatMap(zone -> zone.bindings().stream())
                .map(CategoryBindingDefinition::storageArea).toList();
        List<AreaBounds> sampleAreas = view == View.MATERIAL ? markerAreas(zones) : List.of();
        Map<String, Visibility> markersByDimension = new LinkedHashMap<>();
        if (view != View.RAW) {
            containers = containers.stream().filter(stock -> {
                Visibility markers = markersByDimension.computeIfAbsent(stock.dimension(),
                        key -> key.equals(dimension) ? current : visibility(key));
                Set<BlockPosition> allowed = view == View.DISPLAY ? markers.visible() : Set.of();
                return visible(stock, cached.get(stock.id()).blockId(), dimension,
                        recognitionAreas, storageAreas, sampleAreas, markers.known(), allowed);
            }).toList();
        }
        return new WarehouseInventory("READY", "Chest Tracker 最近记录；未打开的容器与外部改动需重新核对。",
                dimension, Instant.now(), containers, areas.entries());
    }

    static boolean excludedFacility(List<BlockPosition> positions, Set<BlockPosition> points,
            List<AreaBounds> facilities, List<AreaBounds> displayStorage) {
        return (positions.stream().anyMatch(points::contains) || inAreas(positions, facilities))
                && !inAreas(positions, displayStorage);
    }

    private static AreaBounds bounds(RegionDefinition region) {
        return new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ());
    }

    record InventoryAreas(List<WarehouseInventory.Area> entries, List<AreaBounds> storage) {}

    static InventoryAreas inventoryAreas(AppConfig config, String dimension, Set<BlockPosition> allowedMarkers) {
        List<WarehouseInventory.Area> areas = new ArrayList<>();
        var storage = new HashSet<AreaBounds>();
        var members = new LinkedHashMap<String, AreaBounds>();
        for (var region : config.regions()) {
            String id = "region:" + region.id();
            var bounds = bounds(region);
            members.put(id, bounds);
            if (region.storageEnabled()) storage.add(bounds);
            areas.add(new WarehouseInventory.Area(id, "区域 · " + region.name(),
                    dimension, List.of(bounds), region.name(), List.of()));
        }
        for (var zone : config.categoryZones()) {
            areas.add(zoneArea(zone, dimension, allowedMarkers));
        }
        for (var point : config.coordinates()) {
            if (point.dimension() != null && !point.dimension().equals(dimension)) continue;
            members.put("coordinate:" + point.id(), new AreaBounds(point.x(), point.y(), point.z(),
                    point.x(), point.y(), point.z()));
        }
        for (var warehouse : config.coordinateCatalog().warehouses()) {
            var layout = warehouse.members().stream().map(members::get)
                    .filter(java.util.Objects::nonNull).distinct().toList();
            storage.addAll(layout);
            areas.add(new WarehouseInventory.Area("warehouse:" + warehouse.id(), "仓库 · " + warehouse.name(),
                    dimension, layout, warehouse.name(), List.of()));
        }
        return new InventoryAreas(areas, List.copyOf(storage));
    }

    static WarehouseInventory.Area zoneArea(CategoryZoneDefinition zone, String dimension,
            Set<BlockPosition> allowedMarkers) {
        String scope = zone.scan() == null ? dimension : zone.scan().dimension();
        List<AreaBounds> layout = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (var binding : zone.bindings()) {
            layout.add(binding.storageArea());
            names.add(binding.name());
        }
        if (dimension.equals(scope)) {
            for (var p : allowedMarkers) {
                if (zone.bindings().stream().anyMatch(binding -> binding.markerArea().contains(p))) {
                    layout.add(new AreaBounds(p.x(), p.y(), p.z(), p.x(), p.y(), p.z()));
                }
            }
        }
        return new WarehouseInventory.Area("category-zone:" + zone.id(), "仓储布局 · " + zone.name(),
                scope, layout, zone.name(), names);
    }

    private Visibility visibility(String dimension) {
        return markerCache == null ? Visibility.EMPTY
                : markerCache.visibility(MinecraftWorldScope.identify(minecraft, dimension));
    }

    static boolean visible(WarehouseInventory.Container stock, String blockId, String dimension,
            List<AreaBounds> markerAreas, List<AreaBounds> storageAreas,
            List<AreaBounds> sampleAreas, Set<BlockPosition> knownMarkers,
            Set<BlockPosition> allowedMarkers) {
        if (!stock.dimension().equals(dimension)) {
            return stock.positions().stream().noneMatch(knownMarkers::contains)
                    || stock.positions().stream().anyMatch(allowedMarkers::contains);
        }
        if (isMarkerContainer(stock, blockId, dimension, sampleAreas)) {
            return false;
        }
        boolean marker = inAreas(stock.positions(), markerAreas);
        boolean storage = inAreas(stock.positions(), storageAreas);
        return !marker || storage || stock.positions().stream().anyMatch(allowedMarkers::contains);
    }

    static boolean inAreas(List<BlockPosition> positions, List<AreaBounds> areas) {
        return positions.stream().anyMatch(position ->
                areas.stream().anyMatch(area -> area.contains(position)));
    }

    private enum View { RAW, DISPLAY, MATERIAL }

    static List<AreaBounds> markerAreas(List<CategoryZoneDefinition> zones) {
        return zones.stream().flatMap(zone -> zone.bindings().stream())
                .filter(binding -> ContainerContentsCategoryRule.ID.equals(binding.ruleId()))
                .map(CategoryBindingDefinition::markerArea)
                .toList();
    }

    static boolean isMarkerContainer(WarehouseInventory.Container stock, String blockId,
            String dimension, List<AreaBounds> markerAreas) {
        return dimension.equals(stock.dimension())
                && ContainerContentsCategoryRule.CONTAINER_TYPES.contains(blockId)
                && stock.positions().stream().anyMatch(position ->
                        markerAreas.stream().anyMatch(area -> area.contains(position)));
    }

    /** Look up only the requested block(s) in the active world's bank. */
    static Optional<ContainerStockSnapshot> recorded(ClientLevel level, ContainerTarget target) {
        var key = MemoryBankAccess.INSTANCE.getLoaded().flatMap(bank -> bank.getKey(level.dimension().identifier()));
        if (key.isEmpty()) return Optional.empty();
        var memories = key.get().getMemories();
        for (var point : target.entrances()) {
            var memory = memories.get(new BlockPos(point.x(), point.y(), point.z()));
            if (memory != null) return recorded(target, point, memory);
        }
        return Optional.empty();
    }

    static Optional<ContainerStockSnapshot> recorded(ContainerTarget target, BlockPosition origin, Memory memory) {
        if (memory.entityUuid() != null || memory.container().isEmpty()) return Optional.empty();
        String type = BuiltInRegistries.BLOCK.getKey(memory.container().get()).toString();
        if (!target.type().equals(type) && !target.type().equals("container")) return Optional.empty();
        var positions = new HashSet<BlockPosition>();
        positions.add(origin);
        memory.otherPositions().forEach(pos -> positions.add(position(pos)));
        if (!positions.equals(Set.copyOf(target.entrances()))) return Optional.empty();
        int slots = RecordedContainerCapacity.slots(type, positions.size());
        if (slots == 0) return Optional.empty();
        var stacks = memory.fullItems().stream().filter(s -> !s.isEmpty()).toList();
        if (stacks.size() > slots) return Optional.empty();
        return Optional.of(CacheSnapshot.from(slots, stacks));
    }

    static WarehouseInventory.Container container(String dimension,
            List<BlockPosition> positions, Memory memory, String blockId) {
        Map<String, WarehouseInventory.Entry> items = new LinkedHashMap<>();
        List<WarehouseInventory.Box> boxes = new ArrayList<>();
        int full = 0;
        int partial = 0;
        int empty = 0;
        int occupied = 0;
        for (ItemStack stack : memory.fullItems()) {
            if (stack.isEmpty()) continue;
            occupied++;
            if (MinecraftItemIdentity.isBox(stack)) {
                var content = MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().toList();
                if (content.isEmpty()) {
                    empty += stack.getCount();
                    add(items, stack, false, 1, 0);
                } else {
                    if (MinecraftItemIdentity.full(stack)) full += stack.getCount();
                    else partial += stack.getCount();
                    var counted = new HashSet<String>();
                    for (var inner : content) {
                        int copies = counted.add(MinecraftItemIdentity.key(inner)) ? stack.getCount() : 0;
                        add(items, inner, true, stack.getCount(), copies);
                    }
                    List<WarehouseInventory.Entry> boxItems = content.stream().map(inner ->
                            new WarehouseInventory.Entry(MinecraftItemIdentity.key(inner),
                                    MinecraftItemIdentity.base(inner),
                                    inner.getHoverName().getString(), inner.getCount(), 0,
                                    inner.getMaxStackSize(),
                                    MinecraftItemIdentity.iconModel(inner))).toList();
                    for (int index = 0; index < stack.getCount(); index++) {
                        boxes.add(new WarehouseInventory.Box(MinecraftItemIdentity.boxCategory(stack),
                                content.size(), boxItems));
                    }
                }
            } else {
                add(items, stack, false, 1, 0);
            }
        }
        var name = memory.renderName();
        Instant recorded = memory.realTimestamp();
        int slots = RecordedContainerCapacity.slots(blockId, positions.size());
        return new WarehouseInventory.Container(containerId(dimension, positions),
                name == null ? "已记录容器" : name.getString(), dimension, positions,
                recorded == null || recorded.equals(Instant.EPOCH) ? null : recorded,
                slots, occupied, full, partial, empty,
                List.copyOf(items.values()), boxes);
    }

    private static void add(Map<String, WarehouseInventory.Entry> items, ItemStack stack,
            boolean boxed, int multiplier, int boxes) {
        String key = MinecraftItemIdentity.key(stack);
        long count = Math.multiplyExact((long) stack.getCount(), multiplier);
        var previous = items.get(key);
        long loose = previous == null ? 0 : previous.loose();
        long packed = previous == null ? 0 : previous.boxed();
        items.put(key, new WarehouseInventory.Entry(key, MinecraftItemIdentity.base(stack),
                stack.getHoverName().getString(), loose + (boxed ? 0 : count),
                packed + (boxed ? count : 0), stack.getMaxStackSize(),
                MinecraftItemIdentity.iconModel(stack), (previous == null ? 0 : previous.boxCount()) + boxes));
    }

    private static String containerId(String dimension, List<BlockPosition> positions) {
        return dimension + ":" + positions.stream().min(dev.stowling.automation.ContainerTarget.POSITION_ORDER).orElseThrow();
    }

    private static BlockPosition position(net.minecraft.core.BlockPos position) {
        return new BlockPosition(position.getX(), position.getY(), position.getZ());
    }

    private record CachedContainer(Memory memory, Instant timestamp, String blockId,
            WarehouseInventory.Container container) {
    }
}
