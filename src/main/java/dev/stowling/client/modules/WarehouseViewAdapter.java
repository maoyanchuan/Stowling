package dev.stowling.client.modules;

import com.stowling.modules.cache.CacheEntry;
import com.stowling.modules.cache.ContainerKey;
import com.stowling.modules.cache.ContainerType;
import com.stowling.modules.warehouse.StorageRule;
import com.stowling.modules.warehouse.Warehouse;
import com.stowling.modules.warehouse.WarehouseConfig;
import com.stowling.modules.warehouse.WarehouseEntry;
import dev.stowling.control.InventoryInfo;
import dev.stowling.control.InventoryItemInfo;
import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.inventory.WarehouseInventory.Entry;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.scan.SavedCategoryLayout;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;

public final class WarehouseViewAdapter {
    private final LiveCacheStore store;
    private volatile Map<ContainerKey, List<BlockPosition>> positions = Map.of();

    public WarehouseViewAdapter(LiveCacheStore store) {
        this.store = store;
    }

    public void syncLayout(AppConfig config, Warehouse warehouse) {
        var layout = new LinkedHashMap<ContainerKey, List<BlockPosition>>();
        for (var zone : config.categoryZones()) {
            var scan = zone.scan();
            if (scan == null || scan.slices().size() != scan.sliceCount()) {
                continue;
            }
            var dimension = Identifier.parse(scan.dimension());
            var blocks = SavedCategoryLayout.storageBlocks(scan);
            var saved = new LinkedHashMap<AreaBounds, String>();
            for (var binding : zone.bindings()) {
                saved.put(binding.storageArea(), binding.id().toString());
            }
            for (var slice : scan.slices()) {
                if (!slice.reason().isEmpty()) {
                    continue;
                }
                for (var template : blocks) {
                    var block = template.shift(scan.axis(), scan.delta(slice.index()));
                    String group = saved.get(block.bounds());
                    if (group == null) {
                        continue;
                    }
                    var type = switch (block.blockId()) {
                        case "minecraft:barrel" -> ContainerType.BARREL;
                        case "minecraft:chest", "minecraft:trapped_chest" -> ContainerType.CHEST;
                        case "minecraft:shulker_box" -> ContainerType.SHULKER_BOX;
                        default -> null;
                    };
                    if (type == null) {
                        continue;
                    }
                    var pos = block.position();
                    var parts = block.partner() == null ? List.of(pos)
                            : List.of(pos, block.partner());
                    var key = new ContainerKey(dimension,
                            new BlockPos(pos.x(), pos.y(), pos.z()), type);
                    var rule = StorageRule.whole(parts.size() * 27, Set.of(),
                            StorageRule.Form.EITHER);
                    var binding = zone.bindings().stream()
                            .filter(value -> value.id().toString().equals(group))
                            .findFirst().orElse(null);
                    BlockPos standingBlock = null;
                    BlockPos boxPosition = null;
                    if (binding != null && binding.standingPlan() != null
                            && binding.standingPlan().enabled()
                            && !binding.standingPlan().points().isEmpty()) {
                        var point = binding.standingPlan().points().getFirst().position();
                        if (point != null) standingBlock = new BlockPos(point.blockPosition().x(),
                                point.blockPosition().y(), point.blockPosition().z());
                    }
                    if (binding != null && binding.storagePolicy() != null
                            && binding.storagePolicy().packingArea() != null) {
                        var packing = binding.storagePolicy().packingArea();
                        boxPosition = new BlockPos(packing.minX(), packing.minY(), packing.minZ());
                    }
                    var access = new WarehouseConfig.Access(standingBlock, boxPosition);
                    warehouse.register(new WarehouseEntry(key, group, Set.of(), rule, null,
                            Set.of(), access));
                    layout.put(key, parts);
                }
            }
        }
        positions = Map.copyOf(layout);
    }

    public List<InventoryInfo> inventory() {
        var result = new ArrayList<InventoryInfo>();
        for (var cache : store.entries()) {
            var items = new ArrayList<InventoryItemInfo>();
            for (var stack : cache.current().slots()) {
                if (stack.isEmpty()) {
                    continue;
                }
                if (isBox(stack)) {
                    for (var item : contents(stack)) {
                        items.add(new InventoryItemInfo(id(item),
                                item.getCount() * stack.getCount(), "BOXED"));
                    }
                } else {
                    items.add(new InventoryItemInfo(id(stack), stack.getCount(), "LOOSE"));
                }
            }
            var key = cache.key();
            result.add(new InventoryInfo(key.type().name(), containerId(key),
                    key.dimension().toString(), cache.lastObservedAt(),
                    cache.lastChange().name(), items));
        }
        return List.copyOf(result);
    }

    public WarehouseInventory warehouse(AppConfig config, String dimension) {
        if (dimension == null) {
            return new WarehouseInventory("UNAVAILABLE", "请先进入游戏世界", "", Instant.now(),
                    List.of(), List.of());
        }
        var containers = store.entries().stream().map(this::container).toList();
        return new WarehouseInventory("READY", "", dimension, Instant.now(), containers,
                areas(config, dimension));
    }

    private static List<WarehouseInventory.Area> areas(AppConfig config, String dimension) {
        var areas = new ArrayList<WarehouseInventory.Area>();
        var bounds = new LinkedHashMap<String, AreaBounds>();
        for (var point : config.coordinates()) {
            if (point.dimension() == null || point.dimension().equals(dimension)) {
                int r = point.radius() == null ? 0 : point.radius();
                bounds.put("coordinate:" + point.id(), new AreaBounds(point.x() - r,
                        point.y() - r, point.z() - r, point.x() + r, point.y() + r,
                        point.z() + r));
            }
        }
        for (var region : config.regions()) {
            var area = RefreshCacheAreaResolver.bounds(region);
            String id = "region:" + region.id();
            bounds.put(id, area);
            areas.add(new WarehouseInventory.Area(id, region.name(), dimension, List.of(area)));
        }
        for (var warehouse : config.coordinateCatalog().warehouses()) {
            var members = warehouse.members().stream().filter(bounds::containsKey)
                    .map(bounds::get).toList();
            areas.add(new WarehouseInventory.Area("warehouse:" + warehouse.id(),
                    warehouse.name(), dimension, members));
        }
        for (var zone : config.categoryZones()) {
            var world = zone.scan() == null ? dimension : zone.scan().dimension();
            areas.add(new WarehouseInventory.Area("category-zone:" + zone.id(), zone.name(),
                    world, zone.bindings().stream().map(b -> b.storageArea()).toList(),
                    zone.name(), zone.bindings().stream().map(b -> b.name()).toList()));
        }
        return areas;
    }

    private WarehouseInventory.Container container(CacheEntry cache) {
        var items = new LinkedHashMap<String, Entry>();
        var boxes = new ArrayList<WarehouseInventory.Box>();
        int occupied = 0;
        int full = 0;
        int empty = 0;
        for (var stack : cache.current().slots()) {
            if (stack.isEmpty()) {
                continue;
            }
            occupied++;
            if (!isBox(stack)) {
                add(items, stack, stack.getCount(), 0, 0);
                continue;
            }
            var inside = new LinkedHashMap<String, Entry>();
            var contents = contents(stack);
            boolean filled = contents.size() == 27 && contents.stream()
                    .allMatch(item -> item.getCount() == item.getMaxStackSize());
            if (filled) {
                full++;
            } else if (contents.isEmpty()) {
                empty++;
            }
            for (var item : contents) {
                int count = item.getCount();
                int first = inside.containsKey(id(item)) ? 0 : stack.getCount();
                add(items, item, 0, count * stack.getCount(), first);
                add(inside, item, count, 0, 0);
            }
            String category = filled ? "FULL" : contents.isEmpty() ? "EMPTY" : "PARTIAL";
            boxes.add(new WarehouseInventory.Box(category, contents.size(),
                    List.copyOf(inside.values())));
        }
        var key = cache.key();
        var p = key.position();
        var parts = positions.getOrDefault(key, List.of(new BlockPosition(p.getX(), p.getY(),
                p.getZ())));
        String name = switch (key.type()) {
            case CHEST -> "箱子";
            case BARREL -> "木桶";
            case SHULKER_BOX -> "潜影盒";
        };
        return new WarehouseInventory.Container(containerId(key), name,
                key.dimension().toString(), parts, cache.lastObservedAt(), cache.current().size(),
                occupied, full, boxes.size() - full - empty, empty, List.copyOf(items.values()),
                boxes);
    }

    private static String containerId(ContainerKey key) {
        return key.dimension() + ":" + key.position().toShortString();
    }

    private static String id(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    private static boolean isBox(ItemStack stack) {
        return stack.getItem() instanceof BlockItem block
                && block.getBlock() instanceof ShulkerBoxBlock;
    }

    private static List<ItemStack> contents(ItemStack stack) {
        var result = new ArrayList<ItemStack>();
        var data = stack.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
        for (var item : data.nonEmptyItems()) {
            result.add(item.create());
        }
        return result;
    }

    private static void add(Map<String, Entry> items, ItemStack stack, long loose, long boxed,
            int boxes) {
        var id = id(stack);
        var old = items.get(id);
        if (old != null) {
            loose += old.loose();
            boxed += old.boxed();
            boxes += old.boxCount();
        }
        items.put(id, new Entry(id, id, stack.getHoverName().getString(), loose, boxed,
                stack.getMaxStackSize(), id, boxes));
    }
}
