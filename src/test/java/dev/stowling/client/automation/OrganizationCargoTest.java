package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.*;
import static dev.stowling.client.automation.MaterialCollectionWorld.counts;
import static dev.stowling.client.automation.MaterialCollectionWorld.SITE;
import static dev.stowling.v2.model.RegionStorageMode.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OrganizationCargoTest {
    private static final StoragePolicy LOOSE = new StoragePolicy(StorageMode.MIXED,
            50, true, null, false, 27, null);
    private static final StoragePolicy BOXES = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);

    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }

    private void run(Path path, String scenario) throws Exception {
        var suite = new MaterialCollectionWorld.GameFixture().loadClass(getClass().getName());
        var method = suite.getDeclaredMethod(scenario, Path.class);
        method.setAccessible(true);
        method.invoke(null, path);
    }

    @Test void carriesAllFourKindsAcrossChests(@TempDir Path path) throws Exception {
        run(path, "mixed");
    }
    @Test void onlyClearsWhenTheNextStackCannotFit(@TempDir Path path) throws Exception {
        run(path, "pressure");
    }
    @Test void returnsOnlyTheUnacceptedAmountToItsSource(@TempDir Path path) throws Exception {
        run(path, "partial");
    }
    @Test void finishesBothDestinationsOnStop(@TempDir Path path) throws Exception {
        run(path, "stop");
    }
    @Test void uncertainOverflowStopsBeforeAnyReturn(@TempDir Path path) throws Exception {
        run(path, "unknown");
    }
    @Test void mergeShellTravelsWithExistingEmptyBox(@TempDir Path path) throws Exception {
        run(path, "merge");
    }
    @Test void clearsLooseOverflowBeforeOpeningAFullRailBox(@TempDir Path path) throws Exception {
        run(path, "refill");
    }

    @Test void sendsOnlyTheExcessHalfBoxAndKeepsTheFullOne(@TempDir Path path) throws Exception {
        run(path, "halfBox");
    }

    @Test void disabledStorageKeepsLooseCargo(@TempDir Path path) throws Exception {
        run(path, "disabled");
    }
    @Test void mixedOverflowBatchesTwoSourcesIntoOneBox(@TempDir Path path) throws Exception {
        run(path, "packedMixed");
    }
    @Test void mixedOverflowReturnsOnlyUnusedLoans(@TempDir Path path) throws Exception {
        run(path, "spareShell");
    }
    @Test void optInWithoutSourceDoesNotUsePersonalShells(@TempDir Path path) throws Exception {
        run(path, "noSupplier");
    }
    @Test void pureOverflowSeparatesItems(@TempDir Path path) throws Exception {
        run(path, "packedPure");
    }
    @Test void defaultDoesNotBorrowAndReturnsEachSource(@TempDir Path path) throws Exception {
        run(path, "noBorrow");
    }
    @Test void savedMembersKeepModesAndExcludeReservedBins(@TempDir Path path) throws Exception {
        run(path, "savedMembers");
    }

    private static ItemStack box(int sticks) {
        var item = new ItemStack(Items.SHULKER_BOX);
        if (sticks > 0) item.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                sticks == 1728 ? Collections.nCopies(27, new ItemStack(Items.STICK, 64))
                        : List.of(new ItemStack(Items.STICK, sticks))));
        return item;
    }

    private static ContainerTarget bin(BlockPosition at, StoragePolicy policy) {
        return new ContainerTarget(at, "minecraft:barrel", null, policy);
    }

    private static IndependentClassificationWorld prepare(Path path) throws Exception {
        var world = new IndependentClassificationWorld(path);
        world.bind(BIN, net.minecraft.world.level.block.Blocks.GLASS.defaultBlockState(), LOOSE);
        world.game.chest(EMPTY);
        world.game.chest(OVERFLOW);
        return world;
    }

    private static TaskModuleResult organize(IndependentClassificationWorld world,
            int stopAfter, ContainerTarget... targets) throws Exception {
        var overflow = ResourceReference.parse(world.point(OVERFLOW));
        var empty = ResourceReference.parse(world.point(EMPTY));
        return organize(world, stopAfter, overflow, empty, false, Set.of(), targets);
    }

    private static TaskModuleResult organize(IndependentClassificationWorld world, int stopAfter,
            ResourceReference overflow, ResourceReference empty, boolean borrow,
            Set<BlockPosition> excluded, ContainerTarget... targets) throws Exception {
        world.configure(false);
        var game = world.game;
        var context = world.context;
        var field = IndependentClassificationWorld.class.getDeclaredField("containers");
        field.setAccessible(true);
        var containers = (MinecraftContainerModule) field.get(world);
        var boxes = IndependentClassificationWorld.class.getDeclaredField("shulkers");
        boxes.setAccessible(true);
        var port = ((MinecraftShulkerOperations) boxes.get(world)).forAccount(context);
        OrganizationModule.Rearrange sort = (target, next) -> new TaskModuleExecutor() {
            public TaskModuleResult start() { return tick(); }
            public TaskModuleResult tick() {
                var slots = game.containers.get(target.position()).getItems();
                var move = next.apply(List.copyOf(slots));
                if (move.isEmpty()) return TaskModuleResult.succeeded("排好");
                var result = move.get().apply(slots);
                for (int i = 0; i < slots.size(); i++) slots.set(i, result.get(i));
                return TaskModuleResult.running("移动一格");
            }
            public void cancel() {}
        };
        var action = new OrganizationModule(context, containers, sort, port,
                target -> MinecraftStorageAutomation.constraints(context.shulkerPolicy(), DIMENSION,
                        target, null, null, Set.of(), Set.of()), List.of(targets),
                List.of(bin(OVERFLOW, LOOSE)), empty == null ? List.of() : List.of(bin(EMPTY, BOXES)),
                overflow, empty, borrow, excluded);
        var result = action.start();
        for (int i = 0; i < 400 && (result.state() == TaskModuleState.RUNNING
                || result.state() == TaskModuleState.WAITING); i++) {
            if (stopAfter > 0 && game.visits.size() >= stopAfter) {
                if (game.visits.size() == stopAfter) assertFalse(action.safeToStop());
                action.requestStop();
            }
            result = action.tick();
        }
        assertTrue(action.safeToStop());
        return result;
    }

    private static List<BlockPosition> visits(MaterialCollectionWorld game) {
        return game.visits.stream().map(MaterialCollectionWorld.Visit::at).toList();
    }

    private static ResourceReference region(IndependentClassificationWorld world, BlockPosition at,
            boolean enabled, RegionStorageMode mode) {
        var region = new RegionDefinition(UUID.randomUUID(), "库位" + at.x(), at.x(), 64, 0, at.x(), 64, 0,
                enabled, mode);
        world.regions.put(region.id(), region);
        return ResourceReference.of(ResourceType.REGION, region.id());
    }

    private static ResourceReference warehouse(IndependentClassificationWorld world, ResourceReference... refs) {
        var saved = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "仓库",
                java.util.Arrays.stream(refs).map(ResourceReference::encode).toList());
        world.warehouses.put(saved.id(), saved);
        return ResourceReference.of(ResourceType.WAREHOUSE, saved.id());
    }

    private static void actions(IndependentClassificationWorld world, int boxes, int opens, BlockPosition... stops) {
        assertEquals(boxes, world.game.placements, world.game.visits::toString);
        assertEquals(boxes, world.game.recoveries);
        assertEquals(opens, world.game.opens.size(), world.game.opens::toString);
        assertEquals(List.of(stops), world.arrivals);
        assertEquals(boxes, Collections.frequency(world.arrivals, SITE));
    }

    private static List<Map<String, Integer>> packed(MaterialCollectionWorld game, BlockPosition at) {
        return game.containers.get(at).getItems().stream().filter(stack -> !stack.isEmpty())
                .map(stack -> {
                    assertTrue(MinecraftItemIdentity.isBox(stack));
                    return MinecraftDroppedItemObserver.boxContents(stack);
                }).toList();
    }

    private static void disabled(Path path) throws Exception { send(path, false, BOX_PURE, true, 2); }
    private static void packedMixed(Path path) throws Exception { send(path, true, BOX_MIXED, true, 1); }
    private static void spareShell(Path path) throws Exception { send(path, true, BOX_MIXED, true, 2); }
    private static void packedPure(Path path) throws Exception { send(path, true, BOX_PURE, true, 2); }
    private static void noBorrow(Path path) throws Exception { send(path, true, BOX_MIXED, false, 2); }
    private static void noSupplier(Path path) throws Exception { send(path, true, BOX_MIXED, true, 0); }

    private static void send(Path path, boolean enabled, RegionStorageMode mode, boolean borrow, int supply)
            throws Exception {
        var world = prepare(path);
        var game = world.game;
        var overflow = region(world, OVERFLOW, enabled, mode);
        var sample = ResourceReference.parse(world.point(LEFT));
        var skipped = ResourceReference.parse(world.point(SECOND));
        var empty = supply == 0 ? null : warehouse(world, sample, skipped, ResourceReference.parse(world.point(BIN)),
                ResourceReference.parse(world.point(EMPTY)));
        game.chest(LEFT, box(0));
        game.chest(SECOND, box(0));
        game.chest(EMPTY, Collections.nCopies(supply, box(0)).toArray(ItemStack[]::new));
        game.backpack.setItem(5, box(0));
        game.chest(BIN, new ItemStack(Items.GLASS, 9));
        game.chest(NEXT, new ItemStack(Items.STONE, 6));
        var result = organize(world, 0, overflow, empty, borrow, Set.of(RIGHT, SECOND),
                bin(BIN, BOXES), bin(NEXT, BOXES));
        assertEquals(Map.of(MinecraftItemIdentity.key(box(0)), 1), counts(game.backpack), game.visits::toString);
        assertTrue(world.context.workspace().managedItems().isEmpty());
        assertTrue(Collections.disjoint(game.opens, List.of(LEFT, RIGHT, SECOND)));
        var both = Map.of("minecraft:glass", 9, "minecraft:stone", 6);
        if (!borrow || empty == null) {
            assertEquals(TaskModuleState.FAILED, result.state(), result.message());
            assertTrue(result.message().contains("空盒"), result::message);
            assertTrue(game.containers.get(OVERFLOW).isEmpty());
            assertEquals(Map.of("minecraft:glass", 9), counts(game.containers.get(BIN)));
            assertEquals(Map.of("minecraft:stone", 6), counts(game.containers.get(NEXT)));
            assertEquals(supply, packed(game, EMPTY).size());
            assertFalse(game.opens.contains(EMPTY));
            actions(world, 0, 5, BIN, NEXT, OVERFLOW, NEXT, BIN);
            return;
        }
        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
        assertTrue(game.containers.get(BIN).isEmpty() && game.containers.get(NEXT).isEmpty());
        if (!enabled) {
            assertEquals(both, counts(game.containers.get(OVERFLOW)));
            assertEquals(2, packed(game, EMPTY).size());
            actions(world, 0, 3, BIN, NEXT, OVERFLOW);
        } else if (mode == BOX_MIXED) {
            assertEquals(List.of(both), packed(game, OVERFLOW));
            assertEquals(supply - 1, packed(game, EMPTY).size());
            if (supply == 1) actions(world, 1, 7, BIN, NEXT, OVERFLOW, EMPTY, SITE, OVERFLOW);
            else actions(world, 1, 8, BIN, NEXT, OVERFLOW, EMPTY, SITE, OVERFLOW, EMPTY);
        } else {
            assertEquals(Set.of(Map.of("minecraft:glass", 9), Map.of("minecraft:stone", 6)),
                    Set.copyOf(packed(game, OVERFLOW)));
            assertTrue(game.containers.get(EMPTY).isEmpty());
            actions(world, 2, 9, BIN, NEXT, OVERFLOW, EMPTY, SITE, OVERFLOW, SITE, OVERFLOW);
        }
    }

    private static void savedMembers(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        var overflow = warehouse(world, ResourceReference.parse(world.point(LEFT)),
                ResourceReference.parse(world.point(SECOND)), ResourceReference.parse(world.point(BIN)),
                ResourceReference.parse(world.point(EMPTY)), region(world, NEXT, true, NORMAL),
                region(world, PARTIAL, true, BOX_PURE), region(world, OVERFLOW, true, BOX_MIXED));
        var empty = ResourceReference.parse(world.point(EMPTY));
        game.chest(SECOND);
        game.chest(BIN, new ItemStack(Items.STICK, 8));
        game.chest(NEXT, new ItemStack(Items.STICK, 63));
        game.chest(PARTIAL, box(1728));
        var half = game.containers.get(PARTIAL).getItem(0);
        var stacks = new java.util.ArrayList<>(Collections.nCopies(26, new ItemStack(Items.STICK, 64)));
        stacks.add(new ItemStack(Items.STICK, 62));
        half.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(stacks));
        for (var at : List.of(NEXT, PARTIAL)) {
            for (int i = 1; i < 27; i++) game.containers.get(at).setItem(i, new ItemStack(Items.DIRT, 64));
        }
        var mixed = box(0);
        mixed.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(Items.GLASS, 4))));
        game.chest(OVERFLOW, mixed);
        var result = organize(world, 0, overflow, empty, false, Set.of(RIGHT, SECOND), bin(BIN, BOXES));
        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
        assertEquals(64, counts(game.containers.get(NEXT)).get("minecraft:stick"));
        assertEquals(1, counts(game.containers.get(PARTIAL)).get(MinecraftItemIdentity.key(box(1728))));
        assertEquals(List.of(Map.of("minecraft:stick", 5, "minecraft:glass", 4)), packed(game, OVERFLOW));
        assertTrue(game.backpack.isEmpty());
        assertTrue(Collections.disjoint(game.opens, List.of(LEFT, RIGHT, SECOND, EMPTY)));
        assertEquals(1, Collections.frequency(game.opens, BIN));
        actions(world, 2, 10, BIN, NEXT, PARTIAL, SITE, PARTIAL, OVERFLOW, SITE, OVERFLOW);
    }

    private static void mixed(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        game.backpack.setItem(0, new ItemStack(Items.GOLDEN_CARROT, 40));
        game.backpack.setItem(1, box(0));
        game.backpack.setItem(9, new ItemStack(Items.STICK, 5));
        var personal = counts(game.backpack);
        var manager = world.registry.inventory();
        manager.observe();
        manager.setLocked(manager.view(false, true, Map.of()).revision(), 0, true);
        game.chest(BIN, box(15));
        game.chest(NEXT, box(1728));
        game.chest(PARTIAL, box(0));
        game.chest(SECOND, new ItemStack(Items.STICK, 22));
        var result = organize(world, 0, bin(BIN, LOOSE), bin(NEXT, LOOSE),
                bin(PARTIAL, BOXES), bin(SECOND, BOXES));
        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
        assertEquals(List.of(BIN, NEXT, PARTIAL, SECOND, EMPTY, OVERFLOW), visits(game));
        assertEquals(personal, counts(game.backpack));
        assertEquals(Set.of(0), manager.lockedSlots());
        assertEquals(Map.of("minecraft:shulker_box", 1), counts(game.containers.get(EMPTY)));
        assertEquals(Map.of(MinecraftItemIdentity.key(box(15)), 1,
                MinecraftItemIdentity.key(box(1728)), 1, "minecraft:stick", 22),
                counts(game.containers.get(OVERFLOW)));
        actions(world, 0, 6, BIN, NEXT, PARTIAL, SECOND, EMPTY, OVERFLOW);
    }

    private static void pressure(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        for (int i = 9; i < 35; i++) game.backpack.setItem(i, new ItemStack(Items.DIRT, 64));
        game.chest(BIN, new ItemStack(Items.STICK, 10));
        game.chest(NEXT, new ItemStack(Items.STICK, 40));
        game.chest(SECOND, new ItemStack(Items.GLASS, 20));
        var result = organize(world, 0, bin(BIN, BOXES), bin(NEXT, BOXES), bin(SECOND, BOXES));
        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
        assertEquals(List.of(BIN, NEXT, OVERFLOW, SECOND, OVERFLOW), visits(game));
        assertEquals(Map.of("minecraft:stick", 50), game.visits.get(2).offered());
        assertEquals(Map.of("minecraft:dirt", 26 * 64), counts(game.backpack));
    }

    private static void partial(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        game.chest(BIN, new ItemStack(Items.STICK, 14));
        game.chest(NEXT, new ItemStack(Items.STICK, 20));
        var dest = game.containers.get(OVERFLOW);
        for (int i = 0; i < 26; i++) dest.setItem(i, box(0));
        dest.setItem(26, new ItemStack(Items.STICK, 42));
        var result = organize(world, 0, bin(BIN, BOXES), bin(NEXT, BOXES));
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals(List.of(BIN, NEXT, OVERFLOW, NEXT), visits(game));
        assertTrue(game.containers.get(BIN).isEmpty());
        assertEquals(Map.of("minecraft:stick", 12), counts(game.containers.get(NEXT)));
        assertTrue(game.backpack.isEmpty());
    }

    private static void stop(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        game.chest(BIN, box(20));
        game.chest(NEXT, box(0));
        game.chest(SECOND, box(10));
        var result = organize(world, 2, bin(BIN, LOOSE), bin(NEXT, LOOSE), bin(SECOND, LOOSE));
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals(List.of(BIN, NEXT, EMPTY, OVERFLOW), visits(game));
        assertTrue(game.backpack.isEmpty());
        assertTrue(ItemStack.matches(box(10), game.containers.get(SECOND).getItem(0)));
    }

    private static void unknown(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        game.chest(BIN, box(15));
        game.chest(NEXT, box(15));
        game.fault = new MaterialCollectionWorld.Fault(OVERFLOW, false, 1, 1, false);
        var result = organize(world, 0, bin(BIN, LOOSE), bin(NEXT, LOOSE));
        assertEquals(Map.of(MinecraftItemIdentity.key(box(15)), 1), result.unconfirmed());
        assertEquals(List.of(BIN, NEXT, OVERFLOW), visits(game));
    }

    private static void merge(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        game.chest(BIN, box(15), box(37));
        game.chest(NEXT, box(0));
        var result = organize(world, 0, bin(BIN, BOXES), bin(NEXT, BOXES));
        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
        assertTrue(ItemStack.matches(box(52), game.containers.get(BIN).getItem(0)));
        assertEquals(List.of(NEXT, EMPTY), visits(game).subList(game.visits.size() - 2, game.visits.size()));
        assertEquals(Map.of("minecraft:shulker_box", 2), game.visits.getLast().offered());
    }

    private static void refill(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        game.chest(BIN, new ItemStack(Items.GLASS, 20));
        var railBox = new ItemStack(Items.SHULKER_BOX);
        railBox.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                Collections.nCopies(27, new ItemStack(Items.RAIL, 64))));
        game.chest(NEXT, railBox);
        var policy = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null, true);
        var result = organize(world, 0, bin(BIN, BOXES), bin(NEXT, policy));
        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
        assertEquals(List.of(BIN, OVERFLOW, NEXT, MaterialCollectionWorld.SITE, NEXT, EMPTY),
                visits(game));
        assertEquals(Map.of("minecraft:rail", 1728), counts(game.containers.get(NEXT)));
        assertTrue(game.backpack.isEmpty());
    }

    private static void halfBox(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        game.chest(BIN, box(15), box(1728));
        game.chest(NEXT, box(10));
        var policy = new StoragePolicy(StorageMode.MIXED, 50, true, null, false, 26, null);
        var result = organize(world, 0, bin(BIN, policy), bin(NEXT, LOOSE));
        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
        assertEquals(List.of(BIN, NEXT, OVERFLOW), visits(game));
        assertEquals(Map.of(MinecraftItemIdentity.key(box(1728)), 1), counts(game.containers.get(BIN)));
        assertEquals(Map.of(MinecraftItemIdentity.key(box(15)), 1, MinecraftItemIdentity.key(box(10)), 1),
                counts(game.containers.get(OVERFLOW)));
    }
}
