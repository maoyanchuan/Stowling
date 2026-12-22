package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.BIN;
import static dev.stowling.client.automation.MaterialCollectionWorld.SITE;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.FoodConsumptionPort;
import dev.stowling.automation.FoodConsumptionResult;
import dev.stowling.automation.FoodStatus;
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

class AutoEatRangeTest {
    @BeforeAll static void initialize() { MinecraftTestBootstrap.initialize(); }

    @ParameterizedTest
    @ValueSource(strings = {"loose", "packed", "warehouse", "folder", "zone", "unknownReturn"})
    void refillsFromPhysicalStock(String source, @TempDir Path directory) throws Throwable {
        var scenario = new MaterialCollectionWorld.GameFixture().loadClass(Meal.class.getName());
        var run = scenario.getDeclaredMethod("run", String.class, Path.class);
        run.setAccessible(true);
        try {
            run.invoke(null, source, directory);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    static final class Meal implements FoodConsumptionPort {
        static final String BREAD = "minecraft:bread";
        final IndependentClassificationWorld world;
        int bites;

        Meal(Path directory) throws ReflectiveOperationException {
            world = new IndependentClassificationWorld(directory);
        }

        static void run(String source, Path directory) throws ReflectiveOperationException {
            new Meal(directory).refill(source);
        }

        void refill(String source) {
            var game = world.game;
            boolean packed = !source.equals("loose");
            boolean unknownReturn = source.equals("unknownReturn");
            if (unknownReturn) game.fault = new MaterialCollectionWorld.Fault(BIN, false, 0, 1, false);
            var bread = new ItemStack(Items.BREAD, 64);
            var extra = new ItemStack(Items.BREAD, 26);
            if (packed) {
                var box = new ItemStack(Items.SHULKER_BOX);
                box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                        List.of(bread, extra, new ItemStack(Items.CARROT, 3))));
                game.chest(BIN, box);
            } else {
                game.chest(BIN, bread, extra);
            }
            var region = new RegionDefinition(UUID.randomUUID(), "食物区", BIN.x(), BIN.y(), BIN.z(),
                    BIN.x(), BIN.y(), BIN.z(), packed, RegionStorageMode.BOX_MIXED);
            String area = "region:" + region.id();
            var saved = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "粮仓", List.of(area));
            String warehouse = "warehouse:" + saved.id();
            UUID folder = UUID.randomUUID();
            var catalog = CoordinateCatalog.EMPTY.editFolder(folder, "食物")
                    .editWarehouse(saved.id(), saved.name(), saved.members()).move(area, folder).move(warehouse, folder);
            var zone = new CategoryZoneDefinition(UUID.randomUUID(), "分类", List.of(
                    new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(10, 65, 0, 10, 65, 0),
                            new AreaBounds(10, 64, 0, 10, 64, 0), "DIRECT_BLOCK_ID")));
            var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(),
                    List.of(region), List.of(zone)).withCoordinateCatalog(catalog);
            String ref = switch (source) {
                case "folder" -> "folder:" + folder;
                case "warehouse" -> warehouse;
                case "zone" -> "category-zone:" + zone.id();
                default -> area;
            };
            var step = TaskFlowTemplates.scheduledEating(ref, BREAD, 15, 70).getFirst();
            var ports = world.registry;
            var context = new TaskExecutionContext(ports.navigation(), ports.droppedItems(), ports.containerRegions(),
                    ports.containerTransfers(), ports.containerWithdrawals(), ports.containerInspections(),
                    ports.categoryMarkerCache(), this, ports.categoryZones(), Map.of(), Map.of(region.id(), region),
                    Map.of(zone.id(), zone), new TaskRunWorkspace(), ports.inventory(), ports.storageAutomation(),
                    Map.of(saved.id(), saved));
            var meal = ports.create(new TaskAreaSelection(config).resolve(step), context);
            var result = meal.start();
            for (int tick = 0; tick < 200 && ClassificationTransfers.pending(result); tick++) result = meal.tick();
            assertEquals(2, ports.inventory().lockedSlots().size());
            assertEquals(packed ? 1 : 0, game.placements);
            assertEquals(packed ? 1 : 0, game.recoveries);
            assertEquals(packed ? List.of(BIN, SITE, BIN) : List.of(BIN), world.arrivals);
            assertEquals(packed ? List.of(BIN, BIN, SITE, BIN) : List.of(BIN), game.opens);
            var chest = game.containers.get(BIN);
            if (unknownReturn) {
                assertEquals(TaskModuleState.FAILED, result.state());
                assertTrue(result.message().contains("归还原箱数量未确认"), result.message());
                assertEquals(0, bites);
                assertEquals(70, MaterialCollectionWorld.counts(game.backpack).get(BREAD));
                var shell = game.backpack.getItems().stream().filter(MinecraftItemIdentity::isBox).findFirst().orElseThrow();
                assertEquals(Map.of(MinecraftItemIdentity.key(shell), 1), result.unconfirmed());
                return;
            }
            assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
            assertEquals(1, bites);
            assertEquals(Map.of(BREAD, 69), MaterialCollectionWorld.counts(game.backpack));
            assertTrue(context.workspace().managedItems().isEmpty());
            if (packed) {
                assertEquals(1, chest.getItems().stream().filter(s -> !s.isEmpty()).count());
                assertEquals(Map.of(BREAD, 20, "minecraft:carrot", 3),
                        MinecraftDroppedItemObserver.boxContents(chest.getItem(0)));
            } else {
                assertEquals(Map.of(BREAD, 20), MaterialCollectionWorld.counts(chest));
            }
        }

        public FoodStatus observe() { return new FoodStatus(true, 15 + bites, 0); }
        public boolean isFood(String id) { return BREAD.equals(id); }
        public FoodConsumptionResult startEating(String itemId, Set<String> keys) {
            assertEquals(Set.of(BREAD), keys);
            assertEquals(Map.of(BREAD, 70), MaterialCollectionWorld.counts(world.game.backpack));
            assertTrue(world.game.backpack.removeItem(9, 1).is(Items.BREAD));
            bites++;
            return FoodConsumptionResult.succeeded("已进食", Map.of(BREAD, 1));
        }
        public FoodConsumptionResult startEating(String itemId) { throw new AssertionError("补给应先锁定"); }
        public FoodConsumptionResult pollEating() { throw new AssertionError(); }
        public void cancelEating() {}
    }
}
