package dev.stowling.navigation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import dev.stowling.domain.BlockPosition;
import dev.stowling.client.automation.MinecraftPickupSafety;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryStandingPoint;
import dev.stowling.v2.model.CategoryPositionDraft;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

class BaritoneNavigationServiceTest {
    @Test
    void fasterApproachWalksEarlierButLongRunsAndGapJumpsArePreserved() {
        var end = new BlockPos(3, 64, 0);
        var here = new Vec3(1, 64, 0.5);
        var fast = new Vec3(0.28, 0, 0);
        assertTrue(ArrivalWalk.nearEnd(here, fast, end));
        assertFalse(ArrivalWalk.nearEnd(here, new Vec3(0.1, 0, 0), end));
        assertFalse(ArrivalWalk.nearEnd(here, fast, end.east(5)));
        assertTrue(ArrivalWalk.needsRunUp(end.west(2), end));
        assertFalse(ArrivalWalk.needsRunUp(end.west(), end));
        assertTrue(ArrivalWalk.flatStep(end.west(), end, 64, 0.6));
        assertFalse(ArrivalWalk.flatStep(end.west(), end.above(), 64, 0.6));
        assertFalse(ArrivalWalk.flatStep(end.west(2), end, 64, 0.6));
        assertFalse(ArrivalWalk.flatStep(end.west(), end, 63.25, 0.6));
    }

    @Test
    void recoveryPrefersBackThenAnUnusedSideAndNeverMovesBlindly() {
        var origin = new BlockPos(10, 66, 10);
        var back = new BlockPosition(9, 64, 10);
        var side = new BlockPosition(10, 64, 11);
        Set<BlockPosition> safe = Set.of(back, side);
        assertEquals(back, BaritoneNavigationService.selectStep(
                origin, Direction.EAST, false, null, safe::contains).orElseThrow());
        assertEquals(side, BaritoneNavigationService.selectStep(
                origin, Direction.EAST, false, back, safe::contains).orElseThrow());
        assertTrue(BaritoneNavigationService.selectStep(
                origin, Direction.EAST, true, null, safe::contains).isEmpty());
        assertTrue(BaritoneNavigationService.selectStep(
                origin, Direction.EAST, false, null, pos -> false).isEmpty());
    }

    @Test
    void configuredSupportBlockTargetsTheFeetAboveItIncludingNegativeHeights() {
        for (int supportY : List.of(-44, 0, 64)) {
            var point = new CategoryStandingPoint(new CategoryPositionDraft(1, supportY, 0),
                    null, null, false);
            Goal goal = BaritoneNavigationService.interactionGoal(
                    new BlockPosition(0, supportY + 4, 0), point.feetArea(),
                    4.5, 1.62, Set.of()).orElseThrow();

            assertTrue(goal.isInGoal(1, supportY + 1, 0));
            assertFalse(goal.isInGoal(1, supportY, 0));
            assertFalse(goal.isInGoal(1, supportY + 2, 0));
            assertFalse(goal.isInGoal(2, supportY + 1, 0));
        }
    }

    @Test
    void storageLeavesThePickupPointEvenWhenItAlreadyReachesTheCache() {
        BlockPosition chest = new BlockPosition(5, -43, 32);
        var drops = List.of(new AABB(5.3, -44, 34.3, 5.55, -43.75, 34.55));
        Goal goal = BaritoneNavigationService.interactionGoal(chest, null, 4.5, 1.62,
                Set.of(), feet -> MinecraftPickupSafety.safe(new AABB(feet.x() + 0.2,
                        feet.y(), feet.z() + 0.2, feet.x() + 0.8, feet.y() + 1.8,
                        feet.z() + 0.8), drops)).orElseThrow();

        assertFalse(goal.isInGoal(5, -44, 34));
        assertTrue(goal.isInGoal(5, -44, 31));
    }

    @Test
    void configuredStandingAreaCannotFallBackToAnUnsafePickupPoint() {
        assertTrue(BaritoneNavigationService.interactionGoal(new BlockPosition(5, -43, 32),
                new AreaBounds(5, -44, 34, 5, -44, 34), 4.5, 1.62, Set.of(),
                feet -> false).isEmpty());
    }

    @Test
    void standingGoalRequiresTheSpecifiedStepAndExcludesTheSpaceBelowTheChest() {
        Goal goal = BaritoneNavigationService.interactionGoal(new BlockPosition(0, 68, 0),
                new AreaBounds(1, 64, 0, 2, 64, 0), 4.5, 1.62, Set.of()).orElseThrow();

        assertTrue(goal.isInGoal(1, 64, 0));
        assertTrue(goal.isInGoal(2, 64, 0));
        assertFalse(goal.isInGoal(0, 64, 0));
        assertFalse(goal.isInGoal(1, 60, 0));
    }

    @Test
    void standingGoalRejectsAnAreaThatCannotReachTheContainer() {
        assertTrue(BaritoneNavigationService.interactionGoal(new BlockPosition(0, 68, 0),
                new AreaBounds(1, 58, 0, 1, 58, 0), 4.5, 1.62, Set.of()).isEmpty());
    }

    @Test
    void interactionGoalAcceptsReachableStanceOutsideOldRadius() {
        BlockPosition chest = new BlockPosition(5, -43, 32);
        Goal interaction = BaritoneNavigationService.interactionGoal(
                chest, null, 4.5, 1.62, Set.of()).orElseThrow();
        Goal oldNearGoal = BaritoneNavigationService.nearContainerGoal(chest, 2);
        Goal reducedReach = BaritoneNavigationService.interactionGoal(
                chest, null, 1.5, 1.62, Set.of()).orElseThrow();

        assertFalse(oldNearGoal.isInGoal(6, -45, 34));
        assertTrue(interaction.isInGoal(6, -45, 34));
        assertFalse(interaction.isInGoal(6, -51, 34));
        assertFalse(reducedReach.isInGoal(6, -45, 34));
    }

    @Test
    void excludesTheObservedStallButRetainsTheUsableStance() {
        BlockPosition chest = new BlockPosition(5, -43, 32);
        BlockPosition stalled = new BlockPosition(8, -45, 36);
        Goal unfiltered = BaritoneNavigationService.interactionGoal(
                chest, null, 4.5, 1.62, Set.of()).orElseThrow();
        Goal alternative = BaritoneNavigationService.interactionGoal(
                chest, null, 4.5, 1.62, Set.of(stalled)).orElseThrow();

        assertTrue(unfiltered.isInGoal(stalled.x(), stalled.y(), stalled.z()));
        assertFalse(alternative.isInGoal(stalled.x(), stalled.y(), stalled.z()));
        assertTrue(alternative.isInGoal(6, -45, 34));
    }

    @Test
    void strictInteractionGoalExcludesEdgeOnlyAndHalfBlockElevatedStancesWithoutChangingBaseline() {
        BlockPosition floorChest = new BlockPosition(0, 64, 0);
        Goal baselineFloor = BaritoneNavigationService.interactionGoal(
                floorChest, null, 4.5, 1.62, Set.of()).orElseThrow();
        Goal strictFloor = BaritoneNavigationService.strictInteractionGoal(
                floorChest, null, 4.5, 1.62, Set.of(), feet -> true).orElseThrow();

        // Diagonal outer block (4,64,3): center is within 4.5, outer corner is out of reach.
        assertTrue(baselineFloor.isInGoal(4, 64, 3));
        assertFalse(strictFloor.isInGoal(4, 64, 3));
        // Straight block (4,64,0) and inner diagonal (3,64,3): full block is within 4.5.
        assertTrue(strictFloor.isInGoal(4, 64, 0));
        assertTrue(strictFloor.isInGoal(3, 64, 3));

        // High chest (0,68,0): baseline includes (4,64,0) via +0.5 eye height / block center,
        // but outer edge at flat eyeHeight is out of reach.
        BlockPosition highChest = new BlockPosition(0, 68, 0);
        Goal baselineHigh = BaritoneNavigationService.interactionGoal(
                highChest, null, 4.5, 1.62, Set.of()).orElseThrow();
        Goal strictHigh = BaritoneNavigationService.strictInteractionGoal(
                highChest, null, 4.5, 1.62, Set.of(), feet -> true).orElseThrow();
        assertTrue(baselineHigh.isInGoal(4, 64, 0));
        assertFalse(strictHigh.isInGoal(4, 64, 0));
        assertTrue(strictHigh.isInGoal(3, 64, 0));

        // Respects rejected stances and pickup safety predicate.
        Goal filtered = BaritoneNavigationService.strictInteractionGoal(
                highChest, null, 4.5, 1.62, Set.of(new BlockPosition(3, 64, 0)),
                feet -> !feet.equals(new BlockPosition(2, 64, 0))).orElseThrow();
        assertFalse(filtered.isInGoal(3, 64, 0));
        assertFalse(filtered.isInGoal(2, 64, 0));
        assertTrue(filtered.isInGoal(1, 64, 0));
    }

    @Test
    void coordinateRadiusZeroUsesExactBlockGoal() {
        BlockPosition target = new BlockPosition(7, -40, 1);

        Goal goal = BaritoneNavigationService.coordinateGoal(target, 0);

        assertTrue(goal instanceof GoalBlock);
        assertTrue(goal.isInGoal(7, -40, 1));
        assertFalse(goal.isInGoal(8, -40, 1));
        assertFalse(goal.isInGoal(7, -41, 1));
    }

    @Test
    void coordinateRadiusOneUsesActualThreeDimensionalGoalNear() {
        BlockPosition target = new BlockPosition(7, -40, 1);

        Goal goal = BaritoneNavigationService.coordinateGoal(target, 1);

        assertTrue(goal instanceof GoalNear);
        assertTrue(goal.isInGoal(8, -40, 1));
        assertTrue(goal.isInGoal(7, -41, 1));
        assertFalse(goal.isInGoal(8, -39, 1));
        assertFalse(goal.isInGoal(7, -38, 1));
    }

    @Test
    void coordinateRadiusLargerThanOneIsNotExpandedOrTwoBlocks() {
        BlockPosition target = new BlockPosition(7, -40, 1);

        Goal goal = BaritoneNavigationService.coordinateGoal(target, 3);

        assertTrue(goal instanceof GoalNear);
        assertTrue(goal.isInGoal(9, -38, 2));
        assertFalse(goal.isInGoal(9, -38, 3));
        assertFalse(goal.isInGoal(7, -44, 1));
        assertEquals(goal, new GoalNear(
                new net.minecraft.core.BlockPos(7, -40, 1),
                3
        ));
    }

    @Test
    void nearContainerGoalAcceptsVerticalAndRadiusApproaches() {
        BlockPosition target = new BlockPosition(7, -40, 1);
        var goal = BaritoneNavigationService.nearContainerGoal(target, 4);

        assertTrue(goal.isInGoal(8, -40, 1));
        assertTrue(goal.isInGoal(7, -41, 1));
        assertTrue(goal.isInGoal(7, -44, 1));
        assertFalse(goal.isInGoal(20, -40, 1));
    }

    @Test
    void nearGoalStaysInsideInteractionRange() {
        assertEquals(4, BaritoneNavigationService.nearGoalRadius(4, 4.5D));
        assertEquals(4, BaritoneNavigationService.nearGoalRadius(7, 4.5D));
        assertEquals(2, BaritoneNavigationService.nearGoalRadius(2, 4.5D));
        assertEquals(1, BaritoneNavigationService.nearGoalRadius(4, 1.5D));
        assertEquals(4, BaritoneNavigationService.nearGoalRadius(4, 8.0D));
    }
}
