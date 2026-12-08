package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.InventorySlotFixture;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.DroppedItemObserverPort;
import dev.stowling.automation.FoodConsumptionPort;
import dev.stowling.automation.FoodConsumptionResult;
import dev.stowling.automation.FoodStatus;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AutoClassifyAreaDefinition;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskFlowTemplates;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.AutoClassifyTaskFactory;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.TaskFlowExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GlobalPlayerInventoryTest {
    private static final String IRON = "minecraft:iron_ingot";
    private static final String GOLD = "minecraft:gold_ingot";
    private static final String BREAD = "minecraft:bread";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reconcilesRecoveredNamedBoxAfterOverflow(boolean secondCacheHasSpace) {
        String box = "minecraft:yellow_shulker_box#s1-2a@minecraft:stone";
        var source = new InventorySource(Map.of(BREAD, 5, box, 1));
        var registry = registry(source);
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 1, 64, 0, 2, 64, 0);
        var first = new ContainerTarget(new BlockPosition(1, 64, 0), "minecraft:chest");
        var second = new ContainerTarget(new BlockPosition(2, 64, 0), "minecraft:chest");
        var attempts = new ArrayList<ContainerTarget>();
        var transfers = new ContainerTransferPort() {
            @Override
            public ContainerTransferResult startCollectedCacheDeposit(ContainerTarget target,
                    Map<String, Integer> items) {
                attempts.add(target);
                assertEquals(Map.of(box, 1), items);
                if (target.equals(first) || !secondCacheHasSpace) {
                    return ContainerTransferResult.succeeded("full", items);
                }
                source.set(Map.of(BREAD, 5));
                return ContainerTransferResult.succeeded("stored", Map.of(), items);
            }

            @Override
            public ContainerTransferResult startDeposit(ContainerTarget target, Map<String, Integer> items) {
                throw new AssertionError("expected cache deposit");
            }

            @Override
            public ContainerTransferResult pollDeposit() {
                throw new AssertionError("transfer already settled");
            }

            @Override
            public void cancelDeposit() {}
        };
        var workspace = new TaskRunWorkspace();
        workspace.configureClassificationTask(true);
        workspace.recordWithdrawn(box, 1);
        var context = new TaskExecutionContext(registry.navigation(), registry.droppedItems(),
                (region, types, volume) -> ContainerScanResult.success(List.of(first, second)),
                transfers, registry.containerWithdrawals(), registry.categoryZones(), Map.of(),
                Map.of(cache.id(), cache), Map.of(), workspace);
        context.inventory().observe();
        InventorySlotFixture.lockFirst(context.inventory(),
                context.inventory().view(false, true, Map.of()).revision(), BREAD, true);
        // Exercise the saved managed-cache return independently of the generated classification task.
        var scan = TaskStep.action(UUID.randomUUID(), ConfigValidator.SCAN_CONTAINERS_IN_REGION,
                Map.of(ConfigValidator.REGION_REF, "region:" + cache.id()));
        var select = TaskStep.action(UUID.randomUUID(), ConfigValidator.SELECT_CONTAINER,
                Map.of(TaskFlowTemplates.RESET_CACHE_HAS_MORE, "true"));
        var deposit = TaskStep.action(UUID.randomUUID(), ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                Map.of(ConfigValidator.TARGET_REF, "output:container", ConfigValidator.ITEM_SOURCE, "managed",
                        ConfigValidator.RETRY_ON_FAILURE, "true", ConfigValidator.CACHE_RETURN, "true"));
        var tail = List.of(scan, TaskStep.repeat(UUID.randomUUID(), Map.of("condition", "HAS_CONTAINERS"),
                List.of(select, deposit)), TaskStep.action(UUID.randomUUID(), ConfigValidator.ASSERT_NO_MANAGED_ITEMS,
                Map.of()));
        tail.forEach(step -> ConfigValidator.requireValidStep(step, Map.of(), Map.of(cache.id(), cache)));
        var flow = new TaskFlowExecutor(tail, context, new TaskFlowExecutor.Host() {
            @Override
            public TaskModuleExecutor createAction(TaskStep step) {
                return registry.create(step, context);
            }

            @Override
            public void createTask(String taskRef, TaskPriority priority) {
                throw new AssertionError("unexpected task handoff");
            }
        }, false);
        TaskModuleResult result = flow.tick();
        for (int tick = 0; tick < 100 && result.state() != TaskModuleState.SUCCEEDED
                && result.state() != TaskModuleState.FAILED; tick++) result = flow.tick();

        assertEquals(List.of(first, second), attempts);
        assertEquals(secondCacheHasSpace ? TaskModuleState.SUCCEEDED : TaskModuleState.FAILED,
                result.state(), result.message());
        assertEquals(secondCacheHasSpace ? Map.of() : Map.of(box, 1), workspace.managedItems());
        assertEquals(secondCacheHasSpace ? Map.of(cache.id(), 1) : Map.of(), workspace.consumeCacheUpdates());
        assertEquals(5, source.current.count(BREAD));
    }

    @Test
    void combinedTasksKeepCollectedCacheReturns() {
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 1, 64, 0, 2, 64, 0);
        var tail = classificationReconciliation(cache, AutoClassifyDefinition.Kind.COMBINED);
        var pass = tail.get(1).steps();
        assertEquals(3, pass.size());
        assertEquals("collected", pass.get(1).steps().getLast().parameters().get("itemSource"));
        assertEquals(TaskModuleIds.SYNC_PLAYER_INVENTORY, pass.getLast().moduleId());
    }

    private static List<TaskStep> classificationReconciliation(RegionDefinition cache,
            AutoClassifyDefinition.Kind kind) {
        var settings = new AutoClassifyDefinition(UUID.randomUUID(), "Sort", false, false, true,
                "coordinate:" + UUID.randomUUID(), null, "region:" + cache.id(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + UUID.randomUUID())),
                TaskPriority.NORMAL, false, null, null, null, null, kind, null, null, null, null,
                null, null);
        var steps = AutoClassifyTaskFactory.tasks(settings, List.of()).stream()
                .filter(task -> task.id().equals(settings.classificationTaskId()))
                .findFirst().orElseThrow().steps();
        return steps.stream().dropWhile(step -> !TaskModuleIds.SYNC_PLAYER_INVENTORY.equals(step.moduleId()))
                .toList();
    }

    @Test
    void scheduledMealUsesProtectedStockBeforeWithdrawingAndProtectsTheRefill() {
        InventorySource source = new InventorySource(Map.of(BREAD, 1));
        MealFoodPort food = new MealFoodPort(source);
        TaskModuleRuntimeRegistry registry = registry(source, food);
        registry.setStorageAutomation(food);
        TaskRunManager runs = new TaskRunManager(registry.navigation(), registry);
        runs.tick();
        var view = registry.inventory().view(false, true, Map.of());
        InventorySlotFixture.lockFirst(registry.inventory(), view.revision(), BREAD, true);
        var chest = new CoordinatePoint(UUID.randomUUID(), "Food chest", 0, 64, 0);
        var task = new TaskDefinition(UUID.randomUUID(), "Meal", TaskPriority.URGENT, false,
                TaskFlowTemplates.scheduledEating("coordinate:" + chest.id(), BREAD, 18));

        runs.start(task, List.of(chest));
        for (int tick = 0; tick < 20 && runs.busy(); tick++) {
            runs.tick();
        }
        runs.tick();

        assertFalse(runs.busy());
        assertEquals(List.of("eat", "withdraw", "eat"), food.actions);
        assertEquals("已补给并进食（食物箱已空）", runs.runs().getFirst().message());
        assertEquals(Set.of("自动进食"), registry.inventory().view(false, false, Map.of())
                .lockSources().get(MealFoodPort.DESTINATION));
        assertEquals(64, food.requestedCount);
        assertEquals(20, food.level);
        assertEquals(Set.of(MealFoodPort.DESTINATION), registry.inventory().lockedSlots());
        var bread = registry.inventory().view(false, true, Map.of()).items().getFirst();
        assertEquals(4, bread.count());
        assertEquals(4, bread.protectedCount());
        assertEquals(0, bread.taskCount());
    }

    @Test
    void mealEatsUnlockedFoodBeforeRefillAndPassesTheRequestedCount() {
        InventorySource source = new InventorySource(Map.of(BREAD, 1));
        MealFoodPort food = new MealFoodPort(source);
        TaskModuleRuntimeRegistry registry = registry(source, food);
        registry.setStorageAutomation(food);
        TaskRunManager runs = new TaskRunManager(registry.navigation(), registry);
        runs.tick();
        var chest = new CoordinatePoint(UUID.randomUUID(), "Food chest", 0, 64, 0);
        var task = new TaskDefinition(UUID.randomUUID(), "Meal", TaskPriority.NORMAL, false,
                TaskFlowTemplates.scheduledEating("coordinate:" + chest.id(), BREAD, 18, 12));

        runs.start(task, List.of(chest));
        for (int tick = 0; tick < 30 && runs.busy(); tick++) runs.tick();
        runs.tick();

        assertFalse(runs.busy());
        assertEquals(List.of("unlocked", "withdraw", "eat"), food.actions);
        assertEquals(12, food.requestedCount);
        assertEquals(20, food.level);
        assertEquals(Set.of(MealFoodPort.DESTINATION), registry.inventory().lockedSlots());
        var bread = registry.inventory().view(false, true, Map.of()).items().getFirst();
        assertEquals(4, bread.protectedCount());
        assertEquals(0, bread.taskCount());
    }

    @Test
    void interruptedRecoveryIsConfirmedBeforeTheUnassignedBoxCanBecomePersonal() {
        String box = "minecraft:shulker_box#recovered";
        InventorySource source = new InventorySource(Map.of(IRON, 5));
        TaskModuleRuntimeRegistry registry = registry(source);
        boolean[] pending = {false};
        boolean[] recovered = {false};
        registry.setStorageAutomation(new StorageAutomationPort() {
            @Override
            public boolean hasTemporaryResources(UUID owner) {
                return pending[0];
            }

            @Override
            public TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
                    Map<String, Integer> items) {
                throw new AssertionError("only interruption cleanup is expected");
            }

            @Override
            public TaskModuleExecutor cleanup(TaskExecutionContext context) {
                return new TaskModuleExecutor() {
                    @Override
                    public TaskModuleResult start() {
                        return tick();
                    }

                    @Override
                    public TaskModuleResult tick() {
                        assertEquals(0, context.inventory().expectedInventory().orElseThrow()
                                .count(box));
                        context.inventory().recordWithdrawn(context.workspace().inventoryAccount(),
                                Map.of(box, 1));
                        assertEquals(1, context.inventory().expectedInventory().orElseThrow()
                                .count(box));
                        context.workspace().consumeDeposit("managed", Map.of(box, 1), Map.of());
                        source.set(Map.of(IRON, 5));
                        pending[0] = false;
                        recovered[0] = true;
                        return TaskModuleResult.succeeded("recovered and stored");
                    }

                    @Override
                    public void cancel() {
                    }
                };
            }
        });
        TaskRunManager runs = new TaskRunManager(registry.navigation(), registry);
        runs.tick();
        var point = new CoordinatePoint(UUID.randomUUID(), "Pickup", 0, 64, 0);
        var task = new TaskDefinition(UUID.randomUUID(), "Interrupted", List.of(TaskStep.action(
                UUID.randomUUID(), TaskModuleIds.COLLECT_DROPPED_ITEMS,
                Map.of(TaskModuleIds.AREA_REF, "coordinate:" + point.id()))));
        var run = runs.start(task, List.of(point));
        runs.tick();
        pending[0] = true;
        source.set(Map.of(IRON, 5, box, 1));

        runs.cancel(run.runId());
        for (int tick = 0; tick < 10 && runs.busy(); tick++) runs.tick();

        assertTrue(recovered[0]);
        assertFalse(runs.busy());
    }

    @Test
    void toolGivenImmediatelyBeforeStartingATaskIsNotClaimedByItsSyncStep() {
        InventorySource source = new InventorySource(Map.of());
        TaskModuleRuntimeRegistry registry = registry(source);
        TaskRunManager runs = new TaskRunManager(registry.navigation(), registry);
        runs.tick();
        source.set(Map.of("minecraft:diamond_pickaxe#new", 1));
        TaskDefinition task = new TaskDefinition(UUID.randomUUID(), "Sync", List.of(
                TaskStep.action(UUID.randomUUID(), TaskModuleIds.SYNC_PLAYER_INVENTORY, Map.of())));

        runs.start(task, List.of());
        for (int tick = 0; tick < 45; tick++) runs.tick();

        assertFalse(runs.busy());
        var item = runs.playerInventory().items().getFirst();
        assertEquals(0, item.protectedCount());
        assertEquals(0, item.taskCount());
        assertEquals(1, item.classificationCount());
    }

    @Test
    void browserItemsCanStartReconciliationWithOnlyBackgroundClassificationEnabled() {
        InventorySource source = new InventorySource(Map.of(IRON, 5));
        TaskModuleRuntimeRegistry registry = registry(source);
        TaskRunManager runs = new TaskRunManager(registry.navigation(), registry);
        var point = new CoordinatePoint(UUID.randomUUID(), "Pickup", 0, 64, 0);
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 1);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Storage", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(),
                        new AreaBounds(5, 64, 1, 5, 64, 1),
                        new AreaBounds(5, 64, 0, 5, 64, 0), "DIRECT_BLOCK_ID")));
        var definition = new AutoClassifyDefinition(UUID.randomUUID(), "Automatic",
                true, false, true, "coordinate:" + point.id(), 2, "region:" + cache.id(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())),
                TaskPriority.NORMAL);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point),
                AutoClassifyTaskFactory.tasks(definition, List.of()), List.of(cache),
                List.of(zone), List.of(), List.of(), List.of(definition));
        runs.tick();
        runs.setPlayerInventoryLocked(runs.playerInventory().revision(), 0, true);
        runs.setPlayerInventoryLocked(runs.playerInventory().revision(), 0, false);
        runs.refreshTriggers(config);
        assertTrue(runs.playerInventory().classificationAvailable());
        runs.tick();

        assertTrue(runs.busy());
        var item = runs.playerInventory().items().getFirst();
        assertEquals(0, item.protectedCount());
        assertEquals(5, item.taskCount());
        assertEquals(0, item.classificationCount());
        assertThrows(IllegalStateException.class,
                () -> runs.setPlayerInventoryLocked(runs.playerInventory().revision(), 35, false));
    }

    @Test
    void idleRuntimeQueuesItemsWhileClassificationIsDisabled() {
        InventorySource source = new InventorySource(Map.of(IRON, 5));
        TaskModuleRuntimeRegistry registry = registry(source);
        TaskRunManager runs = new TaskRunManager(registry.navigation(), registry);
        AutoClassifyDefinition definition = new AutoClassifyDefinition(
                UUID.randomUUID(), "Recovery", true, true, false,
                "coordinate:" + UUID.randomUUID(), 2, "region:" + UUID.randomUUID(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + UUID.randomUUID())),
                TaskPriority.NORMAL
        );
        TaskDefinition task = new TaskDefinition(definition.id(), "Recovery", List.of(
                TaskStep.action(UUID.randomUUID(), TaskModuleIds.SYNC_PLAYER_INVENTORY, Map.of())
        ));
        runs.refreshTriggers(new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(), List.of(task), List.of(), List.of(), List.of(), List.of(),
                List.of(definition)));
        runs.tick();
        assertTrue(runs.runs().isEmpty());

        source.set(Map.of(IRON, 5, GOLD, 3));
        runs.tick();

        assertTrue(runs.runs().isEmpty());
        assertEquals(Map.of(IRON, 5, GOLD, 3), registry.inventory()
                .expectedInventory().orElseThrow().itemCounts());
        assertTrue(registry.inventory().unassignedItems().isEmpty());
        var items = runs.playerInventory().items();
        assertEquals(0, items.stream().mapToInt(item -> item.protectedCount()).sum());
        assertEquals(8, items.stream().mapToInt(item -> item.classificationCount()).sum());
    }

    @Test
    void giftsBetweenTasksAreClaimedOnceByClassification() {
        InventorySource source = new InventorySource(Map.of(IRON, 5));
        PlayerInventoryManager manager = new PlayerInventoryManager(source);
        manager.observe();
        InventorySlotFixture.lockFirst(manager,
                manager.view(false, true, Map.of()).revision(), IRON, true);
        PlayerInventoryAccount collection = manager.account(UUID.randomUUID());
        manager.closeAccount(collection);
        source.set(Map.of(IRON, 5, GOLD, 3));
        manager.observe();
        PlayerInventoryAccount classification = manager.account(UUID.randomUUID());

        assertEquals(3, manager.claimUnexpected(classification, Set.of()));
        assertEquals(Map.of(GOLD, 3), classification.managedItems());
        assertEquals(Map.of(IRON, 5, GOLD, 3), manager.expectedInventory()
                .orElseThrow().itemCounts());
        assertEquals(0, manager.claimUnexpected(classification, Set.of()));
        classification.confirmDeposit("collected", Map.of(GOLD, 3), Map.of());
        source.set(Map.of(IRON, 5));
        manager.observe();
        manager.reconcileUnassignedItems();
        manager.closeAccount(classification);

        assertFalse(manager.needsRecovery());
        assertEquals(Map.of(IRON, 5), manager.expectedInventory().orElseThrow().itemCounts());
    }

    @Test
    void sameSlotAdditionsStayLockedInsteadOfCreatingQuantityProtection() {
        InventorySource source = new InventorySource(Map.of(IRON, 5));
        PlayerInventoryManager manager = new PlayerInventoryManager(source);
        manager.observe();
        InventorySlotFixture.lockFirst(manager,
                manager.view(false, true, Map.of()).revision(), IRON, true);
        source.set(Map.of(IRON, 15));
        manager.observe();
        manager.reconcileUnassignedItems();
        assertEquals(Map.of(IRON, 15), manager.protectedItemCounts());
        assertTrue(manager.unlockedItems().isEmpty());
        assertFalse(manager.needsRecovery());
    }

    @Test
    void knownWithdrawalsAreNotClaimedByAnotherTask() {
        InventorySource source = new InventorySource(Map.of(IRON, 5));
        PlayerInventoryManager manager = new PlayerInventoryManager(source);
        manager.observe();
        InventorySlotFixture.lockFirst(manager,
                manager.view(false, true, Map.of()).revision(), IRON, true);
        PlayerInventoryAccount retrieval = manager.account(UUID.randomUUID());
        PlayerInventoryAccount cleanup = manager.account(UUID.randomUUID());
        source.set(Map.of(IRON, 5, GOLD, 8));
        manager.observe();
        manager.recordWithdrawn(retrieval, Map.of(GOLD, 8));

        assertEquals(0, manager.claimUnexpected(cleanup, Set.of()));
        assertTrue(cleanup.managedItems().isEmpty());
        assertEquals(Map.of(GOLD, 8), retrieval.managedItems());
    }

    @Test
    void unfinishedAccountIsTransferredOnceInsteadOfBeingDiscarded() {
        InventorySource source = new InventorySource(Map.of(IRON, 5));
        PlayerInventoryManager manager = new PlayerInventoryManager(source);
        manager.observe();
        InventorySlotFixture.lockFirst(manager,
                manager.view(false, true, Map.of()).revision(), IRON, true);
        PlayerInventoryAccount failed = manager.account(UUID.randomUUID());
        manager.recordWithdrawn(failed, Map.of(GOLD, 3));
        source.set(Map.of(IRON, 5, GOLD, 3));
        manager.observe();
        manager.closeAccount(failed);
        assertTrue(manager.needsRecovery());
        PlayerInventoryAccount cleanup = manager.account(UUID.randomUUID());

        assertEquals(3, manager.claimUnexpected(cleanup, Set.of()));
        assertTrue(failed.managedItems().isEmpty());
        assertEquals(Map.of(GOLD, 3), cleanup.itemsForSource("collected"));
        assertEquals(0, manager.claimUnexpected(cleanup, Set.of()));
    }

    @Test
    void filterLeavesOtherExplicitClassificationItemsForTheNextTask() {
        InventorySource source = new InventorySource(Map.of());
        PlayerInventoryManager manager = new PlayerInventoryManager(source);
        manager.observe();
        source.set(Map.of(IRON, 5, GOLD, 3));
        manager.observe();
        manager.reconcileUnassignedItems();
        InventorySlotFixture.lockFirst(manager,
                manager.view(false, true, Map.of()).revision(), IRON, false);
        InventorySlotFixture.lockFirst(manager,
                manager.view(false, true, Map.of()).revision(), GOLD, false);

        assertEquals(5, manager.claimUnexpected(manager.account(UUID.randomUUID()), Set.of(IRON)));
        assertEquals(3, manager.view(false, true, Map.of()).items().stream()
                .filter(item -> item.key().equals(GOLD)).findFirst().orElseThrow()
                .classificationCount());
        assertEquals(3, manager.claimUnexpected(manager.account(UUID.randomUUID()), Set.of(GOLD)));
        assertTrue(manager.unassignedItems().isEmpty());
    }

    private static TaskModuleRuntimeRegistry registry(InventorySource source) {
        return registry(source, FoodConsumptionPort.UNAVAILABLE);
    }

    private static TaskModuleRuntimeRegistry registry(InventorySource source,
            FoodConsumptionPort food) {
        NavigationPort navigation = new NavigationPort() {
            @Override
            public NavigationStatus start(BlockPosition target) {
                return NavigationStatus.ARRIVED;
            }

            @Override
            public NavigationStatus status(BlockPosition target) {
                return NavigationStatus.ARRIVED;
            }

            @Override
            public NavigationStatus startInteraction(BlockPosition target, AreaBounds area) {
                return NavigationStatus.ARRIVED;
            }

            @Override
            public dev.stowling.schedule.StopOutcome requestStop() {
                return dev.stowling.schedule.StopOutcome.CLEAN;
            }

            @Override
            public void cancel() {
            }
        };
        TaskModuleRuntimeRegistry base = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        DroppedItemObserverPort droppedItems = new DroppedItemObserverPort() {
            @Override
            public List<DroppedItem> observe(BlockPosition center, int radius) {
                return List.of();
            }

            @Override
            public List<DroppedItem> observe(RegionDefinition region) {
                return List.of();
            }

            @Override
            public Optional<PlayerInventorySnapshot> playerInventorySnapshot() {
                return source.snapshot();
            }

            @Override
            public Optional<Map<String, Integer>> playerItemCounts() {
                return source.snapshot().map(PlayerInventorySnapshot::itemCounts);
            }
        };
        return new TaskModuleRuntimeRegistry(navigation, droppedItems, base.containerRegions(),
                base.containerTransfers(), base.containerWithdrawals(), base.containerInspections(),
                base.categoryMarkerCache(), food, base.categoryZones(),
                StandardTaskModuleFactories.create());
    }

    private static final class MealFoodPort implements FoodConsumptionPort, CountedWithdrawalTestPort {
        private final InventorySource source;
        private final List<String> actions = new ArrayList<>();
        private int level = 12;
        private int requestedCount;
        private static final int DESTINATION = 14;

        private MealFoodPort(InventorySource source) {
            this.source = source;
        }

        @Override
        public FoodStatus observe() {
            return new FoodStatus(true, level, 0);
        }

        @Override
        public TaskModuleExecutor withdrawUpTo(TaskExecutionContext context, ContainerTarget target,
                CountedWithdrawal request, java.util.function.Consumer<CountedWithdrawal.Receipt> settled) {
            assertEquals(new BlockPosition(0, 64, 0), target.position());
            assertEquals(BREAD, request.itemId());
            assertTrue(request.edibleOnly());
            assertTrue(request.stopAfterBatch());
            requestedCount = request.count();
            return new TaskModuleExecutor() {
                public TaskModuleResult start() {
                    actions.add("withdraw");
                    return TaskModuleResult.waiting("withdrawing");
                }

                public TaskModuleResult tick() {
                    setBreadAt(DESTINATION, 5);
                    settled.accept(new CountedWithdrawal.Receipt(Map.of(BREAD, 5), Set.of(DESTINATION),
                            requestedCount - 5, Map.of()));
                    return TaskModuleResult.succeeded("指定容器中可取的物品已用尽");
                }

                public void cancel() {}
            };
        }

        @Override
        public FoodConsumptionResult startEating(String itemId) {
            return eat("unlocked");
        }

        @Override
        public FoodConsumptionResult startEating(String itemId, Set<String> allowedKeys) {
            assertEquals(BREAD, itemId);
            assertEquals(Set.of(BREAD), allowedKeys);
            return eat("eat");
        }

        private FoodConsumptionResult eat(String action) {
            actions.add(action);
            var eaten = source.current.slots().stream().filter(slot -> BREAD.equals(slot.key()))
                    .findFirst().orElseThrow();
            setBreadAt(eaten.index(), eaten.count() - 1);
            level += 4;
            return FoodConsumptionResult.succeeded("eaten", Map.of(BREAD, 1));
        }

        private void setBreadAt(int index, int count) {
            var slots = new ArrayList<>(source.current.slots());
            int total = source.current.count(BREAD) - slots.get(index).count() + count;
            slots.set(index, count == 0 ? PlayerInventorySlot.empty(index)
                    : new PlayerInventorySlot(index, BREAD, BREAD, count, 64, List.of(), 0, 0));
            source.current = new PlayerInventorySnapshot(total == 0 ? Map.of() : Map.of(BREAD, total),
                    Map.of(), Map.of(), slots);
        }

        @Override
        public FoodConsumptionResult pollEating() {
            throw new AssertionError("fake eats immediately");
        }

        @Override
        public void cancelEating() {
        }
    }

    private static final class InventorySource implements PlayerInventoryManager.Source {
        private final InventorySlotFixture slots =
                new InventorySlotFixture();
        private PlayerInventorySnapshot current;

        private InventorySource(Map<String, Integer> counts) {
            set(counts);
        }

        private void set(Map<String, Integer> counts) {
            current = slots.snapshot(counts);
        }

        @Override
        public Optional<PlayerInventorySnapshot> snapshot() {
            return Optional.of(current);
        }
    }
}
