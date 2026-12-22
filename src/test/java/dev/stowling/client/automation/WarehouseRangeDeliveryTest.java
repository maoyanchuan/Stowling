package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.*;
import static dev.stowling.client.automation.MaterialCollectionWorld.SITE;
import static dev.stowling.v2.model.RegionStorageMode.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WarehouseRangeDeliveryTest {
    @BeforeAll static void initialize() { MinecraftTestBootstrap.initialize(); }

    // Use the existing game adapter fixture for real slots, exact box identities and receipts.
    @ParameterizedTest
    @ValueSource(strings = {"mixed", "pure", "preferHalf", "fullWithHalf", "missingMixed", "missingPure",
            "mixedWarehouse", "withdrawMixed", "noRefill", "supplied", "ordered", "uncertain",
            "unmatchedWarehouse", "overflowWarehouse", "unmatchedHalf", "unmatchedPure", "overflowMissing",
            "localMixed", "localLoose", "forcedLoose", "keepEarlierPure", "unmatchedSealed",
            "emptyDefault", "emptyNormal", "emptyMixed", "emptyPure", "emptyFull", "emptySelection",
            "selectedMixed", "selectedSource", "selectedShort", "packedRetry", "packedUnknown", "noDestination",
            "missingImplicitDestination", "partialProgress", "managedOnly", "selectedEmpty",
            "exactlyFull", "looseStackRoom", "uncheckedSecond", "secondHasRoom", "unreachableFirst",
            "mixedBoxRoom", "pureBoxRoom", "filledLastBox",
            "excludeDestinations", "excludeSuppliers", "noAllowedDestination", "noAllowedSupplier",
            "excludeLocalShell", "conflictingAllowedBin", "emptyOnlyLoose", "emptyOnlyOccupied",
            "emptyOnlyPure", "emptyOnlyTrips", "interruptedPacking", "interruptedSecondBox",
            "occupiedLastBin", "doubleChestReceipt", "resumeLoose", "resumePacked",
            "resumeWithForeignItem", "resumeAfterRemoval"})
    void warehouseActions(String scenario, @TempDir Path directory) throws Throwable {
        var suite = new MaterialCollectionWorld.GameFixture().loadClass(Scenario.class.getName());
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

    static final class Scenario {
        static final String GLASS = "minecraft:glass", STONE = "minecraft:stone", DIRT = "minecraft:dirt";
        final IndependentClassificationWorld world;
        final MaterialCollectionWorld game;
        WarehouseModule.RangeTransfer transfer;

        Scenario(Path directory) throws ReflectiveOperationException {
            world = new IndependentClassificationWorld(directory);
            game = world.game;
        }

        ResourceReference region(BlockPosition p, boolean enabled, RegionStorageMode mode) {
            return region(p, p, enabled, mode);
        }

        ResourceReference region(BlockPosition p, BlockPosition end, boolean enabled, RegionStorageMode mode) {
            var region = new RegionDefinition(UUID.randomUUID(), "库位" + p.x(), p.x(), 64, 0, end.x(), 64, 0, enabled, mode);
            world.regions.put(region.id(), region);
            return ResourceReference.of(ResourceType.REGION, region.id());
        }

        ResourceReference warehouse(ResourceReference... members) {
            var saved = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "库房",
                    Arrays.stream(members).map(ResourceReference::encode).toList());
            world.warehouses.put(saved.id(), saved);
            return ResourceReference.of(ResourceType.WAREHOUSE, saved.id());
        }

        ItemStack box(ItemStack... items) {
            var shell = new ItemStack(Items.SHULKER_BOX);
            if (items.length > 0) shell.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(items)));
            return shell;
        }

        void carry(ItemStack... items) {
            for (int i = 0; i < items.length; i++) game.backpack.setItem(i + 9, items[i]);
        }

        void fillSlots(BlockPosition p, int count) {
            for (int i = 0; i < count; i++) game.containers.get(p).setItem(26 - i, new ItemStack(Items.ANDESITE, 64));
        }

        WarehouseModule module(WarehouseModule.RangeDeposit request) {
            world.delivery(WarehouseDelivery.Request.toRange(request));
            return world.context.storageAutomation().warehouseManagement(world.context);
        }

        TaskModuleResult finish(TaskModuleExecutor action, TaskModuleState expected) {
            assertTrue(game.opens.isEmpty() && world.arrivals.isEmpty() && game.placements == 0 && game.recoveries == 0);
            return runToEnd(action, expected);
        }

        TaskModuleResult runToEnd(TaskModuleExecutor action, TaskModuleState expected) {
            TaskModuleResult result = null;
            for (int tick = 0; tick < 400; tick++) {
                result = action.tick();
                if (ClassificationTransfers.pending(result)) continue;
                assertEquals(expected, result.state(), result.message() + " " + game.visits);
                assertTrue(action.safeToStop());
                return result;
            }
            throw new AssertionError("未结束 " + result + game.visits);
        }

        TaskModuleResult deposit(WarehouseModule.RangeDeposit request, TaskModuleState expected) {
            transfer = module(request).depositRange(request);
            assertTrue(transfer.failureReason().isEmpty());
            assertFalse(transfer.rangeFull());
            assertEquals(0, transfer.confirmedTotal());
            assertEquals(Map.of(), transfer.confirmedByContainer());
            var result = finish(transfer, expected);
            assertEquals(expected == TaskModuleState.FAILED ? Optional.of(result.message()) : Optional.empty(),
                    transfer.failureReason());
            return result;
        }

        void receipt(Map<String, Integer> confirmed, Map<String, Integer> remaining, Map<String, Integer> unknown) {
            assertEquals(new WarehouseModule.Quantities(confirmed, remaining, unknown), transfer.quantities());
            assertEquals(confirmed.values().stream().mapToLong(Integer::longValue).sum(), transfer.confirmedTotal());
            var totals = new HashMap<String, Integer>();
            transfer.confirmedByContainer().values().forEach(items ->
                    items.forEach((key, count) -> totals.merge(key, count, Math::addExact)));
            assertEquals(confirmed, totals);
            if (confirmed.isEmpty()) assertTrue(transfer.confirmedByContainer().isEmpty());
        }

        void actions(int boxes, int openings, BlockPosition... arrivals) {
            assertEquals(boxes, game.placements, game.visits::toString);
            assertEquals(boxes, game.recoveries);
            assertEquals(openings, game.opens.size(), game.opens::toString);
            assertEquals(List.of(arrivals), world.arrivals);
            assertEquals(boxes, Collections.frequency(world.arrivals, SITE));
        }

        Map<String, Integer> stock(BlockPosition p) {
            var target = new ContainerTarget(p, "minecraft:barrel");
            var actual = MaterialCollectionWorld.counts(game.containers.get(p));
            assertEquals(actual, world.context.workspace().warehouse().contents(target).orElseThrow());
            return actual;
        }

        List<Map<String, Integer>> boxes(BlockPosition p) {
            stock(p);
            return game.containers.get(p).getItems().stream().filter(MinecraftItemIdentity::isBox)
                    .map(MinecraftDroppedItemObserver::boxContents).toList();
        }

        void mixed() {
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6), new ItemStack(Items.DIRT, 3), box());
            var result = deposit(new WarehouseModule.RangeDeposit(region(BIN, true, BOX_MIXED)), TaskModuleState.SUCCEEDED);
            assertTrue(result.message().contains("已存入 18 件"), result::message);
            receipt(Map.of(GLASS, 9, STONE, 6, DIRT, 3), Map.of(), Map.of());
            assertEquals(Map.of(BIN, Map.of(GLASS, 9, STONE, 6, DIRT, 3)), transfer.confirmedByContainer());
            assertEquals(List.of(Map.of(GLASS, 9, STONE, 6, DIRT, 3)), boxes(BIN));
            assertTrue(world.context.workspace().managedItems().isEmpty() && game.backpack.isEmpty());
            actions(1, 3, BIN, SITE, BIN);
        }

        void pure() {
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6), box(), box());
            deposit(new WarehouseModule.RangeDeposit(region(BIN, true, BOX_PURE)), TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 9, STONE, 6), Map.of(), Map.of());
            assertEquals(Map.of(BIN, Map.of(GLASS, 9, STONE, 6)), transfer.confirmedByContainer());
            assertEquals(Set.of(Map.of(GLASS, 9), Map.of(STONE, 6)), Set.copyOf(boxes(BIN)));
            assertEquals(2, stock(BIN).size());
            assertTrue(world.context.workspace().managedItems().isEmpty() && game.backpack.isEmpty());
            actions(2, 5, BIN, SITE, BIN, SITE, BIN);
        }

        void preferHalf() { half(false); }
        void fullWithHalf() { half(true); }
        void half(boolean full) {
            game.chest(BIN, box());
            game.chest(NEXT, box(new ItemStack(Items.DIRT, 3)));
            if (full) fillSlots(NEXT, 26);
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6));
            var ref = warehouse(region(BIN, true, BOX_MIXED), region(NEXT, true, BOX_MIXED));
            deposit(new WarehouseModule.RangeDeposit(ref), TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 9, STONE, 6), Map.of(), Map.of());
            assertEquals(Map.of(NEXT, Map.of(GLASS, 9, STONE, 6)), transfer.confirmedByContainer());
            assertEquals(List.of(Map.of()), boxes(BIN));
            assertEquals(List.of(Map.of(DIRT, 3, GLASS, 9, STONE, 6)), boxes(NEXT));
            assertTrue(game.visits.stream().noneMatch(v -> v.at().equals(BIN)));
            assertTrue(world.context.workspace().managedItems().isEmpty());
            actions(1, 5, BIN, NEXT, SITE, NEXT);
        }

        void missingPure() { missing(BOX_PURE); }
        void missingMixed() { missing(BOX_MIXED); }
        void missing(RegionStorageMode mode) {
            carry(new ItemStack(Items.STONE, 8));
            var result = deposit(new WarehouseModule.RangeDeposit(region(BIN, true, mode)), TaskModuleState.FAILED);
            assertTrue(result.message().contains("空盒"), result::message);
            receipt(Map.of(), Map.of(STONE, 8), Map.of());
            assertTrue(stock(BIN).isEmpty());
            assertEquals(Map.of(STONE, 8), world.context.workspace().managedItems());
            assertEquals(Map.of(STONE, 8), MaterialCollectionWorld.counts(game.backpack));
            actions(0, 1, BIN);
        }

        void mixedWarehouse() { splitWarehouse(false); }
        void unmatchedWarehouse() { splitWarehouse(true); }

        void splitWarehouse(boolean unmatched) {
            game.chest(BIN, new ItemStack(Items.GLASS, 63));
            fillSlots(BIN, 26);
            var half = new ItemStack[27];
            Arrays.setAll(half, i -> new ItemStack(Items.GLASS, i == 26 ? 62 : 64));
            game.chest(NEXT, box(half));
            fillSlots(NEXT, 26);
            game.chest(PARTIAL, box(new ItemStack(Items.DIRT, 4)));
            var ref = warehouse(region(BIN, false, BOX_PURE), region(NEXT, true, BOX_PURE), region(PARTIAL, true, BOX_MIXED));
            carry(new ItemStack(Items.GLASS, 8));
            var result = unmatched ? deliver(List.of(), List.of(), new WarehouseDeliveryPolicy.Target(ref), TaskModuleState.SUCCEEDED)
                    : deposit(new WarehouseModule.RangeDeposit(ref), TaskModuleState.SUCCEEDED);
            assertTrue(result.message().contains("已存入 8 件"), result::message);
            if (!unmatched) {
                receipt(Map.of(GLASS, 8), Map.of(), Map.of());
                assertEquals(Map.of(BIN, Map.of(GLASS, 1), NEXT, Map.of(GLASS, 2), PARTIAL, Map.of(GLASS, 5)),
                        transfer.confirmedByContainer());
            }
            assertEquals(64, stock(BIN).get(GLASS));
            assertEquals(List.of(Map.of(GLASS, 1728)), boxes(NEXT));
            assertEquals(List.of(Map.of(GLASS, 5, DIRT, 4)), boxes(PARTIAL));
            assertTrue(world.context.workspace().managedItems().isEmpty());
            actions(2, 9, BIN, NEXT, SITE, NEXT, PARTIAL, SITE, PARTIAL);
        }

        TaskModuleResult deliver(List<ContainerTarget> fixed, List<WarehouseDeliveryPolicy.Target> overflow,
                WarehouseDeliveryPolicy.Target unmatched, TaskModuleState expected) {
            var policy = new WarehouseDeliveryPolicy(fixed, overflow, unmatched, true,
                    WarehouseDeliveryPolicy.Priority.ROUTE_COST, WarehouseDeliveryPolicy.LocalFallback.BEFORE_SHARED,
                    new WarehouseDeliveryPolicy.Pause(null, false, false),
                    new WarehouseDeliveryPolicy.Labels("配送", "货源", "已存入", "未匹配位置"));
            var zones = world.zones.keySet().stream().map(id -> ResourceReference.of(ResourceType.CATEGORY_ZONE, id)).toList();
            var result = finish(world.delivery(new WarehouseDelivery.Request(null, zones,
                    WarehouseDelivery.FailurePolicy.STOP, false, policy)), expected);
            if (expected == TaskModuleState.SUCCEEDED) {
                assertTrue(world.context.workspace().managedItems().isEmpty() && game.backpack.isEmpty(), result::message);
            }
            return result;
        }

        void overflowWarehouse() {
            fillSlots(BIN, 27);
            game.chest(NEXT, new ItemStack(Items.GLASS, 63));
            fillSlots(NEXT, 26);
            game.chest(PARTIAL, box(new ItemStack(Items.DIRT, 4)));
            var ref = warehouse(region(NEXT, true, NORMAL), region(PARTIAL, true, BOX_MIXED));
            carry(new ItemStack(Items.GLASS, 8), new ItemStack(Items.STONE, 3));
            deliver(List.of(new ContainerTarget(BIN, "minecraft:barrel")),
                    List.of(new WarehouseDeliveryPolicy.Target(ref)), null, TaskModuleState.SUCCEEDED);
            assertEquals(64, stock(NEXT).get(GLASS));
            assertEquals(List.of(Map.of(GLASS, 7, STONE, 3, DIRT, 4)), boxes(PARTIAL));
            actions(1, 6, BIN, NEXT, PARTIAL, SITE, PARTIAL);
        }

        void unmatchedHalf() {
            game.chest(BIN, box());
            game.chest(NEXT, box(new ItemStack(Items.DIRT, 3)));
            var ref = warehouse(region(BIN, true, BOX_MIXED), region(NEXT, true, BOX_MIXED));
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6));
            deliver(List.of(), List.of(), new WarehouseDeliveryPolicy.Target(ref), TaskModuleState.SUCCEEDED);
            assertEquals(List.of(Map.of()), boxes(BIN));
            assertEquals(List.of(Map.of(DIRT, 3, GLASS, 9, STONE, 6)), boxes(NEXT));
            actions(1, 5, BIN, NEXT, SITE, NEXT);
        }

        void unmatchedPure() {
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6), box(), box());
            deliver(List.of(), List.of(), new WarehouseDeliveryPolicy.Target(region(BIN, true, BOX_PURE)),
                    TaskModuleState.SUCCEEDED);
            assertEquals(Set.of(Map.of(GLASS, 9), Map.of(STONE, 6)), Set.copyOf(boxes(BIN)));
            actions(2, 5, BIN, SITE, BIN, SITE, BIN);
        }

        void overflowMissing() {
            fillSlots(BIN, 27);
            game.chest(NEXT);
            game.chest(PARTIAL);
            var ref = warehouse(region(NEXT, true, BOX_PURE), region(PARTIAL, false, BOX_MIXED));
            carry(new ItemStack(Items.GLASS, 8));
            var result = deliver(List.of(new ContainerTarget(BIN, "minecraft:barrel")),
                    List.of(new WarehouseDeliveryPolicy.Target(ref)), null, TaskModuleState.FAILED);
            assertTrue(result.message().contains("没有可用空潜影盒"), result::message);
            assertTrue(stock(NEXT).isEmpty() && game.containers.get(PARTIAL).isEmpty());
            assertEquals(Map.of(GLASS, 8), world.context.workspace().managedItems());
            actions(0, 2, BIN, NEXT);
        }

        void localMixed() { local(true); }
        void localLoose() { local(false); }

        void local(boolean enabled) {
            fillSlots(BIN, 27);
            game.chest(NEXT);
            var ref = region(NEXT, enabled, BOX_MIXED);
            var options = new CategoryZoneOptions("single", "unstackable", "bulk", null, null, false, null,
                    null, false, List.of(), false, false, List.of(), ref.encode());
            var area = new AreaBounds(BIN.x(), 64, 0, BIN.x(), 64, 0);
            var binding = new CategoryBindingDefinition(UUID.randomUUID(), area, area, options.ruleId(), List.of());
            var zone = new CategoryZoneDefinition(UUID.randomUUID(), "工具", List.of(binding), null, options);
            world.zones.put(zone.id(), zone);
            carry(new ItemStack(Items.IRON_PICKAXE), new ItemStack(Items.SHEARS));
            if (enabled) game.containers.get(NEXT).setItem(0, box());
            deliver(List.of(), List.of(), null, TaskModuleState.SUCCEEDED);
            var tools = Map.of("minecraft:iron_pickaxe", 1, "minecraft:shears", 1);
            if (enabled) {
                assertEquals(List.of(tools), boxes(NEXT));
                actions(1, 5, BIN, NEXT, SITE, NEXT);
            } else {
                assertEquals(tools, stock(NEXT));
                actions(0, 2, BIN, NEXT);
            }
        }

        void forcedLoose() {
            carry(new ItemStack(Items.STONE, 6));
            var target = new WarehouseDeliveryPolicy.Target(warehouse(region(BIN, true, BOX_PURE)), NORMAL);
            deliver(List.of(), List.of(), target, TaskModuleState.SUCCEEDED);
            assertEquals(Map.of(STONE, 6), stock(BIN));
            actions(0, 1, BIN);
        }

        void keepEarlierPure() {
            game.chest(BIN, box(new ItemStack(Items.GLASS, 6)));
            fillSlots(BIN, 26);
            game.chest(NEXT);
            var ref = warehouse(region(BIN, true, BOX_PURE), region(NEXT, true, BOX_MIXED));
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 4), box());
            deliver(List.of(), List.of(), new WarehouseDeliveryPolicy.Target(ref), TaskModuleState.SUCCEEDED);
            assertEquals(List.of(Map.of(GLASS, 15)), boxes(BIN));
            assertEquals(List.of(Map.of(STONE, 4)), boxes(NEXT));
            actions(2, 7, BIN, NEXT, SITE, NEXT, BIN, SITE, BIN);
        }

        void unmatchedSealed() {
            game.chest(NEXT);
            var ref = warehouse(region(BIN, true, BOX_PURE), region(NEXT, false, BOX_PURE));
            carry(box(new ItemStack(Items.GLASS, 1), new ItemStack(Items.STONE, 2)));
            deliver(List.of(), List.of(), new WarehouseDeliveryPolicy.Target(ref), TaskModuleState.SUCCEEDED);
            assertTrue(game.containers.get(BIN).isEmpty());
            assertEquals(List.of(Map.of(GLASS, 1, STONE, 2)), boxes(NEXT));
            actions(0, 1, NEXT);
        }

        void withdrawMixed() {
            game.chest(BIN, box(new ItemStack(Items.STONE, 20), new ItemStack(Items.DIRT, 15), new ItemStack(Items.GLASS, 10)));
            var ref = region(BIN, false, BOX_PURE);
            var module = module(new WarehouseModule.RangeDeposit(ref)).forUse(WarehouseModule.ItemUse.MATERIAL);
            var transfer = module.withdraw(ref, Set.of(), List.of(new WarehouseModule.Item(STONE, 7, 64),
                    new WarehouseModule.Item(DIRT, 9, 64), new WarehouseModule.Item(GLASS, 4, 64)));
            finish(transfer, TaskModuleState.SUCCEEDED);
            var wanted = Map.of(STONE, 7, DIRT, 9, GLASS, 4);
            assertEquals(new WarehouseModule.Quantities(wanted, Map.of(), Map.of()), transfer.quantities());
            assertEquals(wanted, MaterialCollectionWorld.counts(game.backpack));
            assertEquals(wanted, world.context.workspace().managedItems());
            assertEquals(List.of(Map.of(STONE, 13, DIRT, 6, GLASS, 6)), boxes(BIN));
            assertEquals(1, game.visits.stream().filter(v -> v.at().equals(SITE)).count());
            actions(1, 4, BIN, SITE, BIN);
        }

        WarehouseModule.RangeDeposit emptyOnly(ResourceReference... destinations) {
            var request = new WarehouseModule.RangeDeposit(null, List.of(destinations), List.of(), null,
                    true, NORMAL, true, false, null, Set.of(), Set.of(), true);
            assertFalse(request.refillExisting());
            return request;
        }

        void doubleChestReceipt() {
            carry(new ItemStack(Items.GLASS, 8));
            var request = new WarehouseModule.RangeDeposit(region(LEFT, RIGHT, true, NORMAL));
            assertFalse(request.requireEmptyContainers());
            deposit(request, TaskModuleState.SUCCEEDED);
            var receipt = transfer.confirmedByContainer();
            assertEquals(Map.of(LEFT, Map.of(GLASS, 8)), receipt);
            assertThrows(UnsupportedOperationException.class, () -> receipt.get(LEFT).clear());
            assertThrows(UnsupportedOperationException.class, receipt::clear);
            actions(0, 1, LEFT);
        }

        void emptyOnlyLoose() {
            game.chest(BIN, new ItemStack(Items.GLASS, 1));
            game.chest(NEXT);
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6));
            var items = Map.of(GLASS, 9, STONE, 6);
            var request = emptyOnly(region(BIN, NEXT, true, NORMAL));
            var module = module(request);
            world.context.workspace().progress().recordDelivery(BIN, Map.of(GLASS, 1));
            transfer = module.depositRange(request);
            finish(transfer, TaskModuleState.SUCCEEDED);
            receipt(items, Map.of(), Map.of());
            assertEquals(Map.of(NEXT, items), transfer.confirmedByContainer());
            assertEquals(Map.of(GLASS, 1), stock(BIN));
            assertEquals(items, stock(NEXT));
            assertEquals(1, game.visits.size());
            actions(0, 2, BIN, NEXT);
        }

        void emptyOnlyOccupied() {
            game.chest(BIN, box(new ItemStack(Items.STONE, 3)));
            game.chest(NEXT, box());
            carry(new ItemStack(Items.STONE, 9), box());
            var result = deposit(emptyOnly(region(BIN, NEXT, true, BOX_PURE)), TaskModuleState.FAILED);
            assertTrue(result.message().contains("空箱"), result::message);
            assertFalse(transfer.rangeFull());
            receipt(Map.of(), Map.of(STONE, 9), Map.of());
            assertEquals(List.of(Map.of(STONE, 3)), boxes(BIN));
            assertEquals(List.of(Map.of()), boxes(NEXT));
            assertTrue(game.visits.isEmpty());
            actions(0, 2, BIN, NEXT);
        }

        void emptyOnlyPure() {
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6), box(), box());
            deposit(emptyOnly(region(BIN, true, BOX_PURE)), TaskModuleState.SUCCEEDED);
            var items = Map.of(GLASS, 9, STONE, 6);
            receipt(items, Map.of(), Map.of());
            assertEquals(Map.of(BIN, items), transfer.confirmedByContainer());
            assertEquals(Set.of(Map.of(GLASS, 9), Map.of(STONE, 6)), Set.copyOf(boxes(BIN)));
            actions(2, 5, BIN, SITE, BIN, SITE, BIN);
        }

        void emptyOnlyTrips() {
            for (int i = 0; i < 35; i++) game.backpack.setItem(i, new ItemStack(Items.DIRT, 64));
            game.chest(SECOND, new ItemStack(Items.GLASS, 64), new ItemStack(Items.GLASS, 8));
            var items = Map.of(GLASS, 72);
            var request = new WarehouseModule.RangeDeposit(region(SECOND, false, NORMAL),
                    List.of(region(BIN, true, NORMAL)), List.of(), null, false, NORMAL, true, false,
                    items, Set.of(), Set.of(), true);
            deposit(request, TaskModuleState.SUCCEEDED);
            receipt(items, Map.of(), Map.of());
            assertEquals(Map.of(BIN, items), transfer.confirmedByContainer());
            assertEquals(items, stock(BIN));
            assertTrue(stock(SECOND).isEmpty());
            actions(0, 5, SECOND, BIN, SECOND, BIN);
        }

        void resume(ResourceReference destination, TaskModuleState expected) {
            var prior = transfer.ownDeposits();
            assertThrows(UnsupportedOperationException.class, () -> prior.get(BIN).clear());
            assertThrows(UnsupportedOperationException.class, prior::clear);
            var request = new WarehouseModule.RangeDeposit(null, List.of(destination), List.of(), null,
                    true, NORMAL, true, false, null, Set.of(), Set.of(), true, prior);
            assertFalse(request.refillExisting());
            var previous = transfer;
            transfer = module(request).depositRange(request);
            assertEquals(prior, transfer.ownDeposits());
            assertEquals(Map.of(), transfer.confirmedByContainer());
            assertEquals(0, transfer.confirmedTotal());
            runToEnd(transfer, expected);
            assertEquals(prior, previous.ownDeposits());
            assertEquals(prior, request.priorOwnDeposits());
        }

        void resumeLoose() {
            var destination = region(BIN, true, NORMAL);
            carry(new ItemStack(Items.GLASS, 9));
            deposit(emptyOnly(destination), TaskModuleState.SUCCEEDED);
            assertEquals(Map.of(BIN, Map.of(GLASS, 9)), transfer.ownDeposits());
            actions(0, 1, BIN);
            carry(new ItemStack(Items.GLASS, 6));
            resume(destination, TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 6), Map.of(), Map.of());
            assertEquals(Map.of(BIN, Map.of(GLASS, 6)), transfer.confirmedByContainer());
            assertEquals(Map.of(GLASS, 15), stock(BIN));
            assertEquals(Map.of(BIN, stock(BIN)), transfer.ownDeposits());
            actions(0, 2, BIN);
        }

        void resumePacked() {
            var destination = region(BIN, true, BOX_MIXED);
            carry(new ItemStack(Items.GLASS, 9), box());
            deposit(emptyOnly(destination), TaskModuleState.SUCCEEDED);
            assertEquals(Map.of(BIN, Map.of(GLASS, 9)), transfer.confirmedByContainer());
            assertEquals(Map.of(BIN, stock(BIN)), transfer.ownDeposits());
            assertEquals(List.of(Map.of(GLASS, 9)), boxes(BIN));
            actions(1, 3, BIN, SITE, BIN);
            carry(new ItemStack(Items.STONE, 6), box());
            resume(destination, TaskModuleState.SUCCEEDED);
            receipt(Map.of(STONE, 6), Map.of(), Map.of());
            assertEquals(Map.of(BIN, Map.of(STONE, 6)), transfer.confirmedByContainer());
            assertEquals(Set.of(Map.of(GLASS, 9), Map.of(STONE, 6)), Set.copyOf(boxes(BIN)));
            assertEquals(Map.of(BIN, stock(BIN)), transfer.ownDeposits());
            actions(2, 6, BIN, SITE, BIN, SITE, BIN);
        }

        void resumeWithForeignItem() {
            game.chest(NEXT);
            var destination = region(BIN, NEXT, true, NORMAL);
            carry(new ItemStack(Items.GLASS, 9));
            deposit(emptyOnly(destination), TaskModuleState.SUCCEEDED);
            actions(0, 1, BIN);
            game.containers.get(BIN).setItem(26, new ItemStack(Items.DIRT, 1));
            carry(new ItemStack(Items.STONE, 6));
            resume(destination, TaskModuleState.SUCCEEDED);
            receipt(Map.of(STONE, 6), Map.of(), Map.of());
            assertEquals(Map.of(NEXT, Map.of(STONE, 6)), transfer.confirmedByContainer());
            assertEquals(Map.of(GLASS, 9, DIRT, 1), stock(BIN));
            assertEquals(Map.of(STONE, 6), stock(NEXT));
            assertEquals(Map.of(BIN, Map.of(GLASS, 9), NEXT, Map.of(STONE, 6)), transfer.ownDeposits());
            actions(0, 3, BIN, NEXT);
        }

        void resumeAfterRemoval() {
            var destination = region(BIN, true, NORMAL);
            carry(new ItemStack(Items.GLASS, 9));
            deposit(emptyOnly(destination), TaskModuleState.SUCCEEDED);
            game.chest(BIN, new ItemStack(Items.GLASS, 3));
            carry(new ItemStack(Items.STONE, 6));
            resume(destination, TaskModuleState.SUCCEEDED);
            assertEquals(Map.of(BIN, Map.of(GLASS, 3, STONE, 6)), transfer.ownDeposits());
            receipt(Map.of(STONE, 6), Map.of(), Map.of());
            actions(0, 2, BIN);
            game.containers.get(BIN).setItem(0, new ItemStack(Items.GLASS, 4));
            carry(new ItemStack(Items.STONE, 2));
            resume(destination, TaskModuleState.FAILED);
            receipt(Map.of(), Map.of(STONE, 2), Map.of());
            assertEquals(Map.of(GLASS, 4, STONE, 6), stock(BIN));
            assertEquals(Map.of(BIN, Map.of(GLASS, 3, STONE, 6)), transfer.ownDeposits());
            actions(0, 3, BIN);
        }

        void interruptedPacking() { insertDuringPacking(false, true); }
        void interruptedSecondBox() { insertDuringPacking(true, true); }
        void occupiedLastBin() { insertDuringPacking(false, false); }

        void insertDuringPacking(boolean second, boolean anotherBin) {
            if (anotherBin) game.chest(NEXT);
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 6), box(), box());
            var request = emptyOnly(region(BIN, anotherBin ? NEXT : BIN, true, second ? BOX_PURE : BOX_MIXED));
            transfer = module(request).depositRange(request);
            int count = second ? 2 : 1;
            boolean inserted = false;
            for (int tick = 0; tick < 400; tick++) {
                var result = transfer.tick();
                if (!ClassificationTransfers.pending(result)) {
                    assertEquals(anotherBin ? TaskModuleState.SUCCEEDED : TaskModuleState.FAILED,
                            result.state(), result::message);
                    break;
                }
                if (!inserted && game.recoveries == count) {
                    assertEquals(second ? 1 : 0, transfer.confirmedByContainer().size());
                    game.containers.get(BIN).setItem(26, new ItemStack(Items.DIRT, 1));
                    inserted = true;
                }
            }
            assertTrue(inserted && transfer.safeToStop());
            assertEquals(1, stock(BIN).get(DIRT));
            assertEquals(count - 1, boxes(BIN).size());
            if (!anotherBin) {
                assertTrue(transfer.failureReason().orElseThrow().contains("空箱"));
                receipt(Map.of(), Map.of(GLASS, 9, STONE, 6), Map.of());
                assertEquals(Map.of(DIRT, 1), stock(BIN));
                assertTrue(game.visits.stream().noneMatch(v -> v.at().equals(BIN)));
                actions(1, 3, BIN, SITE, BIN);
                return;
            }
            receipt(Map.of(GLASS, 9, STONE, 6), Map.of(), Map.of());
            assertEquals(1, boxes(NEXT).size());
            var expected = new HashMap<BlockPosition, Map<String, Integer>>();
            if (second) expected.put(BIN, boxes(BIN).getFirst());
            expected.put(NEXT, boxes(NEXT).getFirst());
            assertEquals(expected, transfer.confirmedByContainer());
            if (second) actions(2, 6, BIN, SITE, BIN, SITE, BIN, NEXT);
            else actions(1, 4, BIN, SITE, BIN, NEXT);
        }

        void noRefill() {
            game.chest(BIN, box(new ItemStack(Items.STONE, 7)));
            carry(new ItemStack(Items.STONE, 8), box());
            deposit(new WarehouseModule.RangeDeposit(null, List.of(region(BIN, true, BOX_PURE)), List.of(), null,
                    false, NORMAL, true), TaskModuleState.SUCCEEDED);
            assertEquals(List.of(Map.of(STONE, 7), Map.of(STONE, 8)), boxes(BIN));
            actions(1, 3, BIN, SITE, BIN);
        }

        void supplied() {
            game.chest(EMPTY, box());
            carry(new ItemStack(Items.GLASS, 6), new ItemStack(Items.DIRT, 7));
            deposit(new WarehouseModule.RangeDeposit(null, List.of(ResourceReference.parse(world.point(BIN))),
                    List.of(ResourceReference.parse(world.point(EMPTY))), null, true, BOX_MIXED, true, true), TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 6, DIRT, 7), Map.of(), Map.of());
            assertTrue(stock(EMPTY).isEmpty());
            assertEquals(List.of(Map.of(GLASS, 6, DIRT, 7)), boxes(BIN));
            actions(1, 5, BIN, EMPTY, SITE, BIN);
        }

        void excludeDestinations() {
            game.chest(LEFT, box(new ItemStack(Items.DIRT, 3)));
            game.chest(SECOND, box());
            carry(new ItemStack(Items.GLASS, 6), new ItemStack(Items.STONE, 7), box());
            var destination = region(LEFT, BIN, true, BOX_MIXED);
            var excluded = new HashSet<>(Set.of(RIGHT, SECOND));
            var request = new WarehouseModule.RangeDeposit(null, List.of(destination), List.of(), null,
                    true, NORMAL, true, false, null, excluded, Set.of());
            excluded.clear();
            deposit(request, TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 6, STONE, 7), Map.of(), Map.of());
            assertEquals(List.of(Map.of(GLASS, 6, STONE, 7)), boxes(BIN));
            assertEquals(List.of(BIN, SITE, BIN), game.opens);
            actions(1, 3, BIN, SITE, BIN);
        }

        void excludeSuppliers() {
            game.chest(LEFT, box());
            game.chest(SECOND, box());
            game.chest(EMPTY, box());
            carry(new ItemStack(Items.GLASS, 6), new ItemStack(Items.STONE, 7));
            var suppliers = warehouse(region(LEFT, SECOND, false, NORMAL), region(EMPTY, false, NORMAL));
            var excluded = new HashSet<>(Set.of(RIGHT, SECOND));
            var request = new WarehouseModule.RangeDeposit(null, List.of(region(BIN, true, BOX_MIXED)),
                    List.of(suppliers), null, true, NORMAL, true, false, null, Set.of(EMPTY), excluded);
            excluded.clear();
            deposit(request, TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 6, STONE, 7), Map.of(), Map.of());
            assertTrue(stock(EMPTY).isEmpty());
            assertEquals(List.of(Map.of(GLASS, 6, STONE, 7)), boxes(BIN));
            assertEquals(List.of(BIN, EMPTY, EMPTY, SITE, BIN), game.opens);
            actions(1, 5, BIN, EMPTY, SITE, BIN);
        }

        void noAllowedDestination() {
            carry(new ItemStack(Items.GLASS, 6));
            var destination = ResourceReference.parse(world.point(RIGHT));
            var result = deposit(new WarehouseModule.RangeDeposit(null, List.of(destination),
                    List.of(), null, true, NORMAL, true, false, null, Set.of(LEFT), Set.of()), TaskModuleState.FAILED);
            assertTrue(result.message().contains("没有可用的存货目的箱"), result::message);
            receipt(Map.of(), Map.of(GLASS, 6), Map.of());
            assertFalse(transfer.rangeFull());
            assertEquals(Map.of(GLASS, 6), MaterialCollectionWorld.counts(game.backpack));
            actions(0, 0);
        }

        void noAllowedSupplier() {
            game.chest(LEFT, box());
            carry(new ItemStack(Items.GLASS, 6));
            var supplier = ResourceReference.parse(world.point(LEFT));
            var result = deposit(new WarehouseModule.RangeDeposit(null, List.of(region(BIN, true, BOX_PURE)),
                    List.of(supplier), null, true, NORMAL, true, false, null, Set.of(), Set.of(RIGHT)),
                    TaskModuleState.FAILED);
            assertTrue(result.message().contains("空盒"), result::message);
            receipt(Map.of(), Map.of(GLASS, 6), Map.of());
            assertEquals(Map.of(GLASS, 6), MaterialCollectionWorld.counts(game.backpack));
            assertTrue(stock(BIN).isEmpty());
            assertEquals(List.of(BIN), game.opens);
            actions(0, 1, BIN);
        }

        void excludeLocalShell() {
            game.chest(BIN, box());
            carry(new ItemStack(Items.GLASS, 6), box());
            deposit(new WarehouseModule.RangeDeposit(null, List.of(region(BIN, true, BOX_PURE)), List.of(),
                    null, true, NORMAL, true, false, null, Set.of(), Set.of(BIN)), TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 6), Map.of(), Map.of());
            assertEquals(List.of(Map.of(), Map.of(GLASS, 6)), boxes(BIN));
            assertTrue(game.backpack.isEmpty());
            actions(1, 3, BIN, SITE, BIN);
        }

        void conflictingAllowedBin() {
            carry(new ItemStack(Items.GLASS, 6));
            var destination = warehouse(region(LEFT, BIN, true, BOX_PURE), region(BIN, true, BOX_MIXED));
            var result = deposit(new WarehouseModule.RangeDeposit(null, List.of(destination), List.of(),
                    null, true, NORMAL, true, false, null, Set.of(RIGHT), Set.of()), TaskModuleState.FAILED);
            assertTrue(result.message().contains("储存方式冲突"), result::message);
            receipt(Map.of(), Map.of(GLASS, 6), Map.of());
            actions(0, 0);
        }

        void ordered() {
            var pure = region(BIN, true, BOX_PURE);
            var loose = region(NEXT, true, NORMAL);
            game.chest(NEXT);
            carry(box(new ItemStack(Items.GLASS, 1), new ItemStack(Items.STONE, 2)));
            deposit(new WarehouseModule.RangeDeposit(List.of(pure, loose)), TaskModuleState.SUCCEEDED);
            receipt(stock(NEXT), Map.of(), Map.of());
            assertTrue(game.containers.get(BIN).isEmpty());
            assertEquals(List.of(Map.of(GLASS, 1, STONE, 2)), boxes(NEXT));
            actions(0, 1, NEXT);
        }

        WarehouseModule.RangeDeposit request(RegionStorageMode mode, Map<String, Integer> items) {
            return new WarehouseModule.RangeDeposit(null, List.of(region(BIN, true, mode)), List.of(),
                    null, true, NORMAL, true, true, items);
        }

        void exactlyFull() {
            fillSlots(BIN, 26);
            carry(new ItemStack(Items.GLASS, 64));
            deposit(request(NORMAL, null), TaskModuleState.SUCCEEDED);
            assertEquals(64, stock(BIN).get(GLASS));
            assertTrue(transfer.rangeFull());
            world.context.workspace().warehouse().forget(new ContainerTarget(BIN, "minecraft:barrel"));
            assertTrue(transfer.rangeFull(), "已结算的回执不随库存记录变化");
            actions(0, 1, BIN);
        }

        void looseStackRoom() {
            game.chest(BIN, new ItemStack(Items.DIRT, 63));
            fillSlots(BIN, 25);
            carry(new ItemStack(Items.GLASS, 64));
            deposit(request(NORMAL, null), TaskModuleState.SUCCEEDED);
            assertEquals(63, stock(BIN).get(DIRT));
            assertFalse(transfer.rangeFull());
            actions(0, 1, BIN);
        }

        void uncheckedSecond() {
            fillSlots(BIN, 26);
            game.chest(NEXT);
            fillSlots(NEXT, 27);
            carry(new ItemStack(Items.GLASS, 64));
            var ref = warehouse(region(BIN, true, NORMAL), region(NEXT, true, NORMAL));
            deposit(new WarehouseModule.RangeDeposit(ref), TaskModuleState.SUCCEEDED);
            assertFalse(transfer.rangeFull());
            actions(0, 1, BIN);
        }

        void secondHasRoom() {
            game.chest(BIN, new ItemStack(Items.GLASS, 63));
            fillSlots(BIN, 26);
            game.chest(NEXT);
            carry(new ItemStack(Items.GLASS, 2));
            var ref = warehouse(region(BIN, false, BOX_PURE), region(NEXT, true, NORMAL));
            deposit(new WarehouseModule.RangeDeposit(ref), TaskModuleState.SUCCEEDED);
            assertEquals(64, stock(BIN).get(GLASS));
            assertEquals(1, stock(NEXT).get(GLASS));
            assertFalse(transfer.rangeFull());
            actions(0, 2, BIN, NEXT);
        }

        void unreachableFirst() {
            world.blocked.add(BIN);
            game.chest(NEXT);
            fillSlots(NEXT, 26);
            carry(new ItemStack(Items.GLASS, 64));
            var ref = warehouse(region(BIN, true, NORMAL), region(NEXT, true, NORMAL));
            deposit(new WarehouseModule.RangeDeposit(ref), TaskModuleState.SUCCEEDED);
            assertTrue(transfer.rangeFull());
            actions(0, 1, NEXT);
        }

        void mixedBoxRoom() { refillLastBox(BOX_MIXED, 62); }
        void pureBoxRoom() { refillLastBox(BOX_PURE, 62); }
        void filledLastBox() { refillLastBox(BOX_PURE, 63); }

        void refillLastBox(RegionStorageMode mode, int lastStack) {
            var contents = new ItemStack[27];
            Arrays.setAll(contents, i -> new ItemStack(Items.GLASS, 64));
            var full = box(contents);
            for (int slot = 0; slot < 26; slot++) game.containers.get(BIN).setItem(slot, full.copy());
            contents[26] = new ItemStack(Items.GLASS, lastStack);
            game.containers.get(BIN).setItem(26, box(contents));
            carry(new ItemStack(Items.GLASS, 1));
            deposit(request(mode, null), TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 1), Map.of(), Map.of());
            assertEquals(27, boxes(BIN).size());
            assertEquals(26 * 1728 + 26 * 64 + lastStack + 1,
                    boxes(BIN).stream().mapToInt(box -> box.get(GLASS)).sum());
            assertEquals(lastStack == 63, transfer.rangeFull());
            actions(1, 4, BIN, SITE, BIN);
        }

        void emptyDefault() {
            carry(box(), box());
            deposit(new WarehouseModule.RangeDeposit(region(BIN, true, BOX_MIXED)), TaskModuleState.SUCCEEDED);
            receipt(Map.of(), Map.of(), Map.of());
            assertEquals(Map.of(MinecraftItemIdentity.key(box()), 2), MaterialCollectionWorld.counts(game.backpack));
            actions(0, 0);
        }

        void emptyNormal() {
            carry(new ItemStack(Items.GLASS, 7), box(), box());
            deposit(request(NORMAL, null), TaskModuleState.SUCCEEDED);
            var expected = Map.of(GLASS, 7, MinecraftItemIdentity.key(box()), 2);
            receipt(expected, Map.of(), Map.of());
            assertEquals(expected, stock(BIN));
            assertTrue(game.backpack.isEmpty());
            actions(0, 1, BIN);
        }

        void emptyMixed() {
            carry(new ItemStack(Items.GLASS, 7), new ItemStack(Items.STONE, 3), box(), box(), box());
            deposit(request(BOX_MIXED, null), TaskModuleState.SUCCEEDED);
            receipt(Map.of(GLASS, 7, STONE, 3, MinecraftItemIdentity.key(box()), 2), Map.of(), Map.of());
            assertEquals(2, Collections.frequency(boxes(BIN), Map.of()));
            assertTrue(boxes(BIN).contains(Map.of(GLASS, 7, STONE, 3)));
            assertTrue(world.context.workspace().managedItems().isEmpty() && game.backpack.isEmpty());
            actions(1, 3, BIN, SITE, BIN);
        }

        void emptyPure() {
            var named = box();
            named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("空盒"));
            carry(box(), box(), named);
            var expected = MaterialCollectionWorld.counts(game.backpack);
            deposit(request(BOX_PURE, null), TaskModuleState.SUCCEEDED);
            receipt(expected, Map.of(), Map.of());
            assertEquals(expected, stock(BIN));
            assertTrue(game.backpack.isEmpty());
            actions(0, 1, BIN);
        }

        void emptyFull() {
            fillSlots(BIN, 26);
            carry(box(), box());
            deposit(request(BOX_PURE, null), TaskModuleState.FAILED);
            var one = Map.of(MinecraftItemIdentity.key(box()), 1);
            receipt(one, one, Map.of());
            assertEquals(one, MaterialCollectionWorld.counts(game.backpack));
            assertEquals(List.of(Map.of()), boxes(BIN));
            assertFalse(transfer.rangeFull());
            actions(0, 1, BIN);
        }

        void emptySelection() {
            carry(new ItemStack(Items.STONE, 8), box());
            var before = MaterialCollectionWorld.counts(game.backpack);
            deposit(request(NORMAL, Map.of()), TaskModuleState.SUCCEEDED);
            receipt(Map.of(), Map.of(), Map.of());
            assertEquals(before, MaterialCollectionWorld.counts(game.backpack));
            assertTrue(world.context.workspace().managedItems().isEmpty());
            actions(0, 0);
        }

        void selectedMixed() {
            carry(new ItemStack(Items.GLASS, 9), new ItemStack(Items.STONE, 8), new ItemStack(Items.DIRT, 6), box(), box());
            var selected = Map.of(GLASS, 3, STONE, 2);
            deposit(request(BOX_MIXED, selected), TaskModuleState.SUCCEEDED);
            receipt(selected, Map.of(), Map.of());
            assertEquals(List.of(selected), boxes(BIN));
            assertEquals(Map.of(GLASS, 6, STONE, 6, DIRT, 6, MinecraftItemIdentity.key(box()), 1),
                    MaterialCollectionWorld.counts(game.backpack));
            assertFalse(world.context.workspace().managedItems().containsKey(DIRT));
            actions(1, 3, BIN, SITE, BIN);
        }

        void selectedSource() {
            carry(new ItemStack(Items.STONE, 2), new ItemStack(Items.DIRT, 6));
            game.chest(SECOND, new ItemStack(Items.STONE, 12), new ItemStack(Items.DIRT, 7), box(), box());
            var selected = Map.of(STONE, 5, MinecraftItemIdentity.key(box()), 1);
            deposit(new WarehouseModule.RangeDeposit(region(SECOND, false, NORMAL), List.of(region(BIN, true, NORMAL)),
                    List.of(), null, true, NORMAL, true, true, selected), TaskModuleState.SUCCEEDED);
            receipt(selected, Map.of(), Map.of());
            assertEquals(selected, stock(BIN));
            assertEquals(Map.of(STONE, 9, DIRT, 7, MinecraftItemIdentity.key(box()), 1), stock(SECOND));
            assertEquals(Map.of(DIRT, 6), MaterialCollectionWorld.counts(game.backpack));
            actions(0, 3, SECOND, BIN);
        }

        void selectedShort() {
            carry(new ItemStack(Items.GLASS, 5), new ItemStack(Items.STONE, 7));
            var result = deposit(request(NORMAL, Map.of(GLASS, 8)), TaskModuleState.FAILED);
            assertTrue(result.message().contains("不足"));
            receipt(Map.of(GLASS, 5), Map.of(GLASS, 3), Map.of());
            assertEquals(Map.of(GLASS, 5), stock(BIN));
            assertEquals(Map.of(STONE, 7), MaterialCollectionWorld.counts(game.backpack));
            actions(0, 1, BIN);
        }

        void packedRetry() {
            game.chest(BIN, box(new ItemStack(Items.DIRT, 11)));
            game.chest(NEXT);
            carry(new ItemStack(Items.GLASS, 7), new ItemStack(Items.STONE, 6));
            game.fault = new MaterialCollectionWorld.Fault(BIN, false, 0, 0, false);
            var selected = Map.of(GLASS, 5, STONE, 3);
            deposit(new WarehouseModule.RangeDeposit(null, List.of(region(BIN, true, BOX_MIXED),
                    region(NEXT, true, NORMAL)), List.of(), null, true, NORMAL, true, false, selected),
                    TaskModuleState.SUCCEEDED);
            receipt(selected, Map.of(), Map.of());
            assertEquals(Map.of(NEXT, selected), transfer.confirmedByContainer());
            assertTrue(stock(BIN).isEmpty());
            assertEquals(List.of(Map.of(GLASS, 5, STONE, 3, DIRT, 11)), boxes(NEXT));
            assertEquals(Map.of(GLASS, 2, STONE, 3), MaterialCollectionWorld.counts(game.backpack));
            actions(1, 5, BIN, SITE, BIN, NEXT);
        }

        void packedUnknown() {
            game.chest(BIN, box(new ItemStack(Items.DIRT, 11)));
            carry(new ItemStack(Items.GLASS, 7), new ItemStack(Items.STONE, 6));
            game.fault = new MaterialCollectionWorld.Fault(BIN, false, 0, 1, false);
            deposit(request(BOX_MIXED, null), TaskModuleState.FAILED);
            receipt(Map.of(), Map.of(), Map.of(GLASS, 7, STONE, 6));
            assertTrue(game.containers.get(BIN).isEmpty());
            actions(1, 4, BIN, SITE, BIN);
        }

        void noDestination() {
            var selected = Map.of(GLASS, 5);
            carry(new ItemStack(Items.GLASS, 5));
            deposit(new WarehouseModule.RangeDeposit(null, List.of(region(NEXT, true, BOX_PURE)),
                    List.of(), null, true, NORMAL, true, false, selected), TaskModuleState.FAILED);
            receipt(Map.of(), selected, Map.of());
            assertEquals(selected, MaterialCollectionWorld.counts(game.backpack));
            actions(0, 0);
        }

        void missingImplicitDestination() {
            carry(new ItemStack(Items.GLASS, 5), box());
            deposit(new WarehouseModule.RangeDeposit(region(NEXT, true, BOX_PURE)), TaskModuleState.FAILED);
            receipt(Map.of(), Map.of(GLASS, 5), Map.of());
            assertTrue(world.context.workspace().managedItems().isEmpty());
            actions(0, 0);
        }

        void partialProgress() {
            game.chest(BIN, new ItemStack(Items.GLASS, 62));
            fillSlots(BIN, 26);
            game.chest(NEXT);
            carry(new ItemStack(Items.GLASS, 12));
            var request = new WarehouseModule.RangeDeposit(null, List.of(region(BIN, true, NORMAL),
                    region(NEXT, true, BOX_PURE)), List.of(), null, true, NORMAL, true, false, Map.of(GLASS, 8));
            transfer = module(request).depositRange(request);
            var before = transfer.quantities();
            boolean sawPartial = false;
            for (int tick = 0; tick < 400; tick++) {
                var result = transfer.tick();
                if (!ClassificationTransfers.pending(result)) {
                    assertEquals(TaskModuleState.FAILED, result.state());
                    break;
                }
                if (transfer.confirmedTotal() > 0) {
                    receipt(Map.of(GLASS, 2), Map.of(GLASS, 6), Map.of());
                    assertTrue(transfer.failureReason().isEmpty());
                    sawPartial = true;
                }
            }
            assertTrue(sawPartial && transfer.safeToStop());
            assertTrue(transfer.failureReason().orElseThrow().contains("空盒"));
            assertEquals(Map.of(GLASS, 8), before.remaining());
            receipt(Map.of(GLASS, 2), Map.of(GLASS, 6), Map.of());
            assertEquals(64, stock(BIN).get(GLASS));
            assertTrue(stock(NEXT).isEmpty());
            assertEquals(Map.of(GLASS, 10), MaterialCollectionWorld.counts(game.backpack));
            actions(0, 2, BIN, NEXT);
        }

        void managedOnly() {
            carry(new ItemStack(Items.STONE, 8), new ItemStack(Items.DIRT, 3), box());
            var request = new WarehouseModule.RangeDeposit(null, List.of(region(BIN, true, NORMAL)),
                    List.of(), null, true, NORMAL, false, true, Map.of(STONE, 6));
            transfer = module(request).depositRange(request);
            world.context.inventory().recordWithdrawn(world.context.workspace().inventoryAccount(), Map.of(STONE, 4));
            finish(transfer, TaskModuleState.FAILED);
            receipt(Map.of(STONE, 4), Map.of(STONE, 2), Map.of());
            assertEquals(Map.of(STONE, 4), stock(BIN));
            assertEquals(Map.of(STONE, 4, DIRT, 3, MinecraftItemIdentity.key(box()), 1),
                    MaterialCollectionWorld.counts(game.backpack));
            assertTrue(world.context.workspace().managedItems().isEmpty());
            actions(0, 1, BIN);
        }

        void selectedEmpty() {
            carry(box(), box(), new ItemStack(Items.STONE, 4));
            var selected = Map.of(MinecraftItemIdentity.key(box()), 1);
            deposit(request(BOX_PURE, selected), TaskModuleState.SUCCEEDED);
            receipt(selected, Map.of(), Map.of());
            assertEquals(selected, stock(BIN));
            assertEquals(Map.of(STONE, 4, MinecraftItemIdentity.key(box()), 1),
                    MaterialCollectionWorld.counts(game.backpack));
            actions(0, 1, BIN);
        }

        void uncertain() {
            game.chest(NEXT);
            carry(new ItemStack(Items.GLASS, 8));
            game.fault = new MaterialCollectionWorld.Fault(BIN, false, 2, 3, false);
            var result = deposit(new WarehouseModule.RangeDeposit(List.of(region(BIN, true, NORMAL),
                    region(NEXT, true, BOX_PURE))), TaskModuleState.FAILED);
            assertEquals(Map.of(GLASS, 3), result.unconfirmed());
            assertFalse(transfer.rangeFull());
            receipt(Map.of(GLASS, 2), Map.of(GLASS, 3), Map.of(GLASS, 3));
            assertEquals(Map.of(BIN, Map.of(GLASS, 2)), transfer.confirmedByContainer());
            assertEquals(2, game.containers.get(BIN).countItem(Items.GLASS));
            assertTrue(world.context.workspace().warehouse().contents(new ContainerTarget(BIN, "minecraft:barrel")).isEmpty());
            actions(0, 1, BIN);
        }
    }
}
