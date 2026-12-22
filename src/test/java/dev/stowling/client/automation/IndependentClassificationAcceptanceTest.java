package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.*;
import static dev.stowling.client.automation.MaterialCollectionWorld.SITE;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.TaskRunState;
import dev.stowling.v2.runtime.modules.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BooleanSupplier;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(IndependentClassificationAcceptanceTest.Fixture.class)
class IndependentClassificationAcceptanceTest {
    private static final String GLASS = "minecraft:glass", STONE = "minecraft:stone";
    private static final int FULL = 27 * 64;
    @TempDir Path directory;
    private IndependentClassificationWorld world;
    private MaterialCollectionWorld game;

    @BeforeAll static void initialize() { MinecraftTestBootstrap.initialize(); }

    // The material suite's class loader supplies physical container and box actions. Each
    // invocation gets fresh slots, a fresh task manager and its own JUnit temporary directory.
    static final class Fixture implements InvocationInterceptor {
        private final Class<?> suite;
        Fixture() throws ClassNotFoundException {
            suite = new MaterialCollectionWorld.GameFixture().loadClass(
                    IndependentClassificationAcceptanceTest.class.getName());
        }
        public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> call,
                ExtensionContext context) throws Throwable {
            var constructor = suite.getDeclaredConstructor();
            constructor.setAccessible(true);
            var instance = constructor.newInstance();
            var setup = suite.getDeclaredMethod("setUp", Path.class);
            setup.setAccessible(true);
            var method = suite.getDeclaredMethod(call.getExecutable().getName(), call.getExecutable().getParameterTypes());
            method.setAccessible(true);
            invocation.skip();
            try {
                setup.invoke(instance, ((IndependentClassificationAcceptanceTest) context.getRequiredTestInstance()).directory);
                method.invoke(instance, call.getArguments().toArray());
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        }
        public void interceptTestTemplateMethod(Invocation<Void> invocation,
                ReflectiveInvocationContext<Method> call, ExtensionContext context) throws Throwable {
            interceptTestMethod(invocation, call, context);
        }
    }

    private void setUp(Path directory) throws ReflectiveOperationException {
        world = new IndependentClassificationWorld(directory);
        game = world.game;
    }

    @Test void fixedDeliveryUsesNoMarkersAndCombinesTwoKindsInOneTrip() {
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 12));
        var bin = new ContainerTarget(BIN, "minecraft:barrel");
        var policy = new WarehouseDeliveryPolicy(List.of(bin, bin), List.of(), null, false,
                WarehouseDeliveryPolicy.Priority.ROUTE_COST, WarehouseDeliveryPolicy.LocalFallback.DISABLED,
                new WarehouseDeliveryPolicy.Pause(null, false, false),
                new WarehouseDeliveryPolicy.Labels("配送", "货源", "已送", "未匹配位置"));
        var request = new WarehouseDelivery.Request(ResourceReference.parse("region:" + world.source.id()),
                List.of(), WarehouseDelivery.FailurePolicy.STOP, false, policy);
        var result = finish(world.delivery(request), TaskModuleState.SUCCEEDED);
        assertTrue(result.message().contains("已送 20 件"), result::message);
        assertFalse(result.message().contains("分类"));
        assertEquals(Map.of(GLASS, 8, STONE, 12), stock(BIN));
        assertTrue(stock(LEFT).isEmpty());
        assertEquals(List.of(LEFT), game.reads);
        assertEquals(List.of(LEFT, BIN), world.arrivals);
        assertEquals(2, game.visits.size());
        assertTrue(world.placements.isEmpty() && world.recoveries.isEmpty());
    }

    @Test void warehouseKeepsInspectedMenusForThreeTripsOfIntactBoxes() {
        var full = box(stacks(27));
        var id = MinecraftItemIdentity.key(full);
        var source = new net.minecraft.world.SimpleContainer(54);
        for (int i = 0; i < 54; i++) source.setItem(i, full.copy());
        game.containers.put(LEFT, source);
        game.chest(SECOND, Collections.nCopies(5, full).toArray(ItemStack[]::new));
        game.chest(BIN, stacks(27));
        var bins = java.util.stream.IntStream.range(20, 32).mapToObj(MaterialCollectionWorld::at).toList();
        for (var bin : bins) game.chest(bin, stacks(27));
        game.chest(bins.get(8));
        game.chest(bins.get(9), stacks(22));
        game.chest(bins.get(11));
        var storage = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
        var target = new ContainerTarget(BIN, "minecraft:barrel", null, storage);
        var area = new RegionDefinition(UUID.randomUUID(), "整盒库", bins.getFirst().x(), 64, 0,
                bins.getLast().x(), 64, 0, RegionStorageMode.BOX_PURE);
        world.regions.put(area.id(), area);
        var fallback = new WarehouseDeliveryPolicy.Target(ResourceReference.parse("region:" + area.id()),
                RegionStorageMode.BOX_PURE);
        var policy = new WarehouseDeliveryPolicy(List.of(target), List.of(fallback), null, false,
                WarehouseDeliveryPolicy.Priority.ROUTE_COST, WarehouseDeliveryPolicy.LocalFallback.DISABLED,
                new WarehouseDeliveryPolicy.Pause(null, false, false),
                new WarehouseDeliveryPolicy.Labels("配送", "货源", "已送", "未匹配位置"));
        var task = world.delivery(new WarehouseDelivery.Request(ResourceReference.parse("region:" + world.source.id()),
                List.of(), WarehouseDelivery.FailurePolicy.STOP, false, policy));
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertTrue(result.message().contains("已送 " + 59 * FULL + " 件，异常 0 条"), result::message);
        var expected = new ArrayList<>(bins);
        expected.add(bins.getLast()); // Only the last chest receives cargo on two trips.
        assertEquals(expected, game.opens.stream().filter(bins::contains).toList());
        assertEquals(1, Collections.frequency(game.opens, BIN));
        assertEquals(List.of(27, 5, 22, 5), game.visits.stream().filter(v -> !v.withdrawal())
                .map(v -> v.offered().get(id)).toList());
        var trips = new ArrayList<Integer>();
        boolean loading = false;
        for (var visit : game.visits) {
            if (visit.withdrawal()) {
                if (!loading) trips.add(0);
                trips.set(trips.size() - 1, trips.getLast() + visit.offered().get(id));
            }
            loading = visit.withdrawal();
        }
        assertEquals(List.of(27, 27, 5), trips);
        assertEquals(expected, world.arrivals.stream().filter(bins::contains).toList());
        assertEquals(27, stock(bins.get(8)).get(id));
        assertEquals(5, stock(bins.get(9)).get(id));
        assertEquals(27, stock(bins.get(11)).get(id));
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty() && game.backpack.isEmpty());
        assertEquals(0, game.placements);
        assertEquals(0, game.recoveries);
        assertNull(game.menus.menu());
    }

    private void glassBin(StoragePolicy policy) { world.bind(BIN, Blocks.GLASS.defaultBlockState(), policy); }
    private static StoragePolicy mixed(int slots, boolean refill) {
        return new StoragePolicy(StorageMode.MIXED, 0, true, null, refill, slots, null, refill);
    }
    private static ItemStack glass(int n) { return new ItemStack(Items.GLASS, n); }
    private static ItemStack[] stacks(int n) {
        return java.util.stream.IntStream.range(0, n).mapToObj(i -> glass(64)).toArray(ItemStack[]::new);
    }
    private static ItemStack box(ItemStack... contents) {
        var shell = new ItemStack(Items.SHULKER_BOX);
        if (contents.length > 0) shell.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(contents)));
        return shell;
    }
    private Map<String, Integer> stock(BlockPosition p) { return MaterialCollectionWorld.counts(game.containers.get(p)); }
    private List<Map<String, Integer>> offers(BlockPosition p, boolean take) {
        return game.visits.stream().filter(v -> v.at().equals(p) && v.withdrawal() == take)
                .map(MaterialCollectionWorld.Visit::offered).toList();
    }
    private List<Map<String, Integer>> boxesAt(BlockPosition p) {
        return game.containers.get(p).getItems().stream().filter(MinecraftItemIdentity::isBox)
                .map(MinecraftDroppedItemObserver::boxContents).toList();
    }
    private TaskModuleResult finish(TaskModuleExecutor task, TaskModuleState expected) {
        TaskModuleResult result = null;
        for (int tick = 0; tick < 600; tick++) {
            result = task.tick();
            if (!ClassificationTransfers.pending(result)) {
                assertEquals(expected, result.state(), result::message);
                assertTrue(task.safeToStop(), result::message);
                return result;
            }
        }
        throw new AssertionError("分类未结束：" + result + "，背包 " + MaterialCollectionWorld.counts(game.backpack));
    }
    private TaskModuleResult complete(boolean preprocess) {
        return finish(world.classification(preprocess), TaskModuleState.SUCCEEDED);
    }
    private void until(TaskModuleExecutor task, BooleanSupplier reached) {
        for (int i = 0; i < 300 && !reached.getAsBoolean(); i++) {
            var result = task.tick();
            assertTrue(ClassificationTransfers.pending(result), result::message);
        }
        assertTrue(reached.getAsBoolean(), "未到达指定搬运阶段");
    }
    private void anomaly(BlockPosition p, String reason) {
        assertTrue(world.manager.anomalies().stream().anyMatch(a ->
                a.location().equals(p.x() + ", " + p.y() + ", " + p.z()) && a.reason().contains(reason)),
                () -> world.manager.anomalies().toString());
    }
    private void overflow() {
        game.chest(OVERFLOW);
        world.parameters.put(TaskCleanupRouting.OVERFLOW_DESTINATION, world.point(OVERFLOW));
    }

    private StoragePolicy reservedGlass() {
        return new StoragePolicy(StorageMode.MIXED, 50, true, null, true,
                2, null, true, "fixed-loose");
    }

    private void overstock(int loose) {
        var contents = new ArrayList<ItemStack>();
        for (int i = 0; i < 26; i++) contents.add(box(stacks(27)));
        if (loose > 0) contents.add(glass(loose));
        game.chest(BIN, contents.toArray(ItemStack[]::new));
    }

    @ParameterizedTest @ValueSource(ints = {0, 20, 64})
    void orderedOverstockSendsOnlyRemainderAndLeavesWarehouseRecord(int loose) {
        var policy = reservedGlass();
        twoGlassZones(policy, StoragePolicy.DEFAULT);
        overstock(loose);
        lockAllBut(1, 1);
        game.chest(LEFT, glass(64));
        var result = complete(true);
        assertEquals(64, stock(BIN).get(GLASS));
        assertEquals(loose, stock(NEXT).getOrDefault(GLASS, 0));
        assertEquals(26, boxesAt(BIN).size());
        assertTrue(offers(BIN, true).isEmpty() && offers(LEFT, false).isEmpty());
        assertEquals(1, offers(LEFT, true).size());
        assertTrue(world.placements.isEmpty() && stock(ROBOT).isEmpty() && stock(OVERFLOW).isEmpty());
        assertTrue(result.message().contains("已分 64 件，异常 0 条"), result::message);
        var target = new ContainerTarget(BIN, "minecraft:barrel").withStandingArea(null, policy);
        assertEquals(CategoryOrganizationCheck.NEEDS_WORK,
                CategoryOrganizationCheck.inspect(world.context.workspace().warehouse(), target));
        assertEquals(stock(BIN), world.context.workspace().warehouse().contents(target).orElseThrow());
    }

    @Test void orderedOverstockDoesNotHoldBoxesOrRevisitAcrossBatches() {
        twoGlassZones(reservedGlass(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        overstock(64);
        lockAllBut(1, 1);
        game.chest(LEFT, box(stacks(27)), box(stacks(27)));
        var result = complete(false);
        assertEquals(1, Collections.frequency(game.reads, BIN));
        assertTrue(offers(BIN, true).isEmpty() && offers(LEFT, false).isEmpty());
        assertEquals(26, boxesAt(BIN).size());
        assertEquals(Collections.nCopies(2, Map.of(GLASS, FULL)), boxesAt(NEXT));
        assertTrue(result.message().contains("已分 3456 件，异常 0 条"), result::message);
    }

    @Test void orderedExcessLooseStockLeavesRoomForIncomingBoxWithoutMovingOldStock() {
        glassBin(reservedGlass());
        game.chest(BIN, stacks(3));
        game.chest(LEFT, box(stacks(27)));
        complete(false);
        assertEquals(192, stock(BIN).get(GLASS));
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
        assertTrue(offers(BIN, true).isEmpty() && world.placements.isEmpty());
    }

    @Test void orderedNoRoomForOverflowDoesNotRepeatWithdrawal() {
        glassBin(reservedGlass());
        overstock(64);
        overflow();
        game.chest(OVERFLOW, stacks(27));
        lockAllBut(1, 1);
        game.chest(LEFT, glass(64));
        var result = complete(false);
        assertEquals(1, offers(LEFT, true).size());
        assertEquals(64, stock(LEFT).get(GLASS));
        assertEquals(26, boxesAt(BIN).size());
        assertTrue(result.message().contains("已退回待分类区"), result::message);
    }

    @Test void orderedStopFinishesDeliveryWithoutTakingExcess() {
        glassBin(reservedGlass());
        overstock(32);
        overflow();
        game.chest(LEFT, glass(64));
        var task = world.classification(false);
        until(task, () -> !offers(BIN, false).isEmpty());
        task.requestStop();
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(64, stock(BIN).get(GLASS));
        assertEquals(32, stock(OVERFLOW).get(GLASS));
        assertTrue(offers(BIN, true).isEmpty() && game.backpack.isEmpty());
    }

    @Test void orderedUncertainFillStopsBeforeAnyOverflowDelivery() {
        glassBin(reservedGlass());
        overstock(32);
        overflow();
        game.chest(LEFT, glass(64));
        game.fault = new MaterialCollectionWorld.Fault(BIN, false, 12, 1, false);
        var result = finish(world.classification(false), TaskModuleState.FAILED);
        assertEquals(Map.of(GLASS, 1), result.unconfirmed());
        assertEquals(1, Collections.frequency(game.opens, BIN));
        assertNull(game.menus.menu());
        assertTrue(result.message().contains("已分 12 件"), result::message);
        assertTrue(offers(OVERFLOW, false).isEmpty() && offers(BIN, true).isEmpty());
        assertTrue(world.context.workspace().warehouse().contents(
                new ContainerTarget(BIN, "minecraft:barrel")).isEmpty());
    }

    @Test void orderedNormalDepositDoesNotStartOrganizationOrBorrowShell() {
        glassBin(reservedGlass());
        game.chest(BIN, box(stacks(27)));
        game.chest(LEFT, glass(50));
        complete(false);
        assertEquals(50, stock(BIN).get(GLASS));
        assertTrue(world.placements.isEmpty() && offers(BIN, true).isEmpty());
    }

    @Test void yieldPutsEmptyShellsAwayBeforeResuming() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, box(), box(), box());
        game.chest(EMPTY);
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        lockAllBut(0, 2);
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        until(task, () -> !offers(LEFT, true).isEmpty());
        task.requestYield(false);
        until(task, task::yielded);
        assertEquals(0, game.backpack.countItem(Items.SHULKER_BOX));
        assertEquals(Map.of(MinecraftItemIdentity.key(box()), 2), stock(EMPTY));
        task.resumeTurn();
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(MinecraftItemIdentity.key(box()), 3), stock(EMPTY));
    }

    @Test void yieldFinishesCurrentLoadBeforeFetchingMore() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN);
        game.chest(LEFT, glass(64), glass(5));
        lockAllBut(1, 1);
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        until(task, () -> !offers(LEFT, true).isEmpty());
        task.requestYield(false);
        until(task, task::yielded);
        assertEquals(Map.of(GLASS, 64), stock(BIN));
        assertEquals(Map.of(GLASS, 5), stock(LEFT));
        task.resumeTurn();
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 69), stock(BIN));
    }

    @Test void eatingAfterTheLastDeliveryEndsAtTheBinWithoutReopeningSources() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(8));
        game.chest(SECOND);
        classifyWithMeal(BIN, () -> {});
        assertEquals(1, Collections.frequency(game.reads, SECOND));
        assertEquals(Map.of(GLASS, 8), stock(BIN));
        assertEquals(BIN, world.position);
    }

    private void classifyWithMeal(BlockPosition mealPosition, Runnable atMeal) {
        world.configure(false);
        var sorting = new TaskDefinition(UUID.randomUUID(), "分类", TaskPriority.NORMAL, false, List.of(world.step),
                null, null, false, false, null, world.cleanup);
        var meal = new TaskDefinition(UUID.randomUUID(), "进食", TaskPriority.URGENT, false,
                List.of(TaskStep.action(UUID.randomUUID(), TaskModuleIds.EAT_FOOD, Map.of())),
                null, null, false, false, null, null, new AutoEatOptions(false, null, 64));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.copyOf(world.points.values()),
                List.of(sorting, meal), List.of(world.source), List.of(world.zone));
        var factories = new ArrayList<>(StandardTaskModuleFactories.create());
        factories.removeIf(f -> f.moduleId().equals(TaskModuleIds.EAT_FOOD));
        var meals = new ArrayList<BlockPosition>();
        factories.add(new TaskModuleRuntimeFactory() {
            public String moduleId() { return TaskModuleIds.EAT_FOOD; }
            public TaskModuleExecutor create(TaskStep step, TaskExecutionContext context) {
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() {
                        meals.add(world.position);
                        atMeal.run();
                        return TaskModuleResult.succeeded("已进食");
                    }
                    public TaskModuleResult tick() { return start(); }
                    public void cancel() {}
                };
            }
        });
        var ports = world.registry;
        var registry = new TaskModuleRuntimeRegistry(ports.navigation(), ports.droppedItems(), ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), ports.categoryZones(), factories);
        registry.setStorageAutomation(ports.storageAutomation());
        var manager = new dev.stowling.v2.runtime.TaskRunManager(ports.navigation(), registry);
        manager.start(sorting, config, null);
        for (int i = 0; i < 100 && offers(LEFT, true).isEmpty(); i++) manager.tick();
        assertFalse(offers(LEFT, true).isEmpty());
        manager.start(meal, config, null);
        for (int i = 0; i < 150 && manager.pendingTask(sorting.id()).isPresent(); i++) manager.tick();
        assertEquals(List.of(mealPosition), meals, () -> manager.runs().toString());
        assertTrue(manager.runs().stream().anyMatch(r -> r.taskId().equals(sorting.id())
                && r.state() == TaskRunState.SUCCEEDED), () -> manager.runs().toString());
        assertEquals(1, Collections.frequency(game.reads, LEFT));
    }

    @Test void mealResumeKeepsConfirmedTemporaryCargoWithoutRecountingIt() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(8));
        overflow();
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        yieldAfterWithdrawal(task, 1);
        assertEquals(Map.of(GLASS, 8), stock(LEFT));
        task.resumeAfterFood();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(1, Collections.frequency(game.reads, LEFT));
        assertEquals(Map.of(GLASS, 8), stock(OVERFLOW));
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
        assertTrue(result.message().contains("已分 8 件，异常 0 条"), result::message);
    }

    @Test void rechecksTheSourceWhenFoodRestockChangedItsContents() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(8));
        game.chest(SECOND, glass(12));
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        until(task, () -> !offers(SECOND, true).isEmpty());
        task.requestYield(false);
        until(task, task::yielded);
        game.chest(LEFT, glass(5));
        world.context.workspace().warehouse().observe(new ContainerTarget(LEFT, "minecraft:chest"), Map.of(GLASS, 5));
        task.resumeAfterFood();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(2, Collections.frequency(game.reads, LEFT));
        assertEquals(List.of(Map.of(GLASS, 5)), offers(LEFT, true));
        assertEquals(Map.of(GLASS, 17), stock(BIN));
        assertTrue(result.message().contains("已分 17 件，异常 0 条"), result::message);
    }

    private void yieldAfterWithdrawal(TaskModuleExecutor.Yieldable task, int visits) {
        until(task, () -> offers(LEFT, true).size() == visits);
        task.requestYield(false);
        until(task, task::yielded);
    }

    @Test void recentSourceIsCheckedOnWithdrawalAndNewGoodsJoinTheSameTrip() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 12));
        var task = world.classification(false);
        world.context.workspace().warehouse().observe(new ContainerTarget(LEFT, "minecraft:chest"),
                CacheSnapshot.from(54, List.of(glass(8))));
        finish(task, TaskModuleState.SUCCEEDED);
        assertTrue(stock(LEFT).isEmpty());
        assertEquals(Map.of(GLASS, 8), stock(BIN));
        assertEquals(Map.of(STONE, 12), stock(NEXT));
        assertEquals(0, Collections.frequency(game.reads, LEFT));
        assertEquals(1, Collections.frequency(world.arrivals, LEFT));
        assertEquals(2, offers(LEFT, true).size());
        assertEquals(4, game.visits.size());
        assertTrue(world.placements.isEmpty() && world.recoveries.isEmpty());
    }

    @Test void resumedSourceUsesACompleteReadFromTheInterveningTurn() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(8));
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        yieldAfterWithdrawal(task, 1);
        game.chest(LEFT, glass(12));
        world.context.workspace().warehouse().observe(new ContainerTarget(LEFT, "minecraft:chest"),
                CacheSnapshot.from(54, List.of(glass(12))));
        task.resumeTurn();
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 20), stock(BIN));
        assertEquals(1, Collections.frequency(game.reads, LEFT));
        assertEquals(2, Collections.frequency(world.arrivals, LEFT));
        assertEquals(4, game.visits.size());
        assertTrue(world.placements.isEmpty() && world.recoveries.isEmpty());
    }

    @Test void resumeCombinesPickupWithRemainingStockOnEveryTurn() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(64), glass(5));
        lockAllBut(1, 1);
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        yieldAfterWithdrawal(task, 1);
        game.chest(LEFT, glass(17));
        task.resumeTurn();
        yieldAfterWithdrawal(task, 2);
        assertEquals(List.of(Map.of(GLASS, 64), Map.of(GLASS, 17)), offers(BIN, false));
        game.chest(SECOND, glass(8));
        task.resumeTurn();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 89), stock(BIN));
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty());
        assertEquals(3, Collections.frequency(game.reads, LEFT));
        assertEquals(1, Collections.frequency(game.reads, SECOND));
        assertTrue(result.message().contains("已分 89 件，异常 0 条"), result::message);
    }

    @Test void resumePrepacksNewPickupTogetherWithExistingStacks() {
        glassBin(mixed(1, false));
        stoneBin();
        game.chest(SECOND, new ItemStack(Items.STONE, 1));
        game.chest(LEFT, stacks(26));
        var task = (TaskModuleExecutor.Yieldable) world.classification(true);
        until(task, () -> !offers(SECOND, true).isEmpty());
        task.requestYield(false);
        until(task, task::yielded);
        game.chest(SECOND, glass(64), box());
        task.resumeTurn();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
        assertTrue(stock(SECOND).isEmpty() && stock(LEFT).isEmpty());
        assertTrue(result.message().contains("已分 1729 件，异常 0 条"), result::message);
    }

    @Test void resumeOnlyTakesNewUnitsOfReturnedItem() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, new ItemStack(Items.STONE, 7));
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        yieldAfterWithdrawal(task, 1);
        assertEquals(Map.of(STONE, 7), stock(LEFT));
        game.chest(LEFT, new ItemStack(Items.STONE, 10), glass(12));
        task.resumeTurn();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(STONE, 7), Map.of(STONE, 3, GLASS, 12)), offers(LEFT, true));
        assertEquals(Map.of(STONE, 10), stock(LEFT));
        assertTrue(result.message().contains("已分 12 件，异常 2 条"), result::message);
        assertTrue(result.message().contains("已退回待分类区 {minecraft:stone=10}"), result::message);
    }

    @Test void resumeDoesNotFetchStaleStockWhenChestIsBlocked() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(64), glass(5));
        lockAllBut(1, 1);
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        yieldAfterWithdrawal(task, 1);
        world.blocked.addAll(List.of(LEFT, RIGHT));
        game.chest(SECOND, glass(8));
        task.resumeTurn();
        var result = finish(task, TaskModuleState.FAILED);
        assertEquals(List.of(Map.of(GLASS, 64)), offers(LEFT, true));
        assertEquals(Map.of(GLASS, 72), stock(BIN));
        assertTrue(result.message().contains("未核对来源箱"), result::message);
    }

    @Test void resumeKeepsReservedShellAndOnlyStoresNewSurplus() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, box(), box());
        game.chest(EMPTY);
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), true, 1));
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        yieldAfterWithdrawal(task, 1);
        game.chest(LEFT, box(), box(), box());
        task.resumeTurn();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        String shell = MinecraftItemIdentity.key(box());
        assertEquals(Map.of(shell, 1), stock(LEFT));
        assertEquals(Map.of(shell, 3), stock(EMPTY));
        assertTrue(result.message().contains("按上限保留空盒 1 个"), result::message);
    }

    @Test void resumeCanStopDuringStocktakeWithoutLosingProgress() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(12));
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        yieldAfterWithdrawal(task, 1);
        game.chest(LEFT, glass(10));
        game.chest(SECOND, glass(5));
        task.resumeTurn();
        until(task, () -> game.reads.contains(SECOND));
        task.requestStop();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertTrue(result.message().contains("分类已停止。已分 12 件"), result::message);
        assertEquals(Map.of(GLASS, 10), stock(LEFT));
        assertEquals(Map.of(GLASS, 5), stock(SECOND));
    }

    private void stoneBin() {
        world.bind(NEXT, Blocks.STONE.defaultBlockState(), StoragePolicy.DEFAULT);
        game.chest(NEXT);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void skipsConfirmedFullBinsAcrossSourceBatches(boolean packed) {
        glassBin(packed ? new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null) : StoragePolicy.DEFAULT);
        var filled = stacks(27);
        if (!packed) filled[0] = glass(62);
        game.chest(BIN, filled);
        game.chest(LEFT, glass(64), glass(5));
        lockAllBut(1, 1);
        overflow();
        var task = world.classification(false);
        until(task, () -> !offers(OVERFLOW, false).isEmpty());
        long reads = game.reads.stream().filter(BIN::equals).count();
        int deposits = offers(BIN, false).size();
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(reads, game.reads.stream().filter(BIN::equals).count());
        assertEquals(deposits, offers(BIN, false).size());
        assertEquals(Map.of(GLASS, packed ? 69 : 67), stock(OVERFLOW));
        assertTrue(stock(LEFT).isEmpty());
    }

    @Test void unpacksLaterSourceBoxesAwayFromTheConfirmedFullBin() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(64));
        game.chest(SECOND, box(glass(12)));
        lockAllBut(1, 2);
        overflow();
        complete(false);
        assertEquals(List.of(SECOND), world.placements.stream().map(p -> p.constraints().anchor()).toList());
        assertEquals(1, offers(BIN, false).size());
        assertEquals(76, stock(OVERFLOW).get(GLASS));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void mergesIncomingHalvesBeforeStoringAnotherBox(boolean outside) {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null, false, null,
                outside ? world.point(PARTIAL) : null));
        overflow();
        game.chest(BIN);
        if (outside) game.chest(PARTIAL, box(stacks(26)));
        game.chest(LEFT, box(glass(40)), box(glass(40)));
        var result = complete(false);
        if (outside) {
            assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
            assertEquals(List.of(Map.of(GLASS, 16)), boxesAt(PARTIAL));
        } else {
            assertEquals(List.of(Map.of(GLASS, 80)), boxesAt(BIN));
        }
        assertEquals(List.of(Map.of()), boxesAt(OVERFLOW));
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty(), result::message);
        assertTrue(result.message().contains("已分 81 件"), result::message);
    }

    private void twoGlassZones(StoragePolicy first, StoragePolicy second) {
        twoZones(first, Blocks.GLASS, second);
    }

    private void twoZones(StoragePolicy first, net.minecraft.world.level.block.Block secondSample, StoragePolicy second) {
        var a = new CategoryZoneDefinition(UUID.randomUUID(), "A", List.of(
                world.binding(BIN, Blocks.GLASS.defaultBlockState(), first)));
        var b = new CategoryZoneDefinition(UUID.randomUUID(), "B", List.of(
                world.binding(NEXT, secondSample.defaultBlockState(), second)));
        world.zones.put(a.id(), a);
        world.zones.put(b.id(), b);
        world.parameters.put(ContainerCacheRefresh.TARGET_REFS,
                "[\"category-zone:" + a.id() + "\",\"category-zone:" + b.id() + "\"]");
        game.chest(NEXT);
        game.chest(ROBOT);
        world.parameters.put(TaskCleanupRouting.ROBOT_WAREHOUSE, world.point(ROBOT));
        overflow();
    }

    private void filledMixedChest(ItemStack last) {
        var chest = new net.minecraft.world.SimpleContainer(54);
        for (int i = 0; i < 27; i++) chest.setItem(i, glass(64));
        for (int i = 27; i < 53; i++) chest.setItem(i, box(stacks(27)));
        chest.setItem(53, last);
        game.containers.put(BIN, chest);
    }

    private StoragePolicy orderedMixed() {
        return new StoragePolicy(StorageMode.MIXED, 50, true, null, false, 27, null, false, "fixed-loose");
    }

    @Test void sendsFourKindsOfRailsInOneRunWithoutRevisitingFullMixedChests() {
        var rails = List.of(Blocks.RAIL, Blocks.POWERED_RAIL, Blocks.DETECTOR_RAIL, Blocks.ACTIVATOR_RAIL);
        var bulk = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
        var ordinary = new ArrayList<CategoryBindingDefinition>();
        var storage = new ArrayList<CategoryBindingDefinition>();
        var loads = new ArrayList<ItemStack>();
        for (int i = 0; i < rails.size(); i++) {
            var sample = rails.get(i).defaultBlockState();
            var at = MaterialCollectionWorld.at(10 + i);
            ordinary.add(world.binding(at, sample, orderedMixed()));
            var stack = new ItemStack(rails.get(i).asItem(), 64);
            var full = box(Collections.nCopies(27, stack).toArray(ItemStack[]::new));
            loads.add(full);
            var chest = new net.minecraft.world.SimpleContainer(54);
            game.containers.put(at, chest);
            // The last type can still fill one box slot after the other three are full.
            for (int n = 0; n < (i == 3 ? 53 : 54); n++) chest.setItem(n, n < 27 ? stack.copy() : full.copy());
            for (int j = 0; j < 2; j++) {
                var bin = MaterialCollectionWorld.at(20 + i * 2 + j);
                storage.add(world.binding(bin, sample, bulk));
                game.containers.put(bin, new net.minecraft.world.SimpleContainer(54));
            }
        }
        var a = new CategoryZoneDefinition(UUID.randomUUID(), "普通区", ordinary);
        var b = new CategoryZoneDefinition(UUID.randomUUID(), "大宗区", storage);
        world.zones.put(a.id(), a);
        world.zones.put(b.id(), b);
        world.parameters.put(ContainerCacheRefresh.TARGET_REFS,
                "[\"category-zone:" + a.id() + "\",\"category-zone:" + b.id() + "\"]");
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        // Rotate through all four kinds, refilling the source during each pause.
        for (int batch = 0; batch < 16; batch++) {
            var boxes = new ItemStack[27];
            for (int n = 0; n < boxes.length; n++) boxes[n] = loads.get((batch + n) % 4);
            game.chest(LEFT, boxes);
            if (batch > 0) task.resumeTurn();
            if (batch < 15) yieldAfterWithdrawal(task, batch + 1);
        }
        var result = finish(task, TaskModuleState.SUCCEEDED);
        for (int i = 0; i < rails.size(); i++) {
            var at = MaterialCollectionWorld.at(10 + i);
            assertEquals(1, Collections.frequency(game.reads, at));
            assertEquals(i == 3 ? 1 : 0, offers(at, false).size());
            assertTrue(offers(at, true).isEmpty());
            var key = MinecraftItemIdentity.key(loads.get(i));
            assertEquals(Map.of(key, 54), stock(MaterialCollectionWorld.at(20 + i * 2)));
            assertEquals(Map.of(key, i == 3 ? 53 : 54), stock(MaterialCollectionWorld.at(21 + i * 2)));
        }
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
        assertTrue(result.message().contains("已分 " + 432 * FULL + " 件，异常 0 条"), result::message);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void exchangesFullBoxForMatchingPartialBeforeNextZone(boolean preprocess) {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        var partial = box(glass(37));
        filledMixedChest(partial.copy());
        var full = box(stacks(27));
        game.chest(LEFT, full);
        var result = complete(preprocess);
        assertEquals(FULL, stock(BIN).get(GLASS));
        assertEquals(Collections.nCopies(27, Map.of(GLASS, FULL)), boxesAt(BIN));
        assertEquals(List.of(Map.of(GLASS, 37)), boxesAt(NEXT));
        assertEquals(List.of(Map.of(MinecraftItemIdentity.key(partial), 1)), offers(BIN, true));
        assertEquals(List.of(Map.of(MinecraftItemIdentity.key(full), 1)), offers(BIN, false));
        assertEquals(1, Collections.frequency(game.reads, BIN));
        assertTrue(world.placements.isEmpty() && game.backpack.isEmpty());
        assertFalse(game.reads.contains(ROBOT));
        assertTrue(stock(OVERFLOW).isEmpty());
        assertTrue(result.message().contains("已分 1728 件，异常 0 条"), result::message);
    }

    @Test void routesFullBoxesPastAFullMatchingZoneAndKeepsExternalHalfStorage() {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null,
                false, null, world.point(PARTIAL)));
        game.chest(PARTIAL);
        filledMixedChest(box(glass(17)));
        game.chest(LEFT, box(stacks(27)), box(stacks(27)));
        var result = complete(true);
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(NEXT));
        assertEquals(List.of(Map.of(GLASS, 17)), boxesAt(PARTIAL));
        assertTrue(world.placements.isEmpty() && stock(ROBOT).isEmpty());
        assertTrue(result.message().contains("已分 3456 件，异常 0 条"), result::message);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void mergesTwoPartialBoxesInFullMixedChest(boolean preprocess) {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        filledMixedChest(box(stacks(26)));
        game.backpack.setItem(9, box(glass(64), glass(32)));
        var result = complete(preprocess);
        assertEquals(Collections.nCopies(27, Map.of(GLASS, FULL)), boxesAt(BIN));
        assertEquals(List.of(Map.of(GLASS, 32)), boxesAt(NEXT));
        assertEquals(List.of(Map.of(GLASS, 64)), offers(SITE, true));
        assertEquals(2, world.placements.size());
        assertTrue(stock(ROBOT).isEmpty() && game.backpack.isEmpty());
        assertTrue(result.message().contains("已分 96 件，异常 0 条"), result::message);
    }

    @Test void returnsBorrowedHalfIfExchangeDepositFails() {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        filledMixedChest(box(glass(12)));
        game.chest(LEFT, box(stacks(27)));
        game.fault = new MaterialCollectionWorld.Fault(BIN, false, 0, 0, false);
        var result = finish(world.classification(true), TaskModuleState.FAILED);
        assertTrue(boxesAt(BIN).contains(Map.of(GLASS, 12)));
        assertTrue(stock(NEXT).isEmpty() && stock(ROBOT).isEmpty());
        assertEquals(1, game.backpack.countItem(Items.SHULKER_BOX));
        assertTrue(result.message().contains("已分 0 件"), result::message);
    }

    @Test void routesOnlyLooseRemainderToSecondZoneBeforeRobot() {
        twoGlassZones(StoragePolicy.DEFAULT, StoragePolicy.DEFAULT);
        var first = stacks(27);
        first[0] = glass(60);
        game.chest(BIN, first);
        game.chest(LEFT, glass(8));
        var result = complete(true);
        assertEquals(FULL, stock(BIN).get(GLASS));
        assertEquals(4, stock(NEXT).get(GLASS));
        assertTrue(stock(ROBOT).isEmpty() && game.backpack.isEmpty());
        assertTrue(result.message().contains("已分 8 件，异常 0 条"), result::message);
    }

    @Test void keepsUnconfirmedExchangeOnSite() {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        filledMixedChest(box(glass(25)));
        game.chest(LEFT, box(stacks(27)));
        game.fault = new MaterialCollectionWorld.Fault(BIN, false, 0, 1, false);
        var result = finish(world.classification(true), TaskModuleState.FAILED);
        assertEquals(Map.of(MinecraftItemIdentity.key(box(stacks(27))), 1), result.unconfirmed());
        assertEquals(1, offers(BIN, false).size());
        assertEquals(2, game.backpack.countItem(Items.SHULKER_BOX));
        assertTrue(stock(NEXT).isEmpty() && stock(ROBOT).isEmpty());
    }

    @Test void skipsUnrelatedPartialAndUsesRobotOnlyAfterBothZonesAreFull() {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        filledMixedChest(box(new ItemStack(Items.STONE, 10)));
        game.chest(NEXT, Collections.nCopies(27, box(stacks(27))).toArray(ItemStack[]::new));
        game.chest(LEFT, box(stacks(27)));
        var result = complete(true);
        assertTrue(offers(BIN, true).isEmpty() && offers(NEXT, true).isEmpty());
        assertTrue(game.reads.indexOf(BIN) < game.reads.indexOf(NEXT));
        assertTrue(game.reads.indexOf(NEXT) < game.reads.indexOf(ROBOT));
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(ROBOT));
        assertTrue(result.message().contains("已分 1728 件，异常 0 条"), result::message);
    }

    @Test void unpacksIncomingFullBoxIntoAllReservedLooseSlotsBeforeRobot() {
        glassBin(orderedMixed());
        filledMixedChest(box(stacks(27)));
        for (int i = 0; i < 27; i++) game.containers.get(BIN).setItem(i, ItemStack.EMPTY);
        game.chest(LEFT, box(stacks(27)));
        game.chest(ROBOT);
        world.parameters.put(TaskCleanupRouting.ROBOT_WAREHOUSE, world.point(ROBOT));
        game.chest(EMPTY);
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));

        var result = complete(true);
        assertEquals(FULL, stock(BIN).get(GLASS));
        assertEquals(Collections.nCopies(27, Map.of(GLASS, FULL)), boxesAt(BIN));
        assertEquals(List.of(Map.of(GLASS, FULL)), offers(SITE, true));
        assertTrue(offers(BIN, true).isEmpty() && !game.reads.contains(ROBOT));
        assertEquals(List.of(Map.of()), boxesAt(EMPTY));
        assertTrue(game.backpack.isEmpty());
        // The empty shell delivered to its warehouse also counts as one item.
        assertTrue(result.message().contains("已分 1729 件，异常 0 条"), result::message);
    }

    @Test void finishesDirectStopsBeforeUnpackingAndBeforeFetchingTheNextLoad() {
        twoZones(orderedMixed(), Blocks.STONE, StoragePolicy.DEFAULT);
        filledMixedChest(box(stacks(27)));
        game.containers.get(BIN).setItem(0, ItemStack.EMPTY);
        lockAllBut(2, 0);
        game.backpack.setItem(9, box(stacks(27)));
        game.backpack.setItem(10, new ItemStack(Items.STONE, 64));
        game.chest(LEFT, new ItemStack(Items.STONE, 6));

        var task = world.classification(true);
        until(task, () -> game.reads.contains(BIN));
        assertTrue(game.visits.isEmpty() && world.placements.isEmpty());
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(send(NEXT, STONE, 64), game.visits.getFirst());
        assertEquals(take(SITE, Map.of(GLASS, 64)), game.visits.get(1));
        assertEquals(send(BIN, GLASS, 64), game.visits.get(2));
        assertEquals(FULL, stock(BIN).get(GLASS));
        assertEquals(70, stock(NEXT).get(STONE));
        assertEquals(List.of(Map.of(GLASS, FULL - 64)), boxesAt(ROBOT));
        assertTrue(result.message().contains("已分 1798 件，异常 0 条"), result::message);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void fillsRemainingLooseSlotsAcrossSeveralUnpackingTrips(boolean preprocess) {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        filledMixedChest(box(stacks(27)));
        game.containers.get(BIN).setItem(0, ItemStack.EMPTY);
        game.containers.get(BIN).setItem(1, glass(50));
        lockAllBut(2, 0);
        game.chest(LEFT, box(stacks(27)));

        var result = complete(preprocess);
        assertEquals(List.of(Map.of(GLASS, 64), Map.of(GLASS, 14)), offers(SITE, true));
        assertEquals(FULL, stock(BIN).get(GLASS));
        assertEquals(List.of(Map.of(GLASS, FULL - 78)), boxesAt(NEXT));
        assertTrue(result.message().contains("已分 1728 件，异常 0 条"), result::message);
    }

    @Test void keepsTheIncomingBoxWhenOnlyHotbarSlotsAreAvailable() {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        filledMixedChest(box(stacks(27)));
        game.containers.get(BIN).setItem(0, ItemStack.EMPTY);
        lockAllBut(0, 2);
        game.backpack.setItem(8, box(stacks(27)));

        var result = finish(world.classification(true), TaskModuleState.FAILED);
        assertTrue(result.message().contains("拆盒"), result::message);
        assertTrue(world.placements.isEmpty() && !game.reads.contains(ROBOT));
        assertTrue(MinecraftItemIdentity.isBox(game.backpack.getItem(8)));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void takesOnlyMissingLooseItemsFromFullBoxBeforeNextZone(boolean preprocess) {
        twoGlassZones(orderedMixed(), new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        filledMixedChest(box(stacks(27)));
        game.containers.get(BIN).setItem(0, glass(50));
        game.chest(LEFT, box(stacks(27)));

        var result = complete(preprocess);
        assertEquals(FULL, stock(BIN).get(GLASS));
        assertEquals(List.of(Map.of(GLASS, 14)), offers(SITE, true));
        assertEquals(List.of(Map.of(GLASS, FULL - 14)), boxesAt(NEXT));
        assertTrue(stock(ROBOT).isEmpty() && game.backpack.isEmpty());
        assertTrue(result.message().contains("已分 1728 件，异常 0 条"), result::message);
    }

    @Test void picksOneReceiverThatCanTakeTheWholePartial() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        game.chest(BIN, box(stacks(26)), box(glass(30)));
        game.chest(LEFT, box(glass(64), glass(12)));
        overflow();
        complete(true);
        assertEquals(List.of(Map.of(GLASS, 26 * 64), Map.of(GLASS, 106)), boxesAt(BIN));
        assertEquals(2, world.recoveries.size());
        assertEquals(1, offers(BIN, true).size());
        assertEquals(1, offers(BIN, false).size());
        // Inspect the destination, drain the incoming box, borrow the receiver, fill it and return it.
        assertEquals(List.of(LEFT, BIN, SITE, BIN, SITE, BIN, OVERFLOW), world.arrivals);
        assertEquals(1, Collections.frequency(game.reads, BIN));
        assertEquals(2, world.placements.size());
        assertEquals(List.of(Map.of()), boxesAt(OVERFLOW));
    }

    @Test void partialSuppliesOnlyMissingLooseQuotaAndStoresRemainderIntact() {
        glassBin(orderedMixed());
        filledMixedChest(box(stacks(27)));
        game.containers.get(BIN).setItem(0, glass(50));
        game.containers.get(BIN).setItem(53, ItemStack.EMPTY);
        game.chest(LEFT, box(glass(40)));
        var result = complete(true);
        assertEquals(FULL, stock(BIN).get(GLASS));
        assertTrue(boxesAt(BIN).contains(Map.of(GLASS, 26)));
        assertEquals(List.of(Map.of(GLASS, 14)), offers(SITE, true));
        assertEquals(1, world.placements.size());
        assertTrue(result.message().contains("已分 40 件，异常 0 条"), result::message);
    }

    @Test void mergesIntoAnotherCategoryBinWithNoSpareCargoSlot() {
        var policy = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
        glassBin(policy);
        world.bind(NEXT, Blocks.GLASS.defaultBlockState(), policy);
        game.chest(BIN);
        game.chest(NEXT, box(glass(44)));
        game.chest(LEFT, box(glass(32)));
        overflow();
        lockAllBut(1, 2);
        complete(false);
        assertTrue(stock(BIN).isEmpty());
        assertEquals(List.of(Map.of(GLASS, 76)), boxesAt(NEXT));
        assertEquals(List.of(Map.of()), boxesAt(OVERFLOW));
    }

    private void lockAllBut(int cargoSlots, int hotbarSlots) {
        var inventory = world.registry.inventory();
        for (int i = 0; i < 36; i++) {
            if (i < 9 - hotbarSlots || i >= 9 + cargoSlots) game.backpack.setItem(i, new ItemStack(Items.BREAD, 64));
        }
        inventory.observe();
        for (int i = 0; i < 36; i++) {
            if (i < 9 - hotbarSlots || i >= 9 + cargoSlots) inventory.setLocked(inventory.view(false, true, Map.of()).revision(), i, true);
        }
    }

    private MaterialCollectionWorld.Visit take(BlockPosition source, Map<String, Integer> items) {
        return new MaterialCollectionWorld.Visit(source, true, items);
    }

    private MaterialCollectionWorld.Visit send(BlockPosition target, String item, int count) {
        return new MaterialCollectionWorld.Visit(target, false, Map.of(item, count));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void takesAllFittingItemsFromOneChestBeforeDelivering(boolean preprocess) {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        game.chest(LEFT, glass(17), new ItemStack(Items.STONE, 6));
        complete(preprocess);
        assertEquals(List.of(take(LEFT, Map.of(GLASS, 17, STONE, 6)),
                send(BIN, GLASS, 17), send(NEXT, STONE, 6)), game.visits);
    }

    @Test void loadsBothSourcesBeforeVisitingEitherDestination() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        game.chest(LEFT, glass(17));
        game.chest(SECOND, new ItemStack(Items.STONE, 6));
        complete(false);
        assertEquals(List.of(take(SECOND, Map.of(STONE, 6)), take(LEFT, Map.of(GLASS, 17)),
                send(BIN, GLASS, 17), send(NEXT, STONE, 6)), game.visits);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void routesIndependentGoodsByStandRegardlessOfZoneOrderBeforeOverflow(boolean reverseZones) {
        var logs = new CategoryZoneDefinition(UUID.randomUUID(), "A", List.of(
                world.binding(NEXT, Blocks.BIRCH_LOG.defaultBlockState(), StoragePolicy.DEFAULT),
                world.binding(BIN, Blocks.SPRUCE_LOG.defaultBlockState(), mixed(0, false))));
        var oak = new CategoryZoneDefinition(UUID.randomUUID(), "B", List.of(
                world.binding(PARTIAL, Blocks.OAK_LOG.defaultBlockState(), StoragePolicy.DEFAULT)));
        world.zones.put(logs.id(), logs);
        world.zones.put(oak.id(), oak);
        var first = reverseZones ? oak : logs;
        var second = reverseZones ? logs : oak;
        world.parameters.put(ContainerCacheRefresh.TARGET_REFS,
                "[\"category-zone:" + first.id() + "\",\"category-zone:" + second.id() + "\"]");
        game.chest(NEXT);
        game.chest(PARTIAL);
        overflow();
        var full = box(Collections.nCopies(27, new ItemStack(Items.SPRUCE_LOG, 64)).toArray(ItemStack[]::new));
        var birch = new ItemStack(Items.BIRCH_LOG, 7);
        var oakLogs = new ItemStack(Items.OAK_LOG, 11);
        var unmatched = new ItemStack(Items.ANDESITE, 5);
        game.chest(LEFT, unmatched, full, oakLogs, birch);
        complete(false);

        String boxKey = MinecraftItemIdentity.key(full);
        var load = take(LEFT, Map.of("minecraft:andesite", 5, boxKey, 1, "minecraft:oak_log", 11, "minecraft:birch_log", 7));
        var looseA = send(NEXT, "minecraft:birch_log", 7);
        var boxedA = send(BIN, boxKey, 1);
        var looseB = send(PARTIAL, "minecraft:oak_log", 11);
        var overflowDelivery = send(OVERFLOW, "minecraft:andesite", 5);
        assertEquals(List.of(load, boxedA, looseA, looseB, overflowDelivery), game.visits);
        assertEquals(List.of(Map.of("minecraft:spruce_log", FULL)), boxesAt(BIN));
        assertEquals(looseA.offered(), stock(NEXT));
        assertEquals(looseB.offered(), stock(PARTIAL));
        assertEquals(overflowDelivery.offered(), stock(OVERFLOW));
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void sendsUnclaimedMixedBoxRemainderIntactToOverflow(boolean packing) {
        glassBin(StoragePolicy.DEFAULT);
        overflow();
        world.parameters.put(ClassificationRemainderPolicy.OVERFLOW_PACKING_ENABLED, Boolean.toString(packing));
        game.chest(OVERFLOW, box(new ItemStack(Items.STONE, 2)));
        game.chest(LEFT, box(glass(8), new ItemStack(Items.STONE, 4)));

        var result = complete(false);

        assertEquals(Map.of(GLASS, 8), stock(BIN), result::message);
        assertEquals(List.of(Map.of(STONE, 2), Map.of(STONE, 4)), boxesAt(OVERFLOW), result::message);
        assertEquals(List.of(Map.of(GLASS, 8)), offers(SITE, true));
        assertEquals(1, world.placements.size());
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty(), result::message);
        assertTrue(result.message().contains("已分 12 件，异常 0 条"), result::message);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void sendsUnclaimedBoxDirectlyToOverflowWithEmptyWarehouse(boolean inBackpack) {
        glassBin(StoragePolicy.DEFAULT);
        overflow();
        world.parameters.put(ClassificationRemainderPolicy.OVERFLOW_PACKING_ENABLED, "true");
        world.parameters.put(TaskCleanupRouting.ROBOT_WAREHOUSE, world.point(ROBOT));
        game.chest(ROBOT);
        game.chest(EMPTY);
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 9));
        var mixed = box(new ItemStack(Items.STONE, 4), new ItemStack(Items.ANDESITE, 3));
        String key = MinecraftItemIdentity.key(mixed);
        if (inBackpack) {
            game.backpack.setItem(9, mixed);
            game.chest(LEFT, glass(2));
        } else game.chest(LEFT, glass(2), mixed);

        var result = complete(true);

        assertEquals(Map.of(GLASS, 2), stock(BIN), result::message);
        assertEquals(Map.of(key, 1), stock(OVERFLOW), result::message);
        assertEquals(send(OVERFLOW, key, 1), game.visits.getLast());
        assertTrue(world.placements.isEmpty());
        assertTrue(stock(ROBOT).isEmpty() && stock(EMPTY).isEmpty());
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
        assertTrue(result.message().contains("已分 9 件，异常 0 条"), result::message);
    }

    @Test void unclaimedFullAndPartialBoxesDoNotUseTheEmptyBoxAllowance() {
        glassBin(StoragePolicy.DEFAULT);
        overflow();
        game.chest(EMPTY);
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), true, 1));
        var full = box(Collections.nCopies(27, new ItemStack(Items.STONE, 64)).toArray(ItemStack[]::new));
        var partial = box(new ItemStack(Items.STONE, 4));
        game.chest(LEFT, full, partial, box());

        var result = complete(true);

        assertEquals(Map.of(MinecraftItemIdentity.key(full), 1, MinecraftItemIdentity.key(partial), 1),
                stock(OVERFLOW), result::message);
        assertEquals(1, offers(OVERFLOW, false).size());
        assertEquals(List.of(Map.of()), boxesAt(LEFT));
        assertTrue(world.placements.isEmpty() && stock(EMPTY).isEmpty() && game.backpack.isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void returnsUnclaimedBoxOnceWhenOverflowIsMissingOrFull(boolean full) {
        glassBin(StoragePolicy.DEFAULT);
        if (full) {
            overflow();
            game.chest(OVERFLOW, stacks(27));
        }
        var mixed = box(new ItemStack(Items.STONE, 4), new ItemStack(Items.ANDESITE, 3));
        var original = Map.of(MinecraftItemIdentity.key(mixed), 1);
        game.chest(LEFT, mixed);

        var result = complete(true);

        assertEquals(original, stock(LEFT), result::message);
        assertEquals(List.of(original), offers(LEFT, true));
        assertEquals(List.of(original), offers(LEFT, false));
        assertTrue(world.placements.isEmpty());
        anomaly(LEFT, full ? "不可分类位置没有可用空间" : "未配置不可分类位置");
        assertTrue(game.backpack.isEmpty(), result::message);
    }

    private static RegionDefinition region(BlockPosition pos, RegionStorageMode mode) {
        return new RegionDefinition(UUID.randomUUID(), "储存区 " + pos.x(),
                pos.x(), pos.y(), pos.z(), pos.x(), pos.y(), pos.z(), mode);
    }

    private void runSavedRouting(List<RegionDefinition> regions, ClassificationRemainderPolicy remainder,
            String robot, boolean mixed) {
        world.configure(false);
        var task = new TaskDefinition(UUID.randomUUID(), "分类", List.of(world.step));
        var settings = new AutoClassifyDefinition(task.id(), "分类", false, false, true, null, null,
                "region:" + world.source.id(), List.of(new AutoClassifyAreaDefinition("category-zone:" + world.zone.id())),
                TaskPriority.NORMAL, robot != null, world.cleanup, null, robot, null,
                AutoClassifyDefinition.Kind.CLASSIFICATION, null, null, null, false, remainder, mixed);
        var all = new ArrayList<>(regions);
        all.add(world.source);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.copyOf(world.points.values()),
                List.of(task), all, List.of(world.zone), List.of(), List.of(), List.of(settings),
                new CoordinateCatalog(List.of(), List.copyOf(world.warehouses.values()), Map.of()));
        world.manager.startOnce(task, config);
        for (int tick = 0; tick < 600; tick++) {
            world.manager.tick();
            var run = world.manager.runs().getFirst();
            switch (run.state()) {
                case QUEUED, RUNNING, WAITING, INTERRUPTING -> { continue; }
                default -> assertEquals(TaskRunState.SUCCEEDED, run.state(), run::message);
            }
            assertTrue(game.backpack.isEmpty(), run::message);
            return;
        }
        fail("分类未结束 " + world.manager.runs());
    }

    private ClassificationRouting.Target target(BlockPosition pos, RegionStorageMode mode) {
        return new ClassificationRouting.Target(ResourceReference.parse(world.point(pos)), mode);
    }

    private void routing(ClassificationRouting.Target unclaimed, ClassificationRouting.Target... overflow) {
        world.parameters.putAll(new ClassificationRouting(List.of(overflow), unclaimed).parameters());
    }

    private void routingActions(int boxes, int openings, BlockPosition... arrivals) {
        assertEquals(boxes, game.placements, game.visits::toString);
        assertEquals(boxes, game.recoveries);
        assertEquals(openings, game.opens.size(), game.opens::toString);
        assertEquals(List.of(arrivals), world.arrivals);
        assertEquals(boxes, Collections.frequency(world.arrivals, SITE));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void routingSavedWarehouseKeepsMemberModesForOverflowAndUnmatched(boolean overflow) {
        world.bind(BIN, (overflow ? Blocks.GLASS : Blocks.STONE).defaultBlockState(), StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(8));
        var loose = stacks(27);
        loose[26] = glass(63);
        game.chest(NEXT, loose);
        game.chest(PARTIAL, stacks(27));
        var half = stacks(27);
        half[26] = glass(62);
        game.chest(ROBOT, stacks(26));
        game.containers.get(ROBOT).setItem(26, box(half));
        game.chest(OVERFLOW, box(new ItemStack(Items.STONE, 3)));
        var members = List.of(
                new RegionDefinition(UUID.randomUUID(), "普通", 11, 64, 0, 11, 64, 0, false, RegionStorageMode.BOX_PURE),
                new RegionDefinition(UUID.randomUUID(), "散装", 12, 64, 0, 12, 64, 0, true, RegionStorageMode.NORMAL),
                region(ROBOT, RegionStorageMode.BOX_PURE), region(OVERFLOW, RegionStorageMode.BOX_MIXED));
        var warehouse = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "多成员仓库",
                members.stream().map(member -> "region:" + member.id()).toList());
        world.warehouses.put(warehouse.id(), warehouse);
        var ref = "warehouse:" + warehouse.id();
        runSavedRouting(members, overflow ? new ClassificationRemainderPolicy(List.of(ref), null)
                : new ClassificationRemainderPolicy(List.of(), ref), null, false);

        assertTrue(stock(LEFT).isEmpty());
        assertEquals(Map.of(GLASS, FULL), stock(NEXT));
        assertEquals(Map.of(GLASS, FULL), stock(PARTIAL));
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(ROBOT));
        assertEquals(List.of(Map.of(GLASS, 5, STONE, 3)), boxesAt(OVERFLOW));
        if (overflow) routingActions(2, 13, LEFT, BIN, NEXT, PARTIAL, ROBOT, SITE, ROBOT, OVERFLOW, SITE, OVERFLOW);
        else routingActions(2, 12, LEFT, NEXT, PARTIAL, ROBOT, SITE, ROBOT, OVERFLOW, SITE, OVERFLOW);
    }

    @ParameterizedTest @ValueSource(strings = {"BOX_PURE", "BOX_MIXED", "disabled", "coordinate"})
    void routingUnstackableOverflowInheritsLocalStorage(String storage) {
        boolean pure = storage.equals("BOX_PURE");
        boolean mixed = storage.equals("BOX_MIXED");
        var local = new RegionDefinition(UUID.randomUUID(), "工具溢出", NEXT.x(), NEXT.y(), NEXT.z(),
                NEXT.x(), NEXT.y(), NEXT.z(), mixed || pure, pure ? RegionStorageMode.BOX_PURE : RegionStorageMode.BOX_MIXED);
        var ref = storage.equals("coordinate") ? world.point(NEXT) : "region:" + local.id();
        var options = new CategoryZoneOptions("single", "unstackable", "bulk", null, null, false, null,
                null, false, List.of(), false, false, List.of(), ref);
        var area = new AreaBounds(BIN.x(), BIN.y(), BIN.z(), BIN.x(), BIN.y(), BIN.z());
        var binding = new CategoryBindingDefinition(UUID.randomUUID(), area, area, options.ruleId(), List.of());
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "工具", List.of(binding), null, options);
        world.zones.put(zone.id(), zone);
        world.parameters.put(ContainerCacheRefresh.TARGET_REFS, "[\"category-zone:" + zone.id() + "\"]");
        game.chest(LEFT, new ItemStack(Items.IRON_PICKAXE), new ItemStack(Items.SHEARS));
        game.chest(BIN, stacks(27));
        game.chest(NEXT);
        if (mixed || pure) game.containers.get(NEXT).setItem(0, box());
        if (pure) game.containers.get(NEXT).setItem(1, box());
        game.chest(OVERFLOW);
        runSavedRouting(List.of(local), new ClassificationRemainderPolicy(List.of(world.point(OVERFLOW)), null), null, false);

        assertTrue(stock(LEFT).isEmpty() && stock(OVERFLOW).isEmpty());
        var tools = Map.of("minecraft:iron_pickaxe", 1, "minecraft:shears", 1);
        if (pure) {
            assertEquals(Set.of(Map.of("minecraft:iron_pickaxe", 1), Map.of("minecraft:shears", 1)), Set.copyOf(boxesAt(NEXT)));
            routingActions(2, 10, LEFT, BIN, NEXT, SITE, NEXT, SITE, NEXT);
        } else if (mixed) {
            assertEquals(List.of(tools), boxesAt(NEXT));
            routingActions(1, 7, LEFT, BIN, NEXT, SITE, NEXT);
        } else {
            assertEquals(tools, stock(NEXT));
            routingActions(0, 4, LEFT, BIN, NEXT);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void routingUnmatchedRegionHonorsStorageSwitch(boolean enabled) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, new ItemStack(Items.STONE, 5));
        game.chest(NEXT, box(glass(2)));
        var area = new RegionDefinition(UUID.randomUUID(), "收纳", NEXT.x(), NEXT.y(), NEXT.z(),
                NEXT.x(), NEXT.y(), NEXT.z(), enabled, RegionStorageMode.BOX_MIXED);
        runSavedRouting(List.of(area), new ClassificationRemainderPolicy(List.of(), "region:" + area.id()), null, false);
        assertEquals(enabled ? 0 : 5, game.containers.get(NEXT).countItem(Items.STONE));
        assertEquals(List.of(enabled ? Map.of(GLASS, 2, STONE, 5) : Map.of(GLASS, 2)), boxesAt(NEXT));
        if (enabled) routingActions(1, 6, LEFT, NEXT, SITE, NEXT);
        else routingActions(0, 3, LEFT, NEXT);
    }

    @Test void routingLegacyPackingOffStillForcesLooseStorage() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, new ItemStack(Items.STONE, 5));
        game.chest(NEXT);
        var area = region(NEXT, RegionStorageMode.BOX_PURE);
        runSavedRouting(List.of(area), new ClassificationRemainderPolicy(false, null,
                true, "region:" + area.id(), false), null, false);
        assertEquals(Map.of(STONE, 5), stock(NEXT));
        routingActions(0, 3, LEFT, NEXT);
    }

    @Test void routingInSavedOrderFillsPureThenMixedAndSeparatesUnmatched() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(9), new ItemStack(Items.STONE, 3));
        game.chest(BIN, stacks(27));
        game.chest(OVERFLOW, stacks(27));
        var partial = stacks(27);
        partial[26] = glass(60);
        game.chest(ROBOT, stacks(26));
        game.containers.get(ROBOT).setItem(26, box(partial));
        game.chest(NEXT, box(new ItemStack(Items.STONE, 2)));
        game.chest(PARTIAL);
        var normal = region(OVERFLOW, RegionStorageMode.NORMAL);
        var pure = region(ROBOT, RegionStorageMode.BOX_PURE);
        var mixed = region(NEXT, RegionStorageMode.BOX_MIXED);
        runSavedRouting(List.of(mixed, pure, normal), new ClassificationRemainderPolicy(
                List.of("region:" + normal.id(), "region:" + pure.id(), "region:" + mixed.id()),
                world.point(PARTIAL)), null, false);

        assertEquals(List.of(BIN, OVERFLOW, ROBOT, NEXT), game.visits.stream()
                .map(MaterialCollectionWorld.Visit::at).filter(Set.of(BIN, OVERFLOW, ROBOT, NEXT)::contains)
                .distinct().toList());
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(ROBOT));
        assertEquals(List.of(Map.of(STONE, 2, GLASS, 5)), boxesAt(NEXT));
        assertEquals(Map.of(STONE, 3), stock(PARTIAL));
        assertTrue(stock(LEFT).isEmpty());
    }

    @Test void routingOnlyOffersTheConfirmedBalanceToNextTarget() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        var partial = stacks(27);
        partial[26] = glass(60);
        game.chest(OVERFLOW, partial);
        game.chest(ROBOT);
        game.chest(LEFT, glass(11));
        routing(null, target(OVERFLOW, RegionStorageMode.NORMAL), target(ROBOT, RegionStorageMode.NORMAL));
        var result = complete(false);
        assertEquals(FULL, stock(OVERFLOW).get(GLASS));
        assertEquals(List.of(Map.of(GLASS, 7)), offers(ROBOT, false));
        assertTrue(result.message().contains("已分 11 件"), result::message);
    }

    @ParameterizedTest @ValueSource(strings = {"NORMAL", "BOX_MIXED", "BOX_PURE"})
    void routingOriginalBoxesFollowUnclassifiableModeWithoutOpening(String storage) {
        glassBin(StoragePolicy.DEFAULT);
        var mode = RegionStorageMode.valueOf(storage);
        var pure = box(new ItemStack(Items.STONE, 4));
        var mixed = box(new ItemStack(Items.STONE, 3), new ItemStack(Items.ANDESITE, 2));
        game.chest(LEFT, pure, mixed);
        game.chest(OVERFLOW);
        game.chest(NEXT);
        routing(target(NEXT, mode), target(OVERFLOW, RegionStorageMode.NORMAL));
        var result = complete(true);
        assertTrue(world.placements.isEmpty() && stock(OVERFLOW).isEmpty());
        assertEquals(1, stock(NEXT).get(MinecraftItemIdentity.key(pure)));
        boolean refused = mode == RegionStorageMode.BOX_PURE;
        assertEquals(1, stock(refused ? LEFT : NEXT).get(MinecraftItemIdentity.key(mixed)));
        assertTrue(result.message().contains(refused ? "已分 4 件" : "已分 9 件"), result::message);
        if (refused) anomaly(LEFT, "混装盒原盒退回");
    }

    @Test void routingMixedRemainderReturnsAfterOnlyClaimedContentsAreTaken() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, box(glass(8), new ItemStack(Items.STONE, 1), new ItemStack(Items.ANDESITE, 3)));
        game.chest(OVERFLOW);
        game.chest(NEXT);
        routing(target(NEXT, RegionStorageMode.BOX_PURE), target(OVERFLOW, RegionStorageMode.NORMAL));
        complete(false);
        assertEquals(Map.of(GLASS, 8), stock(BIN));
        assertEquals(List.of(Map.of(STONE, 1, "minecraft:andesite", 3)), boxesAt(LEFT));
        assertEquals(1, world.placements.size());
        assertTrue(stock(NEXT).isEmpty() && stock(OVERFLOW).isEmpty());
        anomaly(LEFT, "混装盒原盒退回");
    }

    @ParameterizedTest @ValueSource(strings = {"BOX_MIXED", "BOX_PURE"})
    void routingUnmatchedLooseUsesOwnRegionMode(String storage) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, new ItemStack(Items.STONE, 5), box());
        game.chest(NEXT, box(glass(2)));
        game.chest(OVERFLOW);
        var area = region(NEXT, RegionStorageMode.valueOf(storage));
        runSavedRouting(List.of(area), new ClassificationRemainderPolicy(
                List.of(world.point(OVERFLOW)), "region:" + area.id()), null, true);
        if (storage.equals("BOX_PURE")) {
            assertEquals(List.of(Map.of(GLASS, 2), Map.of(STONE, 5)), boxesAt(NEXT));
        } else {
            assertEquals(List.of(Map.of(GLASS, 2, STONE, 5), Map.of()), boxesAt(NEXT));
        }
        assertTrue(stock(OVERFLOW).isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void routingUnavailableUnmatchedNeverTriesAvailableOverflow(boolean full) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, new ItemStack(Items.STONE, 7), box());
        game.chest(NEXT, stacks(27));
        game.chest(OVERFLOW);
        routing(full ? target(NEXT, RegionStorageMode.NORMAL) : null, target(OVERFLOW, RegionStorageMode.NORMAL));
        complete(false);
        assertTrue(stock(OVERFLOW).isEmpty() && offers(OVERFLOW, false).isEmpty());
        assertEquals(7, stock(LEFT).get(STONE));
        assertEquals(List.of(Map.of()), boxesAt(LEFT));
        anomaly(LEFT, full ? "不可分类位置没有可用空间" : "未配置不可分类位置");
    }

    @Test void routingAllTargetsFullReturnsOnceWithReason() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(8));
        for (var pos : List.of(BIN, OVERFLOW, NEXT)) game.chest(pos, stacks(27));
        routing(null, target(OVERFLOW, RegionStorageMode.NORMAL), target(NEXT, RegionStorageMode.BOX_PURE));
        complete(false);
        assertEquals(List.of(Map.of(GLASS, 8)), offers(LEFT, false));
        anomaly(LEFT, "溢出目的地没有可用空间");
    }

    @Test void routingSkipsUnavailableButMissingShellStopsBeforeLooseDestination() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(8));
        game.chest(NEXT);
        game.chest(ROBOT);
        game.chest(OVERFLOW);
        world.blocked.add(NEXT);
        routing(null, target(NEXT, RegionStorageMode.NORMAL), target(ROBOT, RegionStorageMode.BOX_PURE),
                target(OVERFLOW, RegionStorageMode.NORMAL));
        var result = finish(world.classification(false), TaskModuleState.FAILED);
        assertTrue(result.message().contains("没有可用空潜影盒"), result::message);
        assertTrue(stock(LEFT).isEmpty() && stock(ROBOT).isEmpty() && stock(OVERFLOW).isEmpty());
        assertEquals(Map.of(GLASS, 8), MaterialCollectionWorld.counts(game.backpack));
        assertEquals(Map.of(GLASS, 8), world.context.workspace().managedItems());
        routingActions(0, 4, LEFT, BIN, ROBOT);
    }

    @Test void routingUsesLaterMixedHalfBeforeOpeningAnEmptyBoxInTheSameRegion() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, new ItemStack(Items.STONE, 5));
        game.chest(ROBOT, box());
        game.chest(OVERFLOW, box(glass(7)));
        var area = new RegionDefinition(UUID.randomUUID(), "混装区", 14, 64, 0, 15, 64, 0,
                RegionStorageMode.BOX_MIXED);
        runSavedRouting(List.of(area), new ClassificationRemainderPolicy(List.of(), "region:" + area.id()), null, false);
        assertEquals(List.of(Map.of()), boxesAt(ROBOT));
        assertEquals(List.of(Map.of(GLASS, 7, STONE, 5)), boxesAt(OVERFLOW));
        assertTrue(offers(ROBOT, true).isEmpty());
    }

    @Test void routingPureUsesTheLastEmptyBoxInAnOtherwiseFullChest() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, new ItemStack(Items.STONE, 5));
        game.chest(NEXT, stacks(26));
        game.containers.get(NEXT).setItem(26, box());
        routing(target(NEXT, RegionStorageMode.BOX_PURE));
        var result = complete(false);
        assertEquals(List.of(Map.of(STONE, 5)), boxesAt(NEXT));
        assertTrue(result.message().contains("已分 5 件"), result::message);
    }

    @Test void routingLegacyModesOverrideNewRegionSettings() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(6), new ItemStack(Items.STONE, 3), box());
        game.chest(ROBOT, box(new ItemStack(Items.STONE, 5)));
        game.chest(OVERFLOW, box(glass(2)));
        var robot = region(ROBOT, RegionStorageMode.BOX_MIXED);
        var shared = region(OVERFLOW, RegionStorageMode.NORMAL);
        runSavedRouting(List.of(robot, shared), new ClassificationRemainderPolicy(
                false, null, true, "region:" + shared.id(), true), "region:" + robot.id(), false);
        assertEquals(List.of(Map.of(STONE, 5), Map.of(GLASS, 6)), boxesAt(ROBOT));
        assertEquals(List.of(Map.of(GLASS, 2, STONE, 3)), boxesAt(OVERFLOW));
    }

    @Test void routingShortFillKeepsBothBalancesPastARefusedBoxReturn() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(9));
        var partial = stacks(27);
        partial[26] = glass(60);
        game.chest(ROBOT, box(partial));
        game.chest(OVERFLOW);
        game.chest(EMPTY, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        routing(null, target(ROBOT, RegionStorageMode.BOX_PURE), target(OVERFLOW, RegionStorageMode.NORMAL));
        game.fault = new MaterialCollectionWorld.Fault(ROBOT, false, 0, 0, false);
        var result = complete(false);
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(OVERFLOW));
        assertEquals(5, stock(OVERFLOW).get(GLASS));
        assertEquals(1, offers(ROBOT, false).size());
        assertTrue(offers(EMPTY, true).isEmpty());
        assertTrue(result.message().contains("已分 9 件"), result::message);
        anomaly(ROBOT, "装好的潜影盒未能存入");
    }

    @Test void routingPackedCreditExcludesOldContentsWhenReturnWasRefused() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(7));
        game.chest(ROBOT, box(new ItemStack(Items.STONE, 4)));
        game.chest(NEXT);
        game.chest(OVERFLOW);
        routing(null, target(ROBOT, RegionStorageMode.BOX_MIXED), target(NEXT, RegionStorageMode.BOX_PURE),
                target(OVERFLOW, RegionStorageMode.NORMAL));
        game.fault = new MaterialCollectionWorld.Fault(ROBOT, false, 0, 0, false);
        var result = complete(false);
        assertTrue(stock(NEXT).isEmpty());
        assertEquals(List.of(Map.of(GLASS, 7, STONE, 4)), boxesAt(OVERFLOW));
        assertTrue(result.message().contains("已分 7 件"), result::message);
    }

    @ParameterizedTest @ValueSource(strings = {"deposit", "borrow", "return"})
    void routingUnconfirmedStopsBeforeNextDestination(String operation) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(6));
        game.chest(ROBOT, box(glass(2)));
        game.chest(OVERFLOW);
        routing(null, target(ROBOT, operation.equals("deposit") ? RegionStorageMode.NORMAL : RegionStorageMode.BOX_PURE),
                target(OVERFLOW, RegionStorageMode.NORMAL));
        game.fault = new MaterialCollectionWorld.Fault(ROBOT, operation.equals("borrow"),
                operation.equals("deposit") ? 2 : 0, 1, false);
        var result = finish(world.classification(false), TaskModuleState.FAILED);
        assertFalse(result.unconfirmed().isEmpty());
        assertEquals(ROBOT, game.visits.getLast().at());
        assertTrue(offers(OVERFLOW, false).isEmpty() && offers(LEFT, false).isEmpty());
    }

    @Test void choosesTheNextBinFromTheLatestPlayerPosition() {
        // From the source at y=64, glass is closer than oak. From stone at y=70, oak is closer.
        var stone = new BlockPosition(LEFT.x(), 70, LEFT.z());
        var glass = new BlockPosition(LEFT.x(), 56, LEFT.z());
        var oak = new BlockPosition(LEFT.x(), 75, LEFT.z());
        world.bind(glass, Blocks.GLASS.defaultBlockState(), StoragePolicy.DEFAULT);
        world.bind(oak, Blocks.OAK_LOG.defaultBlockState(), StoragePolicy.DEFAULT);
        world.bind(stone, Blocks.STONE.defaultBlockState(), StoragePolicy.DEFAULT);
        game.chest(glass);
        game.chest(oak);
        game.chest(stone);
        game.chest(LEFT, glass(3), new ItemStack(Items.OAK_LOG, 5), new ItemStack(Items.STONE, 7));
        complete(false);
        assertEquals(List.of(take(LEFT, Map.of(GLASS, 3, "minecraft:oak_log", 5, STONE, 7)),
                send(stone, STONE, 7), send(oak, "minecraft:oak_log", 5), send(glass, GLASS, 3)), game.visits);
    }

    @Test void deliversFullCargoBeforeCollectingFromTheSecondChestWithAnEmptyHotbar() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        game.chest(SECOND, stacks(27));
        game.chest(LEFT, new ItemStack(Items.STONE, 3));
        complete(false);
        assertEquals(List.of(take(SECOND, Map.of(GLASS, FULL)), send(BIN, GLASS, FULL),
                take(LEFT, Map.of(STONE, 3)), send(NEXT, STONE, 3)), game.visits);
    }

    @Test void borrowsThePackingShellIntoTheHotbarWithAllCargoSlotsFull() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        game.chest(LEFT, stacks(27));
        game.chest(SECOND, box());
        var task = world.classification(false);
        until(task, () -> !offers(SECOND, true).isEmpty());
        assertTrue(MinecraftItemIdentity.isBox(game.backpack.getItem(0)));
        assertEquals(List.of(Map.of(GLASS, FULL)), offers(LEFT, true));
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
    }

    @Test void deliversEightPickedUpBoxesBeforeRetryingTheLoan() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        lockAllBut(1, 8);
        game.chest(LEFT, glass(8));
        game.chest(EMPTY, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        var task = world.classification(true);
        until(task, () -> game.reads.contains(EMPTY));
        var full = box(stacks(27));
        for (int i = 1; i <= 8; i++) game.backpack.setItem(i, full.copy());
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(send(BIN, MinecraftItemIdentity.key(full), 8), game.visits.get(1));
        assertEquals(2, Collections.frequency(game.reads, EMPTY));
        assertEquals(1, offers(EMPTY, true).size());
        assertEquals(9, boxesAt(BIN).size());
        assertTrue(result.message().contains("已分 " + (8 * FULL + 8) + " 件，异常 0 条"), result::message);
    }

    @Test void stopsWithoutScanningForShellsWhenNothingCanFreeASlot() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        lockAllBut(1, 0);
        game.backpack.setItem(9, glass(8));
        game.chest(EMPTY, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        var result = finish(world.classification(false), TaskModuleState.FAILED);
        assertTrue(result.message().contains("腾出一格"), result::message);
        assertFalse(game.reads.contains(EMPTY));
        assertEquals(8, game.backpack.countItem(Items.GLASS));
    }

    @Test void combinesTheLastBoxWithFittingSourceContentsBeforeLeaving() {
        glassBin(mixed(0, false));
        stoneBin();
        var full = box(stacks(27));
        var extra = box(new ItemStack(Items.STONE, 8));
        game.backpack.setItem(9, full);
        game.chest(LEFT, extra);
        overflow();
        complete(true);
        assertEquals(take(LEFT, Map.of(MinecraftItemIdentity.key(extra), 1)), game.visits.getFirst());
        assertEquals(Map.of(STONE, 8), stock(NEXT));
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
        assertEquals(1, world.recoveries.size());
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
    }

    @Test void defersOnlyWhatDoesNotFitAndTopsUpTheSameStackBeforeOverflow() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        overflow();
        lockAllBut(2, 1);
        var almostFull = stacks(27);
        almostFull[0] = glass(60);
        game.chest(BIN, almostFull);
        game.chest(SECOND, glass(64), new ItemStack(Items.STONE, 64));
        game.chest(LEFT, glass(4));
        var result = complete(false);
        assertEquals(List.of(take(SECOND, Map.of(GLASS, 64, STONE, 64)),
                send(BIN, GLASS, 64), send(NEXT, STONE, 64), take(LEFT, Map.of(GLASS, 4)),
                send(OVERFLOW, GLASS, 64)), game.visits);
        assertTrue(result.message().contains("已分 132 件，异常 0 条"), result::message);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void deliversTheSecondLoadBeforeTakingTheCarriedBalanceToOverflow(boolean preprocess) {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        overflow();
        lockAllBut(2, 1);
        var almostFull = stacks(27);
        almostFull[0] = glass(58);
        game.chest(BIN, almostFull);
        game.chest(SECOND, glass(64), new ItemStack(Items.STONE, 64));
        game.chest(LEFT, glass(6), new ItemStack(Items.STONE, 64), new ItemStack(Items.STONE, 4));
        var result = complete(preprocess);
        assertEquals(List.of(take(SECOND, Map.of(GLASS, 64, STONE, 64)), send(BIN, GLASS, 64),
                send(NEXT, STONE, 64), take(LEFT, Map.of(GLASS, 6, STONE, 64)),
                send(NEXT, STONE, 64), send(OVERFLOW, GLASS, 64),
                take(LEFT, Map.of(STONE, 4)), send(NEXT, STONE, 4)), game.visits);
        assertTrue(result.message().contains("已分 202 件，异常 0 条"), result::message);
        assertTrue(world.context.workspace().managedItems().isEmpty());
    }

    @Test void returnsRejectedCargoTogetherAfterTheLastDirectStop() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        world.bind(PARTIAL, Blocks.OAK_LOG.defaultBlockState(), StoragePolicy.DEFAULT);
        game.chest(PARTIAL);
        world.blocked.addAll(List.of(BIN, NEXT));
        game.chest(LEFT, glass(7), new ItemStack(Items.STONE, 4), new ItemStack(Items.OAK_LOG, 8));
        var result = complete(false);
        assertEquals(send(PARTIAL, "minecraft:oak_log", 8), game.visits.get(1));
        assertEquals(List.of(Map.of(GLASS, 7, STONE, 4)), offers(LEFT, false));
        assertEquals(Map.of(GLASS, 7, STONE, 4), stock(LEFT));
        assertTrue(result.message().contains("已分 8 件"), result::message);
        assertTrue(game.backpack.isEmpty());
    }

    @Test void cancellationWithDeferredCargoDoesNotRefill() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        stoneBin();
        lockAllBut(2, 1);
        game.chest(SECOND, glass(8), new ItemStack(Items.STONE, 64), box());
        game.chest(LEFT, new ItemStack(Items.STONE, 9));
        var task = world.classification(false);
        until(task, () -> !offers(NEXT, false).isEmpty());
        task.requestStop();
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
        assertEquals(Map.of(STONE, 9), stock(LEFT));
        assertTrue(offers(LEFT, true).isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void yieldsAfterDirectDeliveriesAndReclaimsTheBalance(boolean fullBin) {
        glassBin(fullBin ? StoragePolicy.DEFAULT : new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        if (fullBin) game.chest(BIN, stacks(27));
        overflow();
        stoneBin();
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 3));
        if (!fullBin) game.chest(SECOND, box());
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        yieldAfterWithdrawal(task, 1);
        assertEquals(Map.of(STONE, 3), stock(NEXT));
        assertEquals(Map.of(GLASS, 8), stock(LEFT));
        assertTrue(offers(SECOND, true).isEmpty() && stock(OVERFLOW).isEmpty());
        assertTrue(game.backpack.isEmpty() && world.context.workspace().managedItems().isEmpty());
        game.chest(LEFT, glass(12));
        task.resumeTurn();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        if (fullBin) assertEquals(Map.of(GLASS, 12), stock(OVERFLOW));
        else assertEquals(List.of(Map.of(GLASS, 12)), boxesAt(BIN));
        assertTrue(result.message().contains("已分 15 件，异常 0 条"), result::message);
        assertFalse(result.message().contains("已退回"), result::message);
    }

    private TaskModuleExecutor.Yieldable interruptionLoad(String destination) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(8));
        overflow();
        world.cleanup = world.cleanup.withDestination(destination);
        return (TaskModuleExecutor.Yieldable) world.classification(false);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void interruptionExplicitSourceKeepsDefaultBehaviour(boolean cancel) {
        var task = interruptionLoad("region:" + world.source.id());
        if (cancel) {
            until(task, () -> !offers(LEFT, true).isEmpty());
            task.requestStop();
            var result = finish(task, TaskModuleState.SUCCEEDED);
            assertTrue(result.message().contains("已退回待分类区"), result::message);
        } else {
            yieldAfterWithdrawal(task, 1);
        }
        assertEquals(Map.of(GLASS, 8), stock(LEFT));
        assertTrue(game.backpack.isEmpty());
        if (!cancel) {
            task.resumeAfterFood();
            finish(task, TaskModuleState.SUCCEEDED);
            assertEquals(Map.of(GLASS, 8), stock(OVERFLOW));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"coordinate", "region", "warehouse"})
    void interruptionReclaimsOnlyConfirmedCargoAfterSourceRescan(String kind) {
        var area = region(PARTIAL, RegionStorageMode.NORMAL);
        world.regions.put(area.id(), area);
        var warehouse = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "暂存仓",
                List.of(world.point(EMPTY), "region:" + area.id()));
        world.warehouses.put(warehouse.id(), warehouse);
        var destination = switch (kind) {
            case "warehouse" -> "warehouse:" + warehouse.id();
            case "region" -> "region:" + area.id();
            default -> world.point(PARTIAL);
        };
        boolean split = kind.equals("warehouse");
        var full = stacks(27);
        full[0] = glass(61);
        game.chest(EMPTY, full);
        game.chest(PARTIAL, glass(20), new ItemStack(Items.STONE, 6));
        var task = interruptionLoad(destination);
        yieldAfterWithdrawal(task, 1);
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
        assertEquals(Map.of(GLASS, split ? 25 : 28, STONE, 6), stock(PARTIAL));
        assertEquals(Map.of(GLASS, split ? FULL : FULL - 3), stock(EMPTY));
        game.chest(LEFT, glass(4));
        task.resumeTurn();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(2, Collections.frequency(game.reads, LEFT));
        assertEquals(List.of(Map.of(GLASS, split ? 5 : 8)), offers(PARTIAL, true));
        assertEquals(split ? List.of(Map.of(GLASS, 3)) : List.of(), offers(EMPTY, true));
        assertEquals(Map.of(GLASS, 20, STONE, 6), stock(PARTIAL));
        assertEquals(Map.of(GLASS, FULL - 3), stock(EMPTY));
        assertEquals(Map.of(GLASS, 12), stock(OVERFLOW));
        assertTrue(result.message().contains("已分 12 件，异常 0 条"), result::message);
    }

    @Test void interruptionPointInsideSourceAreaIsCountedOnlyOnce() {
        game.chest(SECOND);
        var task = interruptionLoad(world.point(SECOND));
        yieldAfterWithdrawal(task, 1);
        assertEquals(Map.of(GLASS, 8), stock(SECOND));
        task.resumeTurn();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(GLASS, 8)), offers(SECOND, true));
        assertEquals(Map.of(GLASS, 8), stock(OVERFLOW));
        assertTrue(result.message().contains("已分 8 件，异常 0 条"), result::message);
    }

    @Test void interruptionMealReclaimsWithoutRescanningSources() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(8));
        overflow();
        game.chest(PARTIAL, glass(15), new ItemStack(Items.STONE, 3));
        world.cleanup = world.cleanup.withDestination(world.point(PARTIAL));
        classifyWithMeal(PARTIAL, () -> {
            assertEquals(Map.of(GLASS, 23, STONE, 3), stock(PARTIAL));
            assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
        });
        assertEquals(List.of(Map.of(GLASS, 8)), offers(PARTIAL, true));
        assertEquals(Map.of(GLASS, 15, STONE, 3), stock(PARTIAL));
        assertEquals(Map.of(GLASS, 8), stock(OVERFLOW));
    }

    @Test void interruptionCancellationStoresOnlyTheLoadedBatch() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        game.chest(SECOND, glass(8), new ItemStack(Items.STONE, 6));
        game.chest(LEFT, glass(5));
        game.chest(PARTIAL, glass(10));
        world.cleanup = world.cleanup.withDestination(world.point(PARTIAL));
        var task = world.classification(false);
        until(task, () -> !game.visits.isEmpty());
        awaitWithdrawalPlan(task);
        task.requestStop();
        finish(task, TaskModuleState.SUCCEEDED);
        var items = Map.of(GLASS, 8, STONE, 6);
        assertEquals(List.of(take(SECOND, items), new MaterialCollectionWorld.Visit(PARTIAL, false, items)), game.visits);
        assertEquals(Map.of(GLASS, 18, STONE, 6), stock(PARTIAL));
        assertEquals(Map.of(GLASS, 5), stock(LEFT));
        assertTrue(game.backpack.isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"full", "uncertain", "cancelFull"})
    void interruptionCannotReleaseUnsettledCargo(String failure) {
        boolean uncertain = failure.equals("uncertain");
        game.chest(PARTIAL, uncertain ? stacks(0) : stacks(27));
        var task = interruptionLoad(world.point(PARTIAL));
        until(task, () -> !offers(LEFT, true).isEmpty());
        if (uncertain) game.fault = new MaterialCollectionWorld.Fault(PARTIAL, false, 1, 2, false);
        if (failure.equals("cancelFull")) task.requestStop();
        else task.requestYield(false);
        var result = finish(task, TaskModuleState.FAILED);
        assertFalse(task.yielded());
        assertTrue(result.message().contains("暂存"), result::message);
        assertEquals(uncertain ? Map.of(GLASS, 2) : Map.of(), result.unconfirmed());
        assertEquals(Map.of(GLASS, uncertain ? 7 : 8), MaterialCollectionWorld.counts(game.backpack));
        assertTrue(stock(LEFT).isEmpty() && stock(OVERFLOW).isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"blocked", "missing", "uncertain", "short"})
    void interruptionReclaimStopsWhenReceiptIsUnsafe(String failure) {
        game.chest(PARTIAL, glass(20));
        var task = interruptionLoad(world.point(PARTIAL));
        yieldAfterWithdrawal(task, 1);
        switch (failure) {
            case "blocked" -> world.blocked.add(PARTIAL);
            case "missing" -> game.chest(PARTIAL, glass(20));
            case "uncertain" -> game.fault = new MaterialCollectionWorld.Fault(PARTIAL, true, 1, 2, false);
            case "short" -> game.fault = new MaterialCollectionWorld.Fault(PARTIAL, true, 3, 0, false);
        }
        task.resumeTurn();
        var result = finish(task, TaskModuleState.FAILED);
        assertTrue(result.message().contains("取回暂存余货"), result::message);
        assertEquals(failure.equals("uncertain") ? Map.of(GLASS, 2) : Map.of(), result.unconfirmed());
        if (failure.equals("missing")) assertEquals(Map.of(GLASS, 20), stock(PARTIAL));
        assertTrue(stock(LEFT).isEmpty() && stock(OVERFLOW).isEmpty());
    }

    @Test void interruptionDestinationNeverReceivesOrdinaryReturns() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 3));
        game.chest(PARTIAL, glass(10));
        world.cleanup = world.cleanup.withDestination(world.point(PARTIAL));
        var result = complete(false);
        assertTrue(result.message().contains("已退回待分类区"), result::message);
        assertEquals(List.of(Map.of(GLASS, 8, STONE, 3)), offers(LEFT, false));
        assertEquals(Map.of(GLASS, 8, STONE, 3), stock(LEFT));
        assertEquals(Map.of(GLASS, 10), stock(PARTIAL));
        assertTrue(offers(PARTIAL, false).isEmpty());
    }

    @Test void uncertainTemporaryDepositDoesNotReleaseTheTurn() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        game.chest(LEFT, glass(8));
        game.chest(SECOND, box());
        var task = (TaskModuleExecutor.Yieldable) world.classification(false);
        until(task, () -> !offers(LEFT, true).isEmpty());
        game.fault = new MaterialCollectionWorld.Fault(LEFT, false, 1, 2, false);
        task.requestYield(false);
        var result = finish(task, TaskModuleState.FAILED);
        assertEquals(Map.of(GLASS, 2), result.unconfirmed());
        assertFalse(task.yielded());
        assertTrue(offers(SECOND, true).isEmpty() && offers(SECOND, false).isEmpty());
    }

    private void noPlacementSite(BlockPosition at) {
        world.placementFailures.put(at, new PlaceResult(PlaceStatus.FAILED, PlacementFailure.NO_VALID_SITE,
                List.of(), null, List.of(MinecraftItemIdentity.key(box()))));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void skipsFailedPlacementAcrossBatchesAndDeliversTheRemainder(boolean borrowShell) {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        world.bind(NEXT, Blocks.GLASS.defaultBlockState(), StoragePolicy.DEFAULT);
        world.bind(PARTIAL, Blocks.STONECUTTER.defaultBlockState(), StoragePolicy.DEFAULT);
        var almostFull = stacks(27);
        almostFull[0] = glass(62);
        game.chest(NEXT, almostFull);
        game.chest(PARTIAL);
        overflow();
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), true, 1));
        game.chest(EMPTY);
        lockAllBut(2, 1);
        game.backpack.setItem(9, glass(64));
        game.backpack.setItem(10, new ItemStack(Items.STONECUTTER));
        // The direct delivery frees a slot before the loan. Keep four items for the following batch.
        if (borrowShell) game.chest(LEFT, box(), glass(64), glass(4));
        else {
            game.backpack.setItem(8, box());
            game.chest(LEFT, glass(4));
        }
        noPlacementSite(BIN);
        // NEXT confirms only one of its two free spaces on the first trip.
        game.fault = new MaterialCollectionWorld.Fault(NEXT, false, 1, 0, false);

        var result = complete(false);
        var shell = Map.of(MinecraftItemIdentity.key(box()), 1);
        assertEquals(List.of(BIN), world.placements.stream().map(r -> r.constraints().anchor()).toList());
        assertTrue(world.recoveries.isEmpty());
        assertEquals(borrowShell ? 1L : 0L, offers(LEFT, true).stream().filter(shell::equals).count(), game.visits::toString);
        assertEquals(List.of(shell), offers(LEFT, false));
        assertEquals(shell, stock(LEFT));
        assertEquals(FULL, stock(NEXT).get(GLASS));
        int secondOverflow = borrowShell ? 67 : 3;
        assertEquals(List.of(Map.of(GLASS, 63), Map.of(GLASS, secondOverflow)), offers(OVERFLOW, false));
        assertEquals(Map.of(GLASS, 63 + secondOverflow), stock(OVERFLOW));
        assertEquals(Map.of("minecraft:stonecutter", 1), stock(PARTIAL));
        assertTrue(world.context.workspace().managedItems().isEmpty());
        assertTrue(result.message().contains("按上限保留空盒 1 个"), result::message);
        anomaly(BIN, "NO_VALID_SITE");
        var failures = world.manager.anomalies().stream().filter(a -> a.reason().contains("NO_VALID_SITE")).toList();
        assertEquals(1, failures.size());
        assertEquals(world.context.workspace().runId(), failures.getFirst().runId());
        assertTrue(failures.getFirst().reason().contains(borrowShell ? "借盒已归还" : "空盒留在背包"));
    }

    @Test void skipsFailedSourcePrepackAndUsesTheCarriedShellAtTheCategory() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        game.backpack.setItem(0, box());
        game.chest(LEFT, stacks(27));
        noPlacementSite(LEFT);
        complete(true);
        assertEquals(List.of(LEFT, BIN), world.placements.stream().map(r -> r.constraints().anchor()).toList());
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
        anomaly(LEFT, "空盒留在背包");
    }

    @ParameterizedTest @ValueSource(strings = {"placement", "shortReturn", "unconfirmedReturn"})
    void stopsWhenPlacementOrLoanReturnIsUnsettled(String failure) {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        game.chest(LEFT, box());
        game.backpack.setItem(9, glass(7));
        overflow();
        String key = MinecraftItemIdentity.key(box());
        var shell = Map.of(key, 1);
        boolean placement = failure.equals("placement");
        if (placement) {
            var unknown = new UnconfirmedPlacement(key, new ContainerTarget(SITE, "minecraft:shulker_box"), DIMENSION);
            world.placementFailures.put(BIN, new PlaceResult(PlaceStatus.UNCONFIRMED, null, List.of(), unknown, List.of()));
        } else {
            noPlacementSite(BIN);
            game.fault = new MaterialCollectionWorld.Fault(LEFT, false, 0, failure.equals("shortReturn") ? 0 : 1, false);
        }
        var task = world.classification(false);
        var result = finish(task, TaskModuleState.FAILED);
        assertEquals(failure.equals("shortReturn") ? Map.of() : shell, result.unconfirmed());
        assertEquals(List.of(shell), offers(LEFT, true));
        assertEquals(placement ? List.of() : List.of(shell), offers(LEFT, false));
        assertTrue(offers(OVERFLOW, false).isEmpty());
        assertEquals(7, MaterialCollectionWorld.counts(game.backpack).get(GLASS));
        assertEquals(1, world.placements.size());
        assertTrue(world.manager.anomalies().stream().noneMatch(a -> a.reason().contains("本轮跳过")));
        assertEquals(result, task.tick());
    }

    @ParameterizedTest @ValueSource(ints = {0, 9})
    void unpacksAsMuchCargoAsFitsAlongsideTheRecoveredShell(int hotbarSlots) {
        glassBin(StoragePolicy.DEFAULT);
        overflow();
        lockAllBut(27, hotbarSlots);
        game.chest(LEFT, box(stacks(27)));
        complete(false);
        int cycles = hotbarSlots == 0 ? 2 : 1;
        assertEquals(cycles, world.placements.size());
        assertEquals(cycles, world.recoveries.size());
        assertEquals(cycles, offers(BIN, false).size());
        assertEquals(cycles, Collections.frequency(world.arrivals, BIN), world.arrivals::toString);
        assertEquals(1, Collections.frequency(world.arrivals, LEFT));
        assertEquals(cycles, offers(SITE, true).size());
        assertEquals(hotbarSlots == 0 ? List.of(Map.of(GLASS, 26 * 64), Map.of(GLASS, 64))
                : List.of(Map.of(GLASS, FULL)), offers(SITE, true));
        assertEquals(FULL, stock(BIN).get(GLASS));
        assertFalse(game.containers.containsKey(SITE));
    }

    @Test void fillsOnlyUnlockedSlotsAndMatchingStacksBeforeStartingAnotherBatch() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        lockAllBut(2, 0);
        var protectedStack = game.backpack.getItem(0);
        game.backpack.setItem(9, glass(60));
        game.chest(LEFT, glass(4), new ItemStack(Items.STONE, 64), new ItemStack(Items.STONE, 12));
        var result = complete(false);
        assertEquals(List.of(take(LEFT, Map.of(GLASS, 4, STONE, 64)), send(BIN, GLASS, 64),
                send(NEXT, STONE, 64), take(LEFT, Map.of(STONE, 12)), send(NEXT, STONE, 12)), game.visits);
        assertSame(protectedStack, game.backpack.getItem(0));
        assertEquals(Map.of("minecraft:bread", 34 * 64), MaterialCollectionWorld.counts(game.backpack));
        assertTrue(stock(LEFT).isEmpty());
        assertTrue(result.message().contains("已分 140 件"), result::message);
    }

    @Test void combinesIntactFullBoxesWithLooseCargoAndLeavesEmptyShellsForSettlement() {
        glassBin(mixed(0, false));
        stoneBin();
        var full = box(stacks(27));
        String key = MinecraftItemIdentity.key(full);
        game.chest(LEFT, full, full, new ItemStack(Items.STONE, 8), box());
        overflow();
        complete(true);
        assertEquals(take(LEFT, Map.of(key, 2, STONE, 8)), game.visits.getFirst());
        assertEquals(List.of(Map.of(key, 2)), offers(BIN, false));
        assertEquals(List.of(Map.of(STONE, 8)), offers(NEXT, false));
        assertEquals(take(LEFT, Map.of(MinecraftItemIdentity.key(box()), 1)), game.visits.get(3));
        assertTrue(world.placements.isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void leavesRoomToBorrowAndRecoverABoxAlongsideOtherCargo(boolean preprocess) {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        stoneBin();
        lockAllBut(3, 0);
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 64), new ItemStack(Items.STONE, 6), box());
        complete(preprocess);
        assertEquals(take(LEFT, Map.of(GLASS, 8, STONE, 64)), game.visits.getFirst());
        // The shell is at our feet and taking it still leaves the stone deliverable.
        assertEquals(take(LEFT, Map.of(MinecraftItemIdentity.key(box()), 1)), game.visits.get(1));
        assertEquals(send(NEXT, STONE, 64), game.visits.get(2));
        assertEquals(take(LEFT, Map.of(STONE, 6)), game.visits.get(5));
        assertEquals(send(NEXT, STONE, 6), game.visits.get(6));
        assertEquals(3, offers(LEFT, true).size());
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
        assertEquals(List.of(Map.of(STONE, 64), Map.of(STONE, 6)), offers(NEXT, false));
        assertEquals(1, world.recoveries.size());
        assertFalse(game.containers.containsKey(SITE));
    }

    @ParameterizedTest @ValueSource(ints = {1, 2})
    void combinesTwoLoansAtOneWarehouseWhenBothBoxesFit(int spare) {
        lockAllBut(2, spare);
        var boxed = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
        glassBin(boxed);
        world.bind(NEXT, Blocks.STONE.defaultBlockState(), boxed);
        game.chest(NEXT);
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 6));
        game.chest(EMPTY, box(), box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        complete(false);
        assertEquals(Collections.nCopies(2 / spare, Map.of(MinecraftItemIdentity.key(box()), spare)), offers(EMPTY, true));
        assertEquals(2, game.placements);
        assertEquals(2, game.recoveries);
        assertEquals(2 / spare, Collections.frequency(world.arrivals, EMPTY), world.arrivals::toString);
        assertEquals(2 / spare * 2, Collections.frequency(game.opens, EMPTY), game.opens::toString);
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
        assertEquals(List.of(Map.of(STONE, 6)), boxesAt(NEXT));
        assertEquals(Map.of("minecraft:bread", (34 - spare) * 64), MaterialCollectionWorld.counts(game.backpack));
        assertTrue(world.context.workspace().managedItems().isEmpty());
    }

    @ParameterizedTest @ValueSource(ints = {0, 1})
    void picksUpAnOnRouteShellOnlyWhenThereIsRoom(int spare) {
        var supply = new BlockPosition(7, 64, 0);
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        stoneBin();
        lockAllBut(2, spare);
        game.backpack.setItem(9, glass(8));
        game.backpack.setItem(10, new ItemStack(Items.STONE, 6));
        game.chest(supply, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(supply), false, 0));
        complete(false);
        var takeBox = take(supply, Map.of(MinecraftItemIdentity.key(box()), 1));
        var sendStone = send(NEXT, STONE, 6);
        assertEquals(1, Collections.frequency(game.visits, takeBox));
        assertEquals(spare > 0, game.visits.indexOf(takeBox) < game.visits.indexOf(sendStone), game.visits::toString);
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
        assertEquals(Map.of(STONE, 6), stock(NEXT));
    }

    @Test void lostReceiverIsReplannedWithOtherLoansBeforeGoingForALongShellTrip() {
        var remote = new BlockPosition(70, 64, 0);
        glassBin(mixed(0, false));
        world.bind(NEXT, Blocks.STONE.defaultBlockState(), mixed(0, false));
        game.chest(LEFT, glass(9), new ItemStack(Items.STONE, 7));
        game.chest(BIN);
        game.chest(NEXT, box(new ItemStack(Items.STONE, 1)));
        game.chest(remote, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(remote), false, 0));
        var task = world.classification(false);
        until(task, () -> !offers(LEFT, true).isEmpty());
        world.context.workspace().warehouse().observe(new ContainerTarget(BIN, "minecraft:barrel"),
                CacheSnapshot.from(27, List.of(box(glass(2)))));
        world.context.workspace().warehouse().observe(new ContainerTarget(NEXT, "minecraft:barrel"),
                CacheSnapshot.from(27, List.of(box(new ItemStack(Items.STONE, 1)))));
        finish(task, TaskModuleState.SUCCEEDED);
        var visits = game.visits.stream().map(MaterialCollectionWorld.Visit::at).toList();
        assertTrue(visits.indexOf(NEXT) >= 0 && visits.indexOf(NEXT) < visits.indexOf(remote), visits::toString);
        assertEquals(1, offers(remote, true).size());
        assertEquals(List.of(Map.of(GLASS, 9)), boxesAt(BIN));
        assertEquals(List.of(Map.of(STONE, 8)), boxesAt(NEXT));
        assertTrue(game.backpack.isEmpty());
    }

    @Test void replacedReceiverUsesTheNewIdentityWithoutBorrowingAnEmptyBox() {
        glassBin(mixed(0, false));
        game.chest(LEFT, glass(9));
        game.chest(BIN, box(glass(6)));
        game.chest(EMPTY, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        var task = world.classification(false);
        until(task, () -> !offers(LEFT, true).isEmpty());
        world.context.workspace().warehouse().observe(new ContainerTarget(BIN, "minecraft:barrel"),
                CacheSnapshot.from(27, List.of(box(glass(2)))));
        finish(task, TaskModuleState.SUCCEEDED);
        assertTrue(offers(EMPTY, true).isEmpty());
        assertEquals(List.of(Map.of(GLASS, 15)), boxesAt(BIN));
        assertTrue(game.backpack.isEmpty());
    }

    @Test void staleBoxOnlyReadIsCheckedBeforeDispatchingASeparateSupplyTrip() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        game.chest(LEFT, glass(11));
        game.chest(BIN, box(glass(10)));
        game.chest(EMPTY, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        var task = world.classification(false);
        until(task, () -> !offers(LEFT, true).isEmpty());
        var target = new ContainerTarget(BIN, "minecraft:barrel");
        var ledger = world.context.workspace().warehouse();
        ledger.observe(target, CacheSnapshot.from(27, List.of()));
        ledger.recheck(target);
        finish(task, TaskModuleState.SUCCEEDED);
        assertTrue(game.reads.contains(BIN));
        assertFalse(game.reads.contains(EMPTY));
        assertEquals(List.of(Map.of(GLASS, 21)), boxesAt(BIN));
    }

    @Test void onlyFreshOrFrequentBoxStorageSuggestsASpare() {
        var hot = new dev.stowling.v2.runtime.modules.AdaptiveCache.Advice(true, false, true, false, 1, 4);
        var cold = new dev.stowling.v2.runtime.modules.AdaptiveCache.Advice(true, false, false, false, 1, 0);
        var old = new WarehouseDepositQuery.PackingEstimate(0, 0, 1, false, false);
        assertTrue(WarehouseDistribution.considerSpare(hot, old));
        assertFalse(WarehouseDistribution.considerSpare(cold, old));
        assertTrue(WarehouseDistribution.considerSpare(cold, new WarehouseDepositQuery.PackingEstimate(0, 0, 1, false, true)));
        assertFalse(WarehouseDistribution.considerSpare(hot, new WarehouseDepositQuery.PackingEstimate(8, 0, 0, false, true)));
        assertFalse(WarehouseDistribution.considerSpare(hot, new WarehouseDepositQuery.PackingEstimate(0, 4, 1, false, true)));
        assertFalse(WarehouseDistribution.considerSpare(new AdaptiveCache.Advice(true, true, true, false, 1, 4), old));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void refillCostUsesTheActualReachOfTheDeliveryStand(boolean reachable) {
        checkRefill(reachable, 12, reachable);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void aReachableSourceDoesNotJustifyBacktrackingForTheNewDelivery(boolean reachable) {
        // From 11, direct delivery at 9 then supply at 13 and delivery at 10 costs 9.
        // Supply first, then 10, return to the pickup stand at 11, finish at 9 costs 8.
        checkRefill(reachable, 9, false);
    }

    private void checkRefill(boolean reachable, int destination, boolean takeFirst) {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        stoneBin();
        lockAllBut(2, 1);
        game.backpack.setItem(9, glass(8));
        game.backpack.setItem(10, new ItemStack(Items.STONE, 64));
        var nearby = new BlockPosition(destination, 64, 0);
        routing(target(nearby, RegionStorageMode.NORMAL));
        game.chest(nearby);
        game.chest(SECOND, new ItemStack(Items.ANDESITE, 5));
        game.chest(EMPTY, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        world.inReach = (from, to) -> from.equals(to) || reachable && from.equals(NEXT) && to.equals(SECOND);
        var result = complete(false);
        assertEquals(takeFirst ? SECOND : EMPTY, game.visits.get(1).at(), game.visits::toString);
        assertEquals(Map.of("minecraft:andesite", 5), stock(nearby));
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
        assertTrue(result.message().contains("已分 77 件，异常 0 条"), result::message);
    }

    @Test void takesNearbySupplyBeforeReturningForDistantUnrelatedStock() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        stoneBin();
        lockAllBut(2, 1);
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 64), new ItemStack(Items.STONE, 6));
        game.chest(EMPTY, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        complete(true);
        assertEquals(List.of(take(LEFT, Map.of(GLASS, 8, STONE, 64)), send(NEXT, STONE, 64),
                take(EMPTY, Map.of(MinecraftItemIdentity.key(box()), 1))), game.visits.subList(0, 3));
        assertEquals(List.of(take(LEFT, Map.of(STONE, 6)), send(NEXT, STONE, 6)), game.visits.subList(5, 7));
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
        assertTrue(world.context.workspace().managedItems().isEmpty());
    }

    @Test void returnsTheShellCollectedDuringRefillToItsOwnChestOnPlacementFailure() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        stoneBin();
        overflow();
        lockAllBut(2, 1);
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 64));
        game.chest(SECOND, new ItemStack(Items.STONE, 6), box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), true, 1));
        noPlacementSite(BIN);
        var result = complete(false);
        var shell = Map.of(MinecraftItemIdentity.key(box()), 1);
        assertEquals(List.of(shell), offers(SECOND, false));
        assertEquals(shell, stock(SECOND));
        assertEquals(Map.of(STONE, 70), stock(NEXT));
        assertEquals(Map.of(GLASS, 8), stock(OVERFLOW));
        assertTrue(result.message().contains("已分 78 件"), result::message);
        anomaly(BIN, "借盒已归还");
    }

    @Test void prepacksAcrossChestsWithJustEnoughRoomForTheBoxAndItsLooseQuota() {
        glassBin(new StoragePolicy(StorageMode.PER_ITEM_MIXED, 0, true, null, false, 1, null));
        stoneBin();
        lockAllBut(27, 1);
        var first = new ArrayList<>(List.of(stacks(26)));
        first.addFirst(new ItemStack(Items.STONE, 64));
        game.chest(LEFT, first.toArray(ItemStack[]::new));
        game.chest(SECOND, glass(64), glass(64), box());
        complete(true);
        String shell = MinecraftItemIdentity.key(box());
        assertEquals(List.of(take(SECOND, Map.of(GLASS, 128)), take(LEFT, Map.of(GLASS, 25 * 64)),
                take(SECOND, Map.of(shell, 1)), send(SITE, GLASS, FULL)), game.visits.subList(0, 4));
        assertEquals(List.of(Map.of(GLASS, 64), Map.of(MinecraftItemIdentity.key(box(stacks(27))), 1)), offers(BIN, false), game.visits::toString);
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
        assertEquals(64, stock(NEXT).get(STONE));
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void sendsTheLoadedBatchBeforeFetchingABoxThatNeedsUnpacking(boolean preprocess) {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        lockAllBut(2, 0);
        var mixedBox = box(glass(8), new ItemStack(Items.STONE, 5));
        var pureBox = preprocess ? box(glass(12)) : box(stacks(27));
        game.chest(LEFT, new ItemStack(Items.STONE, 64), mixedBox, pureBox);
        game.chest(SECOND, glass(64));
        overflow();
        complete(preprocess);
        assertEquals(List.of(take(SECOND, Map.of(GLASS, 64)), take(LEFT, Map.of(STONE, 64)),
                send(BIN, GLASS, 64), send(NEXT, STONE, 64), take(LEFT, Map.of(MinecraftItemIdentity.key(mixedBox), 1))),
                game.visits.subList(0, 5));
        assertEquals(List.of(Map.of(STONE, 64), Map.of(MinecraftItemIdentity.key(mixedBox), 1),
                Map.of(MinecraftItemIdentity.key(pureBox), 1)), offers(LEFT, true).stream()
                        .filter(items -> !items.containsKey(MinecraftItemIdentity.key(box()))).toList());
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty());
        assertEquals(69, stock(NEXT).get(STONE));
        assertEquals(preprocess ? 84 : FULL + 72, stock(BIN).get(GLASS) + stock(OVERFLOW).getOrDefault(GLASS, 0));
        assertEquals(world.placements.size(), world.recoveries.size());
        assertFalse(game.containers.containsKey(SITE));
    }

    @Test void reconcilesEachItemInAShortMultiItemReceipt() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        game.chest(LEFT, glass(10), new ItemStack(Items.STONE, 6));
        var task = world.classification(false);
        // The player fills the pack between planning the withdrawal and receiving it.
        awaitWithdrawalPlan(task);
        for (int i = 0; i < 36; i++) game.backpack.setItem(i, new ItemStack(Items.BREAD, 64));
        game.backpack.setItem(9, glass(61));
        until(task, () -> !game.visits.isEmpty());
        game.backpack.clearContent();
        game.backpack.setItem(9, glass(3)); // The player removes only their own items.
        var result = finish(task, TaskModuleState.FAILED);
        assertEquals(List.of(take(LEFT, Map.of(GLASS, 10, STONE, 6)), take(LEFT, Map.of(GLASS, 7)),
                send(BIN, GLASS, 10)), game.visits);
        assertEquals(Map.of(STONE, 6), stock(LEFT));
        anomaly(LEFT, "实收 3/10");
        anomaly(LEFT, "实收 0/6");
        assertTrue(result.message().contains("未处理来源物品") && result.message().contains(STONE + "=6"), result::message);
    }

    private void awaitWithdrawalPlan(TaskModuleExecutor task) {
        for (int tick = 0; tick < 300; tick++) {
            var step = task.tick();
            assertTrue(ClassificationTransfers.pending(step), step::message);
            if (step.message().startsWith("取出 ")) return;
        }
        fail("未安排来源箱取货");
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void cancellationBetweenSourceChestsReturnsTheWholeLoad(boolean secondVisitScheduled) {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        game.chest(SECOND, glass(8), new ItemStack(Items.STONE, 6));
        game.chest(LEFT, glass(5));
        var task = world.classification(false);
        until(task, () -> !game.visits.isEmpty());
        if (secondVisitScheduled) awaitWithdrawalPlan(task);
        task.requestStop();
        var result = finish(task, TaskModuleState.SUCCEEDED);
        var items = Map.of(GLASS, 8, STONE, 6);
        assertEquals(List.of(take(SECOND, items), new MaterialCollectionWorld.Visit(LEFT, false, items)), game.visits);
        assertEquals(Map.of(GLASS, 13, STONE, 6), stock(LEFT));
        assertTrue(stock(SECOND).isEmpty());
        assertTrue(result.message().contains("已退回待分类区"), result::message);
        assertTrue(game.backpack.isEmpty());
    }

    @Test void combinesBothSourcesAndUnlockedBackpackWhileRecoveringWithProtectedToolsExcluded() {
        glassBin(StoragePolicy.DEFAULT);
        var full = box(stacks(27));
        game.chest(LEFT, full);
        game.chest(SECOND, glass(9));
        game.backpack.setItem(0, glass(5));
        var pick = new ItemStack(Items.DIAMOND_PICKAXE);
        game.backpack.setItem(32, pick);
        var food = new ItemStack(Items.BREAD, 8);
        game.backpack.setItem(33, food);
        var inventory = world.registry.inventory();
        inventory.observe();
        for (int slot : List.of(32, 33)) {
            inventory.setLocked(inventory.view(false, true, Map.of()).revision(), slot, true);
        }
        world.bind(NEXT, Blocks.GLASS.defaultBlockState(), StoragePolicy.DEFAULT);
        game.chest(NEXT);
        overflow();
        var task = world.classification(true);
        until(task, () -> !world.recoveries.isEmpty());
        assertSame(pick, game.backpack.getItem(32));
        assertSame(food, game.backpack.getItem(33));
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(GLASS, FULL), stock(BIN));
        assertEquals(Map.of(GLASS, 14), stock(NEXT));
        assertEquals(1, Collections.frequency(game.reads, LEFT));
        assertFalse(game.reads.contains(RIGHT));
        assertEquals(List.of(Map.of(MinecraftItemIdentity.key(full), 1)), offers(LEFT, true));
        assertEquals(List.of(Map.of(GLASS, 9)), offers(SECOND, true));
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty());
        assertEquals(List.of(Map.of()), boxesAt(OVERFLOW));
        assertTrue(world.recoveries.stream().allMatch(r -> r.excludeLockedSlots()));
        assertEquals(Map.of("minecraft:diamond_pickaxe", 1, "minecraft:bread", 8),
                MaterialCollectionWorld.counts(game.backpack));
        assertSame(pick, game.backpack.getItem(32));
        assertSame(food, game.backpack.getItem(33));
        assertEquals(OVERFLOW, world.position);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void preprocessingSwitchChangesWhereLooseCargoIsPacked(boolean preprocess) {
        glassBin(mixed(1, false));
        game.chest(LEFT, stacks(26));
        game.chest(SECOND, glass(64), box());
        complete(preprocess);
        assertEquals(preprocess ? 0 : 64, stock(BIN).getOrDefault(GLASS, 0));
        assertEquals(List.of(Map.of(GLASS, preprocess ? FULL : FULL - 64)), boxesAt(BIN));
        assertFalse(world.placements.isEmpty());
        assertEquals(preprocess ? SECOND : BIN, world.placements.getFirst().constraints().anchor());
        assertTrue(stock(SECOND).isEmpty() && stock(LEFT).isEmpty() && game.backpack.isEmpty());
    }

    private static ItemStack mixedLoad(int glassStacks, int stoneStacks) {
        var contents = new ArrayList<>(List.of(stacks(glassStacks)));
        for (int i = 0; i < stoneStacks; i++) contents.add(new ItemStack(Items.STONE, 64));
        return box(contents.toArray(ItemStack[]::new));
    }

    @Test void poolsRepeatedMixedLoadsBeforeVisitingEitherBin() {
        glassBin(mixed(0, false));
        stoneBin();
        overflow();
        game.chest(LEFT, mixedLoad(23, 4), mixedLoad(23, 4), box(), box());
        game.chest(SECOND, mixedLoad(8, 2));
        complete(true);

        assertEquals(List.of(Map.of(GLASS, 8 * 64), Map.of(GLASS, 19 * 64),
                Map.of(GLASS, 4 * 64), Map.of(GLASS, 23 * 64)), offers(SITE, true).subList(0, 4));
        assertEquals(List.of(Map.of(GLASS, FULL), Map.of(GLASS, FULL)), boxesAt(BIN));
        assertEquals(1, offers(BIN, false).size());
        assertEquals(List.of(Map.of(STONE, 10 * 64)), offers(NEXT, false));
        assertTrue(world.placements.stream().allMatch(p -> Set.of(LEFT, SECOND).contains(p.constraints().anchor())));
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty() && game.backpack.isEmpty());
        assertEquals(world.placements.size(), world.recoveries.size());
    }

    @Test void reusesAnEmptiedRemainderWhenNoEmptyBoxesAreInStock() {
        glassBin(mixed(0, false));
        stoneBin();
        overflow();
        game.chest(LEFT, mixedLoad(23, 4), mixedLoad(23, 4));
        game.chest(SECOND, box(stacks(8)));
        complete(true);
        assertEquals(List.of(Map.of(GLASS, FULL), Map.of(GLASS, FULL)), boxesAt(BIN));
        assertEquals(1, offers(BIN, false).size());
        assertEquals(List.of(Map.of(STONE, 8 * 64)), offers(NEXT, false), game.visits::toString);
        assertTrue(world.placements.stream().allMatch(p -> Set.of(LEFT, SECOND).contains(p.constraints().anchor())));
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty() && game.backpack.isEmpty());
    }

    @Test void poolsMixedLoadsAcrossTripsWhenOnlyLooseStorageIsAllowed() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        overflow();
        game.chest(LEFT, mixedLoad(23, 4), mixedLoad(23, 4));
        game.containers.put(BIN, new net.minecraft.world.SimpleContainer(54));
        complete(true);
        assertEquals(List.of(Map.of(GLASS, FULL), Map.of(GLASS, 19 * 64)),
                offers(BIN, false));
        assertEquals(List.of(Map.of(STONE, 8 * 64)), offers(NEXT, false));
        assertTrue(world.placements.stream().allMatch(p -> LEFT.equals(p.constraints().anchor())));
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
    }

    @Test void poolsSmallLooseLoadsAcrossBoxesAndKeepsUnknownContentsIntact() {
        glassBin(StoragePolicy.DEFAULT);
        overflow();
        game.chest(LEFT, box(glass(25), new ItemStack(Items.STONE, 3)), box(glass(27)));
        game.chest(SECOND, box(glass(12)));
        complete(true);
        assertEquals(List.of(Map.of(GLASS, 64)), offers(BIN, false));
        assertTrue(boxesAt(OVERFLOW).contains(Map.of(STONE, 3)));
        assertTrue(world.placements.stream().allMatch(p -> Set.of(LEFT, SECOND).contains(p.constraints().anchor())));
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty() && game.backpack.isEmpty());
    }

    @Test void poolsMatchingLooseCargoOnlyUpToRecoverySpace() {
        glassBin(StoragePolicy.DEFAULT);
        lockAllBut(3, 0);
        overflow();
        game.chest(LEFT, box(glass(48)), box(glass(48)));
        game.chest(SECOND, box(glass(48)));
        complete(true);
        assertEquals(144, stock(BIN).get(GLASS));
        assertTrue(offers(BIN, false).size() < 3);
        assertEquals(world.placements.size(), world.recoveries.size());
        assertTrue(stock(LEFT).isEmpty() && stock(SECOND).isEmpty());
    }

    @Test void fullBoxPassesThroughIntactWhilePartialAndMixedBoxesSupplyTheNextFullBox() {
        glassBin(mixed(0, false));
        var full = box(stacks(27));
        var half = box(stacks(13));
        var mixedContents = new ArrayList<>(List.of(stacks(14)));
        mixedContents.add(new ItemStack(Items.STONE, 3));
        var mixed = box(mixedContents.toArray(ItemStack[]::new));
        game.chest(LEFT, full, half);
        game.chest(SECOND, mixed, box());
        game.chest(EMPTY, new ItemStack(Items.DYED_SHULKER_BOX.blue()));
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), true, 1));
        overflow();
        complete(true);
        assertEquals(List.of(Map.of(GLASS, FULL), Map.of(GLASS, FULL)), boxesAt(BIN));
        var placed = world.placements.stream().map(r -> r.boxes().getFirst()).toList();
        assertFalse(placed.contains(MinecraftItemIdentity.key(full)));
        assertTrue(placed.containsAll(List.of(MinecraftItemIdentity.key(half), MinecraftItemIdentity.key(mixed))));
        assertEquals(List.of(Map.of(GLASS, 14 * 64), Map.of(GLASS, 13 * 64)), offers(SITE, true));
        assertEquals(List.of(Map.of(GLASS, FULL)), offers(SITE, false));
        assertEquals(3, placed.size());
        assertTrue(offers(EMPTY, true).isEmpty());
        assertEquals(1, boxesAt(LEFT).size() + boxesAt(SECOND).size());
        assertEquals(List.of(Map.of()), boxesAt(EMPTY));
        assertEquals(List.of(Map.of(STONE, 3)), boxesAt(OVERFLOW));
        assertTrue(game.backpack.isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void sharedStorageTakesMultipleKindsInOneOpeningAndBooksOnlyWhatFits(boolean limited) {
        glassBin(StoragePolicy.DEFAULT);
        var extra = new CategoryContainerOverrideDefinition(UUID.randomUUID(), BIN,
                CategoryContainerOverrideMode.ADD, List.of(STONE));
        var binding = world.bindings.removeFirst();
        world.bindings.add(new CategoryBindingDefinition(binding.id(), binding.markerArea(), binding.storageArea(),
                binding.ruleId(), List.of(), List.of(extra), null, StoragePolicy.DEFAULT));
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 7));
        if (limited) {
            overflow();
            var stock = stacks(27);
            stock[0] = glass(60);
            stock[1] = new ItemStack(Items.STONE, 56);
            game.chest(BIN, stock);
        }
        var result = complete(false);
        assertEquals(List.of(Map.of(GLASS, 8, STONE, 7)), offers(BIN, false));
        assertEquals(limited ? FULL - 64 : 8, stock(BIN).get(GLASS));
        assertEquals(limited ? 63 : 7, stock(BIN).get(STONE));
        if (limited) assertEquals(Map.of(GLASS, 4), stock(OVERFLOW));
        assertTrue(result.message().contains("已分 15 件"), result::message);
        assertTrue(world.context.workspace().managedItems().isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void combinesKnownAndForecastNeedsBeforePassingTheSharedSupply(boolean bothObserved) {
        var supply = new BlockPosition(7, 64, 0);
        glassBin(bothObserved ? mixed(0, false) : new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        world.bind(NEXT, Blocks.STONE.defaultBlockState(), mixed(0, false));
        game.chest(NEXT);
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 6));
        game.chest(supply, box(), box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(supply), false, 0));
        var task = world.classification(false);
        until(task, () -> !offers(LEFT, true).isEmpty());
        for (var target : bothObserved ? List.of(BIN, NEXT) : List.of(NEXT)) {
            world.context.workspace().warehouse().observe(new ContainerTarget(target, "minecraft:barrel"),
                    CacheSnapshot.from(27, List.of()));
        }
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(MinecraftItemIdentity.key(box()), 2)), offers(supply, true));
        assertEquals(supply, game.visits.get(1).at());
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
        assertEquals(List.of(Map.of(STONE, 6)), boxesAt(NEXT));
        assertTrue(result.message().contains("已分 14 件，异常 0 条"), result::message);
    }

    @Test void perItemQuotaUsesEachStackLimitBeforePackingTheSurplus() {
        var perItem = new StoragePolicy(StorageMode.PER_ITEM_MIXED, 0, true, null, false, 1, null);
        glassBin(perItem);
        // A second marker for the same destination has a 16-item stack limit.
        var snow = new CategoryContainerOverrideDefinition(UUID.randomUUID(), BIN,
                CategoryContainerOverrideMode.ADD, List.of("minecraft:snowball"));
        var binding = world.bindings.removeFirst();
        world.bindings.add(new CategoryBindingDefinition(binding.id(), binding.markerArea(), binding.storageArea(),
                binding.ruleId(), List.of(), List.of(snow), null, perItem));
        game.chest(LEFT, stacks(27));
        game.chest(SECOND, glass(64), new ItemStack(Items.SNOWBALL, 16), new ItemStack(Items.SNOWBALL, 4), box(), box());
        complete(true);
        assertEquals(64, stock(BIN).get(GLASS));
        assertEquals(16, stock(BIN).get("minecraft:snowball"));
        assertEquals(Set.of(Map.of(GLASS, FULL), Map.of("minecraft:snowball", 4)), Set.copyOf(boxesAt(BIN)));
        assertEquals(2, boxesAt(BIN).size());
        assertEquals(List.of(Map.of("minecraft:snowball", 16), Map.of(GLASS, 64)), offers(BIN, false).subList(0, 2));
        assertTrue(game.backpack.isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void mixedStorageLeavesInternalRefillToIndependentOrganization(boolean refill) {
        glassBin(mixed(1, refill));
        var full = box(stacks(27));
        game.chest(BIN, full);
        game.chest(LEFT, glass(4));
        complete(false);
        assertEquals(4, stock(BIN).get(GLASS));
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
        assertTrue(offers(BIN, true).isEmpty());
        assertFalse(game.containers.containsKey(SITE));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void plansRequiredChecksAlongsideTheRemainingDirectStops(boolean near) {
        var store = new BlockPosition(near ? 10 : 32, 64, 0);
        var rest = new BlockPosition(20, 64, 0);
        world.bind(store, Blocks.GLASS.defaultBlockState(),
                new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null, false, null, world.point(PARTIAL)));
        game.chest(store);
        game.chest(PARTIAL, box(glass(1)));
        game.chest(rest);
        routing(target(rest, RegionStorageMode.NORMAL));
        game.chest(LEFT, glass(8), new ItemStack(Items.STONE, 3));
        var task = world.classification(false);
        until(task, () -> !offers(rest, false).isEmpty());
        assertEquals(near, game.reads.contains(store), game.reads::toString);
        assertTrue(offers(PARTIAL, true).isEmpty());
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(1, Collections.frequency(game.reads, store));
        assertEquals(List.of(Map.of(GLASS, 9)), boxesAt(PARTIAL));
        assertTrue(result.message().contains("已分 11 件，异常 0 条"), result::message);
    }

    @ParameterizedTest @ValueSource(strings = {"room", "tight", "uncertain", "redirect"})
    void finishesNearbyPackingBeforeTakingSealedCargoAway(String scenario) {
        var store = new BlockPosition(48, 64, 0);
        world.bind(store, Blocks.GLASS.defaultBlockState(),
                new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null, false, null, world.point(PARTIAL)));
        game.chest(store);
        var almostFull = stacks(27);
        almostFull[26] = glass(60);
        game.chest(PARTIAL, box(almostFull));
        game.chest(LEFT, glass(9));
        game.chest(EMPTY, box());
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        boolean spare = !scenario.equals("tight");
        if (!spare) lockAllBut(1, 1);
        if (scenario.equals("uncertain")) {
            game.fault = new MaterialCollectionWorld.Fault(store, false, 0, 1, false);
            var stopped = finish(world.classification(false), TaskModuleState.FAILED);
            assertFalse(stopped.unconfirmed().isEmpty());
            assertEquals(store, game.visits.getLast().at());
            assertEquals(List.of(Map.of(GLASS, 5)), boxesAt(PARTIAL));
            assertTrue(stopped.message().contains("已分 5 件"), stopped::message);
            return;
        }
        if (scenario.equals("redirect")) {
            overflow();
            game.fault = new MaterialCollectionWorld.Fault(store, false, 0, 0, false);
            var redirected = complete(false);
            assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(OVERFLOW));
            assertEquals(List.of(Map.of(GLASS, 5)), boxesAt(PARTIAL));
            assertTrue(redirected.message().contains("已分 9 件"), redirected::message);
            assertTrue(world.context.workspace().managedItems().isEmpty());
            return;
        }
        var result = complete(false);
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(store));
        assertEquals(List.of(Map.of(GLASS, 5)), boxesAt(PARTIAL));
        assertEquals(spare ? store : PARTIAL, game.visits.getLast().at(), game.visits::toString);
        assertEquals(1, Collections.frequency(game.reads, PARTIAL), game.reads::toString);
        assertTrue(result.message().contains("已分 9 件，异常 0 条"), result::message);
        assertTrue(world.context.workspace().managedItems().isEmpty());
    }

    @Test void boxOnlySendsPartialOutsideAndBorrowsItOnTheNextRun() {
        glassBin(new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null, false, null, world.point(PARTIAL)));
        game.chest(PARTIAL);
        game.chest(LEFT, glass(64), box());
        complete(false);
        assertTrue(stock(BIN).isEmpty());
        assertEquals(List.of(Map.of(GLASS, 64)), boxesAt(PARTIAL));
        var partialKey = stock(PARTIAL).keySet().iterator().next();
        game.chest(LEFT, stacks(26));
        complete(false);
        assertEquals(List.of(Map.of(partialKey, 1)), offers(PARTIAL, true));
        assertTrue(stock(PARTIAL).isEmpty());
        assertEquals(List.of(Map.of(GLASS, FULL)), boxesAt(BIN));
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
    }

    @Test void skipsBlockedDoubleChestAndFirstTargetAndLogsBothPositions() {
        glassBin(StoragePolicy.DEFAULT);
        world.bind(NEXT, Blocks.GLASS.defaultBlockState(), StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(40));
        game.chest(SECOND, glass(7));
        game.chest(NEXT);
        world.blocked.addAll(List.of(LEFT, RIGHT, BIN));
        var result = finish(world.classification(false), TaskModuleState.FAILED);
        assertTrue(result.message().contains("未核对来源箱") && result.message().contains(LEFT.toString()), result::message);
        assertEquals(Map.of(GLASS, 40), stock(LEFT));
        assertTrue(offers(LEFT, true).isEmpty() && offers(BIN, false).isEmpty());
        assertEquals(Map.of(GLASS, 7), stock(NEXT));
        anomaly(LEFT, "无法到达");
        anomaly(BIN, "无法到达");
        assertEquals(NEXT, world.position);
    }

    @Test void shortWithdrawalUsesTheObservedRemainderOnTheNextTrip() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(10));
        var task = world.classification(false);
        until(task, () -> game.reads.contains(LEFT));
        game.chest(LEFT, glass(8));
        game.fault = new MaterialCollectionWorld.Fault(LEFT, true, 3, 0, false);
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(GLASS, 10), Map.of(GLASS, 5)), offers(LEFT, true));
        assertEquals(Map.of(GLASS, 8), stock(BIN));
        assertTrue(stock(LEFT).isEmpty());
    }

    @ParameterizedTest @ValueSource(ints = {0, 3})
    void shortWithdrawalCanConfirmTheSourceIsEmpty(int actual) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(10));
        var task = world.classification(false);
        until(task, () -> game.reads.contains(LEFT));
        game.chest(LEFT, glass(actual));
        var result = finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(GLASS, 10)), offers(LEFT, true));
        assertEquals(actual, stock(BIN).getOrDefault(GLASS, 0));
        assertFalse(result.message().contains("未核对来源箱"), result::message);
    }

    @Test void unreachableAfterStocktakeReportsTheSourceAndDeliversFromTheNextChest() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(10), new ItemStack(Items.STONE, 9));
        game.chest(SECOND, glass(4));
        var task = world.classification(false);
        until(task, () -> game.reads.contains(SECOND));
        world.blocked.addAll(List.of(LEFT, RIGHT));
        var result = finish(task, TaskModuleState.FAILED);
        anomaly(LEFT, "无法到达");
        anomaly(LEFT, "未核对来源箱");
        assertTrue(result.message().contains("未核对来源箱") && result.message().contains(LEFT.toString()), result::message);
        assertTrue(offers(LEFT, true).isEmpty());
        assertEquals(Map.of(GLASS, 10, STONE, 9), stock(LEFT));
        anomaly(LEFT, STONE + " 实收 0/9");
        anomaly(LEFT, GLASS + " 实收 0/10");
        assertEquals(Map.of(GLASS, 4), stock(BIN));
    }

    @Test void zeroReceiptWithVisibleStockReportsOnlyTheObservedRemainder() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, glass(10));
        var task = world.classification(false);
        until(task, () -> game.reads.contains(LEFT));
        game.chest(LEFT, glass(6));
        game.fault = new MaterialCollectionWorld.Fault(LEFT, true, 0, 0, false);
        var result = finish(task, TaskModuleState.FAILED);
        assertEquals(List.of(Map.of(GLASS, 10)), offers(LEFT, true));
        assertEquals(Map.of(GLASS, 6), stock(LEFT));
        assertTrue(result.message().contains("未处理来源物品") && result.message().contains(GLASS + "=6"), result::message);
        anomaly(LEFT, "实收 0/10");
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void takesBothShellsFromOneStockedSourceInsteadOfTwoSeparateLoans(boolean known) {
        var boxed = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
        glassBin(boxed);
        world.bind(NEXT, Blocks.STONE.defaultBlockState(), boxed);
        game.chest(NEXT);
        game.chest(LEFT, box());
        game.chest(SECOND, box(), box(), glass(8), new ItemStack(Items.STONE, 6));
        var task = world.classification(false);
        until(task, () -> !offers(SECOND, true).isEmpty());
        if (known) {
            for (var target : List.of(BIN, NEXT)) {
                world.context.workspace().warehouse().observe(new ContainerTarget(target, "minecraft:barrel"),
                        CacheSnapshot.from(27, List.of()));
            }
        }
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(Map.of(GLASS, 8, STONE, 6), Map.of(MinecraftItemIdentity.key(box()), 2)),
                offers(SECOND, true));
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
        assertEquals(List.of(Map.of(STONE, 6)), boxesAt(NEXT));
        assertEquals(2, game.placements);
        assertEquals(2, game.recoveries);
        assertEquals(3, Collections.frequency(game.opens, SECOND), game.opens::toString);
        assertEquals(known ? 1 : 2, Collections.frequency(world.arrivals, SECOND), world.arrivals::toString);
    }

    @Test void failedSourceBoxLoanReportsTheShellAndUsesTheNextSource() {
        glassBin(mixed(0, false));
        game.backpack.setItem(0, glass(8));
        game.chest(LEFT, box());
        game.chest(SECOND, box());
        game.fault = new MaterialCollectionWorld.Fault(LEFT, true, 0, 0, false);
        var result = finish(world.classification(false), TaskModuleState.FAILED);
        String shell = MinecraftItemIdentity.key(box());
        assertEquals(List.of(Map.of(shell, 1)), offers(LEFT, true));
        assertEquals(Map.of(shell, 1), stock(LEFT));
        assertTrue(result.message().contains("未处理来源物品") && result.message().contains(shell + "=1"), result::message);
        anomaly(LEFT, "实收 0/1");
        assertEquals(List.of(Map.of(shell, 1)), offers(SECOND, true));
        assertTrue(stock(SECOND).isEmpty());
        assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(BIN));
    }

    @Test void shortWithdrawalDoesNotRequeueGoodsReturnedToTheSameChest() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, new ItemStack(Items.STONE, 10));
        lockAllBut(1, 0);
        game.backpack.setItem(9, new ItemStack(Items.STONE, 64));
        game.fault = new MaterialCollectionWorld.Fault(LEFT, true, 3, 0, false);
        var result = complete(false);
        assertEquals(List.of(Map.of(STONE, 10), Map.of(STONE, 7)), offers(LEFT, true));
        assertEquals(Map.of(STONE, 74), stock(LEFT));
        assertTrue(result.message().contains("已退回待分类区 {minecraft:stone=74}"), result::message);
    }

    @ParameterizedTest @ValueSource(ints = {4, 9})
    void batchesNineEmptyShellsWithinUnlockedSpace(int slots) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, Collections.nCopies(9, box()).toArray(ItemStack[]::new));
        game.chest(EMPTY);
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), false, 0));
        lockAllBut(slots - 2, 2);
        complete(false);
        String shell = MinecraftItemIdentity.key(box());
        var expected = new ArrayList<MaterialCollectionWorld.Visit>();
        for (int left = 9; left > 0; left -= slots) {
            int count = Math.min(slots, left);
            expected.add(take(LEFT, Map.of(shell, count)));
            expected.add(send(EMPTY, shell, count));
        }
        assertEquals(expected, game.visits);
        assertEquals(Map.of(shell, 9), stock(EMPTY));
    }

    @Test void deliversMixedEmptyShellsTogetherAfterRetainingAcrossSources() {
        glassBin(StoragePolicy.DEFAULT);
        var blue = new ItemStack(Items.DYED_SHULKER_BOX.blue());
        String shell = MinecraftItemIdentity.key(box());
        String blueShell = MinecraftItemIdentity.key(blue);
        game.chest(LEFT, box());
        game.chest(SECOND, box(), box(), blue, blue);
        game.backpack.setItem(0, blue.copy());
        game.chest(EMPTY);
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), true, 2));
        complete(false);
        assertEquals(1, boxesAt(LEFT).size());
        assertEquals(1, boxesAt(SECOND).size());
        var taken = offers(SECOND, true);
        assertEquals(1, taken.size());
        assertEquals(3, taken.getFirst().values().stream().mapToInt(Integer::intValue).sum());
        var delivered = new HashMap<>(taken.getFirst());
        delivered.merge(blueShell, 1, Integer::sum);
        assertTrue(delivered.containsKey(shell));
        assertEquals(List.of(delivered), offers(EMPTY, false));
        assertEquals(delivered, stock(EMPTY));
        assertTrue(game.backpack.isEmpty());
    }

    @Test void zeroReceiptExcludesTheEmptyShellKeptUnderTheLimit() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, box(), box(), box());
        game.chest(EMPTY);
        world.cleanup = new TaskCleanupPolicy(null, TaskResumeMode.RESTART, List.of(), null,
                new EmptyBoxWarehousePolicy(true, world.point(EMPTY), true, 1));
        game.fault = new MaterialCollectionWorld.Fault(LEFT, true, 0, 0, false);
        var result = finish(world.classification(false), TaskModuleState.FAILED);
        String shell = MinecraftItemIdentity.key(box());
        assertEquals(List.of(Map.of(shell, 2)), offers(LEFT, true));
        assertEquals(Map.of(shell, 3), stock(LEFT));
        assertTrue(result.message().contains("按上限保留空盒 1 个"), result::message);
        assertTrue(result.message().contains("未处理来源物品") && result.message().contains(shell + "=2"), result::message);
    }

    @ParameterizedTest @ValueSource(strings = {"available", "full", "disabled"})
    void separatesUnclaimedFromConfirmedCategoryOverflow(String robot) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(BIN, stacks(27));
        game.chest(LEFT, glass(6), new ItemStack(Items.STONE, 3));
        overflow();
        // The robot can continue a matching partial box, even without any empty supplies.
        if (robot.equals("full")) game.chest(ROBOT, stacks(27));
        else game.chest(ROBOT, box(glass(2)));
        if (!robot.equals("disabled")) world.parameters.put(TaskCleanupRouting.ROBOT_WAREHOUSE, world.point(ROBOT));
        complete(false);
        assertEquals(Map.of(GLASS, FULL), stock(BIN));
        assertEquals(robot.equals("available") ? Map.of(STONE, 3) : Map.of(GLASS, 6, STONE, 3), stock(OVERFLOW));
        if (robot.equals("available")) assertEquals(List.of(Map.of(GLASS, 8)), boxesAt(ROBOT));
        if (robot.equals("disabled")) assertFalse(game.reads.contains(ROBOT));
        assertTrue(stock(LEFT).isEmpty() && game.backpack.isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "full", "stranded"})
    void returnsOverflowOrListsWhatActuallyRemainsInTheBackpack(String outcome) {
        glassBin(StoragePolicy.DEFAULT);
        if (!outcome.equals("missing")) {
            overflow();
            game.chest(OVERFLOW, stacks(27));
        }
        game.chest(LEFT, new ItemStack(Items.STONE, 7));
        var task = world.classification(false);
        until(task, () -> MaterialCollectionWorld.counts(game.backpack).equals(Map.of(STONE, 7)));
        if (outcome.equals("stranded")) game.chest(LEFT, stacks(27));
        boolean stranded = outcome.equals("stranded");
        var result = finish(task, stranded ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED);
        if (stranded) {
            assertEquals(Map.of(STONE, 7), MaterialCollectionWorld.counts(game.backpack));
            assertFalse(result.message().contains("已退回待分类区"), result::message);
            assertTrue(result.message().contains("minecraft:stone=7") && result.message().contains("10格"), result::message);
            anomaly(LEFT, "未退回");
        } else {
            assertEquals(Map.of(STONE, 7), stock(LEFT));
            assertTrue(result.message().contains("已退回待分类区 {minecraft:stone=7}"), result::message);
            anomaly(LEFT, "已退回");
            assertTrue(game.backpack.isEmpty());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"source", "deposit", "borrow", "return"})
    void uncertainReceiptIsTerminalAtEveryHandoff(String operation) {
        boolean boxMove = operation.equals("borrow") || operation.equals("return");
        glassBin(boxMove ? mixed(0, false) : StoragePolicy.DEFAULT);
        var donor = box(glass(40));
        if (boxMove) {
            game.chest(BIN, donor);
            // Reserve just the loan slot. The second box must still be pending at the faulty handoff.
            lockAllBut(1, 1);
        }
        game.chest(LEFT, glass(4));
        game.chest(SECOND, box(glass(9), new ItemStack(Items.STONE, 1)));
        overflow();
        world.parameters.put(TaskCleanupRouting.ROBOT_WAREHOUSE, world.point(ROBOT));
        game.chest(ROBOT);
        var task = world.classification(false);
        String key = boxMove ? MinecraftItemIdentity.key(donor) : GLASS;
        if (operation.equals("return")) {
            until(task, () -> !world.recoveries.isEmpty());
            var recovered = game.backpack.getItems().stream().filter(MinecraftItemIdentity::isBox).toList();
            assertEquals(1, recovered.size());
            assertEquals(Map.of(GLASS, 44), MinecraftDroppedItemObserver.boxContents(recovered.getFirst()));
            key = MinecraftItemIdentity.key(recovered.getFirst());
        }
        boolean take = operation.equals("source") || operation.equals("borrow");
        BlockPosition at = operation.equals("source") ? LEFT : BIN;
        int unknown = boxMove ? 1 : 2;
        game.fault = new MaterialCollectionWorld.Fault(at, take, boxMove ? 0 : 1, unknown, false);
        var result = finish(task, TaskModuleState.FAILED);
        var last = game.visits.getLast();
        assertEquals(at, last.at());
        assertEquals(take, last.withdrawal());
        assertEquals(Map.of(key, unknown), result.unconfirmed());
        assertTrue(last.offered().containsKey(key));
        assertTrue(offers(SECOND, true).isEmpty() && offers(ROBOT, false).isEmpty() && offers(OVERFLOW, false).isEmpty());
        if (!boxMove) assertEquals(operation.equals("source") ? 1 : 3, MaterialCollectionWorld.counts(game.backpack).get(GLASS));
        var visits = List.copyOf(game.visits);
        assertEquals(result, task.tick());
        assertEquals(visits, game.visits);
    }

    @Test void cancellationAfterFirstDeliveryFinishesOnlyTheCurrentBackpackBatch() {
        glassBin(StoragePolicy.DEFAULT);
        stoneBin();
        lockAllBut(2, 0);
        game.chest(SECOND, glass(64), new ItemStack(Items.STONE, 64));
        game.chest(LEFT, glass(19));
        var task = world.classification(false);
        until(task, () -> !offers(BIN, false).isEmpty());
        task.requestStop();
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(List.of(take(SECOND, Map.of(GLASS, 64, STONE, 64)), send(BIN, GLASS, 64),
                send(NEXT, STONE, 64)), game.visits);
        assertEquals(Map.of(GLASS, 19), stock(LEFT));
        assertEquals(Map.of("minecraft:bread", 34 * 64), MaterialCollectionWorld.counts(game.backpack));
        assertEquals(game.visits.getLast().at(), world.position);
    }

    @Test void cancellationDuringUnpackingRecoversTheChangedShellAndReturnsConfirmedCargo() {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, box(glass(20)));
        game.chest(SECOND, glass(9));
        game.fault = new MaterialCollectionWorld.Fault(SITE, true, 5, 0, true);
        var task = world.classification(true);
        until(task, () -> game.awaitingCancel);
        assertTrue(game.containers.containsKey(SITE));
        task.requestStop();
        finish(task, TaskModuleState.SUCCEEDED);
        assertFalse(game.containers.containsKey(SITE));
        assertEquals(List.of(Map.of(GLASS, 15)), boxesAt(LEFT));
        assertEquals(14, stock(LEFT).get(GLASS));
        assertEquals(List.of(Map.of(GLASS, 9)), offers(SECOND, true));
        assertTrue(stock(SECOND).isEmpty() && offers(BIN, false).isEmpty());
        assertEquals(1, world.recoveries.size());
        assertTrue(game.backpack.isEmpty());
        assertEquals(LEFT, world.position);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void manualAndFollowUpTaskEntriesCanDeliverBoxedCargo(boolean followUp) {
        glassBin(StoragePolicy.DEFAULT);
        game.chest(LEFT, box(glass(8)));
        overflow();
        world.configure(false);
        var classification = new TaskDefinition(UUID.randomUUID(), "分类", List.of(world.step));
        var parent = new TaskDefinition(UUID.randomUUID(), "派发分类", List.of(TaskStep.createTask(UUID.randomUUID(),
                Map.of("taskRef", "task:" + classification.id(), "priority", "BACKGROUND"))));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.copyOf(world.points.values()),
                List.of(classification, parent), List.of(world.source), List.of(world.zone));
        world.manager.startOnce(followUp ? parent : classification, config);
        for (int tick = 0; tick < 400; tick++) {
            world.manager.tick();
            var run = world.manager.runs().stream().filter(r -> r.taskId().equals(classification.id())).findFirst();
            if (run.isEmpty()) continue;
            switch (run.get().state()) {
                case QUEUED, RUNNING, WAITING, INTERRUPTING -> { continue; }
                default -> assertEquals(TaskRunState.SUCCEEDED, run.get().state(), run.get()::message);
            }
            assertEquals(Map.of(GLASS, 8), stock(BIN));
            assertEquals(List.of(Map.of()), boxesAt(OVERFLOW));
            assertEquals(OVERFLOW, world.position);
            assertTrue(game.backpack.isEmpty());
            return;
        }
        fail("分类未触发或未能结束：" + world.manager.runs());
    }
}
