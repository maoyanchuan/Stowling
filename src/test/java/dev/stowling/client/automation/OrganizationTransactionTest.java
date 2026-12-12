package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OrganizationTransactionTest {
    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }

    @Test void realVisitsReturnEmptyShellAndRefillLooseStacks(@TempDir Path path) throws Exception {
        run(path, "REFILL");
    }

    @Test void realVisitsMergeTwoPartialBoxesWithoutLosingMaterial(@TempDir Path path) throws Exception {
        run(path, "MERGE");
    }

    @Test void overflowFailureReturnsBorrowedBox(@TempDir Path path) throws Exception {
        run(path, "OVERFLOW_BOX");
    }

    @Test void stopDuringRefillFinishesOnlyTheCurrentBox(@TempDir Path path) throws Exception {
        run(path, "STOP");
    }

    @Test void fullBackpackStillSortsAndNeverBorrows(@TempDir Path path) throws Exception {
        run(path, "FULL");
    }

    @Test void consecutiveOverflowBoxesUseConfirmedCapacity(@TempDir Path path) throws Exception {
        run(path, "TWO");
    }

    private void run(Path path, String scenario) throws Exception {
        // Reuse the physical inventory and shulker adapters in the local game fixture.
        var suite = new MaterialCollectionWorld.GameFixture().loadClass(getClass().getName());
        var method = suite.getDeclaredMethod("scenario", Path.class, String.class);
        method.setAccessible(true);
        method.invoke(null, path, scenario);
    }

    private static ItemStack box(int count) {
        var item = new ItemStack(Items.SHULKER_BOX);
        item.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                List.of(new ItemStack(Items.STICK, count))));
        return item;
    }

    private static void scenario(Path path, String kind) throws Exception {
        var world = new IndependentClassificationWorld(path);
        var game = world.game;
        boolean stop = kind.equals("STOP");
        boolean full = kind.equals("FULL");
        boolean refill = kind.equals("REFILL") || stop || full;
        boolean two = kind.equals("TWO");
        boolean overflow = kind.equals("OVERFLOW_BOX") || two;
        var policy = new StoragePolicy(StorageMode.MIXED, 50, true, null, refill,
                overflow ? 27 : 16, null, false);
        world.bind(BIN, net.minecraft.world.level.block.Blocks.GLASS.defaultBlockState(), policy);
        world.configure(false);
        var context = world.context;
        var source = new ContainerTarget(BIN, "minecraft:barrel", null, policy);
        var dest = new ContainerTarget(EMPTY, "minecraft:barrel");
        game.chest(EMPTY);
        if (full) {
            for (int i = 0; i < game.backpack.getContainerSize(); i++) {
                game.backpack.setItem(i, new ItemStack(Items.GLASS, 64));
            }
        }
        if (two) {
            var other = new ItemStack(Items.SHULKER_BOX);
            other.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                    List.of(new ItemStack(Items.GLASS, 12))));
            game.chest(BIN, box(15), other);
        } else if (kind.equals("MERGE") || stop) game.chest(BIN, box(15), box(37));
        else game.chest(BIN, box(15));
        var slots = game.containers.get(BIN).getItems();
        var job = OrganizationPlan.jobs(slots, policy, 27).getFirst();
        assertEquals(refill ? "REFILL" : overflow ? "OVERFLOW_BOX" : kind, job.kind().name());
        var field = IndependentClassificationWorld.class.getDeclaredField("containers");
        field.setAccessible(true);
        var containers = (MinecraftContainerModule) field.get(world);
        var shulkers = IndependentClassificationWorld.class.getDeclaredField("shulkers");
        shulkers.setAccessible(true);
        var port = ((MinecraftShulkerOperations) shulkers.get(world)).forAccount(context);
        OrganizationModule.Rearrange sort = (target, next) -> new TaskModuleExecutor() {
            public TaskModuleResult start() { return tick(); }
            public TaskModuleResult tick() {
                assertEquals(source, target);
                var choice = next.apply(List.copyOf(slots));
                if (choice.isEmpty()) return TaskModuleResult.succeeded("排好");
                var result = choice.get().apply(slots);
                for (int i = 0; i < slots.size(); i++) slots.set(i, result.get(i));
                return TaskModuleResult.running("移动一格");
            }
            public void cancel() {}
        };
        var site = MinecraftStorageAutomation.constraints(context.shulkerPolicy(), DIMENSION, source,
                null, null, Set.of(), Set.of());
        var action = new OrganizationModule(context, containers, sort, port, target -> site,
                List.of(source, source), overflow ? List.of(dest) : List.of(),
                overflow ? List.of() : List.of(dest));
        var result = action.start();
        for (int i = 0; i < 150 && (result.state() == TaskModuleState.RUNNING
                || result.state() == TaskModuleState.WAITING); i++) {
            if (overflow && !two && !game.backpack.isEmpty()) world.blocked.add(EMPTY);
            if (stop && game.containers.containsKey(MaterialCollectionWorld.SITE)) action.requestStop();
            result = action.tick();
        }
        assertEquals(overflow && !two || stop || full ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED,
                result.state(), result.message());
        if (full) {
            assertTrue(game.visits.isEmpty());
            assertTrue(ItemStack.matches(box(15), slots.get(16)));
            assertTrue(game.backpack.getItems().stream().allMatch(s -> s.is(Items.GLASS) && s.getCount() == 64));
            return;
        }
        assertTrue(game.backpack.isEmpty());
        assertFalse(game.containers.containsKey(MaterialCollectionWorld.SITE));
        if (two) {
            assertTrue(game.containers.get(BIN).isEmpty());
            assertEquals(2, MaterialCollectionWorld.counts(game.containers.get(EMPTY)).size());
            assertEquals(1, game.reads.stream().filter(EMPTY::equals).count());
            return;
        }
        assertEquals(overflow ? 0 : 1, MaterialCollectionWorld.counts(game.containers.get(EMPTY))
                .values().stream().mapToInt(Integer::intValue).sum());
        var remaining = slots.stream().filter(s -> !s.isEmpty()).toList();
        if (stop) {
            assertEquals(2, remaining.size());
            assertTrue(remaining.stream().anyMatch(s -> ItemStack.matches(box(37), s)));
            assertTrue(remaining.stream().anyMatch(s -> ItemStack.matches(new ItemStack(Items.STICK, 15), s)));
            return;
        }
        assertEquals(1, remaining.size());
        if (refill) assertTrue(ItemStack.matches(new ItemStack(Items.STICK, 15), remaining.getFirst()));
        else assertTrue(ItemStack.matches(box(overflow ? 15 : 52), remaining.getFirst()));
    }
}
