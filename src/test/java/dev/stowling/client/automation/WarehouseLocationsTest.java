package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerRegionPort;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.InventorySlotFixture;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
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
    private final ResourceReference source = ResourceReference.of(ResourceType.CATEGORY_ZONE, UUID.randomUUID());
    private final TaskRunWorkspace workspace = new TaskRunWorkspace();
    private final Map<AreaBounds, ContainerScanResult> scans = new HashMap<>();
    private final Map<ContainerTarget, Integer> glass = new HashMap<>();
    private final List<ContainerTarget> opened = new ArrayList<>();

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
            public boolean isWithinInteractionRange(BlockPosition p) { return true; }
            public void cancel() {}
        };
        var scanner = new ContainerRegionPort() {
            public ContainerScanResult scan(RegionDefinition region, Set<String> types, int limit) {
                throw new AssertionError("取货须检查储存区是否完整加载");
            }
            public ContainerScanResult scanComplete(RegionDefinition region, Set<String> types, int limit) {
                assertEquals(TemporaryContainerResolver.TYPES, types);
                var area = new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                        region.secondX(), region.secondY(), region.secondZ());
                assertTrue(scans.containsKey(area), "扫描范围必须是已保存的储存区");
                return scans.get(area);
            }
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var slots = new InventorySlotFixture();
        var inventory = new PlayerInventoryManager(() -> Optional.of(slots.snapshot(Map.of())));
        var context = new TaskExecutionContext(nav, ports.droppedItems(), scanner, ports.containerTransfers(),
                ports.containerWithdrawals(), ports.containerInspections(), ports.categoryMarkerCache(),
                ports.foodConsumption(), (z, types, limit) -> { throw new AssertionError("取货触发了分类识别"); },
                points, Map.of(), Map.of(zone.id(), zone), workspace, inventory);
        var locations = new WarehouseLocations(null, null, scanner);
        return WarehouseModule.forContext(context, (target, request, use) -> new TaskModuleExecutor() {
            public TaskModuleResult start() {
                opened.add(target);
                int available = glass.getOrDefault(target, 0);
                int moved = Math.min(available, request.count());
                glass.put(target, available - moved);
                return new ContainerInteractionReceipt(request, target, moved == 0 ? Map.of() : Map.of(GLASS, moved),
                        Map.of()).finish(TaskModuleResult.succeeded("已取货"));
            }
            public TaskModuleResult tick() { throw new AssertionError(); }
            public void cancel() {}
        }, null, null, ref -> locations.materialSources(context, ref));
    }

    @Test
    void withdrawsEightGlassFromStorageWithOnlyASampleChestMarker() {
        var binding = binding(0, 1, 4);
        var sample = doubleChest(0, 1);
        var stocked = chest(2);
        var unknown = chest(3);
        var empty = chest(4);
        scans.put(binding.storageArea(), ContainerScanResult.success(List.of(sample, empty, unknown, stocked)));
        glass.put(sample, 1);
        glass.put(stocked, 8);
        workspace.warehouse().observe(stocked, Map.of(GLASS, 8));
        workspace.warehouse().observe(empty, Map.of());
        var module = warehouse(List.of(binding), Map.of());

        assertEquals(List.of(empty, unknown, stocked), module.sources(source, Set.of()));
        var request = module.withdraw(source, Set.of(), List.of(new WarehouseModule.Item(GLASS, 8, 64)));
        assertEquals(TaskModuleState.SUCCEEDED, request.start().state());
        assertEquals(Map.of(GLASS, 8), request.quantities().confirmed());
        assertEquals(List.of(stocked), opened);
        assertEquals(0, glass.get(stocked));
        assertEquals(1, glass.get(sample));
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
