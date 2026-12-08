package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.*;
import static dev.stowling.client.automation.MaterialCollectionWorld.SITE;
import static org.junit.jupiter.api.Assertions.*;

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
        assertTrue(world.anomalies.list().stream().anyMatch(a ->
                a.location().equals(p.x() + ", " + p.y() + ", " + p.z()) && a.reason().contains(reason)),
                () -> world.anomalies.list().toString());
    }
    private void overflow() {
        game.chest(OVERFLOW);
        world.parameters.put(TaskCleanupRouting.OVERFLOW_DESTINATION, world.point(OVERFLOW));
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
        assertEquals(3, placed.size(), "拆两个来源盒，装一个满盒");
        assertTrue(offers(EMPTY, true).isEmpty());
        assertEquals(1, boxesAt(LEFT).size() + boxesAt(SECOND).size());
        assertEquals(List.of(Map.of(), Map.of()), boxesAt(EMPTY));
        assertEquals(Map.of(STONE, 3), stock(OVERFLOW));
        assertTrue(game.backpack.isEmpty());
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
        assertEquals(Map.of(GLASS, 64), offers(BIN, false).getFirst());
        assertTrue(game.backpack.isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void mixedStorageBorrowsAFullBoxOnlyWhenRefillIsEnabled(boolean refill) {
        glassBin(mixed(1, refill));
        var full = box(stacks(27));
        game.chest(BIN, full);
        game.chest(LEFT, glass(4));
        complete(false);
        assertEquals(refill ? 64 : 4, stock(BIN).get(GLASS));
        assertEquals(List.of(Map.of(GLASS, refill ? FULL - 60 : FULL)), boxesAt(BIN));
        assertEquals(refill ? List.of(Map.of(MinecraftItemIdentity.key(full), 1)) : List.of(), offers(BIN, true));
        assertFalse(game.containers.containsKey(SITE));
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
        complete(false);
        assertEquals(Map.of(GLASS, 40), stock(LEFT));
        assertTrue(offers(LEFT, true).isEmpty() && offers(BIN, false).isEmpty());
        assertEquals(Map.of(GLASS, 7), stock(NEXT));
        anomaly(LEFT, "无法到达");
        anomaly(BIN, "无法到达");
        assertEquals(NEXT, world.position);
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
            assertTrue(result.message().contains("minecraft:stone=7") && result.message().contains("1格"), result::message);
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
        glassBin(boxMove ? mixed(1, true) : StoragePolicy.DEFAULT);
        var donor = box(stacks(27));
        if (boxMove) game.chest(BIN, donor);
        game.chest(LEFT, glass(4));
        game.chest(SECOND, glass(9));
        overflow();
        world.parameters.put(TaskCleanupRouting.ROBOT_WAREHOUSE, world.point(ROBOT));
        game.chest(ROBOT);
        var task = world.classification(false);
        String key = boxMove ? MinecraftItemIdentity.key(donor) : GLASS;
        if (operation.equals("return")) {
            until(task, () -> !world.recoveries.isEmpty());
            var recovered = game.backpack.getItems().stream().filter(MinecraftItemIdentity::isBox).toList();
            assertEquals(1, recovered.size());
            assertEquals(Map.of(GLASS, FULL - 60), MinecraftDroppedItemObserver.boxContents(recovered.getFirst()));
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
        world.bind(NEXT, Blocks.STONE.defaultBlockState(), StoragePolicy.DEFAULT);
        game.chest(NEXT);
        game.chest(LEFT, glass(19));
        game.backpack.setItem(0, glass(5));
        game.backpack.setItem(1, new ItemStack(Items.STONE, 3));
        var task = world.classification(false);
        until(task, () -> !game.visits.isEmpty());
        task.requestStop();
        finish(task, TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 5), stock(BIN));
        assertEquals(Map.of(STONE, 3), stock(NEXT));
        assertEquals(Map.of(GLASS, 19), stock(LEFT));
        assertTrue(offers(LEFT, true).isEmpty() && game.backpack.isEmpty());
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
        assertEquals(5, stock(LEFT).get(GLASS));
        assertTrue(offers(SECOND, true).isEmpty() && offers(BIN, false).isEmpty());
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
