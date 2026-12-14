package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.*;
import static dev.stowling.client.automation.MaterialCollectionWorld.counts;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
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
        world.configure(false);
        world.game.chest(EMPTY);
        world.game.chest(OVERFLOW);
        return world;
    }

    private static TaskModuleResult organize(IndependentClassificationWorld world,
            int stopAfter, ContainerTarget... targets) throws Exception {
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
                List.of(bin(OVERFLOW, LOOSE)), List.of(bin(EMPTY, BOXES)));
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

    private static void mixed(Path path) throws Exception {
        var world = prepare(path);
        var game = world.game;
        game.backpack.setItem(0, new ItemStack(Items.GOLDEN_CARROT, 40));
        game.backpack.setItem(1, box(0));
        game.backpack.setItem(9, new ItemStack(Items.STICK, 5));
        var personal = counts(game.backpack);
        var manager = world.context.inventory();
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
