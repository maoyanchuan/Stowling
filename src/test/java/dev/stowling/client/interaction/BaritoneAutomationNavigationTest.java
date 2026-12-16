package dev.stowling.client.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.WorldObservation;
import dev.stowling.domain.BlockPosition;
import dev.stowling.navigation.NavigationService;
import dev.stowling.navigation.NavigationService.Motion;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryStandingPoint;
import dev.stowling.v2.model.CategoryPositionDraft;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class BaritoneAutomationNavigationTest {
    @Test
    void passingThroughReachInTheAirNeverHandsOffTheBox() {
        var service = new RecordingNavigationService();
        var target = new BlockPosition(63426, 184, 63509);
        var player = new AtomicReference<>(new BlockPosition(63420, 184, 63510));
        var navigation = navigationAt(service, player);
        var approach = ContainerApproach.explicit(navigation,
                new ContainerTarget(target, "minecraft:shulker_box"), false);
        assertEquals(NavigationStatus.NAVIGATING, approach.tick());
        service.navigating = true;
        service.motion = Motion.AIRBORNE;
        service.withinInteractionRange = true;
        assertEquals(NavigationStatus.NAVIGATING, approach.tick());
        assertEquals(0, service.cancellations);
        service.navigating = false;
        service.motion = Motion.MOVING;
        assertEquals(NavigationStatus.NAVIGATING, approach.tick());
        service.withinInteractionRange = false;
        assertEquals(NavigationStatus.NAVIGATING, approach.tick());
        assertEquals(1, service.cancellations);
        assertEquals(1, service.tightInteractionCalls);
        service.motion = Motion.STOPPED;
        assertEquals(NavigationStatus.NAVIGATING, approach.tick());
        assertEquals(2, service.tightInteractionCalls);
        service.withinInteractionRange = true;
        assertEquals(NavigationStatus.ARRIVED, approach.tick());
        assertEquals(target, approach.reached());
    }

    @Test
    void slidingAtTheStartWaitsWithoutExcludingTheOnlyStandingSpot() {
        var service = new RecordingNavigationService();
        var target = new BlockPosition(3, 64, 0);
        var feet = new BlockPosition(0, 64, 0);
        var area = new AreaBounds(0, 64, 0, 0, 64, 0);
        var player = new AtomicReference<>(feet);
        var navigation = navigationAt(service, player);
        service.withinInteractionRange = true;
        service.motion = Motion.MOVING;
        assertEquals(NavigationStatus.NAVIGATING, navigation.startInteraction(target, area));
        assertEquals(0, service.interactionCalls);
        player.set(new BlockPosition(1, 64, 0));
        service.motion = Motion.STOPPED;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        assertEquals(1, service.interactionCalls);
        assertEquals(area, service.standingArea);
        player.set(feet);
        assertEquals(NavigationStatus.ARRIVED, navigation.status(target));
    }

    @Test
    void coordinateLandingCorrectsOvershootAndCancellationStopsCorrection() {
        var service = new RecordingNavigationService();
        var target = new BlockPosition(3, 64, 0);
        var player = new AtomicReference<>(target);
        var navigation = navigationAt(service, player);
        navigation.startWithinRadius(target, 1);
        service.motion = Motion.AIRBORNE;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        service.coordinateTarget = null;
        player.set(new BlockPosition(5, 64, 0));
        service.motion = Motion.STOPPED;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        assertEquals(target, service.coordinateTarget);
        assertEquals(1, service.coordinateRadius);
        player.set(target);
        service.motion = Motion.MOVING;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        navigation.cancel();
        service.motion = Motion.STOPPED;
        assertEquals(NavigationStatus.FAILED, navigation.status(target));
    }

    @Test
    void repeatedOvershootAndEndlessSlidingAreBounded() {
        var service = new RecordingNavigationService();
        var target = new BlockPosition(3, 64, 0);
        var navigation = navigationAt(service, new AtomicReference<>(target));
        navigation.start(target);
        service.motion = Motion.MOVING;
        var status = NavigationStatus.NAVIGATING;
        for (int i = 0; i < 60 && status == NavigationStatus.NAVIGATING; i++) {
            status = navigation.status(target);
        }
        assertEquals(NavigationStatus.FAILED, status);
        service.withinInteractionRange = false;
        navigation.startInteraction(target, null);
        for (int i = 0; i < 3; i++) {
            service.motion = Motion.MOVING;
            service.withinInteractionRange = true;
            assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
            service.motion = Motion.STOPPED;
            service.withinInteractionRange = false;
            status = navigation.status(target);
        }
        assertEquals(NavigationStatus.FAILED, status);
        assertEquals(3, service.tightInteractionCalls);
    }

    @Test
    void recoveryRestartsGetStartupGraceAndExhaustionStopsWithoutAnotherNearRetry() {
        var service = new RecordingNavigationService();
        var player = new AtomicReference<>(new BlockPosition(0, 64, 0));
        var navigation = navigationAt(service, player);
        var target = new BlockPosition(10, 64, 0);
        navigation.startNear(target, 2);
        service.navigating = true;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        service.navigating = false;
        service.update = NavigationService.RouteUpdate.RESTARTED;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        service.update = NavigationService.RouteUpdate.UNCHANGED;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        service.update = NavigationService.RouteUpdate.FAILED;
        assertEquals(NavigationStatus.FAILED, navigation.status(target));
        assertEquals(1, service.nearCalls);
        assertEquals(1, service.cancellations);

        navigation.start(target);
        player.set(target);
        assertEquals(NavigationStatus.ARRIVED, navigation.status(target));
    }

    @Test
    void arrivalDiagnosticsExplainWhetherTheExistingPathWasCancelledWithoutChangingBehavior() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.withinInteractionRange = true;
        service.navigating = true;
        var navigation = navigationAt(service,
                new AtomicReference<>(new BlockPosition(5, -45, 34)));
        var log = new dev.stowling.v2.runtime.TaskDiagnosticLog();
        var result = dev.stowling.v2.runtime.TaskTrace.within(log, java.util.UUID.randomUUID(),
                "TASK", "1", "PICKUP", () -> navigation.startInteraction(
                        new BlockPosition(5, -43, 32), null, false));

        assertEquals(NavigationStatus.ARRIVED, result);
        assertEquals(0, service.cancellations);
        var events = log.read(0, 10).events();
        assertEquals(true, events.stream().anyMatch(event ->
                event.operation().equals("navigation.interaction")
                        && event.details().contains("action=arrive")
                        && event.details().contains("avoidPickups=false")));
        assertEquals(true, events.stream().anyMatch(event ->
                event.operation().equals("navigation.arrive")
                        && event.details().contains("cancelIssued=false")));
    }

    @Test
    void supportBlockConfigurationArrivesOnlyAboveTheBlockAndWithinContainerReach() {
        var point = new CategoryStandingPoint(new CategoryPositionDraft(1, 64, 0),
                null, null, false);
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        service.withinInteractionRange = true;
        AtomicReference<BlockPosition> player = new AtomicReference<>(new BlockPosition(1, 64, 0));
        BaritoneAutomationNavigation navigation = navigationAt(service, player);
        BlockPosition chest = new BlockPosition(0, 68, 0);

        assertEquals(NavigationStatus.NAVIGATING,
                navigation.startInteraction(chest, point.feetArea()));
        assertEquals(new AreaBounds(1, 65, 0, 1, 65, 0), service.standingArea);
        player.set(new BlockPosition(1, 65, 0));
        service.withinInteractionRange = false;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(chest));
        service.withinInteractionRange = true;
        assertEquals(NavigationStatus.ARRIVED, navigation.status(chest));
        assertEquals(new BlockPosition(1, 64, 0), point.position().blockPosition());
    }

    @Test
    void configuredStandingAreaRequiresBothCorrectFeetPositionAndRealReach() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        service.withinInteractionRange = true;
        AtomicReference<BlockPosition> player = new AtomicReference<>(new BlockPosition(0, 64, 0));
        BaritoneAutomationNavigation navigation = navigationAt(service, player);
        BlockPosition chest = new BlockPosition(0, 68, 0);
        AreaBounds area = new AreaBounds(1, 64, 0, 2, 64, 0);

        navigation.startInteraction(chest, area);
        assertEquals(area, service.standingArea);
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(chest, 4));
        player.set(new BlockPosition(1, 64, 0));
        service.withinInteractionRange = false;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(chest, 4));
        service.withinInteractionRange = true;
        assertEquals(NavigationStatus.ARRIVED, navigation.status(chest, 4));
        assertEquals(0, service.nearCalls);
    }

    @Test
    void standingAreaIsRetainedWhenNavigationRetries() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        BaritoneAutomationNavigation navigation = navigationAt(service,
                new AtomicReference<>(new BlockPosition(0, 64, 0)));
        BlockPosition chest = new BlockPosition(0, 68, 0);
        AreaBounds area = new AreaBounds(1, 64, 0, 2, 64, 0);
        navigation.startInteraction(chest, area);
        navigation.status(chest, 4);
        service.navigating = false;
        navigation.status(chest, 4);
        for (int tick = 0; tick < 20; tick++) {
            navigation.status(chest, 4);
        }

        assertEquals(2, service.interactionCalls);
        assertEquals(area, service.standingArea);
        assertEquals(0, service.nearCalls);
    }

    @Test
    void interactionWithoutStandingAreaDoesNotUseRadiusGoal() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        BaritoneAutomationNavigation navigation = navigationAt(service,
                new AtomicReference<>(new BlockPosition(6, -45, 34)));
        BlockPosition chest = new BlockPosition(5, -43, 32);

        assertEquals(NavigationStatus.NAVIGATING, navigation.startInteraction(chest, null));
        assertEquals(1, service.tightInteractionCalls);
        assertEquals(0, service.nearCalls);
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(chest));
        service.withinInteractionRange = true;
        assertEquals(NavigationStatus.ARRIVED, navigation.status(chest));
    }

    @Test
    void containerAlreadyInReachDoesNotSubmitAPath() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.withinInteractionRange = true;
        BaritoneAutomationNavigation navigation = navigationAt(service,
                new AtomicReference<>(new BlockPosition(6, -45, 34)));

        assertEquals(NavigationStatus.ARRIVED,
                navigation.startInteraction(new BlockPosition(5, -43, 32), null));
        assertEquals(0, service.interactionCalls);
        assertEquals(0, service.tightInteractionCalls);
    }

    @Test
    void retriesExcludeRejectedFeetAndDoNotCarryThemToTheNextContainer() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        BlockPosition start = new BlockPosition(8, -45, 36);
        BlockPosition stalled = new BlockPosition(8, -45, 35);
        AtomicReference<BlockPosition> player = new AtomicReference<>(start);
        BaritoneAutomationNavigation navigation = navigationAt(service, player);
        BlockPosition chest = new BlockPosition(5, -43, 32);
        service.feet = start;

        assertEquals(NavigationStatus.NAVIGATING, navigation.startInteraction(chest, null));
        assertEquals(Set.of(start), service.rejectedStances);
        navigation.status(chest);
        player.set(stalled);
        service.feet = stalled;
        service.navigating = false;
        navigation.status(chest);
        for (int tick = 0; tick < 20; tick++) {
            navigation.status(chest);
        }

        assertEquals(1, service.tightInteractionCalls);
        assertEquals(1, service.interactionCalls);
        assertEquals(Set.of(start, stalled), service.rejectedStances);
        navigation.startInteraction(new BlockPosition(6, -43, 32), null);
        assertEquals(Set.of(stalled), service.rejectedStances);
    }

    @Test
    void startNearUsesNearNavigationWithoutExactGoal() {
        RecordingNavigationService service = new RecordingNavigationService();
        BaritoneAutomationNavigation navigation = new BaritoneAutomationNavigation(
                service,
                WorldObservation::disconnected
        );
        BlockPosition target = new BlockPosition(7, -40, 1);

        NavigationStatus status = navigation.startNear(target, 2);

        assertEquals(NavigationStatus.NAVIGATING, status);
        assertEquals(target, service.nearTarget);
        assertEquals(2, service.nearRadius);
        assertEquals(1, service.nearCalls);
        assertNull(service.exactTarget);
        assertNull(service.coordinateTarget);
    }

    @Test
    void arrivesImmediatelyWhenTheTargetIsWithinInteractionRange() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.withinInteractionRange = true;
        BaritoneAutomationNavigation navigation = navigationAt(
                service,
                new AtomicReference<>(new BlockPosition(100, 64, 100))
        );
        BlockPosition target = new BlockPosition(7, 67, 1);

        assertEquals(NavigationStatus.NAVIGATING, navigation.startNear(target, 4));
        NavigationStatus status = navigation.status(target, 4);

        assertEquals(NavigationStatus.ARRIVED, status);
        assertEquals(1, service.interactionChecks);
        assertEquals(1, service.cancellations);
        assertEquals(target, service.nearTarget);
        assertEquals(4, service.nearRadius);
        assertNull(service.exactTarget);
        assertNull(service.coordinateTarget);
    }

    @Test
    void exactNavigationDoesNotStopAtBlockInteractionRange() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.withinInteractionRange = true;
        service.navigating = true;
        BaritoneAutomationNavigation navigation = navigationAt(
                service,
                new AtomicReference<>(new BlockPosition(7, 64, 5))
        );
        BlockPosition target = new BlockPosition(7, 64, 1);

        assertEquals(NavigationStatus.NAVIGATING, navigation.start(target));
        NavigationStatus status = navigation.status(target, 1);

        assertEquals(NavigationStatus.NAVIGATING, status);
        assertEquals(target, service.exactTarget);
        assertEquals(0, service.interactionChecks);
        assertEquals(0, service.cancellations);
        assertNull(service.nearTarget);
        assertNull(service.coordinateTarget);
    }

    @Test
    void exactNavigationWaitsForTheSameBlockByDefault() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        AtomicReference<BlockPosition> player =
                new AtomicReference<>(new BlockPosition(8, 64, 1));
        BaritoneAutomationNavigation navigation = navigationAt(service, player);
        BlockPosition target = new BlockPosition(7, 64, 1);

        assertEquals(NavigationStatus.NAVIGATING, navigation.start(target));
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        player.set(new BlockPosition(9, 64, 1));
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        assertEquals(0, service.cancellations);
        player.set(target);
        assertEquals(NavigationStatus.ARRIVED, navigation.status(target));
        assertEquals(1, service.cancellations);
    }

    @Test
    void startWithinRadiusUsesTheCoordinateEntryInsteadOfContainerNear() {
        RecordingNavigationService service = new RecordingNavigationService();
        BaritoneAutomationNavigation navigation = navigationAt(
                service,
                new AtomicReference<>(new BlockPosition(100, 64, 100))
        );
        BlockPosition target = new BlockPosition(7, 64, 1);

        NavigationStatus status = navigation.startWithinRadius(target, 2);

        assertEquals(NavigationStatus.NAVIGATING, status);
        assertEquals(target, service.coordinateTarget);
        assertEquals(2, service.coordinateRadius);
        assertNull(service.exactTarget);
        assertNull(service.nearTarget);
    }

    @Test
    void coordinateRadiusZeroIgnoresBlockInteractionRange() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        service.withinInteractionRange = true;
        AtomicReference<BlockPosition> player =
                new AtomicReference<>(new BlockPosition(8, 64, 1));
        BaritoneAutomationNavigation navigation = navigationAt(service, player);
        BlockPosition target = new BlockPosition(7, 64, 1);

        navigation.startWithinRadius(target, 0);
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        assertEquals(0, service.interactionChecks);
        player.set(target);
        assertEquals(NavigationStatus.ARRIVED, navigation.status(target));
        assertEquals(1, service.cancellations);
    }

    @Test
    void coordinateRadiusOneUsesThreeDimensionalDistance() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        service.withinInteractionRange = true;
        AtomicReference<BlockPosition> player =
                new AtomicReference<>(new BlockPosition(8, 65, 1));
        BaritoneAutomationNavigation navigation = navigationAt(service, player);
        BlockPosition target = new BlockPosition(7, 64, 1);

        navigation.startWithinRadius(target, 1);
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        player.set(new BlockPosition(7, 66, 1));
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        player.set(new BlockPosition(8, 64, 1));
        assertEquals(NavigationStatus.ARRIVED, navigation.status(target));
    }

    @Test
    void statusWithoutExplicitRadiusUsesTheStartedCoordinateRadius() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        BaritoneAutomationNavigation navigation = navigationAt(
                service,
                new AtomicReference<>(new BlockPosition(9, 64, 1))
        );
        BlockPosition target = new BlockPosition(7, 64, 1);

        navigation.startWithinRadius(target, 2);
        NavigationStatus status = navigation.status(target);

        assertEquals(NavigationStatus.ARRIVED, status);
        assertEquals(1, service.cancellations);
    }

    @Test
    void coordinatePathLostOutsideRadiusFailsInsteadOfArriving() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        BaritoneAutomationNavigation navigation = navigationAt(
                service,
                new AtomicReference<>(new BlockPosition(9, 64, 1))
        );
        BlockPosition target = new BlockPosition(7, 64, 1);

        navigation.startWithinRadius(target, 1);
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target));
        service.navigating = false;
        var log = new dev.stowling.v2.runtime.TaskDiagnosticLog();
        var result = dev.stowling.v2.runtime.TaskTrace.within(log, java.util.UUID.randomUUID(), "TASK", "1", "MOVE",
                () -> navigation.status(target));
        assertEquals(NavigationStatus.FAILED, result);
        org.junit.jupiter.api.Assertions.assertTrue(log.read(0, 10).events().getLast().details().contains("路线中断"));
        assertEquals(1, service.cancellations);
    }

    @Test
    void explicitStatusRadiusKeepsLegacyDistanceSemantics() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        BaritoneAutomationNavigation navigation = navigationAt(
                service,
                new AtomicReference<>(new BlockPosition(7, 64, 5))
        );
        BlockPosition target = new BlockPosition(7, 64, 1);

        navigation.start(target);
        NavigationStatus status = navigation.status(target, 4);

        assertEquals(NavigationStatus.ARRIVED, status);
    }

    @Test
    void nearNavigationRequiresInteractionRangeInsteadOfRadiusAlone() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        BaritoneAutomationNavigation navigation = navigationAt(
                service,
                new AtomicReference<>(new BlockPosition(10, 64, 1))
        );
        BlockPosition target = new BlockPosition(7, 64, 1);

        navigation.startNear(target, 4);
        NavigationStatus status = navigation.status(target, 4);

        assertEquals(NavigationStatus.NAVIGATING, status);
    }

    @Test
    void retriesNearNavigationBeforeReportingFailure() {
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        BaritoneAutomationNavigation navigation = navigationAt(
                service,
                new AtomicReference<>(new BlockPosition(100, 64, 100))
        );
        BlockPosition target = new BlockPosition(7, -40, 1);

        navigation.startNear(target, 4);
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target, 4));
        service.navigating = false;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target, 4));
        for (int tick = 0; tick < 20; tick++) {
            navigation.status(target, 4);
        }
        assertEquals(2, service.nearCalls);

        service.navigating = true;
        navigation.status(target, 4);
        service.navigating = false;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(target, 4));
        for (int tick = 0; tick < 20; tick++) {
            navigation.status(target, 4);
        }
        assertEquals(3, service.nearCalls);

        service.navigating = true;
        navigation.status(target, 4);
        service.navigating = false;
        assertEquals(NavigationStatus.FAILED, navigation.status(target, 4));
    }

    @Test
    void onlyProtectedContainerVisitsTreatNearbyDropsAsUnsafe() {
        BlockPosition target = new BlockPosition(7, 64, 1);
        var player = new AtomicReference<>(new BlockPosition(7, 64, 2));
        var area = new AreaBounds(7, 64, 2, 7, 64, 2);
        var service = new RecordingNavigationService();
        service.pickupHazard = true;
        var navigation = navigationAt(service, player);

        assertEquals(NavigationStatus.NAVIGATING,
                navigation.startInteraction(target, area, false));
        assertEquals(false, service.avoidsPickups);
        service.withinInteractionRange = true;
        assertEquals(NavigationStatus.ARRIVED, navigation.status(target));

        assertEquals(NavigationStatus.NAVIGATING, navigation.startInteraction(target, area));
        assertEquals(true, service.avoidsPickups);
    }

    @Test
    void unspecifiedStancePrefersFullBlockReachAndAllowsEdgeStancesOnRetry() {
        BlockPosition chest = new BlockPosition(5, -43, 32);
        BlockPosition start = new BlockPosition(10, -45, 32);
        RecordingNavigationService service = new RecordingNavigationService();
        service.navigating = true;
        service.feet = start;
        var navigation = navigationAt(service, new AtomicReference<>(start));

        assertEquals(NavigationStatus.NAVIGATING,
                navigation.startInteraction(chest, null, true, false, false));
        assertEquals(1, service.tightInteractionCalls);
        assertEquals(0, service.interactionCalls);
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(chest));

        // When strict inner goal is unreachable, retry falls back to baseline interaction goal.
        service.navigating = false;
        assertEquals(NavigationStatus.NAVIGATING, navigation.status(chest));
        for (int tick = 0; tick < 20; tick++) {
            navigation.status(chest);
        }
        assertEquals(1, service.tightInteractionCalls);
        assertEquals(1, service.interactionCalls);

        // Configured standing area is not altered by tightApproach.
        AreaBounds standing = new AreaBounds(6, -45, 34, 6, -45, 34);
        assertEquals(NavigationStatus.NAVIGATING,
                navigation.startInteraction(chest, standing, true, false, true));
        assertEquals(1, service.tightInteractionCalls);
        assertEquals(2, service.interactionCalls);
    }

    private static BaritoneAutomationNavigation navigationAt(
            RecordingNavigationService service,
            AtomicReference<BlockPosition> player
    ) {
        return new BaritoneAutomationNavigation(
                service,
                () -> new WorldObservation(
                        true,
                        true,
                        "minecraft:overworld",
                        Optional.of(player.get())
                )
        );
    }

    private static final class RecordingNavigationService
            implements NavigationService {
        private RouteUpdate update = RouteUpdate.UNCHANGED;
        private Motion motion = Motion.STOPPED;

        @Override
        public Motion motion() {
            return motion;
        }

        @Override
        public RouteUpdate refreshRoute() {
            return update;
        }

        private BlockPosition exactTarget;
        private BlockPosition nearTarget;
        private BlockPosition coordinateTarget;
        private int nearRadius;
        private int coordinateRadius;
        private int nearCalls;
        private int interactionChecks;
        private int cancellations;
        private boolean withinInteractionRange;
        private boolean pickupHazard;
        private boolean avoidsPickups;
        private boolean navigating;
        private AreaBounds standingArea;
        private int interactionCalls;
        private int tightInteractionCalls;
        private BlockPosition feet;
        private Set<BlockPosition> rejectedStances = Set.of();

        @Override
        public boolean navigateToInteractionRange(BlockPosition target, AreaBounds area,
                Set<BlockPosition> excluded) {
            standingArea = area;
            interactionCalls++;
            rejectedStances = Set.copyOf(excluded);
            return true;
        }

        @Override
        public boolean navigateToInteractionRange(BlockPosition target, AreaBounds area,
                Set<BlockPosition> excluded, boolean avoidPickups) {
            avoidsPickups = avoidPickups;
            return navigateToInteractionRange(target, area, excluded);
        }

        @Override
        public boolean navigateToTightInteractionRange(BlockPosition target, AreaBounds area,
                Set<BlockPosition> excluded, boolean avoidPickups) {
            avoidsPickups = avoidPickups;
            standingArea = area;
            tightInteractionCalls++;
            rejectedStances = Set.copyOf(excluded);
            return true;
        }

        @Override
        public Optional<BlockPosition> interactionFeet() {
            return Optional.ofNullable(feet);
        }

        @Override
        public void navigateTo(BlockPosition target) {
            exactTarget = target;
        }

        @Override
        public void navigateToNear(BlockPosition target, int radius) {
            nearTarget = target;
            nearRadius = radius;
            nearCalls++;
        }

        @Override
        public void navigateToWithinRadius(BlockPosition target, int radius) {
            coordinateTarget = target;
            coordinateRadius = radius;
        }

        @Override
        public boolean isWithinInteractionRange(BlockPosition target) {
            interactionChecks++;
            return withinInteractionRange;
        }

        @Override
        public boolean isWithinInteractionRange(BlockPosition target, boolean avoidPickups) {
            return isWithinInteractionRange(target) && (!avoidPickups || !pickupHazard);
        }

        @Override
        public void cancel() {
            cancellations++;
        }

        @Override
        public boolean isNavigatingOrCalculating() {
            return navigating;
        }
    }
}
