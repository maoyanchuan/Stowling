package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.InventorySlotFixture;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;

class WarehouseBoxWithdrawalTest {
    private static final String GLASS = "minecraft:glass";
    private static final String IRON = "minecraft:iron_ingot";
    private static final String KEY = "minecraft:shulker_box#before@stowling:mixed_contents";
    private static final String UPDATED = "minecraft:shulker_box#after";
    private static final ContainerTarget SOURCE = new ContainerTarget(new BlockPosition(2, 64, 0), "chest");
    private static final ContainerTarget SITE = new ContainerTarget(new BlockPosition(4, 64, 0), "shulker_box");
    private final WarehouseModule.Item item = new WarehouseModule.Item(GLASS, 20, 64);
    private final List<String> calls = new ArrayList<>();
    private int inside = 64;
    private int looseGlass;
    private int boxCount = 1;
    private String unconfirmedBox;
    private boolean siteUnavailable;
    private boolean failReturn;
    private boolean uncertain;
    private boolean returned;
    private boolean recovered;
    private boolean mismatched;
    private PlayerInventorySnapshot initialBackpack = new InventorySlotFixture().snapshot(Map.of());
    private final NavigationPort navigation = new NavigationPort() {
        public NavigationStatus start(BlockPosition p) { throw new AssertionError(); }
        public NavigationStatus status(BlockPosition p) { throw new AssertionError(); }
        public boolean isWithinInteractionRange(BlockPosition p) { return true; }
        public void cancel() {}
    };
    private final TaskModuleRuntimeRegistry ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
    private final TaskExecutionContext context = new TaskExecutionContext(navigation, ports.droppedItems(),
            ports.containerRegions(), ports.containerTransfers(), ports.containerWithdrawals(), ports.containerInspections(),
            ports.categoryMarkerCache(), ports.foodConsumption(), ports.categoryZones(), Map.of(), Map.of(), Map.of(),
            new TaskRunWorkspace(), new PlayerInventoryManager(() -> java.util.Optional.of(backpack())));

    private PlayerInventorySnapshot backpack() {
        if (!recovered) return initialBackpack;
        var slots = new ArrayList<>(initialBackpack.slots());
        slots.set(0, new PlayerInventorySlot(0, UPDATED, "minecraft:shulker_box", 1, 1,
                List.of(), 0, 0, Map.of(GLASS, mismatched ? 1 : inside, IRON, 8)));
        return new PlayerInventorySnapshot(Map.of(UPDATED, 1), Map.of(), Map.of(), slots);
    }

    private final ShulkerOperationsPort shulkers = new ShulkerOperationsPort() {
        public SiteCheckResult checkPlacementAvailability(SiteCheckRequest r) {
            return siteUnavailable ? new SiteCheckResult(Availability.UNAVAILABLE, PlacementFailure.NO_VALID_SITE)
                    : new SiteCheckResult(Availability.AVAILABLE, null);
        }
        public CompletableFuture<PlaceResult> place(PlaceRequest r) {
            assertEquals(List.of(KEY), r.boxes());
            calls.add("place");
            var handle = new ShulkerHandle(UUID.randomUUID(), r.owner(), "world", SITE.position(),
                    KEY, Map.of(GLASS, inside, IRON, 8), null, false);
            return CompletableFuture.completedFuture(new PlaceResult(PlaceStatus.PLACED, null,
                    List.of(new PlacedBox(KEY, SITE, "world", handle)), null, List.of()));
        }
        public CompletableFuture<RecoverResult> recover(RecoverRequest r) {
            calls.add("recover");
            recovered = true;
            return CompletableFuture.completedFuture(new RecoverResult(RecoverStatus.ALL_RECOVERED,
                    List.of(new RecoveredBox(r.handles().getFirst(), UPDATED, Map.of(GLASS, inside, IRON, 8))),
                    null, null, List.of(), 0));
        }
    };

    private static TaskModuleExecutor action(Supplier<TaskModuleResult> run) {
        return new TaskModuleExecutor() {
            public TaskModuleResult start() { return tick(); }
            public TaskModuleResult tick() { return run.get(); }
            public void cancel() {}
        };
    }

    private WarehouseModule warehouse() {
        MinecraftTestBootstrap.initialize();
        var boxed = new WarehouseModule.StoredBox(KEY, boxCount, Map.of(GLASS, 64, IRON, 8));
        context.workspace().warehouse().observe(SOURCE, Map.of(KEY, boxCount, GLASS, looseGlass));
        WarehouseModule.BoxInteraction boxes = (target, key, borrow, placement) -> action(() -> {
            assertEquals(SOURCE, target);
            if (borrow) assertEquals(WithdrawalPlacement.HOTBAR_FIRST, placement);
            calls.add(borrow ? "borrow" : "return");
            assertEquals(borrow || inside == 64 && !calls.contains("recover") ? KEY : UPDATED, key);
            if (key.equals(unconfirmedBox)) return TaskModuleResult.unconfirmed("等待核对", Map.of(key, 1));
            if (!borrow && failReturn) return TaskModuleResult.failed("原箱已满");
            returned = !borrow;
            return TaskModuleResult.succeeded("已确认");
        });
        var module = WarehouseModule.forContext(context, (target, req, use) -> action(() -> {
            if (req.operation() == dev.stowling.v2.model.ContainerInteraction.Operation.OPEN) {
                calls.add("inspect");
                context.workspace().warehouse().observe(target, Map.of(KEY, 1, GLASS, 2));
                return TaskModuleResult.succeeded("盘点完成");
            }
            Map<String, Integer> loose = looseGlass == 0 ? Map.of() : Map.of(GLASS, looseGlass);
            return new ContainerInteractionReceipt(req, target, loose, Map.of())
                    .finish(TaskModuleResult.failed("表层缺货"));
        }), boxes, new WarehouseModule.PackedStock() {
            public List<WarehouseModule.StoredBox> boxesAt(ContainerTarget src) { return List.of(boxed); }
            public TaskModuleExecutor unpack(ContainerTarget src, String key, WarehouseModule.Item selected, int wanted,
                    WarehouseModule.ItemUse use) {
                return new WarehouseBoxWithdrawal(context, src, key, selected, wanted, shulkers,
                        () -> new PlacementConstraints("world", src.position(), SiteSearchScope.BASELINE, null,
                                new FallbackPolicy(List.of()), SiteScoreOrder.NEAREST_ANCHOR, true,
                                false, true, true, true, Set.of(), Set.of()), () -> true, boxes,
                        target -> new ContainerTransferVisit() {
                            Map<String, Integer> moved;
                            public ContainerTarget target() { return target; }
                            public Map<String, Integer> transferred() { return moved; }
                            public TaskModuleResult start() { return tick(); }
                            public TaskModuleResult tick() {
                                assertEquals(SITE, target);
                                calls.add("take");
                                var plan = MinecraftWarehouseManagement.withdrawalPlan(List.of(
                                        new ItemStack(Items.GLASS, inside), new ItemStack(Items.IRON_INGOT, 8)),
                                        selected.itemId(), wanted, context, use, true);
                                assertEquals(Map.of(GLASS, 20), plan);
                                if (uncertain) {
                                    moved = Map.of(GLASS, 3);
                                    return TaskModuleResult.unconfirmed("等待核对", Map.of(GLASS, 2));
                                }
                                moved = plan;
                                inside -= moved.get(GLASS);
                                return TaskModuleResult.succeeded("已取料");
                            }
                            public void cancel() {}
                        });
            }
        });
        assertEquals(64 * boxCount + looseGlass, module.query(List.of(SOURCE), GLASS).getFirst().recordedCount().orElseThrow());
        return module;
    }

    private WarehouseModule.Transfer request() { return warehouse().withdraw(List.of(SOURCE), List.of(item)); }

    @ParameterizedTest
    @CsvSource({"8, false, 128", "9, false, 64", "9, true, 64"})
    void unpackUsesBothCargoSlotsOnlyWhenTheBoxCanReturnToTheHotbar(
            int occupiedHotbar, boolean lockHotbar, int expectedGlass) {
        MinecraftTestBootstrap.initialize();
        var slots = new ArrayList<PlayerInventorySlot>();
        for (int i = 0; i < 36; i++) {
            boolean occupied = i < occupiedHotbar || i >= 9 && i < 34;
            slots.add(occupied ? new PlayerInventorySlot(i, IRON, IRON, 64, 64, List.of(), 0, 0)
                    : PlayerInventorySlot.empty(i));
        }
        initialBackpack = new PlayerInventorySnapshot(Map.of(IRON, (occupiedHotbar + 25) * 64),
                Map.of(), Map.of(), slots);
        if (lockHotbar) {
            var locks = Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8);
            context.inventory().configureProtection(PlayerInventorySnapshot.locks(locks), ignored -> {});
            context.inventory().observe();
            assertEquals(locks, context.inventory().lockedSlots());
        }
        var glass = new ItemStack(Items.GLASS, 64);
        var plan = MinecraftWarehouseManagement.withdrawalPlan(List.of(glass, glass.copy(), glass.copy()),
                GLASS, 192, context, WarehouseModule.ItemUse.MATERIAL, true);
        assertEquals(Map.of(GLASS, expectedGlass), plan);
    }

    private TaskModuleResult finish(WarehouseModule.Transfer transfer) {
        for (int i = 0; i < 40; i++) {
            var result = transfer.tick();
            if (result.state() == TaskModuleState.SUCCEEDED || result.state() == TaskModuleState.FAILED) return result;
        }
        throw new AssertionError("仓库请求未结束");
    }

    @Test void materialSourceIsWithdrawnOnlyAfterAnAvailableSiteCheck() {
        siteUnavailable = true;
        var transfer = request();
        assertEquals(TaskModuleState.FAILED, finish(transfer).state());
        assertTrue(calls.isEmpty());
        assertTrue(transfer.quantities().confirmed().isEmpty());
    }

    @Test void cargoFilledByLooseStockReportsCapacityBeforeBorrowing() {
        var slots = new InventorySlotFixture();
        slots.snapshot(Map.of(IRON, 35 * 64));
        initialBackpack = slots.snapshot(Map.of(IRON, 35 * 64, GLASS, 63));
        looseGlass = 1;
        var transfer = request();
        for (int i = 0; i < 5 && transfer.quantities().confirmed().isEmpty(); i++) transfer.tick();
        assertEquals(Map.of(GLASS, 1), transfer.quantities().confirmed());
        initialBackpack = slots.snapshot(Map.of(IRON, 35 * 64, GLASS, 64));
        var result = finish(transfer);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().endsWith(GLASS + " 背包没有可用容量"));
        assertEquals(Map.of(GLASS, 19), transfer.quantities().remaining());
        assertTrue(calls.isEmpty());
    }

    @Test void withdrawsTwentyAndReturnsTheRemainingFortyFour() {
        var transfer = request();
        assertEquals(TaskModuleState.SUCCEEDED, finish(transfer).state());
        assertEquals(List.of("borrow", "place", "take", "recover", "return"), calls);
        assertEquals(Map.of(GLASS, 20), transfer.quantities().confirmed());
        assertEquals(44, inside);
        assertTrue(returned);
    }

    @Test void failedReturnDoesNotReportSuccessOrLoseConfirmedMaterials() {
        failReturn = true;
        var transfer = request();
        var result = finish(transfer);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertTrue(result.message().contains("归还原箱"));
        assertEquals(Map.of(GLASS, 20), transfer.quantities().confirmed());
        assertFalse(returned);
    }

    @Test void unconfirmedBorrowReportsOriginalBoxAndStopsBeforeBorrowingAnother() {
        looseGlass = 3;
        boxCount = 2;
        unconfirmedBox = KEY;
        var transfer = request();
        var result = finish(transfer);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals(Map.of(KEY, 1), result.unconfirmed());
        assertEquals(new WarehouseModule.Quantities(Map.of(GLASS, 3), Map.of(GLASS, 17), Map.of(KEY, 1)),
                transfer.quantities());
        assertEquals(List.of("borrow"), calls);
    }

    @Test void unconfirmedReturnReportsRecoveredBoxAndPreservesConfirmedGlass() {
        unconfirmedBox = UPDATED;
        var transfer = request();
        var result = finish(transfer);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals(Map.of(UPDATED, 1), result.unconfirmed());
        assertEquals(new WarehouseModule.Quantities(Map.of(GLASS, 20), Map.of(), Map.of(UPDATED, 1)),
                transfer.quantities());
        assertEquals(44, inside);
        assertEquals(List.of("borrow", "place", "take", "recover", "return"), calls);
    }

    @Test void cancellationAfterBorrowReturnsTheOriginalBox() {
        var transfer = request();
        for (int i = 0; i < 10 && calls.isEmpty(); i++) transfer.tick();
        assertEquals(List.of("borrow"), calls);
        transfer.requestStop();
        assertEquals(TaskModuleState.FAILED, finish(transfer).state());
        assertEquals(List.of("borrow", "return"), calls);
    }

    @Test void uncertainMaterialReceiptStopsWithoutAnotherClick() {
        uncertain = true;
        var transfer = request();
        assertEquals(TaskModuleState.FAILED, finish(transfer).state());
        assertEquals(List.of("borrow", "place", "take"), calls);
        assertEquals(Map.of(GLASS, 3), transfer.quantities().confirmed());
        assertEquals(Map.of(GLASS, 2), transfer.quantities().unconfirmed());
        assertEquals(Map.of(GLASS, 15), transfer.quantities().remaining());
    }

    @Test void stocktakeIncludesLooseAndPackedMaterialsOnlyOncePerChest() {
        var reading = warehouse().stocktake(List.of(SOURCE, SOURCE));
        assertThrows(IllegalStateException.class, reading::totals);
        assertEquals(TaskModuleState.RUNNING, reading.tick().state());
        assertEquals(TaskModuleState.SUCCEEDED, reading.tick().state());
        assertEquals(Map.of("minecraft:shulker_box", 1, GLASS, 66, IRON, 8), reading.totals());
        assertEquals(List.of("inspect"), calls);
    }

    @Test void stopsBeforeReturningABoxThatDisagreesWithTheBackpack() {
        mismatched = true;
        var transfer = request();
        assertEquals(TaskModuleState.FAILED, finish(transfer).state());
        assertEquals(Map.of(GLASS, 20), transfer.quantities().confirmed());
        assertEquals(List.of("borrow", "place", "take", "recover"), calls);
    }

    @Test void observedIdenticalBoxStacksUseCurrentPhysicalCounts() {
        MinecraftTestBootstrap.initialize();
        var box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
                new ItemStack(Items.IRON_INGOT, 8), new ItemStack(Items.GLASS, 60), new ItemStack(Items.GLASS, 4))));
        var snapshot = CacheSnapshot.from(List.of(box, box.copy(), new ItemStack(Items.GLASS, 2)));
        String key = MinecraftItemIdentity.key(box);
        var stored = MinecraftWarehouseManagement.storedBoxes(snapshot, snapshot.counts());
        assertEquals(List.of(new WarehouseModule.StoredBox(key, 2, Map.of(GLASS, 64, IRON, 8))), stored);
        assertTrue(MinecraftWarehouseManagement.storedBoxes(snapshot, Map.of(GLASS, 2)).isEmpty());
    }

    @Test void looseAndPackedStockFollowTheSameRulesForCountsAndTransfers() {
        MinecraftTestBootstrap.initialize();
        var glass = new ItemStack(Items.GLASS, 8);
        var sample = glass.copyWithCount(4);
        sample.set(DataComponents.CUSTOM_NAME, Component.literal("样品"));
        var pick = new ItemStack(Items.DIAMOND_PICKAXE);
        var namedPick = pick.copy();
        namedPick.set(DataComponents.CUSTOM_NAME, Component.literal("矿工"));
        var blue = new ItemStack(Items.DYED_SHULKER_BOX.blue());
        blue.set(DataComponents.CUSTOM_NAME, Component.literal("周转箱"));
        var red = new ItemStack(Items.DYED_SHULKER_BOX.red());
        var full = blue.copy();
        full.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(glass, sample)));
        var stacks = List.of(sample, glass, namedPick, pick, red, full, blue);
        var snapshot = CacheSnapshot.from(stacks);
        var stock = context.workspace().warehouse();
        stock.observe(SOURCE, snapshot);
        var storage = WarehouseModule.forContext(context, (target, req, use) -> action(() ->
                TaskModuleResult.succeeded("已盘点")), (target, key, withdraw, placement) -> { throw new AssertionError(); },
                new WarehouseModule.PackedStock() {
                    public List<WarehouseModule.StoredBox> boxesAt(ContainerTarget target) {
                        return MinecraftWarehouseManagement.storedBoxes(snapshot, snapshot.counts());
                    }
                    public TaskModuleExecutor unpack(ContainerTarget target, String key, WarehouseModule.Item item,
                            int wanted, WarehouseModule.ItemUse use) { throw new AssertionError(); }
                });
        String pickId = MinecraftItemIdentity.base(pick);
        String boxId = MinecraftItemIdentity.base(blue);
        for (var use : WarehouseModule.ItemUse.values()) {
            var module = storage.forUse(use);
            int boxes = switch (use) { case STORAGE, CLASSIFIED_STORAGE -> 3; case PACKING -> 2; case MATERIAL -> 1; };
            assertEquals(boxes, module.query(List.of(SOURCE), boxId).getFirst().recordedCount().orElseThrow());
            assertEquals(16, module.query(List.of(SOURCE), GLASS).getFirst().recordedCount().orElseThrow());
            var reading = module.stocktake(List.of(SOURCE));
            reading.start();
            assertEquals(TaskModuleState.SUCCEEDED, reading.tick().state());
            var totals = reading.totals();
            assertEquals(16, totals.get(GLASS));
            assertEquals(2, totals.get(pickId));
            assertEquals(boxes, totals.get(use.requestId(boxId)));

            for (String id : List.of(GLASS, pickId, boxId)) {
                var deposit = use.depositItems(snapshot.counts(), id);
                var withdraw = MinecraftWarehouseManagement.withdrawalPlan(stacks, id, 64, context, use, false);
                if (id.equals(GLASS) && use == WarehouseModule.ItemUse.STORAGE) {
                    assertEquals(Map.of(GLASS, 8, MinecraftItemIdentity.key(sample), 4), deposit);
                } else {
                    assertEquals(withdraw, deposit);
                }
                assertEquals(withdraw, MinecraftWarehouseManagement.withdrawalPlan(stacks, id, 64, context, use, true));
                if (id.equals(GLASS)) assertEquals(Map.of(GLASS, 8), withdraw);
                if (id.equals(pickId)) assertEquals(Map.of(pickId, 1, MinecraftItemIdentity.key(namedPick), 1), withdraw);
                if (id.equals(boxId)) {
                    assertEquals(boxes, withdraw.size());
                    assertTrue(withdraw.containsKey(MinecraftItemIdentity.key(blue)));
                    assertEquals(use != WarehouseModule.ItemUse.MATERIAL, withdraw.containsKey(MinecraftItemIdentity.key(red)));
                    assertEquals(boxes == 3, withdraw.containsKey(MinecraftItemIdentity.key(full)));
                }
            }
        }
    }

    @Test void ordinaryCacheAcceptsBothGlassStacksAndBooksTheirExactKeys() {
        MinecraftTestBootstrap.initialize();
        var sample = new ItemStack(Items.GLASS, 4);
        sample.set(DataComponents.CUSTOM_NAME, Component.literal("样品"));
        var cargo = Map.of(GLASS, 8, MinecraftItemIdentity.key(sample), 4);
        var slots = new InventorySlotFixture();
        var inventory = new PlayerInventoryManager(() -> java.util.Optional.of(slots.snapshot(cargo)));
        var port = new ContainerTransferPort() {
            public ContainerTransferResult startDeposit(ContainerTarget target, Map<String, Integer> items) {
                assertEquals(SOURCE, target);
                assertEquals(cargo, items);
                return ContainerTransferResult.succeeded("已存入缓存", Map.of(), items);
            }
            public ContainerTransferResult pollDeposit() { throw new AssertionError(); }
            public void cancelDeposit() { throw new AssertionError(); }
        };
        var workspace = new TaskRunWorkspace();
        var ctx = new TaskExecutionContext(navigation, ports.droppedItems(), ports.containerRegions(), port,
                ports.containerWithdrawals(), ports.containerInspections(), ports.categoryMarkerCache(),
                ports.foodConsumption(), ports.categoryZones(), Map.of(), Map.of(), Map.of(), workspace, inventory);
        cargo.forEach(workspace::recordWithdrawn);
        workspace.warehouse().observe(SOURCE, Map.of());
        var storage = WarehouseModule.forContext(ctx, (target, req, use) ->
                MinecraftWarehouseManagement.deposit(ctx, target, req, use));
        var request = storage.deposit(List.of(SOURCE), List.of(new WarehouseModule.Item(GLASS, 12, 64)));
        assertEquals(TaskModuleState.SUCCEEDED, finish(request).state());
        assertEquals(Map.of(GLASS, 12), request.quantities().confirmed());
        assertEquals(cargo, workspace.warehouse().contents(SOURCE).orElseThrow());
        assertTrue(workspace.managedItems().isEmpty());
        assertEquals(8, storage.query(List.of(SOURCE), GLASS).getFirst().recordedCount().orElseThrow());
    }

    @Test void depositOffersOnlyEligibleExactStacksAndLimitsTheSecondOfferToTheShortfall() {
        String otherGlass = GLASS + "#variant";
        String sample = GLASS + "#sample@stowling:named_item";
        var slots = new InventorySlotFixture();
        var inventory = new PlayerInventoryManager(() -> java.util.Optional.of(
                slots.snapshot(Map.of(GLASS, 4, otherGlass, 4, sample, 64))));
        var offers = new ArrayList<Map<String, Integer>>();
        var port = new ContainerTransferPort() {
            public ContainerTransferResult startDeposit(ContainerTarget target, Map<String, Integer> items) {
                assertEquals(SOURCE, target);
                assertEquals(1, items.size());
                var key = items.keySet().iterator().next();
                assertTrue(Set.of(GLASS, otherGlass).contains(key));
                offers.add(Map.copyOf(items));
                return offers.size() == 1
                        ? ContainerTransferResult.succeeded("只收下一个", Map.of(key, 2), Map.of(key, 1))
                        : ContainerTransferResult.succeeded("已收下余量", Map.of(), items);
            }
            public ContainerTransferResult pollDeposit() { throw new AssertionError(); }
            public void cancelDeposit() { throw new AssertionError(); }
        };
        var ctx = new TaskExecutionContext(navigation, ports.droppedItems(), ports.containerRegions(), port,
                ports.containerWithdrawals(), ports.containerInspections(), ports.categoryMarkerCache(),
                ports.foodConsumption(), ports.categoryZones(), Map.of(), Map.of(), Map.of(), new TaskRunWorkspace(), inventory);
        var request = new dev.stowling.v2.model.ContainerInteraction(dev.stowling.v2.model.ContainerInteraction.Operation.DEPOSIT,
                dev.stowling.v2.model.ResourceReference.output("storage"), GLASS, 3);
        var transfer = MinecraftWarehouseManagement.deposit(ctx, SOURCE, request, WarehouseModule.ItemUse.CLASSIFIED_STORAGE);
        assertEquals(TaskModuleState.RUNNING, transfer.start().state());
        var receipt = transfer.tick().containerReceipt();
        assertEquals(0, receipt.remainingCount());
        assertEquals(Set.of(GLASS, otherGlass), receipt.transferred().keySet());
        assertEquals(List.of(3, 2), offers.stream().map(map -> map.values().iterator().next()).toList());
    }
}
