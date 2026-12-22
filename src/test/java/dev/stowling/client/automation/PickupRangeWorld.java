package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.*;
import static dev.stowling.client.automation.MaterialCollectionWorld.SITE;
import static dev.stowling.client.automation.WarehouseRangeDeliveryTest.Scenario.*;
import static dev.stowling.v2.model.RegionStorageMode.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/** Pickup receipts and real warehouse actions over the same simulated slots. */
public final class PickupRangeWorld implements PickupScan {
    public static void verify(String scenario, Path directory) throws Throwable {
        MinecraftTestBootstrap.initialize();
        var suite = new MaterialCollectionWorld.GameFixture().loadClass(PickupRangeWorld.class.getName());
        var constructor = suite.getDeclaredConstructor(Path.class);
        constructor.setAccessible(true);
        var method = suite.getDeclaredMethod(scenario);
        method.setAccessible(true);
        try {
            method.invoke(constructor.newInstance(directory));
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private final WarehouseRangeDeliveryTest.Scenario slots;
    private final IndependentClassificationWorld world;
    private final MaterialCollectionWorld game;
    private final UUID task = UUID.randomUUID();
    private final List<WorldScanResult.EntityHit> remaining = new ArrayList<>();
    private boolean cacheCycle;

    private PickupRangeWorld(Path directory) throws ReflectiveOperationException {
        slots = new WarehouseRangeDeliveryTest.Scenario(directory);
        world = slots.world;
        game = slots.game;
        world.registry.inventory().retainCollectionTasks(Set.of(task));
        world.registry.inventory().observe();
    }

    @Override
    public WorldScanResult drops(CoordinatePoint point, int radius) {
        return new WorldScanResult("", List.of(), remaining);
    }

    @Override
    public Vec3 playerPosition() { return new Vec3(world.position.x(), 64, 0); }

    private void collect(ItemStack... drops) {
        for (var drop : drops) {
            world.registry.inventory().recordPickup(task, MinecraftItemIdentity.key(drop), drop.getCount());
        }
        slots.carry(drops);
    }

    private TaskModuleResult run(ResourceReference destination, TaskModuleState expected) {
        var origin = world.point(START);
        var registry = world.registry;
        var workspace = new TaskRunWorkspace();
        workspace.inventoryAccount().usePickupReceipts(task);
        workspace.inventoryAccount().setAcceptsClassification(false);
        workspace.configureCleanup(world.cleanup);
        world.context = new TaskExecutionContext(registry.navigation(), registry.droppedItems(), registry.containerRegions(),
                registry.containerTransfers(), registry.containerWithdrawals(), registry.containerInspections(),
                registry.categoryMarkerCache(), registry.foodConsumption(), registry.categoryZones(), world.points,
                world.regions, world.zones, workspace, registry.inventory(), registry.storageAutomation(),
                world.warehouses, workspace.shulkerPolicy(), this);
        var step = cacheCycle ? TaskFlowTemplates.pickupToCache(origin, destination.encode(), Map.of()).getFirst()
                : TaskStep.action(task, ConfigValidator.DROPPED_ITEM_PICKUP, Map.of(
                        ConfigValidator.AREA_REF, origin, ConfigValidator.CACHE_LOCATION_REF, destination.encode()));
        var action = registry.create(step, world.context);
        var started = action.start();
        assertTrue(ClassificationTransfers.pending(started), started::message);
        var result = slots.finish(action, expected);
        if (expected == TaskModuleState.SUCCEEDED) {
            assertTrue(game.backpack.isEmpty() && workspace.managedItems().isEmpty());
        } else {
            assertTrue(workspace.retainsPickupCargoOnFailure());
        }
        return result;
    }

    private void coordinate() { loose(ResourceReference.parse(world.point(BIN))); }
    private void temporary() { loose(slots.region(BIN, false, BOX_PURE)); }

    private void loose(ResourceReference destination) {
        collect(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6));
        run(destination, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 9, STONE, 6), slots.stock(BIN));
        slots.actions(0, 1, BIN);
    }

    private void cacheMixed() {
        cacheCycle = true;
        mixed();
    }

    private void mixed() {
        collect(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6), new ItemStack(Items.DIRT, 3), slots.box());
        run(slots.region(BIN, true, BOX_MIXED), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(GLASS, 9, STONE, 6, DIRT, 3)), slots.boxes(BIN));
        slots.actions(1, 3, BIN, SITE, BIN);
    }

    private void pure() {
        collect(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6), slots.box(), slots.box());
        run(slots.region(BIN, true, BOX_PURE), TaskModuleState.SUCCEEDED);
        assertEquals(Set.of(Map.of(GLASS, 9), Map.of(STONE, 6)), Set.copyOf(slots.boxes(BIN)));
        slots.actions(2, 5, BIN, SITE, BIN, SITE, BIN);
    }

    private void preferHalf() {
        game.chest(BIN, slots.box());
        game.chest(NEXT, slots.box(new ItemStack(Items.DIRT, 3)));
        collect(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6));
        var ref = slots.warehouse(slots.region(BIN, true, BOX_MIXED), slots.region(NEXT, true, BOX_MIXED));
        run(ref, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of()), slots.boxes(BIN));
        assertEquals(List.of(Map.of(GLASS, 9, STONE, 6, DIRT, 3)), slots.boxes(NEXT));
        slots.actions(1, 5, BIN, NEXT, SITE, NEXT);
    }

    private void spareBoxes() {
        collect(new ItemStack(Items.GLASS, 7), slots.box(), slots.box(), slots.box());
        run(slots.region(BIN, true, BOX_MIXED), TaskModuleState.SUCCEEDED);
        assertEquals(2, Collections.frequency(slots.boxes(BIN), Map.of()));
        assertTrue(slots.boxes(BIN).contains(Map.of(GLASS, 7)));
        slots.actions(1, 3, BIN, SITE, BIN);
    }

    private void onlyBoxes() {
        collect(slots.box(), slots.box());
        run(slots.region(BIN, true, BOX_PURE), TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(), Map.of()), slots.boxes(BIN));
        slots.actions(0, 1, BIN);
    }

    private void missing() {
        collect(new ItemStack(Items.STONE, 8));
        var result = run(slots.region(BIN, true, BOX_MIXED), TaskModuleState.FAILED);
        assertTrue(result.message().contains("空盒"), result::message);
        assertEquals(Map.of(STONE, 8), MaterialCollectionWorld.counts(game.backpack));
        assertEquals(Map.of(STONE, 8), world.context.workspace().managedItems());
        assertTrue(slots.stock(BIN).isEmpty());
        slots.actions(0, 1, BIN);
    }

    private void noSite() throws ReflectiveOperationException {
        // Keep warehouse delivery and slot operations real. Only the site is unavailable.
        var warehouseField = IndependentClassificationWorld.class.getDeclaredField("warehouse");
        var containersField = IndependentClassificationWorld.class.getDeclaredField("containers");
        warehouseField.setAccessible(true);
        containersField.setAccessible(true);
        var warehouse = (MinecraftWarehouseManagement) warehouseField.get(world);
        var containers = (MinecraftContainerModule) containersField.get(world);
        var boxes = new ShulkerOperationsPort() {
            int attempts;
            public SiteCheckResult checkPlacementAvailability(SiteCheckRequest request) {
                return new SiteCheckResult(Availability.UNAVAILABLE, PlacementFailure.NO_VALID_SITE);
            }
            public CompletableFuture<PlaceResult> place(PlaceRequest request) {
                attempts++;
                assertEquals(new AreaBounds(18, 64, 0, 18, 64, 0), request.constraints().area());
                return CompletableFuture.completedFuture(new PlaceResult(PlaceStatus.FAILED,
                        PlacementFailure.NO_VALID_SITE, List.of(), null, request.boxes()));
            }
            public CompletableFuture<RecoverResult> recover(RecoverRequest request) {
                throw new AssertionError("未放置的盒子不能回收");
            }
        };
        world.registry.setStorageAutomation(new StorageAutomationPort() {
            public WarehouseModule warehouseManagement(TaskExecutionContext context) {
                return warehouse.requests(context, containers, boxes, target ->
                        MinecraftStorageAutomation.constraints(context.shulkerPolicy(), DIMENSION, target,
                                null, null, Set.of(), Set.of()), ref -> List.of());
            }
            public TaskModuleExecutor deposit(TaskExecutionContext c, ContainerTarget t, Map<String, Integer> items) {
                throw new AssertionError("无处放盒时不能改用散装");
            }
            public TaskModuleExecutor cleanup(TaskExecutionContext c) { throw new AssertionError(); }
        });
        world.cleanup = new TaskCleanupPolicy(null, null, List.of(), world.point(SITE));
        collect(new ItemStack(Items.GLASS, 7), slots.box());
        var before = MaterialCollectionWorld.counts(game.backpack);
        var result = run(slots.region(BIN, true, BOX_PURE), TaskModuleState.FAILED);
        assertTrue(result.message().contains("无法放置潜影盒"), result::message);
        assertEquals(before, MaterialCollectionWorld.counts(game.backpack));
        assertTrue(slots.stock(BIN).isEmpty());
        assertEquals(1, boxes.attempts);
        slots.actions(0, 1, BIN);
    }

    private void warehouse() {
        game.chest(BIN, new ItemStack(Items.GLASS, 63));
        slots.fillSlots(BIN, 26);
        var half = new ItemStack[27];
        Arrays.setAll(half, i -> new ItemStack(Items.GLASS, i == 26 ? 62 : 64));
        game.chest(NEXT, slots.box(half));
        slots.fillSlots(NEXT, 26);
        game.chest(PARTIAL, slots.box(new ItemStack(Items.DIRT, 4)));
        collect(new ItemStack(Items.GLASS, 8));
        run(slots.warehouse(slots.region(BIN, false, BOX_PURE), slots.region(NEXT, true, BOX_PURE),
                slots.region(PARTIAL, true, BOX_MIXED)), TaskModuleState.SUCCEEDED);
        assertEquals(64, slots.stock(BIN).get(GLASS));
        assertEquals(List.of(Map.of(GLASS, 1728)), slots.boxes(NEXT));
        assertEquals(List.of(Map.of(GLASS, 5, DIRT, 4)), slots.boxes(PARTIAL));
        slots.actions(2, 9, BIN, NEXT, SITE, NEXT, PARTIAL, SITE, PARTIAL);
    }

    private void justFull() {
        remaining.add(new WorldScanResult.EntityHit("minecraft:item", UUID.randomUUID(), new Vec3(2.5, 64, 0.5),
                new BlockPos(2, 64, 0), null, null, new WorldScanResult.Item(DIRT, 1)));
        var result = fill(TaskModuleState.FAILED);
        assertTrue(result.message().contains("均已满") && result.message().contains("1728"), result::message);
    }

    private void lastDrop() { fill(TaskModuleState.SUCCEEDED); }

    private TaskModuleResult fill(TaskModuleState expected) {
        var stacks = new ItemStack[27];
        Arrays.setAll(stacks, i -> new ItemStack(Items.GLASS, 64));
        collect(stacks);
        var result = run(slots.region(BIN, false, BOX_MIXED), expected);
        assertEquals(Map.of(GLASS, 1728), slots.stock(BIN));
        slots.actions(0, 1, BIN);
        return result;
    }

    private void supplied() {
        world.cleanup = new TaskCleanupPolicy(null, null, List.of(), world.point(SITE),
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, null));
        borrowBox();
    }

    private void supplyPoint() {
        world.cleanup = new TaskCleanupPolicy(null, null, List.of(world.point(EMPTY)), null);
        borrowBox();
    }

    private void borrowBox() {
        game.chest(EMPTY, slots.box());
        collect(new ItemStack(Items.GLASS, 7));
        run(slots.region(BIN, true, BOX_PURE), TaskModuleState.SUCCEEDED);
        assertTrue(slots.stock(EMPTY).isEmpty());
        assertEquals(List.of(Map.of(GLASS, 7)), slots.boxes(BIN));
        slots.actions(1, 5, BIN, EMPTY, SITE, BIN);
    }

    private void partialFailure() {
        game.chest(BIN, new ItemStack(Items.GLASS, 62));
        slots.fillSlots(BIN, 26);
        game.chest(NEXT);
        collect(new ItemStack(Items.GLASS, 8));
        var result = run(slots.warehouse(slots.region(BIN, true, NORMAL), slots.region(NEXT, true, BOX_PURE)),
                TaskModuleState.FAILED);
        assertTrue(result.message().contains("空盒") && result.message().contains("本轮已确认存入 2 个"), result::message);
        assertEquals(Map.of(GLASS, 6), MaterialCollectionWorld.counts(game.backpack));
        assertEquals(64, slots.stock(BIN).get(GLASS));
        assertTrue(slots.stock(NEXT).isEmpty());
        slots.actions(0, 2, BIN, NEXT);
    }
}
