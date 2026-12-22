package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.InventorySlotFixture;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.client.automation.PickupRangeWorld;
import dev.stowling.client.automation.WorldScanResult;
import dev.stowling.client.automation.WorldScanResult.BlockHit;
import dev.stowling.client.automation.WorldScanResult.EntityHit;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.model.EmptyBoxWarehousePolicy;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.TaskStep;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DroppedItemPickupRoundTest {
    private static final String STONE = "minecraft:stone", DIRT = "minecraft:dirt";

    @ParameterizedTest
    @ValueSource(strings = {"coordinate", "temporary", "mixed", "pure", "preferHalf", "spareBoxes",
            "onlyBoxes", "missing", "noSite", "warehouse", "justFull", "lastDrop", "supplied",
            "supplyPoint", "partialFailure"})
    void pickupStorageActions(String scenario, @TempDir Path directory) throws Throwable {
        PickupRangeWorld.verify(scenario, directory);
    }

    @Test
    void passesBothApprovedSuppliersAndExactPackingPoint() {
        var g = new Game();
        var supply = "coordinate:" + g.second.id();
        var store = "region:" + g.region.id();
        g.workspace.configureCleanup(new TaskCleanupPolicy(null, null, List.of(supply),
                "coordinate:" + g.point.id(), new EmptyBoxWarehousePolicy(true, store, false, null)));
        g.items.put(STONE, 2);
        g.begin();
        assertEquals(TaskModuleState.SUCCEEDED, g.finish().state());
        assertEquals(List.of(ResourceReference.parse(store), ResourceReference.parse(supply)),
                g.request.emptyBoxSources());
        assertEquals(new AreaBounds(0, 64, 0, 0, 64, 0), g.request.packingArea());
    }

    @Test
    void checksInventoryBeforeScanningAndPropagatesTheScanFailure() {
        var g = new Game();
        g.available = false;
        assertEquals(TaskModuleResult.failed("背包不可用"), g.begin());
        assertTrue(g.radii.isEmpty());
        g.available = true;
        g.scanError = "扫描区块尚未加载（1, 2）";
        assertEquals(TaskModuleResult.failed(g.scanError), g.begin());
        assertEquals(List.of(5), g.radii);
    }

    @Test
    void onlyRecoveryBoxLeftIsAnEmptyRoundAndUsesTheStepRadius() {
        var g = new Game();
        g.override = 3;
        g.recovery = g.add(2, "minecraft:shulker_box").id();
        g.begin();
        assertEquals(TaskModuleResult.succeeded("范围内已无掉落物"), g.finish());
        assertEquals(Set.of(3), Set.copyOf(g.radii));
        assertTrue(g.walks.isEmpty());
        assertTrue(g.opens.isEmpty());
    }

    @Test
    void skipsAreLocalToOneRound() {
        var g = new Game();
        var drop = g.add(1, STONE);
        g.begin();
        assertEquals(TaskModuleResult.failed("范围内的掉落物均无法拾取"), g.finish());
        g.begin();
        assertEquals(List.of(1, 1), g.walks);
        g.collect(drop);
        assertEquals(TaskModuleResult.succeeded("已拾取并存入"), g.finish());
    }

    @Test
    void choosesTheShorterSweepThenReplansWhenThePileDisappears() {
        var g = new Game();
        g.walk = NavigationStatus.NAVIGATING;
        g.add(1, STONE);
        var first = g.add(-2, STONE);
        g.add(5, STONE);
        g.begin();
        assertEquals(List.of(-2), g.walks);
        g.entities.remove(first.id());
        g.tick();
        assertEquals(List.of(-2, 1), g.walks);
    }

    @Test
    void prefersAnAlternativeWhenTheClosestChestWasJustConfirmedFull() {
        var g = new Game();
        g.items.put(STONE, 9);
        g.player = new Vec3(12, 64, 0);
        record Slots(int slots, int occupiedSlots, Map<String, Integer> counts)
                implements dev.stowling.automation.ContainerStockSnapshot {}
        var full = new ContainerTarget(new BlockPosition(11, 64, 0), "minecraft:chest");
        g.workspace.warehouse().observe(full, new Slots(27, 27, Map.of("minecraft:dirt", 1728)));
        g.begin("region");
        assertEquals(TaskModuleState.SUCCEEDED, g.finish().state());
        assertEquals(List.of(10), g.opens);
    }

    @Test
    void startsUnloadingAtTheCloserChest() {
        var g = new Game();
        g.items.put(STONE, 9);
        g.player = new Vec3(12, 64, 0);
        g.begin("region");
        assertEquals(TaskModuleState.SUCCEEDED, g.finish().state());
        assertEquals(List.of(11), g.opens);
    }

    @Test
    void tracksSelectedEntityAcrossCellsAndStopsWhenItDisappears() {
        var g = new Game();
        g.walk = NavigationStatus.NAVIGATING;
        g.player = new Vec3(4.5, 64.5, 0.5);
        g.add(0, STONE);
        g.add(1, STONE);
        var near = g.add(3, STONE);
        g.recovery = g.add(4, "minecraft:shulker_box").id();
        g.begin();
        assertEquals(List.of(3), g.walks);
        g.entities.put(near.id(), hit(near.id(), 2, STONE));
        g.tick();
        assertEquals(List.of(3, 2), g.walks);
        g.entities.remove(near.id());
        g.tick();
        assertEquals(List.of(3, 2, 1), g.walks);
        int cancellations = g.stops;
        g.round.requestStop();
        assertEquals(cancellations + 1, g.stops);
        assertEquals(TaskModuleResult.succeeded("已取消"), g.tick());
    }

    @Test
    void retriesAnUnreachableTargetThenPicksAnotherAndDepositsAllUnlockedItems() {
        var g = new Game();
        g.items.put(DIRT, 3);
        g.items.put("minecraft:diamond", 2);
        g.lock("minecraft:diamond");
        g.blockedX = 1;
        g.add(1, STONE);
        var reachable = g.add(2, STONE);
        g.begin();
        g.advance(499);
        g.tick();
        assertEquals(List.of(1), g.walks);
        g.advance(1);
        g.tick();
        g.tick();
        assertEquals(List.of(1, 1, 2), g.walks);
        g.collect(reachable);
        assertEquals(TaskModuleResult.succeeded("已拾取并存入（跳过 1 件无法拾取的掉落物）"), g.finish());
        assertEquals(Map.of(DIRT, 3, STONE, 1), g.stored);
        assertEquals(Map.of("minecraft:diamond", 2), g.items);
        assertEquals(List.of(1, 1, 2), g.walks);
    }

    @Test
    void fillingTheLastCargoSlotWhileTrackingImmediatelyUnloadsHotbarAndMainInventory() {
        var g = new Game();
        String pick = "minecraft:diamond_pickaxe", bread = "minecraft:bread";
        g.items.put(pick, 1);
        g.items.put(bread, 5);
        g.items.put(STONE, 26 * 64);
        g.lock(pick);
        g.lock(bread);
        g.walk = NavigationStatus.NAVIGATING;
        g.add(1, "minecraft:glass");
        g.begin();
        assertEquals(List.of(1), g.walks);
        g.items.put(DIRT, 64);
        assertEquals(TaskModuleResult.running("准备存入全部未锁定物品"), g.tick());
        assertEquals(1, g.stops);
        assertEquals(7, g.inventory.backpackContents().orElseThrow().cargoFreeSlots());
        g.untilStored();
        g.tick();
        assertEquals(Map.of(STONE, 26 * 64, DIRT, 64), g.stored);
        assertEquals(Map.of(pick, 1, bread, 5), g.items);
    }

    @Test
    void atCargoLimitWalksPastNewItemToTopUpPartialStackThenUnloads() {
        var g = new Game();
        g.items.put(STONE, 27 * 64 - 1);
        g.add(1, DIRT);
        var matching = g.add(2, STONE);
        g.begin();
        assertEquals(List.of(2), g.walks);
        g.collect(matching);
        assertEquals(TaskModuleResult.running("准备存入全部未锁定物品"), g.tick());
        g.untilStored();
        assertEquals(Map.of(STONE, 27 * 64), g.stored);
    }

    @Test
    void lockedPartialStackDoesNotSupplyCapacity() {
        var g = new Game();
        g.items.put(STONE, 1);
        g.items.put(DIRT, 35 * 64);
        g.lock(STONE);
        g.add(1, STONE);
        g.begin();
        assertTrue(g.walks.isEmpty());
        g.untilStored();
        assertEquals(Map.of(DIRT, 35 * 64), g.stored);
        assertEquals(Map.of(STONE, 1), g.items);
        g.tick();
        assertEquals(List.of(1), g.walks);
    }

    @Test
    void fullLockedInventoryFailsWithoutOpeningAChest() {
        var g = new Game();
        // Each of the 36 slots holds a stack, including a partly filled one.
        g.items.put(STONE, 35 * 64 + 1);
        g.inventory.configureProtection(PlayerInventorySnapshot.locks(
                java.util.stream.IntStream.range(0, 36).boxed().collect(java.util.stream.Collectors.toSet())), s -> {});
        g.add(1, STONE);
        assertEquals(TaskModuleResult.failed("背包空间不足"), g.begin());
        assertTrue(g.walks.isEmpty());
        assertTrue(g.opens.isEmpty());
    }

    @Test
    void triesOneUnloadForAnUnabsorbableEntityWithNoEmptySlot() {
        var g = new Game();
        g.items.put(STONE, 35 * 64 + 1);
        g.add(1, STONE);
        g.begin();
        for (int i = 0; i < 38; i++) g.tick();
        assertTrue(g.opens.isEmpty());
        assertEquals(TaskModuleResult.failed("范围内的掉落物均无法拾取"), g.finish());
        assertEquals(List.of(1, 1), g.walks);
        assertEquals(List.of(10), g.opens);
    }

    @Test
    void finalUnloadRescansAndPicksDropsThatAppearedAtTheChest() {
        var g = new Game();
        g.items.put(DIRT, 2);
        g.begin();
        g.untilStored();
        var late = g.add(2, STONE);
        g.tick();
        assertEquals(List.of(2), g.walks);
        g.collect(late);
        assertEquals(TaskModuleResult.succeeded("已拾取并存入"), g.finish());
        assertEquals(Map.of(STONE, 1, DIRT, 2), g.stored);
    }

    @ParameterizedTest
    @ValueSource(strings = {"region", "warehouse"})
    void areaAndWarehouseUseRemainingQuantityForTheSecondChest(String type) {
        var g = new Game();
        g.items.put(STONE, 9);
        g.capacity.put(10, 4);
        g.begin(type);
        assertEquals(TaskModuleResult.succeeded("已拾取并存入"), g.finish());
        assertEquals(List.of(10, 11), g.opens);
        assertEquals(List.of(9, 5), g.requests);
        assertEquals(type.equals("region") ? 1 : 0, g.areaScans);
        assertEquals(Map.of(STONE, 9), g.stored);
    }

    @ParameterizedTest
    @ValueSource(strings = {"coordinate", "region", "warehouse"})
    void unconfirmedStopsBeforeAnyFurtherChest(String type) {
        var g = new Game();
        g.items.put(STONE, 8);
        g.capacity.put(10, 3);
        g.unknown = 2;
        g.begin(type);
        var result = g.finish();
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().contains("待核实"));
        assertEquals(Map.of(STONE, 2), result.unconfirmed());
        assertEquals(Map.of(STONE, 3), g.stored);
        assertEquals(List.of(10), g.opens);
    }

    @ParameterizedTest
    @ValueSource(strings = {"coordinate", "warehouse"})
    void exhaustedDestinationsReportFullOrUnreachableAndKeepTheRemainder(String type) {
        var g = new Game();
        g.items.put(STONE, 5);
        g.capacity.put(10, 2);
        g.blockedX = 11;
        g.begin(type);
        var result = g.finish();
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().contains("已满"));
        if (type.equals("warehouse")) assertTrue(result.message().contains("无法到达"));
        assertEquals(Map.of(STONE, 3), g.items);
        assertEquals(List.of(10), g.opens);
    }

    @Test
    void areaScanFailureAndUnreachableSingleContainerReportTheirCauses() {
        var g = new Game();
        g.items.put(STONE, 1);
        g.areaError = "扫描区域超过 262144 格上限";
        g.begin("region");
        assertTrue(g.finish().message().contains(g.areaError));
        g.blockedX = 10;
        g.begin();
        assertTrue(g.finish().message().contains("无法到达"));
        assertTrue(g.opens.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"coordinate", "warehouse"})
    void cancellationDrainsOnlyTheCurrentContainerReceipt(String type) {
        var g = new Game();
        g.items.put(STONE, 5);
        g.hold = true;
        g.capacity.put(10, 2);
        g.begin(type);
        for (int i = 0; i < 20 && g.opens.isEmpty(); i++) g.tick();
        g.round.requestStop();
        assertTrue(g.stopInteraction);
        assertFalse(g.round.safeToStop());
        assertEquals(TaskModuleState.WAITING, g.tick().state());
        g.hold = false;
        assertEquals(TaskModuleResult.succeeded("已取消"), g.tick());
        assertEquals(Map.of(STONE, 2), g.stored);
        assertEquals(List.of(10), g.opens);
        assertTrue(g.round.safeToStop());
    }

    @Test
    void timesOutAt120SecondsAndStopsThePath() {
        var g = new Game();
        g.add(1, STONE);
        g.walk = NavigationStatus.NAVIGATING;
        g.begin();
        g.advance(119999);
        assertEquals(TaskModuleState.RUNNING, g.tick().state());
        g.advance(1);
        assertEquals(TaskModuleResult.failed("等待拾取进展超时"), g.tick());
        assertEquals(1, g.stops);
    }

    private static EntityHit hit(UUID id, int x, String item) {
        return new EntityHit("minecraft:item", id, new Vec3(x + 0.5, 64.5, 0.5),
                new BlockPos(x, 64, 0), null, null, new WorldScanResult.Item(item, 1));
    }

    private static final class Game extends Clock implements NavigationPort, PickupScan, StorageAutomationPort, ContainerTransferPort {
        final CoordinatePoint point = new CoordinatePoint(UUID.randomUUID(), "检测点", 0, 64, 0, null, 5);
        final CoordinatePoint chest = new CoordinatePoint(UUID.randomUUID(), "第一箱", 10, 64, 0);
        final CoordinatePoint second = new CoordinatePoint(UUID.randomUUID(), "第二箱", 11, 64, 0);
        final RegionDefinition region = new RegionDefinition(UUID.randomUUID(), "箱区", 10, 64, 0, 11, 64, 0);
        final CoordinateCatalog.Warehouse warehouse = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "仓库",
                List.of("coordinate:" + chest.id(), "coordinate:" + second.id()));
        final UUID task = UUID.randomUUID();
        final Map<String, Integer> items = new LinkedHashMap<>(), stored = new HashMap<>();
        final Map<UUID, EntityHit> entities = new LinkedHashMap<>();
        final Map<Integer, Integer> capacity = new HashMap<>();
        final List<Integer> walks = new ArrayList<>(), opens = new ArrayList<>(),
                requests = new ArrayList<>(), radii = new ArrayList<>();
        final InventorySlotFixture slots = new InventorySlotFixture();
        boolean available = true, hold, stopInteraction;
        Map<String, Integer> pendingDeposit;
        int depositX;
        final PlayerInventoryManager inventory = new PlayerInventoryManager(
                () -> available ? Optional.of(slots.snapshot(items)) : Optional.empty());
        final TaskRunWorkspace workspace = new TaskRunWorkspace();
        DroppedItemPickupRound round;
        WarehouseModule.RangeDeposit request;
        Vec3 player = new Vec3(0.5, 64.5, 0.5);
        NavigationStatus walk = NavigationStatus.ARRIVED;
        UUID recovery;
        int blockedX = -1, areaScans, unknown, stops;
        Integer override;
        Instant now = Instant.EPOCH;
        String scanError = "", areaError = "";

        Game() {
            inventory.retainCollectionTasks(Set.of(task));
            workspace.inventoryAccount().usePickupReceipts(task);
        }

        EntityHit add(int x, String item) {
            var drop = hit(UUID.randomUUID(), x, item);
            entities.put(drop.id(), drop);
            return drop;
        }

        void collect(EntityHit drop) {
            entities.remove(drop.id());
            inventory.recordPickup(task, drop.item().type(), 1);
            workspace.receivedPickup(drop.id());
            items.merge(drop.item().type(), 1, Integer::sum);
        }

        void lock(String item) {
            inventory.observe();
            InventorySlotFixture.lockFirst(inventory, inventory.view(false, false, Map.of()).revision(), item, true);
        }

        TaskModuleResult begin() { return begin("coordinate"); }
        TaskModuleResult begin(String type) {
            var ports = TaskModuleRuntimeRegistry.unavailablePorts(this);
            var context = new TaskExecutionContext(this, ports.droppedItems(), (area, types, volume) -> {
                if (area.id().equals(region.id())) {
                    var scan = containers(area, null);
                    return scan.succeeded() ? ContainerScanResult.success(PickupScan.targets(scan))
                            : ContainerScanResult.failure(scan.error());
                }
                return ContainerScanResult.success(List.of(new ContainerTarget(
                        new BlockPosition(area.firstX(), area.firstY(), area.firstZ()), "minecraft:chest")));
            },
                    this, ports.containerWithdrawals(), ports.containerInspections(),
                    ports.categoryMarkerCache(), ports.foodConsumption(), ports.categoryZones(),
                    Map.of(point.id(), point, chest.id(), chest, second.id(), second), Map.of(region.id(), region),
                    Map.of(), workspace, inventory, this, Map.of(warehouse.id(), warehouse), workspace.shulkerPolicy(), this);
            var destination = switch (type) {
                case "region" -> region.id();
                case "warehouse" -> warehouse.id();
                default -> chest.id();
            };
            var parameters = new HashMap<String, String>();
            parameters.put(ConfigValidator.AREA_REF, "coordinate:" + point.id());
            parameters.put(ConfigValidator.CACHE_LOCATION_REF, type + ":" + destination);
            if (override != null) parameters.put(ConfigValidator.PICKUP_RADIUS, override.toString());
            var step = TaskStep.action(UUID.randomUUID(), ConfigValidator.DROPPED_ITEM_PICKUP, parameters);
            round = new DroppedItemPickupRound(context, step, this);
            return round.start();
        }

        TaskModuleResult tick() { return round.tick(); }
        TaskModuleResult finish() {
            for (int i = 0; i < 150; i++) {
                var result = tick();
                if (result.state() == TaskModuleState.SUCCEEDED || result.state() == TaskModuleState.FAILED) return result;
            }
            throw new AssertionError("拾取未结束");
        }
        void untilStored() {
            for (int i = 0; i < 20 && stored.isEmpty(); i++) tick();
            assertFalse(stored.isEmpty());
        }

        public WorldScanResult drops(CoordinatePoint point, int radius) {
            radii.add(radius);
            return new WorldScanResult(scanError, List.of(), List.copyOf(entities.values()));
        }
        public WorldScanResult containers(RegionDefinition selected, String dimension) {
            assertEquals(region, selected);
            areaScans++;
            if (!areaError.isEmpty()) return new WorldScanResult(areaError, List.of(), List.of());
            return new WorldScanResult("", List.of(block(10), block(11)), List.of());
        }
        BlockHit block(int x) {
            return new BlockHit("minecraft:chest", new BlockPos(x, 64, 0), null, null, Map.of());
        }
        public Vec3 playerPosition() { return player; }
        public boolean isRecoveryDrop(DroppedItem item) { return item.entityId().equals(recovery); }
        public NavigationStatus start(BlockPosition target) {
            walks.add(target.x());
            return target.x() == blockedX ? NavigationStatus.FAILED : walk;
        }
        public NavigationStatus startInteraction(BlockPosition target, AreaBounds area) {
            return target.x() == blockedX ? NavigationStatus.FAILED : NavigationStatus.ARRIVED;
        }
        public NavigationStatus status(BlockPosition target) { return walk; }
        public void cancel() { stops++; }

        public WarehouseModule warehouseManagement(TaskExecutionContext context) {
            return WarehouseModule.forContext(context, null, null, null, null, ref -> Map.of(), range -> {
                request = range;
                var scan = CacheLocations.scan(context, range.destinations().getFirst(), Set.of("minecraft:chest"),
                        262144, true);
                if (!scan.succeeded()) throw new IllegalArgumentException(scan.message());
                return new PickupTestTransfer(context, range, scan.containers(), () -> false);
            });
        }

        public ContainerTransferResult startDeposit(ContainerTarget target, Map<String, Integer> plan) {
            assertNull(pendingDeposit);
            depositX = target.position().x();
            opens.add(depositX);
            requests.add(plan.values().stream().mapToInt(Integer::intValue).sum());
            pendingDeposit = plan;
            return pollDeposit();
        }

        public ContainerTransferResult pollDeposit() {
            if (hold) return ContainerTransferResult.pending("等待单箱回执", pendingDeposit);
            int space = capacity.getOrDefault(depositX, Integer.MAX_VALUE);
            int unresolved = unknown;
            var moved = new HashMap<String, Integer>();
            var remaining = new HashMap<String, Integer>();
            var unconfirmed = new HashMap<String, Integer>();
            for (var entry : pendingDeposit.entrySet()) {
                String key = entry.getKey();
                int wanted = entry.getValue();
                int uncertain = Math.min(unresolved, wanted);
                int accepted = Math.min(space, wanted - uncertain);
                assertTrue(wanted <= inventory.unlockedItems().getOrDefault(key, 0));
                if (accepted > 0) {
                    items.compute(key, (id, count) -> count == accepted ? null : count - accepted);
                    stored.merge(key, accepted, Integer::sum);
                    moved.put(key, accepted);
                }
                if (wanted > accepted) remaining.put(key, wanted - accepted);
                if (uncertain > 0) unconfirmed.put(key, uncertain);
                space -= accepted;
                unresolved -= uncertain;
            }
            pendingDeposit = null;
            return new ContainerTransferResult(ContainerTransferState.SUCCEEDED,
                    remaining.isEmpty() ? "已确认" : "目标容器已满", remaining, moved, unconfirmed);
        }

        public void cancelDeposit() { stopInteraction = true; }

        public TaskModuleExecutor deposit(TaskExecutionContext c, ContainerTarget t, Map<String, Integer> cargo) {
            throw new AssertionError("不应启动缓存打包");
        }
        public TaskModuleExecutor cleanup(TaskExecutionContext c) { throw new AssertionError("不应返缓存"); }
        void advance(long millis) { now = now.plusMillis(millis); }
        public Instant instant() { return now; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
