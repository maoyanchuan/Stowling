package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RestockSourcesTest {
    static MinecraftRestockWork rangeWork(WarehouseRangeDeliveryTest.Scenario slots,
            ResourceReference destination, boolean toSource, boolean unloaded) throws ReflectiveOperationException {
        var world = slots.world;
        var supply = ResourceReference.parse(world.point(IndependentClassificationWorld.EMPTY));
        var area = slots.region(MaterialCollectionWorld.SITE, false, RegionStorageMode.NORMAL);
        var source = toSource ? destination : slots.region(IndependentClassificationWorld.LEFT, false, RegionStorageMode.NORMAL);
        world.bindings.add(new CategoryBindingDefinition(UUID.randomUUID(), area(3), area(4),
                ContainerContentsCategoryRule.ID));
        world.game.chest(IndependentClassificationWorld.SECOND);
        world.configure(false);
        var c = world.context;
        var target = new ContainerTarget(IndependentClassificationWorld.SECOND, "minecraft:barrel");
        CategoryZonePort claims = (zone, types, volume) -> CategoryZoneResult.success(Map.of("minecraft:glass", List.of(target)));
        ContainerRegionPort scanner = (region, types, volume) -> unloaded && region.id().equals(destination.uuid())
                ? ContainerScanResult.failure("区块未完整加载")
                : c.containerRegions().scanComplete(region, types, volume);
        world.context = new TaskExecutionContext(c.navigation(), c.droppedItems(), scanner,
                c.containerTransfers(), c.containerWithdrawals(), c.containerInspections(), c.categoryMarkerCache(),
                c.foodConsumption(), claims, c.coordinates(), c.regions(), c.categoryZones(), c.workspace(),
                c.inventory(), c.storageAutomation(), c.warehouses());
        var config = new CraftRestockConfig(List.of(ResourceReference.of(ResourceType.CATEGORY_ZONE, world.zone.id())),
                List.of(new CraftRestockConfig.Source(CraftRestockConfig.SourceKind.REGION, source)),
                toSource ? area : null, null, null, null, null, toSource ? null : area,
                1, false, supply, toSource ? null : destination);
        var client = IndependentClassificationWorld.class.getDeclaredField("view");
        var containers = IndependentClassificationWorld.class.getDeclaredField("containers");
        var shulkers = IndependentClassificationWorld.class.getDeclaredField("shulkers");
        client.setAccessible(true);
        containers.setAccessible(true);
        shulkers.setAccessible(true);
        var work = new MinecraftRestockWork((net.minecraft.client.Minecraft) client.get(world),
                world.context, config, (MinecraftContainerModule) containers.get(world),
                ((MinecraftShulkerOperations) shulkers.get(world)).forAccount(world.context),
                (anchor, bounds) -> { throw new AssertionError("范围送存应由仓库负责放盒"); });
        assertEquals(1, work.targets().size());
        var supplies = work.supplies();
        assertEquals(1, supplies.size());
        work.sources(supplies);
        return work;
    }

    private static BlockPosition pos(int x) { return new BlockPosition(x, 64, 0); }
    private static AreaBounds area(int x) { return new AreaBounds(x, 64, 0, x, 64, 0); }
    private static ContainerTarget chest(int x, int partner) {
        return new ContainerTarget(pos(x), "minecraft:chest", null, null, pos(partner));
    }
    private static ResourceReference ref(ResourceType type) {
        return new ResourceReference(type, UUID.randomUUID().toString());
    }

    @Test void realSourceReferencesUseCompleteScansAndCommonExclusionsIncludingOtherEntrance() {
        var point = ref(ResourceType.COORDINATE);
        var saved = ref(ResourceType.WAREHOUSE);
        var region = ref(ResourceType.REGION);
        var classified = ref(ResourceType.CATEGORY_ZONE);
        var sources = List.of(point, saved, region, classified);
        var targetBinding = new CategoryBindingDefinition(UUID.randomUUID(), area(101), area(111),
                ContainerContentsCategoryRule.ID);
        var goal = new CategoryZoneDefinition(UUID.randomUUID(), "目标", List.of(targetBinding));
        var input = new CategoryZoneDefinition(classified.uuid(), "来源", List.of(new CategoryBindingDefinition(
                UUID.randomUUID(), area(131), area(1), ContainerContentsCategoryRule.ID)));
        var disallowed = List.of(chest(100, 101), chest(110, 111), chest(120, 121), chest(130, 131), chest(140, 141));
        var nav = new NavigationPort() {
            public NavigationStatus start(BlockPosition p) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition p) { throw new AssertionError(); }
            public void cancel() { throw new AssertionError(); }
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var visited = new ArrayList<Integer>();
        ContainerRegionPort scanner = new ContainerRegionPort() {
            public ContainerScanResult scan(RegionDefinition r, Set<String> types, int volume) { throw new AssertionError(); }
            public ContainerScanResult scanComplete(RegionDefinition r, Set<String> types, int volume) {
                visited.add(r.firstX());
                var hits = new ArrayList<>(disallowed);
                hits.add(chest(r.firstX(), r.firstX() + 1));
                hits.add(chest(2, 1));
                return ContainerScanResult.success(hits);
            }
        };
        var warehouse = new StorageAutomationPort() {
            public TaskModuleExecutor cleanup(TaskExecutionContext c) { throw new AssertionError(); }
            public TaskModuleExecutor deposit(TaskExecutionContext c, ContainerTarget t, Map<String, Integer> n) { throw new AssertionError(); }
            public WarehouseModule warehouseManagement(TaskExecutionContext c) {
                return WarehouseModule.forContext(c, (t, r, u) -> { throw new AssertionError(); },
                        (t, k, w, p) -> { throw new AssertionError(); }, null, ref -> {
                            assertEquals(classified, ref);
                            var hits = new ArrayList<>(disallowed);
                            hits.add(chest(9, 10));
                            return hits;
                        });
            }
        };
        var members = ref(ResourceType.REGION);
        var regions = new HashMap<UUID, RegionDefinition>();
        for (var e : Map.of(members, 5, region, 7).entrySet()) {
            regions.put(e.getKey().uuid(), new RegionDefinition(e.getKey().uuid(), "区域", e.getValue(), 64, 0,
                    e.getValue() + 1, 64, 0));
        }
        var markers = new CategoryMarkerCachePort() {
            public Optional<Map<BlockPosition, Set<String>>> contents(UUID binding) {
                return binding.equals(targetBinding.id()) ? Optional.of(Map.of(pos(101), Set.of("stone"))) : Optional.empty();
            }
            public void replaceBindings(Map<UUID, Map<BlockPosition, Set<String>>> contents) { throw new AssertionError(); }
        };
        var claims = new CategoryZonePort() {
            public CategoryZoneResult resolve(CategoryZoneDefinition z, Set<String> types, int volume) { throw new AssertionError(); }
            public CategoryZoneResult resolve(CategoryZoneDefinition z, Set<String> types, int volume,
                    Map<BlockPosition, Set<String>> samples, Set<CategoryMarkerSource> sources, boolean classification) {
                assertEquals(Map.of(pos(101), Set.of("stone")), samples);
                assertTrue(classification);
                return CategoryZoneResult.success(Map.of("stone", List.of(chest(110, 111))));
            }
        };
        var context = new TaskExecutionContext(nav, ports.droppedItems(), scanner, ports.containerTransfers(),
                ports.containerWithdrawals(), ports.containerInspections(), markers, ports.foodConsumption(), claims,
                Map.of(point.uuid(), new CoordinatePoint(point.uuid(), "点位", 1, 64, 0)), regions,
                Map.of(goal.id(), goal, classified.uuid(), input), new TaskRunWorkspace(),
                new PlayerInventoryManager(Optional::empty), warehouse, Map.of(saved.uuid(),
                new CoordinateCatalog.Warehouse(saved.uuid(), "仓库", List.of(members.encode()))));

        var resolved = RestockSources.resolve(context, sources, List.of(goal), List.of(chest(121, 120), chest(141, 140)));
        assertEquals(List.of(chest(1, 2), chest(5, 6), chest(7, 8), chest(9, 10)), resolved);
        assertEquals(List.of(1, 5, 7), visited);
        assertEquals(List.of(chest(110, 111)), RestockTargets.savedClaims(context, List.of(goal))
                .getFirst().categories().get("stone"));
    }

    @Test void identicalBoxesRemainIndividualAndUnavailableDetailsStayUnknown() {
        var source = chest(10, 11);
        var unread = chest(12, 13);
        var inside = Map.of("iron", 15, "coal", 2);
        String exact = "minecraft:blue_shulker_box#s1@stowling:mixed_contents";
        var box = new RestockStock.Stack(exact, 1, 1, inside);
        var read = new RestockStock(27, List.of(box, box, new RestockStock.Stack("coal", 3, 64, Map.of()),
                new RestockStock.Stack("iron#special@stowling:named_item", 3, 64, Map.of())));
        var ledger = RestockSources.inventory(List.of(source, unread), t -> t.equals(source)
                ? Optional.of(read) : Optional.empty());
        assertEquals(Map.of("iron", 30, "coal", 7), ledger.available());
        assertEquals(List.of(new RestockSources.Loose(source, "coal", 3)), ledger.loose());
        assertEquals(List.of(new RestockSources.Box(source, 0, exact, inside),
                new RestockSources.Box(source, 1, exact, inside)), ledger.boxes());
        assertEquals(List.of(unread), ledger.unknown());
    }
}

