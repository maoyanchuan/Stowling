package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.InventorySlotFixture;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.ContainerInteraction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class WarehouseModuleTest {
    private static final String STONE = "minecraft:stone";
    private static final String DIRT = "minecraft:dirt";
    private static final ContainerTarget A = chest(1);
    private static final ContainerTarget B = chest(2);
    private static final ContainerTarget C = chest(3);
    private static final List<WarehouseModule.Item> ORDER =
            List.of(new WarehouseModule.Item(STONE, 64, 64));

    private static ContainerTarget chest(int x) {
        return new ContainerTarget(new BlockPosition(x, 64, 0), "chest");
    }

    private record Slots(int slots, int occupiedSlots, Map<String, Integer> counts) implements ContainerStockSnapshot {}

    @Test void cacheReportCountsEachPhysicalContainerOnceAndExplainsRechecks() {
        var game = new Game();
        var module = game.warehouse();
        game.stock.observe(A, new Slots(27, 0, Map.of()));
        game.stock.observe(B, new Slots(27, 1, Map.of(STONE, 1)));
        game.stock.recheck(B);
        var log = new dev.stowling.v2.runtime.TaskDiagnosticLog();
        var pending = dev.stowling.v2.runtime.TaskTrace.within(log, java.util.UUID.randomUUID(),
                "TASK", "1", "warehouse", () -> module.dueForRefresh(List.of(A, A, B, C)));
        assertEquals(List.of(B, C), pending);
        assertTrue(game.walks.isEmpty() && game.opens.isEmpty());
        var report = log.read(0, 10).events().getFirst().details();
        assertTrue(report.contains("命中 1/3（33%）") && report.contains("省去 1 次"), report);
        assertTrue(report.contains("上次读数异常=1") && report.contains("首次核对=1"), report);
    }

    @Test void organizationSelectionDeduplicatesAndKeepsUnknownOutOfAnomalyTargets() {
        var game = new Game();
        var result = game.warehouse(target -> target.equals(A) ? WarehouseModule.OrganizationStatus.NEEDS_WORK
                : target.equals(B) ? WarehouseModule.OrganizationStatus.NORMAL
                : WarehouseModule.OrganizationStatus.UNKNOWN).selectOrganization(
                new WarehouseModule.OrganizationSelectionRequest(List.of(A, A, B, C), true, List.of(), null, null));

        assertEquals(List.of(A), result.targets());
        assertEquals(List.of(A), result.route());
        assertEquals(3, result.discovered());
        assertEquals(1, result.selected());
        assertEquals(1, result.normal());
        assertEquals(1, result.unknown());
        assertTrue(result.protectedPositions().contains(A.position()));
        assertTrue(result.protectedPositions().contains(B.position()));
        assertTrue(result.protectedPositions().contains(C.position()));
    }

    @Test void organizationSelectionAllModeUsesAllDistinctCandidatesWithoutInspection() {
        var game = new Game();
        var result = game.warehouse().selectOrganization(new WarehouseModule.OrganizationSelectionRequest(
                List.of(C, B, C), false, List.of(), null, null));

        assertEquals(List.of(C, B), result.targets());
        assertEquals(List.of(C, B), result.route());
        assertEquals(2, result.discovered());
        assertEquals(2, result.selected());
        assertEquals(0, result.normal());
        assertEquals(0, result.unknown());
    }

    private static class Game implements NavigationPort, ContainerTransferPort {
        final TaskRunWorkspace workspace = new TaskRunWorkspace();
        final WarehouseStock stock = workspace.warehouse();
        final List<BlockPosition> walks = new ArrayList<>();
        final List<Integer> quantities = new ArrayList<>();
        final List<WithdrawalPlacement> placements = new ArrayList<>();
        final List<ContainerTarget> opens = new ArrayList<>();
        final Map<ContainerTarget, Slots> live = new HashMap<>();
        ContainerTarget jammed;
        BlockPosition unreachable;
        final InventorySlotFixture slots = new InventorySlotFixture();
        PlayerInventorySnapshot backpack;
        int carried;
        PickupScan scan = PickupScan.UNAVAILABLE;
        int firstConfirmed = 20;
        int unknown;
        int cancelledWalks;
        boolean waiting;
        boolean stopped;
        String exactItem = STONE;
        Map<String, Integer> finalObservation;
        Set<Integer> locks = Set.of();

        WarehouseModule warehouse() {
            return warehouse((target, key, withdraw, placement) -> { throw new AssertionError(); });
        }

        WarehouseModule warehouse(WarehouseModule.OrganizationInspector inspector) {
            return warehouse((target, key, withdraw, placement) -> { throw new AssertionError(); }, inspector);
        }

        WarehouseModule warehouse(WarehouseModule.BoxInteraction boxes) {
            return warehouse(boxes, null);
        }

        WarehouseModule warehouse(WarehouseModule.BoxInteraction boxes, WarehouseModule.OrganizationInspector inspector) {
            var inventory = new PlayerInventoryManager(() -> Optional.of(backpack != null ? backpack : slots.snapshot(
                    carried == 0 ? Map.of() : Map.of(exactItem, carried))));
            inventory.configureProtection(PlayerInventorySnapshot.locks(locks), ignored -> {});
            var ports = TaskModuleRuntimeRegistry.unavailablePorts(this);
            var context = new TaskExecutionContext(this, ports.droppedItems(), ports.containerRegions(),
                    this, ports.containerWithdrawals(), ports.containerInspections(),
                    ports.categoryMarkerCache(), ports.foodConsumption(), ports.categoryZones(),
                    Map.of(), Map.of(), Map.of(), workspace, inventory, StorageAutomationPort.UNAVAILABLE,
                    Map.of(), workspace.shulkerPolicy(), scan);
            return inspector == null ? WarehouseModule.forContext(context, this::open, boxes)
                    : WarehouseModule.forContext(context, this::open, boxes, inspector);
        }

        public ContainerTransferResult startDeposit(ContainerTarget target, Map<String, Integer> items) {
            opens.add(target);
            int wanted = items.get(exactItem);
            quantities.add(wanted);
            int moved = target.equals(A) ? Math.min(wanted, firstConfirmed) : wanted;
            carried -= moved;
            return ContainerTransferResult.succeeded("已结算", moved == wanted ? Map.of() : Map.of(exactItem, wanted - moved),
                    Map.of(exactItem, moved));
        }

        public ContainerTransferResult pollDeposit() { throw new AssertionError(); }
        public void cancelDeposit() { throw new AssertionError(); }

        private TaskModuleExecutor open(ContainerTarget target, ContainerInteraction request, WarehouseModule.ItemUse use) {
            opens.add(target);
            if (request.operation() == ContainerInteraction.Operation.OPEN) {
                return new WarehouseModule.StockRead() {
                    public TaskModuleResult start() { return tick(); }
                    public TaskModuleResult tick() {
                        if (waiting && !stopped) return TaskModuleResult.waiting("等待箱内明细");
                        return target.equals(jammed) ? TaskModuleResult.failed("箱盖受阻") : TaskModuleResult.succeeded("已打开");
                    }
                    public Optional<ContainerStockSnapshot> snapshot() { return Optional.ofNullable(live.get(target)); }
                    public void cancel() { stopped = true; }
                };
            }
            quantities.add(request.count());
            placements.add(request.placement());
            return new TaskModuleExecutor() {
                public TaskModuleResult start() { return tick(); }
                public TaskModuleResult tick() {
                    if (waiting && !stopped) return TaskModuleResult.waiting("等待确认");
                    int moved = Math.min(request.count(), target.equals(A) ? firstConfirmed : Integer.MAX_VALUE);
                    carried += moved;
                    var items = moved == 0 ? Map.<String, Integer>of() : Map.of(exactItem, moved);
                    if (finalObservation != null) stock.observe(target, finalObservation);
                    var unresolved = unknown == 0 ? Map.<String, Integer>of() : Map.of(STONE, unknown);
                    return new ContainerInteractionReceipt(request, target, items, unresolved)
                            .finish(TaskModuleResult.succeeded("已结算"));
                }
                public void cancel() { stopped = true; }
            };
        }

        public NavigationStatus start(BlockPosition position) { throw new AssertionError(); }
        public NavigationStatus startInteraction(BlockPosition position, AreaBounds area) {
            walks.add(position);
            return position.equals(unreachable) ? NavigationStatus.FAILED : NavigationStatus.NAVIGATING;
        }
        public NavigationStatus status(BlockPosition position) { return NavigationStatus.ARRIVED; }
        public void cancel() { cancelledWalks++; }
    }

    private static TaskModuleResult finish(TaskModuleExecutor request) {
        for (int tick = 0; tick < 30; tick++) {
            var result = request.tick();
            if (result.state() == TaskModuleState.FAILED || result.state() == TaskModuleState.SUCCEEDED) {
                return result;
            }
        }
        throw new AssertionError("请求未结束");
    }

    private static final class BatchGame extends Game {
        final List<Map<String, Integer>> plans = new ArrayList<>();
        final Map<ContainerTarget, ContainerTransferResult> receipts = new HashMap<>();
        final Map<String, Integer> cargo;
        final Set<String> unstackable;

        BatchGame(Map<String, Integer> items, String... unstackable) {
            this.unstackable = Set.of(unstackable);
            cargo = new HashMap<>(items);
            backpack = slots.snapshot(cargo, this.unstackable);
            items.forEach(workspace::recordWithdrawn);
        }

        @Override
        public ContainerTransferResult startDeposit(ContainerTarget target, Map<String, Integer> items) {
            opens.add(target);
            plans.add(Map.copyOf(items));
            return pollDeposit();
        }

        @Override
        public ContainerTransferResult startCollectedCacheDeposit(ContainerTarget target, Map<String, Integer> items) {
            throw new AssertionError("仓库必须调用普通批量存入");
        }

        @Override
        public ContainerTransferResult pollDeposit() {
            var plan = plans.getLast();
            if (waiting) return ContainerTransferResult.pending("等待单箱回执", plan);
            var receipt = receipts.getOrDefault(opens.getLast(), ContainerTransferResult.succeeded("已存入", Map.of(), plan));
            receipt.transferred().forEach((key, count) ->
                    cargo.compute(key, (ignored, before) -> before.equals(count) ? null : before - count));
            backpack = slots.snapshot(cargo, unstackable);
            return receipt;
        }

        @Override
        public void cancelDeposit() { stopped = true; }
    }

    private static List<WarehouseModule.Item> order(Map<String, Integer> items) {
        return items.entrySet().stream().map(e -> new WarehouseModule.Item(e.getKey(), e.getValue(), 64)).toList();
    }

    @Test
    void fourteenKindsForOneChestStartOneOrdinaryDepositAndPollTheSameVisit() {
        var cargo = new HashMap<String, Integer>();
        for (String color : List.of("white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
                "gray", "light_gray", "cyan", "purple", "blue", "brown", "green")) {
            cargo.put("minecraft:" + color + "_wool", 2);
        }
        var game = new BatchGame(cargo);
        game.waiting = true;
        var request = game.warehouse().deposit(List.of(A, A, B), order(cargo));
        request.start();
        assertTrue(game.plans.isEmpty());
        assertEquals(TaskModuleState.WAITING, request.tick().state());
        assertEquals(TaskModuleState.WAITING, request.tick().state());
        game.waiting = false;
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(List.of(A.position()), game.walks);
        assertEquals(List.of(A), game.opens);
        assertEquals(List.of(cargo), game.plans);
        assertEquals(new WarehouseModule.Quantities(cargo, Map.of(), Map.of()), request.quantities());
    }

    @Test
    void ordinaryDepositCapsVariantsTogetherAndSettlesEachExactKey() {
        String named = STONE + "#sample@stowling:named_item";
        String box = "minecraft:blue_shulker_box";
        String stoneBox = box + "#s1-1@minecraft:stone", dirtBox = box + "#s1-2@minecraft:dirt";
        var cargo = Map.of(STONE, 4, named, 4, stoneBox, 2, dirtBox, 2);
        var game = new BatchGame(cargo, box);
        game.stock.observe(A, Map.of());
        var request = game.warehouse().deposit(List.of(A), List.of(
                new WarehouseModule.Item(STONE, 6, 64), new WarehouseModule.Item(box, 3, 1)));
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(List.of(A), game.opens);
        var plan = game.plans.getFirst();
        assertEquals(cargo.keySet(), plan.keySet());
        assertEquals(6, plan.get(STONE) + plan.get(named));
        assertEquals(3, plan.get(stoneBox) + plan.get(dirtBox));
        var left = new HashMap<>(cargo);
        plan.forEach((key, count) -> left.merge(key, -count, Integer::sum));
        left.values().removeIf(count -> count == 0);
        assertEquals(left, game.workspace.managedItems());
        assertEquals(plan, game.stock.contents(A).orElseThrow());
        assertEquals(plan, game.workspace.progress().deliveredTo(A.position()));
        assertEquals(Map.of(STONE, 6, "minecraft:shulker_box", 3), request.quantities().confirmed());
    }

    @Test
    void classifiedChestBatchesOnlyAllowedMaterialsAndLeavesNamedStacksForStorage() {
        String named = STONE + "#sample@stowling:named_item";
        String glass = "minecraft:glass";
        var game = new BatchGame(Map.of(STONE, 3, named, 2, DIRT, 4, glass, 6));
        var request = game.warehouse().deposit(List.of(A, B), order(Map.of(STONE, 5, DIRT, 4, glass, 6)),
                Map.of(A, Set.of(STONE, glass)));
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(List.of(A, B), game.opens);
        assertEquals(List.of(Map.of(STONE, 3, glass, 6), Map.of(named, 2, DIRT, 4)), game.plans);
    }

    @Test
    void fullThenPartiallyFilledChestPassOnlyOutstandingQuantitiesToNextChest() {
        var wanted = Map.of(STONE, 8, DIRT, 4);
        var game = new BatchGame(Map.of(STONE, 12, DIRT, 9));
        game.receipts.put(A, ContainerTransferResult.succeeded("箱满", wanted, Map.of()));
        game.receipts.put(B, ContainerTransferResult.succeeded("空间不足", Map.of(STONE, 5), Map.of(STONE, 3, DIRT, 4)));
        var request = game.warehouse().deposit(List.of(A, B, C), order(wanted));
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(List.of(A, B, C), game.opens);
        assertEquals(List.of(wanted, wanted, Map.of(STONE, 5)), game.plans);
        assertEquals(new WarehouseModule.Quantities(wanted, Map.of(), Map.of()), request.quantities());
    }

    @Test
    void oneUnconfirmedItemStopsTheWholeBatchAndInvalidatesOnlyThatChest() {
        var cargo = Map.of(STONE, 8, DIRT, 4);
        var game = new BatchGame(cargo);
        var moved = Map.of(STONE, 3, DIRT, 1);
        var unknown = Map.of(DIRT, 2);
        game.stock.observe(A, new Slots(27, 1, Map.of(STONE, 6)));
        game.stock.observe(B, Map.of(STONE, 7));
        game.receipts.put(A, new ContainerTransferResult(ContainerTransferState.FAILED, "回执不完整",
                Map.of(STONE, 5, DIRT, 3), moved, unknown));
        var request = game.warehouse().deposit(List.of(A, B), order(cargo));
        assertEquals(TaskModuleState.FAILED, finish(request).state());
        assertEquals(List.of(A.position()), game.walks);
        assertEquals(List.of(cargo), game.plans);
        assertEquals(new WarehouseModule.Quantities(moved, Map.of(STONE, 5, DIRT, 1), unknown), request.quantities());
        assertEquals(moved, game.workspace.progress().deliveredTo(A.position()));
        assertTrue(game.stock.contents(A).isEmpty());
        assertTrue(game.stock.capacity(A).isEmpty());
        assertEquals(Map.of(STONE, 7), game.stock.contents(B).orElseThrow());
    }

    @Test
    void cancellingDepositWhileWalkingStopsBeforeOpening() {
        var cargo = Map.of(STONE, 8, DIRT, 4);
        var game = new BatchGame(cargo);
        var request = game.warehouse().deposit(List.of(A, B), order(cargo));
        request.start();
        request.cancel();
        assertEquals(TaskModuleState.FAILED, finish(request).state());
        assertEquals(1, game.cancelledWalks);
        assertEquals(List.of(A.position()), game.walks);
        assertTrue(game.opens.isEmpty());
        assertEquals(new WarehouseModule.Quantities(Map.of(), cargo, Map.of()), request.quantities());
    }

    @Test
    void stoppingPendingDepositWaitsForFinalReceiptAndBooksItOnce() {
        var cargo = Map.of(STONE, 8, DIRT, 4);
        var moved = Map.of(STONE, 3, DIRT, 4);
        var game = new BatchGame(cargo);
        game.receipts.put(A, new ContainerTransferResult(ContainerTransferState.FAILED, "已停止", Map.of(STONE, 5), moved));
        game.waiting = true;
        var request = game.warehouse().deposit(List.of(A, B), order(cargo));
        request.start();
        assertEquals(TaskModuleState.WAITING, request.tick().state());
        request.requestStop();
        assertTrue(game.stopped);
        assertFalse(request.safeToStop());
        assertEquals(TaskModuleState.WAITING, request.tick().state());
        assertEquals(cargo, game.workspace.managedItems());
        game.waiting = false;
        var result = finish(request);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertSame(result, request.tick());
        assertTrue(request.safeToStop());
        assertEquals(List.of(A), game.opens);
        assertEquals(new WarehouseModule.Quantities(moved, Map.of(STONE, 5), Map.of()), request.quantities());
        assertEquals(Map.of(STONE, 5), game.workspace.managedItems());
        assertEquals(moved, game.workspace.progress().deliveredTo(A.position()));
    }

    @Test
    void bestEffortUpdatesEachReachableChestAndKeepsUnreachableStock() {
        var game = new Game();
        var old = new Slots(27, 1, Map.of(STONE, 60));
        var first = new Slots(54, 2, Map.of(STONE, 65));
        var last = new Slots(27, 1, Map.of(STONE, 3));
        game.stock.observe(B, old);
        game.unreachable = B.position();
        game.live.put(A, first);
        game.live.put(C, last);

        var request = game.warehouse().stocktakeBestEffort(List.of(A, B, C));
        request.start();
        request.tick();
        assertSame(first, game.stock.lastSlotRead(A).orElseThrow());
        assertEquals(List.of(A.position()), game.walks);
        assertEquals(TaskModuleState.FAILED, finish(request).state());
        assertEquals(List.of(A.position(), B.position(), C.position()), game.walks);
        assertEquals(List.of(A, C), game.opens);
        assertSame(old, game.stock.lastSlotRead(B).orElseThrow());
        assertEquals(old.counts(), game.stock.contents(B).orElseThrow());
        assertSame(last, game.stock.lastSlotRead(C).orElseThrow());
        assertEquals(new WarehouseStock.Capacity(54, 2), game.stock.capacity(A).orElseThrow());
        assertEquals(2, request.successfulCount());
        assertEquals(Map.of(STONE, 68), request.confirmedTotals());
        assertEquals(List.of(new WarehouseModule.StocktakeFailure(B,
                TaskModuleResult.unreachable(B.position()).message())), request.failures());
        assertTrue(request.hasFailures());
        assertFalse(request.cancelled());
        assertThrows(IllegalStateException.class, request::totals);
    }

    @Test
    void failedOpenAndMissingSnapshotKeepOldStockWhileConfirmedEmptyChestClearsIt() {
        var game = new Game();
        var old = new Slots(27, 1, Map.of(STONE, 40));
        var empty = new Slots(27, 0, Map.of());
        for (var target : List.of(A, B, C)) game.stock.observe(target, old);
        game.jammed = A;
        game.live.put(A, empty);
        game.live.put(C, empty);
        var request = game.warehouse().stocktakeBestEffort(List.of(A, B, C));
        assertEquals(TaskModuleState.FAILED, finish(request).state());
        assertEquals(List.of(new WarehouseModule.StocktakeFailure(A, "箱盖受阻"),
                new WarehouseModule.StocktakeFailure(B, "未收到来源箱的完整盘点结果")), request.failures());
        assertSame(old, game.stock.lastSlotRead(A).orElseThrow());
        assertSame(old, game.stock.lastSlotRead(B).orElseThrow());
        assertSame(empty, game.stock.lastSlotRead(C).orElseThrow());
        assertEquals(1, request.successfulCount());
        assertEquals(Map.of(), request.confirmedTotals());
    }

    private static List<ContainerTarget> stocktakeVisits(List<ContainerTarget> input) {
        var game = new Game() {
            AreaBounds currentArea;

            @Override
            public NavigationStatus startInteraction(BlockPosition position, AreaBounds area) {
                currentArea = area;
                return super.startInteraction(position, area);
            }

            @Override
            public boolean isWithinInteractionRange(BlockPosition position, AreaBounds area) {
                return area != null && area.equals(currentArea);
            }
        };
        var snapshot = new Slots(27, 1, Map.of(STONE, 1));
        input.forEach(target -> game.live.put(target, snapshot));
        var request = game.warehouse().stocktakeBestEffort(input);
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        return game.opens;
    }

    @Test
    void preferredSourceBeforeKnownFallbackAndFailedReadRequiresReview() {
        var game = new Game();
        var warehouse = game.warehouse();
        game.live.put(B, new Slots(27, 1, Map.of(STONE, 64)));
        finish(warehouse.stocktake(List.of(B)));
        assertFalse(game.workspace.warehouse().advice(B).due());
        game.jammed = B;
        finish(warehouse.stocktakeBestEffort(List.of(B)));
        assertTrue(game.workspace.warehouse().advice(B).uncertain());
        game.walks.clear();
        warehouse.withdrawPreferred(List.of(B, A), Set.of(A.position()), ORDER).start();
        assertEquals(List.of(A.position()), game.walks);
    }

    @Test
    void plansStocktakeAndEqualStockFromPlayerWithoutPromotingUnknownBins() {
        var game = new Game();
        game.scan = new PickupScan() {
            public net.minecraft.world.phys.Vec3 playerPosition() {
                return new net.minecraft.world.phys.Vec3(4.5, 64, 0.5);
            }
        };
        var warehouse = game.warehouse();
        var snapshot = new Slots(27, 1, Map.of(STONE, 64));
        for (var bin : List.of(A, B, C)) game.live.put(bin, snapshot);
        finish(warehouse.stocktake(List.of(A, B, C, A)));
        assertEquals(List.of(C, B, A), game.opens);
        game.walks.clear();
        var take = warehouse.withdraw(List.of(A, chest(4), C), ORDER);
        take.start();
        assertEquals(List.of(C.position()), game.walks);
    }

    @Test
    void stocktakeGroupsScatteredChestsAndKeepsTheirInputOrder() {
        var station = new AreaBounds(1, 64, 0, 3, 64, 0);
        var sameStation = new AreaBounds(3, 64, 0, 1, 64, 0);
        var a = new ContainerTarget(C.position(), "chest", station);
        var b = new ContainerTarget(A.position(), "chest", sameStation);
        var c = new ContainerTarget(B.position(), "chest", station);
        var start = chest(0);
        var far = chest(7);
        var input = List.of(start, far, a, b, chest(5), c, A);
        assertEquals(List.of(start, a, b, c, chest(5), far), stocktakeVisits(input));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stocktakeSnakesThroughThreeRowsOfFour(boolean withStations) {
        var rows = new ArrayList<List<ContainerTarget>>();
        for (int row = 0; row < 3; row++) {
            var chests = new ArrayList<ContainerTarget>();
            for (int x = 0; x < 4; x++) {
                int y = withStations ? 64 + row : 64;
                int z = withStations ? row : 2 * row;
                var area = withStations ? new AreaBounds(x, y, z, x, y, z) : null;
                chests.add(new ContainerTarget(new BlockPosition(x, y, z + 1), "chest", area));
            }
            rows.add(chests);
        }
        var input = new ArrayList<ContainerTarget>();
        if (withStations) {
            for (int x = 0; x < 4; x++) {
                for (var row : rows) input.add(row.get(x));
            }
        } else {
            rows.forEach(input::addAll);
        }
        var expected = new ArrayList<>(rows.get(0));
        expected.addAll(rows.get(1).reversed());
        expected.addAll(rows.get(2));
        assertEquals(expected, stocktakeVisits(input));
    }

    @Test
    void equalDistancesFromStandingAreaCenterFavorTheFirstGroupInInput() {
        var start = new ContainerTarget(B.position(), "chest", new AreaBounds(0, 64, 0, 3, 65, 0));
        var right = new ContainerTarget(chest(4).position(), "chest", new AreaBounds(3, 64, 0, 3, 64, 0));
        var left = chest(0);
        assertEquals(List.of(start, left, right), stocktakeVisits(List.of(start, left, right)));
        assertEquals(List.of(start, right, left), stocktakeVisits(List.of(start, right, left)));
    }

    @Test
    void strictStocktakeStopsAtTheNearerDiagonalChestAndKeepsTheFirstRead() {
        var game = new Game();
        var start = chest(0);
        var farther = chest(3);
        var diagonal = new ContainerTarget(new BlockPosition(2, 66, 0), "chest");
        game.live.put(start, new Slots(27, 1, Map.of(STONE, 8)));
        game.jammed = diagonal;
        var request = game.warehouse().stocktake(List.of(start, farther, diagonal));
        assertEquals(TaskModuleResult.failed("箱盖受阻"), finish(request));
        assertEquals(List.of(start, diagonal), game.opens);
        assertEquals(Map.of(STONE, 8), request.confirmedTotals());
    }

    @Test
    void bestEffortUsesBothEntrancesAndTheRequestedClassificationStandingAreaOnlyOnce() {
        var area = new AreaBounds(0, 64, 1, 1, 64, 1);
        var target = new ContainerTarget(B.position(), "chest", area, null, A.position(), true);
        var game = new Game() {
            boolean arrived;
            public NavigationStatus startInteraction(BlockPosition position, AreaBounds standing,
                    boolean avoidPickups, boolean classificationStanding) {
                assertEquals(area, standing);
                assertTrue(classificationStanding);
                walks.add(position);
                if (position.equals(A.position())) arrived = true;
                return arrived ? NavigationStatus.ARRIVED : NavigationStatus.FAILED;
            }
            public boolean isWithinInteractionRange(BlockPosition position, AreaBounds standing,
                    boolean avoidPickups, boolean classificationStanding) {
                assertEquals(area, standing);
                assertTrue(classificationStanding);
                return arrived && position.equals(A.position());
            }
        };
        game.live.put(target, new Slots(54, 1, Map.of(STONE, 4)));
        var request = game.warehouse().stocktakeBestEffort(List.of(target, A, B));
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(List.of(B.position(), A.position()), game.walks);
        assertEquals(1, game.opens.size());
        assertSame(target, game.opens.getFirst());
        assertEquals(Map.of(STONE, 4), request.totals());
    }

    @Test
    void cancellingAnApproachPreservesEarlierReadsAndFailuresAndStopsBeforeTheNextChest() {
        var game = new Game();
        game.live.put(A, new Slots(27, 1, Map.of(STONE, 7)));
        game.unreachable = B.position();
        var request = game.warehouse().stocktakeBestEffort(List.of(A, B, C, chest(4)));
        request.start(); // Move to A.
        request.tick();  // Read A.
        request.tick();  // Skip B.
        request.tick();  // Start walking to C.
        request.cancel();
        var result = finish(request);
        assertEquals(TaskModuleResult.failed("已取消仓库盘点"), result);
        assertSame(result, request.tick());
        assertTrue(request.cancelled());
        assertEquals(1, game.cancelledWalks);
        assertEquals(List.of(A.position(), B.position(), C.position()), game.walks);
        assertEquals(List.of(A), game.opens);
        assertEquals(1, request.successfulCount());
        assertEquals(Map.of(STONE, 7), request.confirmedTotals());
        assertEquals(List.of(B), request.failures().stream().map(WarehouseModule.StocktakeFailure::target).toList());
    }

    @Test
    void stopDuringOpenSettlesItsSnapshotWithoutStartingAnotherVisit() {
        var game = new Game();
        game.waiting = true;
        game.live.put(A, new Slots(27, 1, Map.of(STONE, 8)));
        var request = game.warehouse().stocktakeBestEffort(List.of(A, B));
        request.start();
        assertEquals(TaskModuleState.WAITING, request.tick().state());
        request.requestStop();
        assertFalse(request.safeToStop());
        assertEquals(TaskModuleResult.failed("已取消仓库盘点"), request.tick());
        assertTrue(request.safeToStop());
        assertTrue(request.cancelled());
        assertFalse(request.hasFailures());
        assertEquals(1, request.successfulCount());
        assertEquals(Map.of(STONE, 8), request.confirmedTotals());
        assertEquals(List.of(A.position()), game.walks);
    }

    @Test
    void emptyBestEffortStocktakeIsComplete() {
        var request = new Game().warehouse().stocktakeBestEffort(List.of());
        assertEquals(TaskModuleState.SUCCEEDED, request.start().state());
        request.cancel();
        assertFalse(request.cancelled());
        assertEquals(0, request.successfulCount());
        assertEquals(List.of(), request.failures());
        assertEquals(Map.of(), request.totals());
    }

    @Test
    void strictStocktakeStopsAtFirstBadChestAndRefusesIncompleteTotals() {
        var game = new Game();
        game.live.put(A, new Slots(27, 1, Map.of(STONE, 6)));
        game.jammed = B;
        var request = game.warehouse().stocktake(List.of(A, B, C));
        assertThrows(IllegalStateException.class, request::totals);
        assertEquals(TaskModuleResult.failed("箱盖受阻"), finish(request));
        assertEquals(List.of(A, B), game.opens);
        assertEquals(List.of(A.position(), B.position()), game.walks);
        assertThrows(IllegalStateException.class, request::totals);
    }

    @Test
    void selectedBoxIsRequestedAfterArrivalAndReturnedUsingItsNewIdentity() {
        var game = new Game();
        var keys = new ArrayList<String>();
        var directions = new ArrayList<Boolean>();
        game.backpack = withEmptySlots(8, 9);
        var module = game.warehouse((target, key, withdraw, placement) -> {
            assertEquals(A, target);
            if (withdraw) assertEquals(WithdrawalPlacement.HOTBAR_FIRST, placement);
            keys.add(key);
            directions.add(withdraw);
            return new TaskModuleExecutor() {
                public TaskModuleResult start() { return tick(); }
                public TaskModuleResult tick() { return TaskModuleResult.succeeded("已确认"); }
                public void cancel() {}
            };
        });
        String original = "minecraft:blue_shulker_box#s1-1@stowling:mixed_contents";
        String recovered = "minecraft:blue_shulker_box#s1-2@stowling:mixed_contents";
        var borrow = module.withdrawBox(A, original);
        borrow.start();
        assertTrue(keys.isEmpty());
        assertEquals(TaskModuleState.SUCCEEDED, borrow.tick().state());
        var restore = module.returnBox(A, recovered);
        restore.start();
        assertEquals(TaskModuleState.SUCCEEDED, restore.tick().state());
        assertEquals(List.of(original, recovered), keys);
        assertEquals(List.of(true, false), directions);
        assertTrue(game.opens.isEmpty());
        game.backpack = withEmptySlots(0, 0);
        assertEquals(TaskModuleState.FAILED, finish(module.withdrawBox(A, original)).state());
        assertEquals(List.of(original, recovered), keys);
    }

    // Occupied slots contain partial dirt stacks. A borrowed box needs a genuinely empty slot.
    private static PlayerInventorySnapshot withEmptySlots(int first, int end) {
        String dirt = "minecraft:dirt";
        var slots = IntStream.range(0, 36).mapToObj(index -> index >= first && index < end
                ? PlayerInventorySlot.empty(index)
                : new PlayerInventorySlot(index, dirt, dirt, 1, 64, List.of(), 0, 0)).toList();
        int occupied = 36 - (end - first);
        return new PlayerInventorySnapshot(occupied == 0 ? Map.of() : Map.of(dirt, occupied),
                Map.of(), Map.of(), slots);
    }

    @ParameterizedTest
    @EnumSource(value = WarehouseModule.ItemUse.class, names = {"STORAGE", "CLASSIFIED_STORAGE", "MATERIAL"})
    void cargoStopsWithOnlyHotbarSpaceAndUsesCargoWhenAMainSlotOpens(WarehouseModule.ItemUse use) {
        var game = new Game();
        var module = game.warehouse().forUse(use);
        game.backpack = withEmptySlots(0, 9);
        assertEquals(TaskModuleState.FAILED, finish(module.withdraw(List.of(B), ORDER)).state());
        assertTrue(game.walks.isEmpty());
        game.backpack = withEmptySlots(0, 10);
        assertEquals(TaskModuleState.SUCCEEDED, finish(module.withdraw(List.of(B), ORDER)).state());
        assertEquals(List.of(WithdrawalPlacement.CARGO), game.placements);
    }

    @Test
    void sameBoxIsCargoForMaterialDeliveryAndHotbarFirstForPacking() {
        var game = new Game();
        game.exactItem = "minecraft:blue_shulker_box";
        var order = List.of(new WarehouseModule.Item(game.exactItem, 36, 1));
        var module = game.warehouse();
        var material = module.forUse(WarehouseModule.ItemUse.MATERIAL);
        game.backpack = withEmptySlots(0, 9);
        assertEquals(TaskModuleState.FAILED, finish(material.withdraw(List.of(B), order)).state());
        assertTrue(game.opens.isEmpty());
        var packing = module.forUse(WarehouseModule.ItemUse.PACKING).withdraw(List.of(B),
                List.of(new WarehouseModule.Item(game.exactItem, 9, 1)));
        assertEquals(TaskModuleState.SUCCEEDED, finish(packing).state());
        game.backpack = withEmptySlots(0, 36);
        var cargo = material.withdraw(List.of(B), order);
        finish(cargo);
        assertEquals(Map.of(game.exactItem, 27), cargo.quantities().confirmed());
        assertEquals(List.of(9, 27), game.quantities);
        assertEquals(List.of(WithdrawalPlacement.HOTBAR_FIRST, WithdrawalPlacement.CARGO), game.placements);
    }

    @Test
    void queryDistinguishesEmptyAndUnknownWithoutStartingAnAction() {
        var game = new Game();
        game.stock.observe(A, Map.of());
        var module = game.warehouse();
        var found = module.query(List.of(A, B, B), STONE);
        assertEquals(List.of(OptionalInt.of(0), OptionalInt.empty()),
                found.stream().map(WarehouseModule.Candidate::recordedCount).toList());
        assertTrue(game.walks.isEmpty());
        assertTrue(game.opens.isEmpty());
    }

    @Test
    void withdrawStartsWithRecordedStockAndVisitsEachChestOnlyAfterArriving() {
        var game = new Game();
        game.stock.observe(A, Map.of(STONE, 20));
        var request = game.warehouse().withdraw(List.of(B, A, B), ORDER);
        request.start();
        assertEquals(List.of(A.position()), game.walks);
        assertTrue(game.opens.isEmpty());
        var result = finish(request);
        assertEquals(TaskModuleState.SUCCEEDED, result.state());
        assertSame(result, request.tick());
        assertEquals(List.of(A, B), game.opens);
        assertEquals(List.of(64, 44), game.quantities);
        assertEquals(Map.of(STONE, 64), request.quantities().confirmed());
        assertEquals(Map.of(), game.stock.contents(A).orElseThrow());
        assertEquals(Map.of(STONE, 64), game.workspace.managedItems());
    }

    @Test
    void depositsOnlyWhatThePreviousChestDidNotAccept() {
        var game = new Game();
        game.carried = 64;
        game.workspace.recordWithdrawn(STONE, 64);
        game.stock.observe(A, Map.of(STONE, 8));
        game.stock.observe(B, Map.of());
        var request = game.warehouse().deposit(List.of(A, B), ORDER);
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(List.of(64, 44), game.quantities);
        assertEquals(0, game.carried);
        assertEquals(Map.of(STONE, 28), game.stock.contents(A).orElseThrow());
        assertEquals(Map.of(STONE, 44), game.stock.contents(B).orElseThrow());
        assertEquals(Map.of(), game.workspace.managedItems());
        assertEquals(Map.of(STONE, 20), game.workspace.progress().deliveredTo(A.position()));
    }

    @Test
    void depositSkipsBinsWhoseRulesExcludeTheItemAndReportsExhaustion() {
        var game = new Game();
        game.carried = 64;
        var request = game.warehouse().deposit(List.of(B, A), ORDER,
                Map.of(B, Set.of("minecraft:dirt")));
        var log = new dev.stowling.v2.runtime.TaskDiagnosticLog();
        var result = dev.stowling.v2.runtime.TaskTrace.within(log, java.util.UUID.randomUUID(), "TASK", "1", "STORE",
                () -> finish(request));
        assertEquals(TaskModuleState.FAILED, result.state());
        var events = log.read(0, 100).events();
        assertTrue(events.stream().anyMatch(e -> e.details().contains("分类规则不接收")));
        assertTrue(events.getLast().details().contains("候选容器已用尽"));
        assertEquals(List.of(A), game.opens);
        assertEquals(Map.of(STONE, 44), request.quantities().remaining());
    }

    @Test
    void lockedInputIsNotSentAndTheRestOfTheListIsStillProcessed() {
        var game = new Game();
        game.carried = 64;
        game.locks = Set.of(0);
        var request = game.warehouse().deposit(List.of(B), List.of(ORDER.getFirst(),
                new WarehouseModule.Item("minecraft:dirt", 1, 64)));
        assertEquals(TaskModuleState.FAILED, finish(request).state());
        assertEquals(Map.of(STONE, 64, "minecraft:dirt", 1), request.quantities().remaining());
        assertTrue(game.opens.isEmpty());
    }

    @Test
    void classifiedBinLeavesNamedStackableStockForAnUnrestrictedCache() {
        var game = new Game();
        game.carried = 64;
        game.exactItem = STONE + "#sample@stowling:named_item";
        game.workspace.recordWithdrawn(game.exactItem, 64);
        game.stock.observe(B, Map.of());
        var request = game.warehouse().deposit(List.of(A, B), ORDER, Map.of(A, Set.of(STONE)));
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(List.of(B.position()), game.walks);
        assertEquals(List.of(B), game.opens);
        assertEquals(Map.of(game.exactItem, 64), game.stock.contents(B).orElseThrow());
        assertTrue(game.workspace.managedItems().isEmpty());
        assertEquals(0, game.carried);
    }

    @Test
    void packingPoolsColorLinesAndBooksTheActualNamedBoxes() {
        var game = new Game();
        String red = "minecraft:red_shulker_box";
        String blue = "minecraft:blue_shulker_box";
        game.exactItem = red + "#named";
        game.stock.observe(A, Map.of(game.exactItem, 2));
        var order = List.of(new WarehouseModule.Item(red, 1, 1), new WarehouseModule.Item(blue, 1, 1));
        var request = game.warehouse().forUse(WarehouseModule.ItemUse.PACKING).withdraw(List.of(A), order);
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(Map.of("minecraft:shulker_box", 2), request.quantities().confirmed());
        assertEquals(Map.of(game.exactItem, 2), game.workspace.managedItems());
        assertEquals(List.of(2), game.quantities);
    }

    @Test
    void legacyLocksOnEmptyPositionsLeaveRoomForRestocking() {
        var game = new Game();
        game.carried = 52;
        game.locks = IntStream.range(1, 36).boxed().collect(Collectors.toSet());
        var request = game.warehouse().withdraw(List.of(A, B), ORDER);
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(List.of(64, 44), game.quantities);
        assertEquals(List.of(A.position(), B.position()), game.walks);
        assertTrue(request.quantities().remaining().isEmpty());
    }

    @Test
    void unknownStopsBeforeNextChestAndIsExcludedFromDefiniteRemainder() {
        var game = new Game();
        game.unknown = 4;
        game.stock.observe(A, Map.of(STONE, 40));
        var request = game.warehouse().withdraw(List.of(A, B), ORDER);
        assertEquals(TaskModuleState.FAILED, finish(request).state());
        assertEquals(new WarehouseModule.Quantities(Map.of(STONE, 20), Map.of(STONE, 40),
                Map.of(STONE, 4)), request.quantities());
        assertEquals(List.of(A), game.opens);
        assertTrue(game.stock.contents(A).isEmpty());
        assertEquals(Map.of(STONE, 20), game.workspace.managedItems());
    }

    @Test
    void cancellingDuringSecondApproachPreservesPreviousReceipt() {
        var game = new Game();
        var request = game.warehouse().withdraw(List.of(A, B), ORDER);
        request.start();
        request.tick();
        request.tick();
        request.cancel();
        var result = finish(request);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals(1, game.cancelledWalks);
        assertEquals(List.of(A), game.opens);
        assertEquals(new WarehouseModule.Quantities(Map.of(STONE, 20), Map.of(STONE, 44),
                Map.of()), request.quantities());
    }

    @Test
    void stopDuringInteractionWaitsForItsFinalReceipt() {
        var game = new Game();
        game.waiting = true;
        game.stock.observe(A, Map.of(STONE, 25));
        var request = game.warehouse().withdraw(List.of(A, B, C), ORDER);
        request.start();
        request.tick();
        request.requestStop();
        assertFalse(request.safeToStop());
        assertEquals(TaskModuleState.FAILED, finish(request).state());
        assertTrue(request.safeToStop());
        assertEquals(List.of(A), game.opens);
        assertEquals(Map.of(STONE, 20), request.quantities().confirmed());
        assertEquals(Map.of(STONE, 20), game.workspace.managedItems());
        assertEquals(Map.of(STONE, 5), game.stock.contents(A).orElseThrow());
    }

    @Test
    void finalChestObservationAlreadyIncludesTheTransferButBackpackStillNeedsTheExactItems() {
        var game = new Game();
        game.exactItem = STONE + "#s1-2a";
        game.stock.observe(A, Map.of(game.exactItem, 40));
        game.finalObservation = Map.of(game.exactItem, 20);
        var request = game.warehouse().withdraw(List.of(A), ORDER);
        finish(request);
        request.cancel();
        request.tick();
        assertEquals(Map.of(STONE, 20), request.quantities().confirmed());
        assertEquals(Map.of(game.exactItem, 20), game.stock.contents(A).orElseThrow());
        assertEquals(Map.of(game.exactItem, 20), game.workspace.managedItems());
    }
}
