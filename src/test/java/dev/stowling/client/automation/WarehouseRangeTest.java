package dev.stowling.client.automation;

import static dev.stowling.v2.model.RegionStorageMode.BOX_MIXED;
import static dev.stowling.v2.model.RegionStorageMode.BOX_PURE;
import static dev.stowling.v2.model.RegionStorageMode.NORMAL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerRegionPort;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.runtime.modules.CacheLocations;
import dev.stowling.v2.runtime.modules.PlayerInventoryManager;
import dev.stowling.v2.runtime.modules.StorageAutomationPort;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class WarehouseRangeTest {
    private final Map<UUID, RegionDefinition> regions = new HashMap<>();
    private final Map<UUID, CoordinatePoint> points = new HashMap<>();
    private final Map<UUID, ContainerScanResult> scans = new HashMap<>();
    private final List<UUID> scanned = new ArrayList<>();
    private final List<String> actions = new ArrayList<>();
    private final ResourceReference warehouse = ResourceReference.of(ResourceType.WAREHOUSE, UUID.randomUUID());
    private final TaskRunWorkspace workspace = new TaskRunWorkspace();
    private TaskExecutionContext context;
    private WarehouseLocations locations;
    private WarehouseModule module;

    @Test
    void rangeDepositKeepsLegacyDefaultsAndFreezesExactCargo() {
        var all = new WarehouseModule.RangeDeposit(warehouse);
        assertFalse(all.depositRemainingEmptyBoxes());
        assertNull(all.items());
        var items = new HashMap<>(Map.of("minecraft:stone", 4));
        var request = new WarehouseModule.RangeDeposit(null, List.of(warehouse), List.of(), null,
                true, NORMAL, false, true, items);
        items.clear();
        assertEquals(Map.of("minecraft:stone", 4), request.items());
        assertThrows(UnsupportedOperationException.class, () -> request.items().clear());
        assertThrows(IllegalArgumentException.class, () -> new WarehouseModule.RangeDeposit(null,
                List.of(warehouse), List.of(), null, true, NORMAL, true, true, Map.of("minecraft:stone", 0)));
        assertThrows(IllegalArgumentException.class, () -> new WarehouseModule.RangeDeposit(null,
                List.of(warehouse), List.of(), null, true, NORMAL, true, false, Map.of("minecraft:shulker_box", 1)));
    }

    private static ContainerTarget chest(int x) {
        return new ContainerTarget(new BlockPosition(x, 64, 0), "minecraft:chest");
    }

    private static ContainerTarget pair(int x, int partner) {
        return new ContainerTarget(chest(x).position(), "minecraft:chest", null, null, chest(partner).position());
    }

    private ResourceReference region(boolean enabled, RegionStorageMode mode, ContainerTarget... targets) {
        var id = UUID.randomUUID();
        var region = new RegionDefinition(id, "区域" + regions.size(), targets[0].position().x(), 64, 0,
                targets[targets.length - 1].position().x(), 64, 0, enabled, mode);
        regions.put(id, region);
        scans.put(id, ContainerScanResult.success(List.of(targets)));
        return ResourceReference.of(ResourceType.REGION, id);
    }

    private ResourceReference point(ContainerTarget target) {
        var id = UUID.randomUUID();
        points.put(id, new CoordinatePoint(id, "点位" + points.size(), target.position().x(), 64, 0));
        scans.put(id, ContainerScanResult.success(List.of(target)));
        return ResourceReference.of(ResourceType.COORDINATE, id);
    }

    private AssertionError action(String name) {
        actions.add(name);
        return new AssertionError(name);
    }

    @AfterEach
    void noActions() {
        assertEquals(List.of(), actions, "查询不能移动、开箱或放收盒");
    }

    private void setup(ResourceReference... members) {
        var saved = new CoordinateCatalog.Warehouse(warehouse.uuid(), "仓库",
                List.of(members).stream().map(ResourceReference::encode).toList());
        var navigation = new NavigationPort() {
            public NavigationStatus start(BlockPosition p) { throw action("移动"); }
            public NavigationStatus startInteraction(BlockPosition p, AreaBounds area) { throw action("走向箱子"); }
            public NavigationStatus status(BlockPosition p) { throw action("移动轮询"); }
            public void cancel() { throw action("取消移动"); }
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        var scanner = new ContainerRegionPort() {
            public ContainerScanResult scan(RegionDefinition region, Set<String> types, int limit) {
                throw new AssertionError("需要完整扫描");
            }
            public ContainerScanResult scanComplete(RegionDefinition region, Set<String> types, int limit) {
                assertEquals(TemporaryContainerResolver.TYPES, types);
                scanned.add(region.id());
                return scans.get(region.id());
            }
        };
        context = new TaskExecutionContext(navigation, ports.droppedItems(), scanner, ports.containerTransfers(),
                ports.containerWithdrawals(), ports.containerInspections(), ports.categoryMarkerCache(),
                ports.foodConsumption(), ports.categoryZones(), points, regions, Map.of(), workspace,
                new PlayerInventoryManager(Optional::empty), StorageAutomationPort.UNAVAILABLE, Map.of(saved.id(), saved));
        locations = new WarehouseLocations(null, null, scanner);
        module = WarehouseModule.forContext(context, (target, request, use) -> { throw action("开箱"); },
                (target, key, withdraw, placement) -> { throw action("存取盒"); }, new WarehouseModule.PackedStock() {
                    public List<WarehouseModule.StoredBox> boxesAt(ContainerTarget source) { return List.of(); }
                    public TaskModuleExecutor unpack(ContainerTarget source, String key, WarehouseModule.Item item,
                            int wanted, WarehouseModule.ItemUse use) { throw action("放盒拆料"); }
                }, ref -> locations.materialSources(context, ref));
    }

    @Test
    void preservesEveryMembersModeUnlessExplicitlyOverridden() {
        var point = point(chest(1));
        var temporary = region(false, BOX_PURE, chest(2));
        var loose = region(true, NORMAL, chest(3));
        var mixed = region(true, BOX_MIXED, chest(4));
        var pure = region(true, BOX_PURE, chest(5));
        setup(point, temporary, loose, mixed, pure);
        var range = module.resolveRange(warehouse);
        assertEquals(List.of(point.uuid(), temporary.uuid(), loose.uuid(), mixed.uuid(), pure.uuid()), scanned);
        assertEquals(List.of(Optional.empty(), Optional.empty(), Optional.of(NORMAL), Optional.of(BOX_MIXED),
                Optional.of(BOX_PURE)), range.stream().map(CacheLocations.Location::effectiveStorageMode).toList());
        var policy = new WarehouseDeliveryPolicy.Target(warehouse);
        assertEquals(List.of(NORMAL, NORMAL, NORMAL, BOX_MIXED, BOX_PURE),
                range.stream().map(policy::modeFor).toList());
        var forced = new WarehouseDeliveryPolicy.Target(warehouse, BOX_MIXED);
        assertEquals(Collections.nCopies(5, BOX_MIXED), range.stream().map(forced::modeFor).toList());
        var refs = List.of(point, temporary, loose, mixed, pure);
        for (int i = 0; i < refs.size(); i++) {
            assertEquals(Map.of(refs.get(i), range.get(i).effectiveStorageMode()), range.get(i).sources());
            assertEquals(List.of(range.get(i)), module.resolveRange(refs.get(i)));
        }
        assertEquals(List.of(chest(1), chest(2), chest(3), chest(4), chest(5)), module.sources(warehouse, Set.of()));
        assertEquals(List.of(chest(2)), module.sources(temporary, Set.of()));
        assertEquals(List.of(chest(3)), module.sources(loose, Set.of()));
        assertEquals(List.of(chest(4)), module.sources(mixed, Set.of()));
        assertEquals(List.of(chest(5)), module.sources(pure, Set.of()));
        assertEquals(5, module.query(module.sources(warehouse, Set.of()), "minecraft:stone").size());
    }

    @Test
    void mergesBothEntrancesWithoutLosingDisabledOrSameModeReferences() {
        var point = point(chest(8));
        var disabled = region(false, BOX_MIXED, pair(7, 8));
        var first = region(true, BOX_PURE, pair(8, 7));
        var second = region(true, BOX_PURE, pair(7, 8));
        setup(point, disabled, first, second);
        var range = locations.warehouseRange(context, warehouse);
        assertEquals(1, range.size());
        var entry = range.getFirst();
        assertEquals(chest(7).position(), entry.target().physicalPosition());
        assertEquals(Map.of(point, Optional.empty(), disabled, Optional.empty(),
                first, Optional.of(BOX_PURE), second, Optional.of(BOX_PURE)), entry.sources());
        assertEquals(Optional.of(BOX_PURE), entry.effectiveStorageMode());
        assertEquals(List.of(entry.target()), module.sources(warehouse, Set.of()));
        assertTrue(module.sources(warehouse, Set.of(chest(7).position())).isEmpty());
        assertTrue(module.sources(warehouse, Set.of(chest(8).position())).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(value = RegionStorageMode.class, names = {"BOX_MIXED", "NORMAL"})
    void rejectsConflictsBeforeReturningAnyTargets(RegionStorageMode other) {
        boolean single = other == NORMAL;
        var left = region(true, BOX_PURE, chest(1), single ? chest(7) : pair(7, 8));
        var right = region(true, other, single ? chest(7) : pair(8, 7));
        setup(left, right);
        var error = assertThrows(IllegalStateException.class, () -> module.resolveRange(warehouse));
        var message = error.getMessage();
        assertEquals("箱子 (7, 64, 0) 储存方式冲突：纯盒 与 " + (single ? "普通散装" : "杂盒"), message);
        assertEquals(message, assertThrows(IllegalStateException.class,
                () -> module.sources(warehouse, Set.of())).getMessage());
        var legacy = CacheLocations.scan(context, warehouse, TemporaryContainerResolver.TYPES, 1_000_000, true);
        assertFalse(legacy.succeeded());
        assertTrue(legacy.containers().isEmpty());
        assertEquals(message, legacy.message());
    }

    @Test
    void checksOtherSavedStorageBoundsWithoutScanningOutsideTheSelectedRegion() {
        var selected = region(true, NORMAL, pair(7, 8));
        region(true, BOX_MIXED, pair(8, 7));
        setup(selected);
        var error = assertThrows(IllegalStateException.class, () -> module.resolveRange(selected));
        assertEquals("箱子 (7, 64, 0) 储存方式冲突：普通散装 与 杂盒", error.getMessage());
        assertEquals(List.of(selected.uuid()), scanned);
    }

    @Test
    void excludesSupplyPartnerAndStopsOnIncompleteRegion() {
        var supply = point(pair(2, 1));
        var region = region(true, BOX_MIXED, pair(1, 2), chest(3));
        workspace.configureCleanup(new TaskCleanupPolicy(null, null, List.of(supply.encode()), null));
        setup(region);
        assertEquals(List.of(chest(3)), module.sources(region, Set.of()));
        assertEquals(List.of(chest(3)), module.sources(warehouse, Set.of()));
        scans.put(region.uuid(), ContainerScanResult.failure("区域未完整加载"));
        var error = assertThrows(IllegalStateException.class, () -> module.sources(region, Set.of()));
        assertTrue(error.getMessage().contains("区域未完整加载"));
    }
}
