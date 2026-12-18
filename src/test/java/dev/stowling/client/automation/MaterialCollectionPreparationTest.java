package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.MaterialBatch;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MaterialCollectionPreparationTest {
    private static final String DIMENSION = "minecraft:overworld";
    private static final CoordinatePoint POINT = new CoordinatePoint(UUID.randomUUID(), "交付箱", 1, 64, 0);
    private static final RegionDefinition AREA = new RegionDefinition(UUID.randomUUID(), "交付区",
            1, 64, 0, 8, 64, 0);
    private static final String ZONE = "category-zone:" + UUID.randomUUID();
    private static final String REGION = "region:" + AREA.id();
    private static final String GLASS = "minecraft:glass";
    private final TaskRunWorkspace workspace = new TaskRunWorkspace();
    private final Map<BlockPosition, CacheSnapshot> live = new HashMap<>();
    private final List<ContainerTarget> opened = new ArrayList<>();
    private final CompletableFuture<WorldScanResult> scan = new CompletableFuture<>();
    private final List<BlockPosition> supplies = new ArrayList<>();
    private int scans;

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
    }

    private static BlockPosition at(int x) {
        return new BlockPosition(x, 64, 0);
    }

    private static WorldScanResult.BlockHit hit(String type, int x, Integer partner) {
        return new WorldScanResult.BlockHit("minecraft:" + type, new BlockPos(x, 64, 0), null,
                partner == null ? null : new BlockPos(partner, 64, 0), Map.of());
    }

    private static Map<String, String> parameters(String materials) {
        return new HashMap<>(Map.of("materials", materials, "sourceZoneRef", ZONE,
                "targetRef", "coordinate:" + POINT.id()));
    }

    private MaterialCollectionPreparation task(Map<String, String> parameters) {
        var nav = new NavigationPort() {
            public NavigationStatus start(BlockPosition p) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition p) { throw new AssertionError(); }
            public boolean isWithinInteractionRange(BlockPosition p) { return true; }
            public void cancel() {}
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var context = new TaskExecutionContext(nav, ports.droppedItems(), ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(),
                Map.of(POINT.id(), POINT), Map.of(AREA.id(), AREA), Map.of(), workspace);
        return new MaterialCollectionPreparation(context, parameters, DIMENSION, (dimension, area, types) -> {
            scans++;
            assertEquals(DIMENSION, dimension);
            assertEquals(new AreaBounds(1, 64, 0, 8, 64, 0), area);
            assertEquals(new WorldScanModule.Targets(Set.of("minecraft:chest", "minecraft:trapped_chest",
                    "minecraft:barrel"), Set.of(), false), types);
            return scan;
        }, () -> supplies, () -> warehouse(context));
    }

    private WarehouseModule warehouse(TaskExecutionContext context) {
        var packed = new WarehouseModule.PackedStock() {
            public List<WarehouseModule.StoredBox> boxesAt(ContainerTarget target) {
                var snapshot = live.get(target.position());
                return MinecraftWarehouseManagement.storedBoxes(snapshot, snapshot.counts());
            }
            public TaskModuleExecutor unpack(ContainerTarget source, String key, WarehouseModule.Item item,
                    int wanted, WarehouseModule.ItemUse use) { throw new AssertionError(); }
        };
        return WarehouseModule.forContext(context, (target, request, use) -> new TaskModuleExecutor() {
            public TaskModuleResult start() {
                assertEquals(ContainerInteraction.Operation.OPEN, request.operation());
                assertEquals(WarehouseModule.ItemUse.MATERIAL, use);
                opened.add(target);
                var snapshot = live.get(target.position());
                if (snapshot != null) workspace.warehouse().observe(target, snapshot);
                return TaskModuleResult.succeeded("已开箱");
            }
            public TaskModuleResult tick() { throw new AssertionError(); }
            public void cancel() {}
        }, null, packed);
    }

    private static TaskModuleResult finish(MaterialCollectionPreparation task) {
        for (int i = 0; i < 12; i++) {
            var progress = task.tick();
            if (progress.state() != TaskModuleState.RUNNING && progress.state() != TaskModuleState.WAITING) {
                return progress;
            }
        }
        throw new AssertionError("盘点未结束");
    }

    @Test
    void catalogUsesActualStackSizeAndOmitsPackingShells() {
        var catalog = MaterialCatalog.entries();
        assertEquals(16, catalog.stream().filter(item -> item.id().equals("minecraft:ender_pearl"))
                .findFirst().orElseThrow().stackSize());
        assertTrue(catalog.stream().noneMatch(item -> item.id().endsWith("shulker_box")));
    }

    @Test
    void singleDeliveryCannotAlsoSupplyBoxes() {
        supplies.add(at(1));
        var task = task(parameters("{\"minecraft:glass\":10}"));
        assertTrue(finish(task).message().contains("重叠"));
        assertTrue(opened.isEmpty());
    }

    @Test
    void onlyFreshEmptyBinsCanWaitForTheGuardedDeposit() {
        var params = parameters("{\"minecraft:glass\":10}");
        params.put("targetRef", REGION);
        params.put("deliveryMode", "INDEPENDENT");
        var empty = new ContainerTarget(at(1), "minecraft:chest");
        var uncertain = new ContainerTarget(at(8), "minecraft:barrel");
        workspace.warehouse().observe(empty, CacheSnapshot.from(27, List.of()));
        workspace.warehouse().observe(uncertain, CacheSnapshot.from(27, List.of()));
        workspace.warehouse().recheck(uncertain);
        live.put(at(8), CacheSnapshot.from(List.of(new ItemStack(Items.GLASS, 10))));
        scan.complete(new WorldScanResult("", List.of(hit("chest", 1, null), hit("barrel", 8, null)), List.of()));
        var task = task(params);
        assertEquals(TaskModuleState.SUCCEEDED, finish(task).state());
        assertEquals(List.of(uncertain), opened);
        assertEquals(List.of(empty), task.result().destinations());
        assertEquals(Map.of(GLASS, 10), task.result().remaining());
    }

    @Test
    void independentKeepsOccupiedDestinationsExcludedFromSourcesButNotAvailableForDelivery() {
        var params = parameters("{\"minecraft:glass\":10}");
        params.put("targetRef", REGION);
        params.put("deliveryMode", "INDEPENDENT");
        live.put(at(1), CacheSnapshot.from(List.of(new ItemStack(Items.GLASS, 10))));
        live.put(at(8), CacheSnapshot.EMPTY);
        scan.complete(new WorldScanResult("", List.of(hit("chest", 1, null), hit("barrel", 8, null)), List.of()));
        var task = task(params);
        assertEquals(TaskModuleState.SUCCEEDED, finish(task).state());
        assertEquals(2, task.result().deliveryArea().size());
        assertEquals(List.of(at(8)), task.result().destinations().stream().map(ContainerTarget::position).toList());
        assertEquals(Map.of(GLASS, 10), task.result().remaining());
    }

    @Test
    void continuationCountsItsBoxContentsEvenAfterCollectionByPlayer() {
        var params = parameters("{\"minecraft:glass\":10}");
        workspace.progress().recordDelivery(at(1), Map.of("boxKey", 1));
        MaterialBatch.of(workspace.progress()).boxContents.put("boxKey", Map.of(GLASS, 7));
        live.put(at(1), CacheSnapshot.EMPTY);
        for (String mode : List.of("INDEPENDENT", "APPEND")) {
            params.put("deliveryMode", mode);
            var task = task(params);
            assertEquals(TaskModuleState.SUCCEEDED, finish(task).state());
            assertEquals(Map.of(GLASS, 3), task.result().remaining());
        }
    }

    @Test
    void onlyShulkerBoxesFinishBeforeRequiringAnyLocation() {
        var task = task(Map.of("materials", """
                {"minecraft:shulker_box":1,"minecraft:purple_shulker_box":2,"minecraft:black_shulker_box":3}
                """, "collectShulkerBoxes", "true"));
        assertEquals(TaskModuleResult.succeeded("无需收集、已完成"), task.start());
        assertEquals(Map.of(), task.result().remaining());
        assertTrue(opened.isEmpty());
        assertEquals(0, scans);
    }

    @Test
    void requiresPickupRangeEvenWhenDeliveryStockWasPreviouslyRecorded() {
        var params = parameters("{\"minecraft:glass\":1}");
        params.remove("sourceZoneRef");
        workspace.warehouse().observe(new ContainerTarget(at(1), "container"), Map.of(GLASS, 64));
        var task = task(params);
        assertEquals(TaskModuleResult.failed("请选择取货分类区或区域"), task.start());
        assertThrows(IllegalStateException.class, task::result);
        assertTrue(opened.isEmpty());
    }

    @Test
    void liquidAndMinecartOptionsStillApplyToTheOldMaterialMap() {
        var params = parameters("""
                {"minecraft:water_bucket":2,"minecraft:ice":3,"minecraft:lava_bucket":1,
                 "minecraft:minecart":1,"minecraft:chest_minecart":2}
                """);
        live.put(at(1), CacheSnapshot.EMPTY);
        params.put("iceInsteadOfWater", "true");
        params.put("collectMinecarts", "false");
        var ice = task(params);
        assertEquals(TaskModuleState.SUCCEEDED, finish(ice).state());
        assertEquals(Map.of("minecraft:ice", 5), ice.result().remaining());
        params.remove("iceInsteadOfWater");
        params.put("skipWaterBuckets", "true");
        params.put("skipLava", "false");
        var keepLava = task(params);
        assertEquals(TaskModuleState.SUCCEEDED, finish(keepLava).state());
        assertEquals(Map.of("minecraft:ice", 3, "minecraft:lava_bucket", 1), keepLava.result().remaining());
        params.put("skipLava", "true");
        var skipLava = task(params);
        assertEquals(TaskModuleState.SUCCEEDED, finish(skipLava).state());
        assertEquals(Map.of("minecraft:ice", 3), skipLava.result().remaining());
    }

    @Test
    void singleChestCreditsLooseAndBoxedItemsUsingWarehouseIdentity() {
        var sample = new ItemStack(Items.GLASS, 12);
        sample.set(DataComponents.CUSTOM_NAME, Component.literal("样品"));
        var pick = new ItemStack(Items.DIAMOND_PICKAXE);
        pick.set(DataComponents.CUSTOM_NAME, Component.literal("矿工"));
        var healing = PotionContents.createItemStack(Items.POTION, Potions.HEALING);
        var box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
                new ItemStack(Items.GLASS, 3), sample, pick, healing)));
        live.put(at(1), CacheSnapshot.from(List.of(new ItemStack(Items.GLASS, 2), sample, box)));
        var params = parameters("""
                {"minecraft:potion[water]":1,"minecraft:potion":2,"minecraft:glass":8,"minecraft:diamond_pickaxe":1}
                """);
        params.put("boxedDelivery", "true");
        params.put("singleMaterialBoxes", "true");
        var task = task(params);
        assertEquals(TaskModuleState.SUCCEEDED, finish(task).state());
        var result = task.result();
        assertEquals(ResourceReference.parse(ZONE), result.source());
        assertTrue(result.boxedDelivery() && result.singleMaterialBoxes());
        assertEquals(List.of(new ContainerTarget(at(1), "container")), opened);
        assertEquals(opened, result.destinations());
        assertEquals(0, scans);
        assertEquals(Map.of("minecraft:potion", 3, GLASS, 8, "minecraft:diamond_pickaxe", 1), result.required());
        assertEquals(Map.of("minecraft:potion", 1, GLASS, 5, "minecraft:diamond_pickaxe", 1), result.existing());
        assertEquals(Map.of("minecraft:potion", 2, GLASS, 3), result.remaining());
    }

    @Test
    void regionExcludesSupplyPartnerAndCountsDoubleChestOnlyOnce() {
        var params = parameters("{\"minecraft:potion[water]\":2}");
        params.put("sourceZoneRef", "region:" + UUID.randomUUID());
        params.put("targetRef", REGION);
        supplies.add(at(5));
        var potion = new ItemStack(Items.POTION);
        live.put(at(1), CacheSnapshot.from(List.of(potion)));
        live.put(at(8), CacheSnapshot.from(List.of(potion)));
        var task = task(params);
        assertEquals(TaskModuleState.WAITING, task.start().state());
        scan.complete(new WorldScanResult("", List.of(hit("chest", 1, 2), hit("chest", 2, 1),
                hit("trapped_chest", 4, 5), hit("barrel", 8, null)), List.of()));
        assertEquals(TaskModuleState.SUCCEEDED, finish(task).state());
        assertEquals(ResourceReference.parse(params.get("sourceZoneRef")), task.result().source());
        assertEquals(List.of(at(1), at(8)), opened.stream().map(ContainerTarget::position).toList());
        assertEquals(at(2), task.result().destinations().getFirst().partner());
        assertEquals(1, scans);
        assertEquals(Map.of("minecraft:potion", 2), task.result().existing());
        assertEquals(Map.of(), task.result().remaining());
    }

    @Test
    void scanFailurePassesThroughWithoutOpeningAContainer() {
        var params = parameters("{\"minecraft:glass\":1}");
        params.put("targetRef", REGION);
        scan.complete(WorldScanResult.failure("扫描区块尚未加载（1, 0）"));
        var task = task(params);
        assertEquals(TaskModuleResult.failed("扫描区块尚未加载（1, 0）"), task.start());
        assertThrows(IllegalStateException.class, task::result);
        assertTrue(opened.isEmpty());
    }

    @Test
    void unreadSecondChestInvalidatesTheStocktakeEvenWhenFirstChestMeetsDemand() {
        var params = parameters("{\"minecraft:glass\":1}");
        params.put("targetRef", REGION);
        scan.complete(new WorldScanResult("", List.of(hit("chest", 1, null), hit("barrel", 8, null)), List.of()));
        live.put(at(1), CacheSnapshot.from(List.of(new ItemStack(Items.GLASS, 64))));
        var task = task(params);
        assertEquals(TaskModuleResult.failed("未收到容器库存明细"), finish(task));
        assertEquals(List.of(at(1), at(8)), opened.stream().map(ContainerTarget::position).toList());
        assertThrows(IllegalStateException.class, task::result);
    }

    @Test
    void cancellationBeforeWarehouseConfirmationPublishesNoTotals() {
        var task = task(parameters("{\"minecraft:glass\":1}"));
        live.put(at(1), CacheSnapshot.EMPTY);
        assertEquals(TaskModuleState.RUNNING, task.start().state());
        task.requestStop();
        var stopped = task.tick();
        assertEquals(TaskModuleResult.failed("已取消仓库盘点"), stopped);
        assertSame(stopped, task.tick());
        assertThrows(IllegalStateException.class, task::result);
    }
}
