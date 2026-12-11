package dev.stowling.client.automation;

import dev.stowling.automation.CategoryZoneResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.CraftingRecipeSnapshot.*;
import dev.stowling.automation.StandingRange;
import dev.stowling.automation.WorkstationType;
import dev.stowling.automation.WorldObservation;
import dev.stowling.client.interaction.BaritoneAutomationNavigation;
import dev.stowling.domain.BlockPosition;
import dev.stowling.navigation.NavigationService;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RestockTargetStandingTest {
    private static final String SLAB = "minecraft:stone_slab";
    private static final BlockPosition SUPPORT = new BlockPosition(63435, 199, 63559);
    private static final AreaBounds FEET = new CategoryStandingPoint(
            CategoryPositionDraft.of(SUPPORT), null, null, false).feetArea();
    private static final BlockPosition NEAR = new BlockPosition(63439, 201, 63559);
    private static final BlockPosition FAR = new BlockPosition(63440, 201, 63559);

    private static List<RestockTargets.Candidate> candidates() {
        var policy = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null, false, null,
                "region:" + UUID.randomUUID());
        var doubleChest = new ContainerTarget(FAR, "minecraft:chest", FEET, policy, NEAR);
        var ordinary = new ContainerTarget(new BlockPosition(63441, 201, 63559), "minecraft:chest");
        var external = new ContainerTarget(new BlockPosition(63442, 201, 63559), "minecraft:chest", FEET);
        var claim = CategoryZoneResult.success(Map.of(SLAB, List.of(doubleChest, ordinary)));
        return RestockTargets.shortlist(List.of(claim), new WarehouseStock(), key -> 64,
                ref -> List.of(external));
    }

    @Test void onlyConfiguredStorageCarriesClassificationStandingIntoInspectionAndDelivery() {
        var targets = candidates();
        var world = new CraftRestockRoundTest.World();
        world.targets.add(new RestockWork.Target(UUID.randomUUID(), SLAB, 64, targets));
        world.stations = Set.of(WorkstationType.STONECUTTER);
        String stone = "minecraft:stone";
        world.book(new Recipe(Layout.STONECUTTING, 1, 1, Map.of(0,
                new Slot(Map.of(stone, Optional.empty()))), new Amount(SLAB, 2)));
        world.at(world.sources().getFirst()).put(stone, 27 * 32);
        world.at(world.supplies().getFirst()).put("minecraft:shulker_box", 1);
        var config = new CraftRestockConfig(List.of(), List.of(), null, null, null, null,
                null, null, 1, false, null, null);
        var results = new ArrayList<CraftRestockResult>();
        var round = new CraftRestockRound(UUID.randomUUID(), config, world, results::add);
        for (int tick = 0; tick < 3000 && results.isEmpty(); tick++) round.tick();

        var storage = targets.getFirst().target();
        assertTrue(storage.classificationStanding());
        assertEquals(List.of(FAR, NEAR), storage.entrances());
        assertEquals(200, storage.standingArea().minY());
        var inspected = world.inspections.get(1);
        assertEquals(targets.stream().map(RestockTargets.Candidate::target).toList(), inspected);
        assertFalse(inspected.get(1).classificationStanding());
        assertFalse(inspected.get(2).classificationStanding());
        assertEquals(Map.of(SLAB, 1), results.getFirst().restockedBoxes());
        assertEquals(List.of(Map.of(SLAB, 27 * 64)), world.boxesAt(storage));
    }

    @Test void settledOnChestLidCanStartStocktakeOnlyWhenAnEntranceIsReachable() {
        var storage = candidates().getFirst().target();
        var world = new CraftRestockRoundTest.World();
        for (boolean reachable : List.of(true, false)) {
            var navigation = new BaritoneAutomationNavigation(new StandingPlayer(reachable),
                    () -> new WorldObservation(true, true, "minecraft:overworld", Optional.of(SUPPORT)));
            var visit = new WarehouseVisit(navigation, storage,
                    () -> world.inspect(List.of(storage), reads -> {}));
            assertEquals(reachable ? TaskModuleState.WAITING : TaskModuleState.FAILED,
                    visit.start().state());
            assertEquals(reachable, visit.interactionStarted());
        }
        assertEquals(List.of(List.of(storage)), world.inspections);
    }

    private record StandingPlayer(boolean reachable) implements NavigationService {
        public boolean isWithinStandingRange(AreaBounds area) {
            return StandingRange.settled(area, 63435.5, 199.875, 63559.5, true, 0, 0);
        }
        public boolean isWithinInteractionRange(BlockPosition entrance) {
            return reachable && NEAR.equals(entrance);
        }
        public void navigateTo(BlockPosition target) { throw new AssertionError(); }
        public void navigateToNear(BlockPosition target, int radius) { throw new AssertionError(); }
        public void cancel() {}
        public boolean isNavigatingOrCalculating() { return false; }
    }
}
