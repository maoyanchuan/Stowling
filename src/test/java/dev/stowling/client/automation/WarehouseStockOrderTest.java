package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.client.automation.WarehouseStockOrder.*;
import dev.stowling.client.automation.WarehouseStockOrder.Flow;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.IntStream;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WarehouseStockOrderTest {
    static final String RAIL = "minecraft:rail", STONE = "minecraft:stone", LOG = "minecraft:oak_log",
            PLANK = "minecraft:oak_planks", CHEST = "minecraft:chest";
    static final int FULL = 27 * 64;
    static final ContainerTarget SOURCE = point(1), RAW = point(2), SHELLS = point(3), RETURNS = point(4),
            DEST = boxed(20), EXTRA = boxed(21), STATION = point(8);

    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }
    static ContainerTarget point(int x) { return new ContainerTarget(new BlockPosition(x, 64, 0), "chest"); }
    static ContainerTarget boxed(int x) {
        return point(x).withStandingArea(null, new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
    }

    static ItemStack box(ItemStack... items) {
        var box = new ItemStack(Items.SHULKER_BOX);
        if (items.length > 0) box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(items)));
        return box;
    }

    static ItemStack rails(int stacks) {
        return box(Collections.nCopies(stacks, new ItemStack(Items.RAIL, 64)).toArray(ItemStack[]::new));
    }

    static Goal goal(String item, int count, ContainerTarget... targets) {
        return new Goal(item, 64, count, count, List.of(SOURCE), List.of(targets), null);
    }

    @Test void partialBoxTravelsIntactAndConfirmedStockDoesNotWaitForRawInputs() {
        var world = new World();
        world.set(SOURCE, 2, rails(9));
        world.set(DEST, 1);
        var goal = new Goal(RAIL, 64, 64, 576, List.of(SOURCE), List.of(DEST), WarehouseProductionTest.policy(576));
        var result = world.run(world.order(goal), false);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(1, result.trips());
        assertEquals(0, world.placed);
        assertEquals(0, world.recovered);
        assertEquals(List.of(SOURCE, DEST), world.opens);
        assertEquals(576, world.count(DEST, RAIL));
        assertEquals(Map.of(RAIL, 576), result.deliveredItems());
        assertEquals(Map.of(RAIL, 1), result.deliveredBoxes());
        assertTrue(result.produced().isEmpty());
    }

    @Test void forcedRefreshIncludesRawInputsEvenWhenDirectFreightIsEnough() {
        var w = new World();
        w.set(SOURCE, 2, rails(9));
        w.set(DEST, 1);
        w.set(RAW, 1);
        w.refresh = Refresh.ALL;
        w.run(w.order(new Goal(RAIL, 64, 64, 576, List.of(SOURCE), List.of(DEST),
                WarehouseProductionTest.policy(576))), false);
        assertEquals(1, Collections.frequency(w.opens, RAW));
        assertTrue(w.opens.indexOf(RAW) < w.opens.lastIndexOf(SOURCE));
    }

    @Test void topsUpOneReceiverAndCarriesWholeBoxesInTheHotbar() {
        var w = new World();
        w.space = new TransportPlanner.Space(1, 3);
        w.set(SOURCE, 4, rails(27), rails(27), rails(27), new ItemStack(Items.RAIL, 64));
        w.set(DEST, 4, rails(26));
        var result = w.run(w.order(goal(RAIL, FULL * 4, DEST)), false);
        assertEquals(FULL * 4, w.count(DEST, RAIL));
        assertEquals(Map.of(RAIL, 3 * FULL + 64), result.deliveredItems());
        assertEquals(Map.of(RAIL, 4), result.deliveredBoxes());
        assertEquals(0, result.reusedSourceBoxes());
        assertEquals(1, result.trips());
        assertEquals(1, Collections.frequency(w.opens, SOURCE));
        assertEquals(List.of(MinecraftItemIdentity.key(rails(26))), w.placedKeys);
        assertEquals(1, w.recovered);
        assertEquals(3, Collections.frequency(w.opens, DEST));
    }

    @Test void oneMixedDonorFeedsTwoMaterialsAtOneStop() {
        var w = new World();
        var target = point(10);
        w.set(SOURCE, 1, box(new ItemStack(Items.RAIL, 15), new ItemStack(Items.STONE, 56)));
        w.set(target, 2);
        var result = w.run(w.order(goal(RAIL, 15, target), goal(STONE, 56, target)), false);
        assertEquals(1, result.trips());
        assertEquals(1, w.placed);
        assertEquals(1, w.recovered);
        assertEquals(2, Collections.frequency(w.opens, target));
        assertEquals(1, Collections.frequency(w.opens, SOURCE));
        assertEquals(15, w.count(target, RAIL));
        assertEquals(56, w.count(target, STONE));
        assertEquals(Map.of(RAIL, 15, STONE, 56), result.deliveredItems());
        assertTrue(result.deliveredBoxes().isEmpty());
    }

    @Test void oneTripToTwoBinsWithAReusableBoxAlreadyOnTheGround() {
        var w = new World();
        w.set(SOURCE, 2, rails(27), rails(27));
        w.set(DEST, 1);
        w.set(EXTRA, 1);
        w.ground.add(w.register(box(new ItemStack(Items.OAK_LOG, 32))));
        var result = w.run(w.order(goal(RAIL, 2 * FULL, DEST, EXTRA)), true);
        assertEquals(1, result.trips());
        assertEquals(1, Collections.frequency(w.opens, SOURCE));
        assertEquals(1, Collections.frequency(w.opens, DEST));
        assertEquals(1, Collections.frequency(w.opens, EXTRA));
        assertEquals(0, w.placed);
        assertEquals(1, w.recovered);
        assertEquals(FULL, w.count(DEST, RAIL));
        assertEquals(FULL, w.count(EXTRA, RAIL));
    }

    @Test void changedDestinationDoesNotCauseAnExtraPlacement() {
        var w = new World();
        var target = point(12);
        w.set(SOURCE, 1, rails(4));
        w.set(target, 1);
        w.live.put(target, CacheSnapshot.from(1, List.of(new ItemStack(Items.STONE, 64))));
        var result = w.run(w.order(goal(RAIL, 64, target)), false);
        assertEquals(Outcome.LIMITED, result.outcome());
        assertEquals(0, w.placed + w.recovered);
        assertEquals(1, Collections.frequency(w.opens, target));
        assertEquals(256, w.count(RETURNS, RAIL));
        assertEquals(List.of(new Receipt(RETURNS, Flow.MATERIAL, Map.of(RAIL, 256), 1)), result.receipts());
        assertEquals(SkipReason.NO_CAPACITY, result.skipped().get(goal(RAIL, 64, target)));
    }

    @Test void confirmedMissingStockReplansFromAnotherAllowedSourceOnlyOnce() {
        var w = new World();
        w.set(SOURCE, 1, rails(2));
        w.set(RAW, 1, rails(2));
        w.set(DEST, 1);
        w.live.put(SOURCE, CacheSnapshot.from(1, List.of()));
        var result = w.run(w.order(new Goal(RAIL, 64, 128, 128, List.of(SOURCE, RAW),
                List.of(DEST), null)), false);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(List.of(SOURCE, RAW, DEST), w.opens);
        assertEquals(128, w.count(DEST, RAIL));
    }

    @Test void directFreightMovesToAnotherPermittedBinWithoutASecondPickup() {
        var w = new World();
        w.set(SOURCE, 1, rails(27));
        w.set(DEST, 1);
        w.set(EXTRA, 1);
        var replacement = new ItemStack(Items.STONE, 64);
        w.remember(replacement);
        w.live.put(DEST, CacheSnapshot.from(1, List.of(replacement)));
        var result = w.run(w.order(goal(RAIL, FULL, DEST, EXTRA)), true);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(1, result.trips());
        assertEquals(List.of(SOURCE, DEST, EXTRA), w.opens);
        assertEquals(FULL, w.count(EXTRA, RAIL));
        assertEquals(0, w.placed + w.recovered);
    }

    @Test void oneMainSlotCanDrainOneBoxInSeveralDrawsWithoutRepackingIt() {
        var w = new World();
        var target = point(10);
        w.space = new TransportPlanner.Space(1, 1);
        w.set(SOURCE, 1, rails(4));
        w.set(target, 4);
        var result = w.run(w.order(goal(RAIL, 256, target)), true);
        assertEquals(1, result.trips());
        assertEquals(256, w.count(target, RAIL));
        assertEquals(1, w.placed);
        assertEquals(1, w.recovered);
        assertEquals(1, Collections.frequency(w.opens, SOURCE));
        assertEquals(5, Collections.frequency(w.opens, target));
    }

    @Test void twoFreeHotbarSlotsCarryFiveBoxesInThreeTrips() {
        var w = new World();
        w.space = new TransportPlanner.Space(0, 2);
        w.set(SOURCE, 5, rails(27), rails(27), rails(27), rails(27), rails(27));
        w.set(DEST, 5);
        var result = w.run(w.order(goal(RAIL, FULL * 5, DEST)), true);
        assertEquals(3, result.trips());
        assertEquals(3, Collections.frequency(w.opens, SOURCE));
        assertEquals(3, Collections.frequency(w.opens, DEST));
        assertEquals(0, w.placed + w.recovered);
        assertEquals(FULL * 5, w.count(DEST, RAIL));
    }

    @Test void onlyConfirmedRemainderMovesToTheNextAllowedReturnBin() {
        var w = new World();
        w.set(RETURNS, 1);
        w.returns = List.of(RETURNS, EXTRA);
        w.ground.add(w.register(box()));
        w.ground.add(w.register(box()));
        var result = w.run(w.order(), false);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(2, w.recovered);
        assertEquals(0, w.placed);
        assertEquals(List.of(RETURNS, EXTRA), w.opens);
        assertEquals(1, w.live.get(RETURNS).occupiedSlots());
        assertEquals(1, w.live.get(EXTRA).occupiedSlots());
        assertTrue(w.bag.isEmpty());
    }

    @Test void stagesGroupCompatibleStockBeforeMovingToTheNextLevel() {
        var w = new World();
        var target = point(18);
        w.set(target, 6, new ItemStack(Items.STONE, 64));
        w.set(SOURCE, 5, new ItemStack(Items.RAIL, 64), new ItemStack(Items.RAIL, 64),
                new ItemStack(Items.RAIL, 64), new ItemStack(Items.STONE, 64), new ItemStack(Items.STONE, 64));
        var levels = List.of(64, 128, 192);
        var a = new Goal(STONE, 64, 192, 192, List.of(SOURCE), List.of(target), null, levels);
        var b = new Goal(RAIL, 64, 192, 192, List.of(SOURCE), List.of(target), null, levels);
        var result = w.run(w.order(a, b), true);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(Map.of(RAIL, 64), result.receipts().getFirst().items());
        assertEquals(Map.of(RAIL, 192, STONE, 128), result.deliveredItems());
        assertEquals(3, result.trips());
        assertEquals(3, Collections.frequency(w.opens, SOURCE));
        assertEquals(3, Collections.frequency(w.opens, target));
        assertEquals(0, w.placed + w.recovered);
        assertThrows(IllegalArgumentException.class, () -> new Goal(RAIL, 64, 192, 192,
                List.of(SOURCE), List.of(target), null, List.of(64, 64)));
    }

    @Test void partialDeliveryCreditsOnlyTheConfirmedBoxAtEachActualDestination() {
        var w = new World();
        w.set(SOURCE, 2, rails(27), rails(27));
        w.set(DEST, 2);
        w.set(EXTRA, 1);
        var occupied = new ItemStack(Items.STONE, 64);
        w.remember(occupied);
        w.live.put(DEST, CacheSnapshot.from(2, List.of(occupied)));
        var result = w.run(w.order(goal(RAIL, 2 * FULL, DEST, EXTRA)), true);
        assertEquals(List.of(new Receipt(DEST, Flow.DELIVERY, Map.of(RAIL, FULL), 1),
                new Receipt(EXTRA, Flow.DELIVERY, Map.of(RAIL, FULL), 1)), result.receipts());
        assertEquals(Map.of(RAIL, 2 * FULL), result.deliveredItems());
        assertEquals(Map.of(RAIL, 2), result.deliveredBoxes());
        assertEquals(List.of(SOURCE, DEST, EXTRA), w.opens);
        assertEquals(1, result.trips());
        assertEquals(0, w.placed + w.recovered);
    }

    @Test void unconfirmedFinalDepositNeverCountsAsDelivery() {
        var w = new World();
        w.set(SOURCE, 1, rails(9));
        w.set(DEST, 1);
        w.uncertain = DEST;
        var order = w.order(goal(RAIL, 576, DEST));
        var result = w.run(order, false);
        assertEquals(Outcome.UNCONFIRMED, result.outcome());
        assertTrue(result.receipts().isEmpty());
        order.tick();
        assertEquals(List.of(SOURCE, DEST), w.opens);
        assertEquals(0, w.placed + w.recovered);
    }

    @Test void availableStockCanBeBlockedByDifferentPhysicalConstraints() {
        var w = new World();
        w.set(SOURCE, 1, new ItemStack(Items.RAIL, 64));
        w.set(DEST, 1);
        var goal = goal(RAIL, 64, DEST);
        var result = w.run(w.order(goal), false);
        assertEquals(Map.of(goal, SkipReason.NO_SHELLS), result.skipped());
        w.space = new TransportPlanner.Space(0, 0);
        assertEquals(Map.of(goal, SkipReason.NO_SPACE), w.run(w.order(goal), false).skipped());
        w.set(SOURCE, 1);
        assertEquals(Map.of(goal, SkipReason.NO_STOCK), w.run(w.order(goal), false).skipped());
        assertEquals(0, w.placed + w.recovered);
        assertTrue(w.opens.isEmpty());
    }

    static final class World implements Operations, ShulkerOperationsPort, NavigationPort, WorkstationInteractionPort {
        final WarehouseStock ledger = new WarehouseStock();
        final PlayerInventoryAccount account = new PlayerInventoryAccount(UUID.randomUUID());
        final Map<ContainerTarget, CacheSnapshot> live = new LinkedHashMap<>();
        final Map<String, ItemStack> examples = new HashMap<>();
        final List<ContainerTarget> opens = new ArrayList<>();
        final List<String> placedKeys = new ArrayList<>();
        final List<PlacedBox> ground = new ArrayList<>();
        final Map<String, Integer> bag = new LinkedHashMap<>();
        final List<String> stationOpens = new ArrayList<>();
        final List<Map<String, Integer>> deliveries = new ArrayList<>();
        final Map<UUID, ContainerTarget> registered = new HashMap<>();
        TransportPlanner.Space space = new TransportPlanner.Space(27, 9);
        Refresh refresh = Refresh.ON_DEMAND;
        List<ContainerTarget> returns = List.of(RETURNS);
        ContainerTarget uncertain;
        int placed, recovered, serial;
        BlockPosition here = point(0).position();
        final CraftingModule crafting;

        World() { this(WarehouseProductionTest.book()); }

        World(CraftingRecipeSnapshot book) {
            set(RETURNS, 54);
            set(SHELLS, 3);
            set(EXTRA, 3);
            remember(new ItemStack(Items.CHEST));
            remember(new ItemStack(Items.OAK_PLANKS));
            crafting = new CraftingModule(() -> book, this, new PlayerInventoryManager(() -> Optional.of(snapshot())),
                    this, k -> 64);
        }

        void remember(ItemStack item) {
            examples.put(MinecraftItemIdentity.key(item), item);
            if (MinecraftItemIdentity.isBox(item))
                MinecraftItemIdentity.contents(item).nonEmptyItemCopyStream().forEach(this::remember);
        }

        void set(ContainerTarget target, int slots, ItemStack... contents) {
            for (var item : contents) remember(item);
            var read = CacheSnapshot.from(slots, List.of(contents));
            live.put(target, read);
            ledger.inspected(target, read);
        }

        int count(ContainerTarget target, String key) { return WarehouseStockOrder.count(live.get(target), key); }

        WarehouseStockOrder order(Goal... goals) {
            return new WarehouseStockOrder(new Request(List.of(goals), List.of(SHELLS), returns,
                    ground, refresh, Pause.AFTER_ACTION), ledger, this, crafting, account, this,
                    target -> new PlacementConstraints("world", target.position(), SiteSearchScope.BASELINE,
                            null, new FallbackPolicy(List.of()), SiteScoreOrder.PLAYER_AND_ANCHOR, true, true,
                            true, true, true, Set.of(), Set.of()));
        }

        Summary run(WarehouseStockOrder order, boolean interrupt) {
            for (int i = 0; i < 4000; i++) {
                var result = order.tick();
                if (!ClassificationTransfers.pending(result)) {
                    if (order.summary().outcome() != Outcome.UNCONFIRMED)
                        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message() + order.summary());
                    return order.summary();
                }
                if (interrupt) {
                    order.requestYield(true);
                    while (!order.yielded() && !order.safeToStop()) order.tick();
                    if (!order.safeToStop()) {
                        assertEquals(TaskModuleState.WAITING, order.tick().state());
                        order.resumeTurn();
                    }
                }
            }
            throw new AssertionError("未结束 " + order.summary());
        }

        public BlockPosition here() { return here; }
        public TransportPlanner.Space space() { return space; }

        public Supplier<TaskModuleResult> visit(Access kind, ContainerTarget target, Map<String, Integer> items,
                Consumer<Map<String, Integer>> receipt) {
            opens.add(target);
            here = target.position();
            return () -> {
                if (target.equals(uncertain)) return TaskModuleResult.unconfirmed("?", items);
                var snapshot = live.get(target);
                if (kind == Access.READ) {
                    ledger.inspected(target, snapshot);
                    receipt.accept(Map.of());
                    return TaskModuleResult.succeeded("ok");
                }
                var counts = new LinkedHashMap<>(snapshot.counts());
                var moved = new LinkedHashMap<String, Integer>();
                for (var pair : items.entrySet()) {
                    var key = pair.getKey();
                    int n = pair.getValue();
                    if (kind == Access.TAKE) n = Math.min(n, counts.getOrDefault(key, 0));
                    else {
                        assertTrue(bag.getOrDefault(key, 0) >= n, "重复存入 " + key);
                        int free = snapshot.slots() - stacks(counts).size();
                        int size = examples.get(key).getMaxStackSize();
                        n = Math.min(n, free * size + Math.floorMod(-counts.getOrDefault(key, 0), size));
                    }
                    if (n == 0) continue;
                    moved.put(key, n);
                    int delta = kind == Access.TAKE ? n : -n;
                    WarehouseStockOrder.add(counts, key, -delta);
                    WarehouseStockOrder.add(bag, key, delta);
                    if (kind == Access.TAKE) account.recordWithdrawn(key, n);
                }
                if (kind == Access.STORE && (target.equals(DEST) || target.equals(EXTRA))) deliveries.add(moved);
                set(target, snapshot.slots(), stacks(counts).toArray(ItemStack[]::new));
                receipt.accept(moved);
                return TaskModuleResult.succeeded("ok");
            };
        }

        List<ItemStack> stacks(Map<String, Integer> counts) {
            var items = new ArrayList<ItemStack>();
            counts.forEach((key, n) -> {
                var stack = examples.get(key);
                for (int left = n; left > 0; left -= stack.getMaxStackSize())
                    items.add(stack.copyWithCount(Math.min(left, stack.getMaxStackSize())));
            });
            return items;
        }

        public SiteCheckResult checkPlacementAvailability(SiteCheckRequest request) {
            return new SiteCheckResult(Availability.AVAILABLE, null);
        }

        PlacedBox register(ItemStack box) {
            var target = point(100 + serial++);
            set(target, 27, MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().toArray(ItemStack[]::new));
            String key = MinecraftItemIdentity.key(box);
            var handle = new ShulkerHandle(UUID.randomUUID(), account.ownerId(), "world", target.position(),
                    key, live.get(target).counts(), null, false);
            registered.put(handle.handleId(), target);
            return new PlacedBox(key, target, "world", handle);
        }

        public CompletionStage<PlaceResult> place(PlaceRequest request) {
            placed++;
            var key = request.boxes().getFirst();
            placedKeys.add(key);
            WarehouseStockOrder.add(bag, key, -1);
            return CompletableFuture.completedFuture(new PlaceResult(PlaceStatus.PLACED, null,
                    List.of(register(examples.get(key))), null, List.of()));
        }

        public CompletionStage<RecoverResult> recover(RecoverRequest request) {
            recovered++;
            var handle = request.handles().getFirst();
            var contents = live.remove(registered.remove(handle.handleId()));
            var item = box(contents.stacks().toArray(ItemStack[]::new));
            remember(item);
            var key = MinecraftItemIdentity.key(item);
            WarehouseStockOrder.add(bag, key, 1);
            var receipt = new RecoveredBox(handle, key, contents.counts());
            return CompletableFuture.completedFuture(new RecoverResult(RecoverStatus.ALL_RECOVERED,
                    List.of(receipt), null, null, List.of(), 0));
        }

        PlayerInventorySnapshot snapshot() {
            var slots = new ArrayList<>(IntStream.range(0, 36).mapToObj(PlayerInventorySlot::empty).toList());
            int main = 9, quick = 0;
            for (var stack : stacks(bag)) {
                int i = MinecraftItemIdentity.isBox(stack) && quick < space.hotbar() ? quick++ : main++;
                var key = MinecraftItemIdentity.key(stack);
                slots.set(i, new PlayerInventorySlot(i, key, key, stack.getCount(), stack.getMaxStackSize(),
                        List.of(), 0, 0));
            }
            return new PlayerInventorySnapshot(Map.copyOf(bag), Map.of(), Map.of(), slots);
        }

        public Supplier<CraftingExecutionResult> craft(CraftingExecutionRequest request) {
            return crafting.start(request)::poll;
        }

        public NavigationStatus start(BlockPosition p) { here = p; return NavigationStatus.ARRIVED; }
        public NavigationStatus startInteraction(BlockPosition p, AreaBounds area) { return start(p); }
        public boolean isWithinInteractionRange(BlockPosition p, AreaBounds area) { return true; }
        public NavigationStatus status(BlockPosition p) { return NavigationStatus.ARRIVED; }
        public void cancel() {}

        public Batch start(WorkstationInteractionRequest request) {
            stationOpens.add(request.resultKey());
            int n = request.requestedCrafts();
            var used = new LinkedHashMap<String, Integer>();
            request.inputs().values().forEach(k -> used.merge(k, n, Integer::sum));
            used.forEach((k, count) -> WarehouseStockOrder.add(bag, k, -count));
            int made = n * request.resultPerCraft();
            WarehouseStockOrder.add(bag, request.resultKey(), made);
            var returns = new LinkedHashMap<String, Integer>();
            var recipe = crafting.snapshot().find(request.resultKey()).candidates().getFirst();
            request.inputs().forEach((cell, key) -> recipe.cells().get(cell).alternatives().get(key)
                    .ifPresent(item -> returns.merge(item.itemKey(), n * item.count(), Integer::sum)));
            returns.forEach((key, count) -> WarehouseStockOrder.add(bag, key, count));
            return new Batch() {
                public WorkstationInteractionResult poll() {
                    return new WorkstationInteractionResult(WorkstationInteractionResult.State.SUCCEEDED,
                            "ok", n, n, 0, 0, used, Map.of(request.resultKey(), made), returns, List.of());
                }
                public WorkstationInteractionResult cancel() { throw new AssertionError(); }
            };
        }
    }
}
