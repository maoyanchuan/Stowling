package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.CategoryZonePort;
import dev.stowling.automation.CategoryZoneResult;
import dev.stowling.automation.ContainerRegionPort;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.InventorySlotFixture;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.category.CategoryRuleRegistry;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.category.DirectBlockIdCategoryRule;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.runtime.modules.ContainerInteractionReceipt;
import dev.stowling.v2.runtime.modules.PlayerInventoryManager;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WarehouseLocationsTest {
    private static final String GLASS = "minecraft:glass";
    private static final String FOOD = "minecraft:golden_carrot";
    private final ResourceReference source = ResourceReference.of(ResourceType.CATEGORY_ZONE, UUID.randomUUID());
    private final TaskRunWorkspace workspace = new TaskRunWorkspace();
    private final Map<AreaBounds, ContainerScanResult> scans = new HashMap<>();
    private final Map<ContainerTarget, Integer> stock = new HashMap<>();
    private final List<CategoryMarker> frames = new ArrayList<>();
    private final List<ContainerTarget> opened = new ArrayList<>();
    private BlockPosition unreachable;

    private static ContainerTarget chest(int x) {
        return new ContainerTarget(new BlockPosition(x, 64, 0), "minecraft:chest");
    }

    private static ContainerTarget doubleChest(int x, int other) {
        return new ContainerTarget(chest(x).position(), "minecraft:chest", null, null, chest(other).position());
    }

    private static CategoryBindingDefinition binding(int marker, int from, int to) {
        return new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(marker, 64, 0, marker, 64, 0),
                new AreaBounds(from, 64, 0, to, 64, 0), ContainerContentsCategoryRule.ID);
    }

    private WarehouseModule warehouse(List<CategoryBindingDefinition> bindings, Map<UUID, CoordinatePoint> points) {
        var zone = new CategoryZoneDefinition(source.uuid(), "玻璃区", bindings);
        var nav = new NavigationPort() {
            public NavigationStatus start(BlockPosition p) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition p) { throw new AssertionError(); }
            public boolean isWithinInteractionRange(BlockPosition p) { return !p.equals(unreachable); }
            public void cancel() {}
        };
        var scanner = new ContainerRegionPort() {
            public ContainerScanResult scan(RegionDefinition region, Set<String> types, int limit) {
                return scanComplete(region, types, limit);
            }
            public ContainerScanResult scanComplete(RegionDefinition region, Set<String> types, int limit) {
                assertEquals(TemporaryContainerResolver.TYPES, types);
                var area = new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                        region.secondX(), region.secondY(), region.secondZ());
                assertTrue(scans.containsKey(area), "扫描范围必须是已保存的储存区或标记区");
                return scans.get(area);
            }
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var slots = new InventorySlotFixture();
        var inventory = new PlayerInventoryManager(() -> Optional.of(slots.snapshot(Map.of())));
        var resolver = new CategoryZonePort() {
            public CategoryZoneResult resolve(CategoryZoneDefinition z, Set<String> types, int limit) {
                throw new AssertionError("应传入样品记录");
            }
            public CategoryZoneResult resolve(CategoryZoneDefinition z, Set<String> types, int limit,
                    Map<BlockPosition, Set<String>> samples) {
                return MinecraftCategoryZoneResolver.resolveBindings(z, types, limit, null, true,
                        (binding, sources, excluded) -> {
                            var markers = new ArrayList<>(frames);
                            samples.forEach((p, ids) -> ids.forEach(id -> markers.add(new CategoryMarker(
                                    p, id, CategoryMarkerSource.CONTAINER_CONTENTS, 0))));
                            return markers;
                        }, scanner, CategoryRuleRegistry.standard());
            }
        };
        var context = new TaskExecutionContext(nav, ports.droppedItems(), scanner, ports.containerTransfers(),
                ports.containerWithdrawals(), ports.containerInspections(), ports.categoryMarkerCache(),
                ports.foodConsumption(), resolver,
                points, Map.of(), Map.of(zone.id(), zone), workspace, inventory);
        var locations = new WarehouseLocations(null, null, scanner);
        return WarehouseModule.forContext(context, (target, request, use) -> new TaskModuleExecutor() {
            public TaskModuleResult start() {
                opened.add(target);
                int available = stock.getOrDefault(target, 0);
                int moved = Math.min(available, request.count());
                stock.put(target, available - moved);
                return new ContainerInteractionReceipt(request, target, moved == 0 ? Map.of() : Map.of(request.itemId(), moved),
                        Map.of()).finish(TaskModuleResult.succeeded("已取货"));
            }
            public TaskModuleResult tick() { throw new AssertionError(); }
            public void cancel() {}
        }, null, null, ref -> locations.materialSources(context, ref),
                ref -> WarehouseLocations.classifiedSources(context, ref));
    }

    @Test
    void withdrawsEightGlassFromStorageWithOnlyASampleChestMarker() {
        var binding = new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(0, 64, 0, 0, 64, 0),
                new AreaBounds(1, 64, 0, 4, 64, 0), ContainerContentsCategoryRule.ID, List.of(), List.of(),
                null, null, true);
        var sample = doubleChest(0, 1);
        var stocked = chest(2);
        var unknown = chest(3);
        var empty = chest(4);
        scans.put(binding.storageArea(), ContainerScanResult.success(List.of(sample, empty, unknown, stocked)));
        scans.put(binding.markerArea(), ContainerScanResult.success(List.of(sample)));
        workspace.warehouse().observe(sample, new CacheSnapshot(54, Map.of(GLASS, 1), List.of(), Map.of(), Set.of()));
        stock.put(sample, 1);
        stock.put(stocked, 8);
        workspace.warehouse().observe(stocked, Map.of(GLASS, 8));
        workspace.warehouse().observe(empty, Map.of());
        var module = warehouse(List.of(binding), Map.of());

        assertEquals(List.of(empty, unknown, stocked), module.sources(source, Set.of()));
        var request = module.withdraw(source, Set.of(), List.of(new WarehouseModule.Item(GLASS, 8, 64)));
        assertEquals(TaskModuleState.SUCCEEDED, request.start().state());
        assertEquals(Map.of(GLASS, 8), request.quantities().confirmed());
        assertEquals(List.of(stocked), opened);
        assertEquals(0, stock.get(stocked));
        assertEquals(1, stock.get(sample));
    }

    private WarehouseModule foodWarehouse() {
        var binding = new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(1, 65, 0, 3, 65, 0),
                new AreaBounds(1, 64, 0, 3, 64, 0), DirectBlockIdCategoryRule.ID);
        scans.put(binding.storageArea(), ContainerScanResult.success(List.of(chest(1), chest(2), chest(3))));
        frames.add(new CategoryMarker(new BlockPosition(1, 65, 0), GLASS, CategoryMarkerSource.ITEM_FRAME, -1));
        frames.add(new CategoryMarker(new BlockPosition(2, 65, 0), FOOD, CategoryMarkerSource.ITEM_FRAME, -1));
        frames.add(new CategoryMarker(new BlockPosition(3, 65, 0), FOOD, CategoryMarkerSource.ITEM_FRAME, -1));
        workspace.warehouse().observe(chest(1), Map.of(FOOD, 64));
        stock.put(chest(1), 64);
        return warehouse(List.of(binding), Map.of()).forUse(WarehouseModule.ItemUse.MATERIAL);
    }

    @Test
    void onlyVisitsMatchingColumnsEvenWhenAnUnrelatedChestWasStocked() {
        var module = foodWarehouse();
        stock.put(chest(2), 3);
        stock.put(chest(3), 5);
        var request = module.withdraw(source, Set.of(), List.of(new WarehouseModule.Item(FOOD, 8, 64)));
        assertTrue(opened.isEmpty());
        assertEquals(TaskModuleState.RUNNING, request.start().state());
        assertEquals(TaskModuleState.SUCCEEDED, request.tick().state());
        assertEquals(List.of(chest(2), chest(3)), opened);
        assertEquals(Map.of(FOOD, 8), request.quantities().confirmed());
    }

    @Test
    void exhaustedCategoryDoesNotFallBackToOtherColumnsOrExcludedChests() {
        var request = foodWarehouse().withdraw(source, Set.of(chest(3).position()),
                List.of(new WarehouseModule.Item(FOOD, 8, 64)));
        assertEquals(TaskModuleState.RUNNING, request.start().state());
        var result = request.tick();
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().contains("分类箱库存不足"));
        assertEquals(List.of(chest(2)), opened);
    }

    @Test
    void unreachableMatchDoesNotProveTheCategoryIsEmpty() {
        unreachable = chest(2).position();
        var request = foodWarehouse().withdraw(source, Set.of(),
                List.of(new WarehouseModule.Item(FOOD, 8, 64)));
        assertEquals(TaskModuleState.RUNNING, request.start().state());
        assertEquals(TaskModuleState.RUNNING, request.tick().state());
        var result = request.tick();
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().contains("部分分类箱无法核实"));
        assertEquals(List.of(chest(3)), opened);
    }

    @Test
    void missingSampleRecordsNeverTriggerBlindWithdrawal() {
        var binding = binding(0, 1, 4);
        scans.put(binding.markerArea(), ContainerScanResult.success(List.of(chest(0))));
        scans.put(binding.storageArea(), ContainerScanResult.success(List.of(chest(1))));
        workspace.warehouse().observe(chest(1), Map.of(FOOD, 64));
        var module = warehouse(List.of(binding), Map.of());
        var error = assertThrows(IllegalStateException.class, () -> module.withdraw(source, Set.of(),
                List.of(new WarehouseModule.Item(FOOD, 8, 64))));
        assertTrue(error.getMessage().contains("未找到对应分类箱"));
        assertTrue(opened.isEmpty());
    }

    @Test
    void noMatchingMarkerLeavesEveryChestClosed() {
        var request = foodWarehouse().withdraw(source, Set.of(),
                List.of(new WarehouseModule.Item("minecraft:bread", 8, 64)));
        var result = request.start();
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().contains("未找到对应分类箱"));
        assertTrue(opened.isEmpty());
    }

    @Test
    void eachItemUsesItsOwnColumnsAfterPartialWithdrawal() {
        var module = foodWarehouse();
        stock.put(chest(3), 3);
        var request = module.withdraw(source, Set.of(), List.of(
                new WarehouseModule.Item(FOOD, 8, 64), new WarehouseModule.Item(GLASS, 1, 64)));
        var result = request.start();
        for (int i = 0; i < 5 && result.state() == TaskModuleState.RUNNING; i++) result = request.tick();
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals(Map.of(FOOD, 3, GLASS, 1), request.quantities().confirmed());
        assertEquals(List.of(chest(2), chest(3), chest(1)), opened);
    }

    @Test
    void excludesEitherEntranceOfReservedChestsAndMergesDoubleChestAcrossBindings() {
        var first = binding(0, 1, 7);
        var second = binding(2, 8, 9);
        var sample = doubleChest(1, 2);
        var supply = doubleChest(3, 4);
        var delivery = doubleChest(5, 6);
        var allowed = doubleChest(7, 8);
        scans.put(first.storageArea(), ContainerScanResult.success(List.of(sample, supply, delivery, allowed)));
        scans.put(second.storageArea(), ContainerScanResult.success(List.of(doubleChest(8, 7), chest(9))));
        var point = new CoordinatePoint(UUID.randomUUID(), "空盒供应", 4, 64, 0);
        var supplyRef = ResourceReference.of(ResourceType.COORDINATE, point.id());
        workspace.configureCleanup(new TaskCleanupPolicy(null, null, List.of(supplyRef.encode()), null));
        var module = warehouse(List.of(first, second), Map.of(point.id(), point));

        assertEquals(List.of(allowed, chest(9)), module.sources(source, Set.of(delivery.partner())));
        assertTrue(opened.isEmpty());
    }

    @Test
    void incompleteSecondStorageAreaStopsWithdrawalBeforeOpeningAnyChest() {
        var first = binding(0, 1, 2);
        var second = binding(3, 4, 5);
        scans.put(first.storageArea(), ContainerScanResult.success(List.of(chest(1))));
        scans.put(second.storageArea(), ContainerScanResult.failure("储存区未完整加载"));
        var module = warehouse(List.of(first, second), Map.of());

        var failure = assertThrows(IllegalStateException.class, () -> module.withdraw(source, Set.of(),
                List.of(new WarehouseModule.Item(GLASS, 8, 64))));
        assertEquals("储存区未完整加载", failure.getMessage());
        assertTrue(workspace.warehouse().contents(chest(4)).isEmpty());
        assertTrue(opened.isEmpty());
    }
}
