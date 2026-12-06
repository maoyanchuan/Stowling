package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.v2.cache.RobotWarehouseCache;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import dev.stowling.v2.runtime.modules.WarehouseAccess;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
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

    WarehouseStock stock(TaskRunWorkspace workspace) {
        var current = minecraft.level;
        if (current == null) return workspace.warehouse();
        if (current != level) {
            level = current;
            stock = new WarehouseStock(target -> MinecraftContainerRegionScanner.physicalPosition(current, target));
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
        return containers.warehouseBox(target, MinecraftItemIdentity.key(box), withdraw, () -> {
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
        return containers.storage(context, target -> {
            var visit = new WarehouseAccess(context, target);
            return (withdraw, cumulative) -> {
                if (withdraw) visit.withdraw(cumulative, Map.of());
                else visit.deposit("managed", cumulative, true);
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
