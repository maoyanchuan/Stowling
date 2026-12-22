package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.AutoEatTask;
import dev.stowling.v2.control.RevisionRequest;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.TaskRunState;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AutoEatRoundTest {
    private static final String FOOD = "minecraft:bread";
    private static final String NAMED = FOOD + "#named";
    @TempDir Path directory;

    @Test
    void checksAtIntervalAndEatsLockedThenUnlockedUntilStrictlyAboveThreshold() {
        var game = new Game(directory);
        game.items.put(NAMED, 1);
        game.items.put(FOOD, 2);
        game.level = 16;
        game.listen(false);
        game.runs.tick();
        assertTrue(game.runs.runs().isEmpty());
        game.level = 14;
        game.lock(NAMED);
        for (int i = 0; i < 19; i++) game.runs.tick();
        assertTrue(game.runs.runs().isEmpty());
        game.runs.tick();
        game.runs.tick();
        game.result(TaskRunState.SUCCEEDED, "已进食");
        assertEquals(List.of("锁定", "未锁定"), game.events);
        assertEquals(16, game.level);
        assertEquals(1, game.items.get(FOOD));
        assertTrue(game.service.autoEatTasks().items().getFirst().settings().enabled());
        game.level = 15;
        for (int i = 0; i < 22; i++) game.runs.tick();
        assertEquals(2, game.runs.runs().size());
        assertEquals(List.of("锁定", "未锁定", "未锁定"), game.events);
    }

    @Test
    void reportsMissingInventoryAndExhaustedCarriedFood() {
        var game = new Game(directory);
        game.available = false;
        game.listen(false);
        game.runs.tick();
        game.result(TaskRunState.FAILED, "背包不可用");
        game.available = true;
        game.nextRound();
        game.result(TaskRunState.FAILED, "背包中没有目标食物");
        game.items.put(FOOD, 1);
        game.nextRound();
        game.runs.tick();
        game.result(TaskRunState.FAILED, "背包中目标食物已吃完，饱食度仍未超过阈值");
        assertEquals(List.of("未锁定"), game.events);
    }

    @Test
    void capsRequestByCapacityAndReportsAnEmptyChestOrAnUnreachableChest() {
        var game = new Game(directory);
        game.items.put("minecraft:stone", 36 * 64);
        game.listen(true);
        game.runs.tick();
        game.result(TaskRunState.FAILED, "背包空间不足");
        assertTrue(game.events.isEmpty());
        game.items.put("minecraft:stone", 35 * 64);
        game.stackSize = 16;
        game.navigationStatus = NavigationStatus.FAILED;
        game.nextRound();
        game.result(TaskRunState.FAILED, "无法到达食物箱");
        game.navigationStatus = NavigationStatus.ARRIVED;
        game.nextRound();
        game.runs.tick();
        assertEquals(16, game.requested);
        game.result(TaskRunState.FAILED, "箱内无目标食物");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 9})
    void refillsAndLocksTheOnlyFreeSlotInEitherInventoryRegion(int freeSlot) {
        var game = new Game(directory);
        if (freeSlot > 0) game.items.put("minecraft:dirt", freeSlot * 64);
        game.items.put("minecraft:glass", 64);
        game.items.put("minecraft:stone", (35 - freeSlot) * 64);
        game.slots.snapshot(game.items);
        game.items.remove("minecraft:glass");
        game.level = 15;
        game.stock = 64;
        game.listen(true);
        game.runs.tick();
        game.runs.tick();
        game.runs.tick();
        game.result(TaskRunState.SUCCEEDED, "已补给并进食");
        assertEquals(64, game.requested);
        assertEquals(Set.of(freeSlot), game.registry.inventory().lockedSlots());
        assertEquals(63, game.items.get(FOOD));
    }

    @Test
    void unknownRefillPausesBeforeAnotherBiteOrRefillUntilVerified() {
        var game = new Game(directory);
        game.level = 15;
        game.stock = 1;
        game.unknown = 2;
        game.listen(true);
        for (int i = 0; i < 60; i++) game.runs.tick();
        var run = game.runs.status().orElseThrow();
        assertEquals(TaskRunState.INTERRUPTION_FAILED, run.state());
        assertEquals(Map.of(FOOD, 2), run.storageToVerify());
        assertEquals(List.of("移动", "取食"), game.events);
        game.runs.retryInterruption(run.runId(), run.storageToVerify());
        assertTrue(game.runs.status().isEmpty());
        game.nextRound();
        assertEquals("锁定", game.events.getLast());
    }

    @Test
    void stopCancelsMovementBeforeOpeningTheChest() {
        var game = new Game(directory);
        game.navigationStatus = NavigationStatus.NAVIGATING;
        game.listen(true);
        game.runs.tick();
        game.stop();
        game.runs.tick();
        game.result(TaskRunState.CANCELLED, "已取消");
        assertEquals(List.of("移动", "停步"), game.events);
    }

    @Test
    void stopDuringWithdrawalWaitsForFinalReceiptAndLocksAllConfirmedSlots() {
        var game = new Game(directory);
        game.stock = 70;
        game.delayReceipt = true;
        game.listen(true);
        game.runs.tick();
        game.stop();
        game.runs.tick();
        game.result(TaskRunState.INTERRUPTING, "等待回执");
        assertTrue(game.registry.inventory().lockedSlots().isEmpty());
        game.delayReceipt = false;
        game.runs.tick();
        game.result(TaskRunState.CANCELLED, "已取消");
        assertEquals(List.of("移动", "取食", "停止取食"), game.events);
        var locks = game.registry.inventory().view(false, false, Map.of()).lockSources();
        assertEquals(Map.of(0, Set.of("自动进食"), 1, Set.of("自动进食")), locks);
    }

    @Test
    void stopWhileEatingReleasesFoodImmediately() {
        var game = new Game(directory);
        game.items.put(FOOD, 2);
        game.holdBite = true;
        game.listen(false);
        game.runs.tick();
        game.stop();
        assertEquals(List.of("未锁定", "停口"), game.events);
        game.runs.tick();
        game.result(TaskRunState.CANCELLED, "已取消");
        assertFalse(game.runs.busy());
    }

    @Test
    void stopRemovesOnlyTheQueuedMeal() {
        var game = new Game(directory);
        game.holdBite = true;
        game.items.put(FOOD, 1);
        var other = new TaskDefinition(UUID.randomUUID(), "另一项任务", TaskPriority.URGENT,
                TaskFlowTemplates.scheduledEating(null, FOOD, 19));
        var active = game.runs.start(other, List.of());
        game.listen(false);
        game.runs.tick();
        game.result(TaskRunState.QUEUED, "排队等待");
        game.stop();
        game.result(TaskRunState.CANCELLED, "排队任务已取消");
        assertEquals(active.runId(), game.runs.status().orElseThrow().runId());
        assertEquals(List.of("未锁定"), game.events);
    }

    @Test
    void folderResolvesAllStockKindsOnceAndSkipsPoints() {
        var game = new Game(directory);
        var region = new RegionDefinition(UUID.randomUUID(), "储存区", 3, 64, 7, 5, 65, 7);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "食物区", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(5, 65, 7, 5, 65, 7),
                        new AreaBounds(5, 64, 7, 5, 64, 7), "DIRECT_BLOCK_ID")));
        UUID folder = UUID.randomUUID(), warehouse = UUID.randomUUID();
        var catalog = CoordinateCatalog.EMPTY.editFolder(folder, "补给")
                .editWarehouse(warehouse, "仓库", List.of("region:" + region.id()))
                .move("coordinate:" + game.chest.id(), folder)
                .move("region:" + region.id(), folder).move("warehouse:" + warehouse, folder)
                .move("category-zone:" + zone.id(), folder);
        game.store.save(game.store.read().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(game.chest), List.of(), List.of(region), List.of(zone)).withCoordinateCatalog(catalog));
        game.level = 15;
        game.stock = 70;
        game.listenSource("folder:" + folder, 70);
        for (int i = 0; i < 5; i++) game.runs.tick();
        game.result(TaskRunState.SUCCEEDED, "已补给并进食");
        assertEquals(List.of("region:" + region.id(), "category-zone:" + zone.id(), "warehouse:" + warehouse),
                game.resolved);
        assertEquals(List.of(3, 5), game.foodChests);
        assertEquals(List.of("移动", "取食64", "移动", "取食6", "锁定"), game.events);
        assertEquals(69, game.items.get(FOOD));
        assertEquals("folder:" + folder, game.service.autoEatTasks().items().getFirst().settings().sourceRef());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void folderWithoutStockMembersFailsBeforeMovement(boolean pointOnly) {
        var game = new Game(directory);
        UUID folder = UUID.randomUUID();
        var catalog = CoordinateCatalog.EMPTY.editFolder(folder, "补给");
        if (pointOnly) catalog = catalog.move("coordinate:" + game.chest.id(), folder);
        game.store.save(game.store.read().revision(), game.store.read().config().withCoordinateCatalog(catalog));
        game.listenSource("folder:" + folder, 10);
        game.runs.tick();
        var run = game.runs.runs().getFirst();
        assertEquals(TaskRunState.FAILED, run.state());
        assertTrue(run.message().contains("文件夹中没有可用的食物来源"), run.message());
        assertTrue(game.resolved.isEmpty() && game.events.isEmpty() && game.foodChests.isEmpty());
    }

    @Test
    void choosesConfirmedFoodBeforeAShelfNeedingReview() {
        var game = new Game(directory);
        game.stock = 8;
        game.reviewFirst = true;
        game.listenZone(8);
        for (int i = 0; i < 5 && game.foodChests.isEmpty(); i++) game.runs.tick();
        assertEquals(List.of(5), game.foodChests);
    }

    @Test
    void eatsCarriedFoodBeforeWithdrawingAcrossZoneChestsAndLockingTheResult() {
        var game = new Game(directory);
        game.level = 14;
        game.items.put(FOOD, 1);
        game.stock = 70;
        game.listenZone(70);
        for (int i = 0; i < 4; i++) game.runs.tick();
        game.result(TaskRunState.SUCCEEDED, "已补给并进食");
        assertEquals(List.of("未锁定", "移动", "取食64", "移动", "取食6", "锁定"), game.events);
        assertEquals(69, game.items.get(FOOD));
        assertFalse(game.registry.inventory().hasAbandonedAccounts());
        assertEquals(2, game.registry.inventory().lockedSlots().size());
    }

    @Test
    void cancelsBetweenChestsAndStillLocksConfirmedZoneFood() {
        var game = new Game(directory);
        game.stock = 70;
        game.listenZone(70);
        game.runs.tick();
        game.stop();
        game.runs.tick();
        game.result(TaskRunState.CANCELLED, "已取消");
        assertEquals(List.of("移动", "取食64"), game.events);
        assertEquals(64, game.items.get(FOOD));
        assertEquals(1, game.registry.inventory().lockedSlots().size());
    }

    @Test
    void skipsZoneWhenOnlyHotbarSpaceIsAvailable() {
        var game = new Game(directory);
        game.items.put("minecraft:dirt", 9 * 64);
        game.items.put("minecraft:stone", 27 * 64);
        game.slots.snapshot(game.items);
        game.items.remove("minecraft:dirt");
        game.listenZone(10);
        game.runs.tick();
        game.result(TaskRunState.FAILED, "主背包空间不足，分类区补给需要主背包空位");
        assertTrue(game.events.isEmpty());
    }

    @Test
    void unloadedZoneDoesNotStartMovementOrFallBackToTheCoordinate() {
        var game = new Game(directory);
        game.zoneLoaded = false;
        game.listenZone(10);
        game.runs.tick();
        game.result(TaskRunState.FAILED, "无法从分类区补给：储存区未完整加载");
        assertTrue(game.events.isEmpty());
    }

    @Test
    void partialZoneSupplyIsEatenOnceAndDoesNotRestartWarehouseSearch() {
        var game = new Game(directory);
        game.level = 15;
        game.stock = 3;
        game.listenZone(10);
        for (int i = 0; i < 4; i++) game.runs.tick();
        game.result(TaskRunState.SUCCEEDED, "已补给并进食（分类区少取 7 个）");
        assertEquals(List.of("移动", "取食3", "移动", "取食0", "锁定"), game.events);
        assertEquals(2, game.items.get(FOOD));
    }

    private static final class Game implements DroppedItemObserverPort, FoodConsumptionPort,
            NavigationPort, CountedWithdrawalTestPort {
        final CoordinatePoint chest = new CoordinatePoint(UUID.randomUUID(), "食物箱", 3, 64, 7);
        final Map<String, Integer> items = new LinkedHashMap<>();
        final InventorySlotFixture slots = new InventorySlotFixture();
        final List<String> events = new ArrayList<>();
        final ConfigStore store;
        final TaskModuleRuntimeRegistry registry;
        final TaskRunManager runs;
        final V2ControlServiceImpl service;
        NavigationStatus navigationStatus = NavigationStatus.ARRIVED;
        int level = 10, requested, stock, unknown, stackSize = 64;
        boolean available = true, zoneLoaded = true, delayReceipt, holdBite;

        Game(Path directory) {
            store = new ConfigStore(directory.resolve("meal.json"));
            store.save(store.loadOrReset().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                    List.of(chest), List.of()));
            var ports = TaskModuleRuntimeRegistry.unavailablePorts(this);
            registry = new TaskModuleRuntimeRegistry(this, this, ports.containerRegions(),
                    ports.containerTransfers(), ports.containerWithdrawals(), ports.containerInspections(),
                    ports.categoryMarkerCache(), this, ports.categoryZones(), StandardTaskModuleFactories.create());
            registry.setStorageAutomation(this);
            runs = new TaskRunManager(this, registry);
            service = new V2ControlServiceImpl(store, runs, List::of);
        }

        void listen(boolean refill) {
            var saved = service.saveAutoEatTask(null, store.read().revision(), new AutoEatTask.Settings(
                    "午餐", FOOD, refill ? chest.id() : null, 15, 1, false, TaskPriority.NORMAL, refill, 100));
            service.setAutoEatListening(saved.taskId(), new RevisionRequest(saved.revision()), true);
        }

        void listenSource(String ref, int count) {
            var saved = service.saveAutoEatTask(null, store.read().revision(), new AutoEatTask.Settings(
                    "午餐", FOOD, null, 15, 1, false, TaskPriority.NORMAL, true, count, null, true, ref));
            service.setAutoEatListening(saved.taskId(), new RevisionRequest(saved.revision()), true);
        }

        void listenZone(int count) {
            var zone = new CategoryZoneDefinition(UUID.randomUUID(), "食物区", List.of(
                    new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(3, 65, 7, 5, 65, 7),
                            new AreaBounds(3, 64, 7, 5, 64, 7), "DIRECT_BLOCK_ID")));
            store.save(store.read().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                    List.of(chest), List.of(), List.of(), List.of(zone), List.of()));
            var saved = service.saveAutoEatTask(null, store.read().revision(), new AutoEatTask.Settings(
                    "午餐", FOOD, null, 15, 1, false, TaskPriority.NORMAL, true, count, zone.id()));
            assertEquals(zone.id(), service.autoEatTasks().items().getFirst().settings().categoryZoneId());
            service.setAutoEatListening(saved.taskId(), new RevisionRequest(saved.revision()), true);
        }

        public boolean isFood(String id) { return FOOD.equals(id); }

        boolean reviewFirst;
        final List<Integer> foodChests = new ArrayList<>();
        final List<String> resolved = new ArrayList<>();

        public WarehouseModule warehouseManagement(TaskExecutionContext context) {
            if (reviewFirst) {
                record Read(int slots, int occupiedSlots, Map<String,Integer> counts) implements ContainerStockSnapshot {}
                var ledger = context.workspace().warehouse();
                var first = new ContainerTarget(new BlockPosition(3, 64, 7), "container");
                var second = new ContainerTarget(new BlockPosition(5, 64, 7), "container");
                var snapshot = new Read(27, 1, Map.of(FOOD, 8));
                ledger.observe(first, snapshot);
                ledger.observe(second, snapshot);
                ledger.recheck(first);
            }
            return WarehouseModule.forContext(context, (target, request, use) -> {
                foodChests.add(target.position().x());
                assertEquals(FOOD, request.itemId());
                assertEquals(WithdrawalPlacement.CARGO, request.placement());
                int moved = Math.min(64, Math.min(stock, request.count()));
                events.add("取食" + moved);
                stock -= moved;
                if (moved > 0) items.merge(FOOD, moved, Integer::sum);
                var receipt = new ContainerInteractionReceipt(request, target,
                        moved == 0 ? Map.of() : Map.of(FOOD, moved), Map.of());
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() { return receipt.finish(TaskModuleResult.succeeded("已取食")); }
                    public TaskModuleResult tick() { throw new AssertionError(); }
                    public void cancel() {}
                };
            }, (target, key, withdraw, placement) -> { throw new AssertionError(); }, null, ref -> {
                resolved.add(ref.encode());
                if (ref.type() == ResourceType.REGION || ref.type() == ResourceType.WAREHOUSE) {
                    assertTrue(ref.type() == ResourceType.REGION ? context.regions().containsKey(ref.uuid())
                            : context.warehouses().containsKey(ref.uuid()));
                    return List.of(new ContainerTarget(new BlockPosition(5, 65, 7), "container"),
                            new ContainerTarget(new BlockPosition(3, 64, 7), "container"));
                }
                assertEquals(ResourceType.CATEGORY_ZONE, ref.type());
                assertTrue(context.categoryZones().containsKey(ref.uuid()));
                if (!zoneLoaded) throw new IllegalStateException("储存区未完整加载");
                if (!context.regions().isEmpty()) return List.of(new ContainerTarget(new BlockPosition(5, 64, 7), "container"));
                return List.of(new ContainerTarget(new BlockPosition(3, 64, 7), "container"),
                        new ContainerTarget(new BlockPosition(5, 64, 7), "container"));
            });
        }

        void stop() {
            var saved = service.autoEatTasks();
            service.setAutoEatListening(saved.items().getFirst().id(), new RevisionRequest(saved.revision()), false);
        }

        void nextRound() {
            int count = runs.runs().size();
            for (int i = 0; i < 25 && runs.runs().size() == count; i++) runs.tick();
            assertEquals(count + 1, runs.runs().size());
        }

        void result(TaskRunState state, String message) {
            var run = runs.runs().getFirst();
            assertEquals(state, run.state(), run.message());
            assertEquals(message, run.message());
            assertEquals(TaskPriority.NORMAL, run.priority());
        }

        void lock(String key) {
            var inventory = registry.inventory();
            inventory.observe();
            InventorySlotFixture.lockFirst(inventory, inventory.view(false, false, Map.of()).revision(), key, true);
        }

        public Optional<PlayerInventorySnapshot> playerInventorySnapshot() {
            return available ? Optional.of(slots.snapshot(items)) : Optional.empty();
        }
        public List<DroppedItem> observe(BlockPosition center, int radius) { return List.of(); }
        public List<DroppedItem> observe(RegionDefinition region) { return List.of(); }
        public FoodStatus observe() { return new FoodStatus(true, level, 0); }
        public int maxStackSize(String itemId) { return stackSize; }
        public FoodConsumptionResult startEating(String itemId) {
            events.add("未锁定");
            return consume(itemId);
        }
        public FoodConsumptionResult startEating(String itemId, Set<String> allowed) {
            events.add("锁定");
            assertEquals(1, allowed.size());
            return consume(allowed.iterator().next());
        }
        private FoodConsumptionResult consume(String key) {
            if (holdBite) return FoodConsumptionResult.pending("正在进食");
            items.compute(key, (k, count) -> count == 1 ? null : count - 1);
            level++;
            return FoodConsumptionResult.succeeded("吃了一份", Map.of(key, 1));
        }
        public FoodConsumptionResult pollEating() { throw new AssertionError("停口后不应继续进食"); }
        public void cancelEating() { events.add("停口"); }
        public NavigationStatus start(BlockPosition pos) { throw new AssertionError("不应返回原位"); }
        public NavigationStatus startInteraction(BlockPosition pos, AreaBounds area) {
            assertTrue(List.of(new BlockPosition(3, 64, 7), new BlockPosition(5, 64, 7)).contains(pos));
            events.add("移动");
            return navigationStatus;
        }
        public NavigationStatus status(BlockPosition pos) { return navigationStatus; }
        public void cancel() { events.add("停步"); }

        public TaskModuleExecutor withdrawUpTo(TaskExecutionContext context, ContainerTarget target,
                CountedWithdrawal request, Consumer<CountedWithdrawal.Receipt> settled) {
            assertEquals(new BlockPosition(3, 64, 7), target.position());
            assertEquals(WithdrawalPlacement.HOTBAR_FIRST, request.placement());
            requested = request.count();
            return new TaskModuleExecutor() {
                public TaskModuleResult start() {
                    events.add("取食");
                    return TaskModuleResult.waiting("开箱中");
                }
                public TaskModuleResult tick() {
                    if (delayReceipt) return TaskModuleResult.waiting("等待回执");
                    var confirmed = stock == 0 ? Map.<String, Integer>of() : Map.of(FOOD, stock);
                    items.putAll(confirmed);
                    var received = new HashSet<Integer>();
                    slots.snapshot(items).slots().stream().filter(slot -> FOOD.equals(slot.key()))
                            .forEach(slot -> received.add(slot.index()));
                    settled.accept(new CountedWithdrawal.Receipt(confirmed, received, requested - stock,
                            unknown == 0 ? Map.of() : Map.of(FOOD, unknown)));
                    return TaskModuleResult.failed(stock == 0 ? "箱内无目标食物" : "指定容器中可取的物品已用尽");
                }
                public void requestStop() { events.add("停止取食"); }
                public void cancel() { throw new AssertionError("应等待单箱回执"); }
            };
        }
    }
}
