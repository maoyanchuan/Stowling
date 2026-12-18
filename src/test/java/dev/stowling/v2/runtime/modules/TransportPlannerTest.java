package dev.stowling.v2.runtime.modules;

import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Result.DONE;
import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Result.NO_PROGRESS;
import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Result.UNCONFIRMED;
import static dev.stowling.v2.runtime.modules.TransportPlanner.Kind.DELIVER;
import static dev.stowling.v2.runtime.modules.TransportPlanner.Kind.LOAD;
import static dev.stowling.v2.runtime.modules.TransportPlanner.Kind.SUPPLY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TransportPlanner.Action;
import dev.stowling.v2.runtime.modules.TransportPlanner.Cargo;
import dev.stowling.v2.runtime.modules.TransportPlanner.Status;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TransportPlannerTest {
    private static BlockPosition at(int x) {
        return new BlockPosition(x, 64, 0);
    }

    private static Cargo cargo(String id, int held, int stock, int target) {
        return new Cargo(id, 64, held, Map.of(at(0), stock), at(target), null);
    }

    private static TransportPlanner run(Cargo... cargo) {
        return GlobalRoutePlanner.transport(List.of(cargo));
    }

    @Test
    void fullBackpackReturnsOnlyForRealStockAndStopsAtFinalDelivery() {
        var p = run(cargo("a", 128, 129, 20));
        var forecast = p.plan(at(5), 0, 0);
        assertEquals(List.of(new Action(1, DELIVER, "a", at(20), 128),
                new Action(2, LOAD, "a", at(0), 128),
                new Action(2, DELIVER, "a", at(20), 128),
                new Action(3, LOAD, "a", at(0), 1),
                new Action(3, DELIVER, "a", at(20), 1)), forecast.actions());
        assertFalse(forecast.complete());
        assertEquals(forecast, p.plan(at(5), 0, 0));
        int free = 0;
        var position = at(5);
        for (var expected : forecast.actions()) {
            var step = p.plan(position, free, free).actions().getFirst();
            assertEquals(expected, step);
            p.report(step, DONE, step.count());
            position = step.stand();
            free += (step.kind() == LOAD ? -1 : 1) * Math.ceilDiv(step.count(), 64);
        }
        assertTrue(p.plan(position, free, free).complete());
    }

    @Test
    void finishesDirectCargoThenCombinesTwoAndTenStacksBeforeBorrowing() {
        var p = run(cargo("stone", 640, 0, 20),
                new Cargo("glass", 64, 128, Map.of(at(0), 640), at(10), at(-5)));
        assertEquals(List.of(new Action(1, DELIVER, "stone", at(20), 640),
                new Action(2, LOAD, "glass", at(0), 640),
                new Action(2, SUPPLY, "glass", at(-5), 1),
                new Action(2, DELIVER, "glass", at(10), 768)),
                p.plan(at(10), 0, 1).actions());
    }

    @Test
    void supplyOnTheWayAllowsImmediateDeliveryWithoutADetourToSource() {
        var p = run(new Cargo("load", 64, 64, Map.of(at(0), 64), at(20), at(15)));
        var actions = p.plan(at(10), 1, 2).actions();
        assertEquals(new Action(1, SUPPLY, "load", at(15), 1), actions.get(0));
        assertEquals(new Action(1, DELIVER, "load", at(20), 64), actions.get(1));
        assertEquals(new Action(2, LOAD, "load", at(0), 64), actions.get(2));
    }

    @Test
    void comparesReturningWithFinishingWhenNextLoadHasAnotherDestination() {
        var held = new Cargo("held", 64, 64, Map.of(), at(20), at(21));
        var near = run(held, cargo("more", 0, 64, 22));
        var far = run(held, cargo("more", 0, 64, -22));
        assertEquals(LOAD, near.plan(at(9), 1, 2).actions().getFirst().kind());
        assertEquals(SUPPLY, far.plan(at(19), 1, 2).actions().getFirst().kind());
    }

    @Test
    void comparesAllOutstandingStopsBeforeReturningForAnotherLoad() {
        var a = new Cargo("a", 64, 64, Map.of(), at(-4), at(2));
        var b = new Cargo("b", 64, 64, Map.of(), at(8), at(-5));
        var next = new Cargo("new", 64, 0, Map.of(at(12), 64), at(-10), null);
        // Returning saves distance for b in isolation, but adds 16 across both loans.
        var plan = run(a, b, next).plan(at(0), 1, 2);
        assertEquals(new Action(1, SUPPLY, "a", at(2), 1), plan.actions().getFirst());
        assertEquals(Status.FINISHED, plan.status());
    }

    @Test
    void includesTheNewLoadsSupplyOnTheFirstLeg() {
        var direct = new Cargo("direct", 64, 0, Map.of(at(2), 64), at(9), null);
        var detour = new Cargo("detour", 64, 0, Map.of(at(1), 64), at(3), at(50));
        var p = run(detour, direct);
        assertEquals("direct", p.plan(at(0), 1, 2).actions().getFirst().id());
        assertEquals("detour", p.plan(at(50), 1, 2).actions().getLast().id());
    }

    @Test
    void partialDeliveryCarriesOnlyTheConfirmedBalanceIntoTheNextLoad() {
        var p = run(cargo("a", 64, 32, 10), cargo("b", 64, 0, 20));
        var send = p.plan(at(9), 0, 0).actions().getFirst();
        p.report(send, DONE, 32);
        assertEquals(List.of(new Action(1, DELIVER, "b", at(20), 64),
                new Action(2, LOAD, "a", at(0), 32),
                new Action(2, DELIVER, "a", at(10), 64)), p.plan(at(10), 0, 0).actions());
    }

    @Test
    void newRequirementMidTripChangesOnlyOutstandingWork() {
        var p = run(cargo("a", 64, 64, 10), cargo("b", 64, 0, 20));
        var old = p.plan(at(9), 0, 0).actions().getFirst();
        p.update(new Cargo("a", 64, 64, Map.of(at(0), 64), at(10), at(-5)));
        assertThrows(IllegalStateException.class, () -> p.report(old, DONE, 64));
        var steps = p.plan(at(10), 0, 1).actions();
        assertEquals(List.of(DELIVER, LOAD, SUPPLY, DELIVER),
                steps.stream().map(Action::kind).toList());
        assertEquals("b", steps.getFirst().id());
    }

    @Test
    void aSecondFailureAfterActualRefillCannotTriggerAThirdTrip() {
        var p = run(cargo("a", 64, 320, 10));
        p.report(p.plan(at(9), 1, 1).actions().getFirst(), NO_PROGRESS, 0);
        var refill = p.plan(at(10), 1, 1).actions().getFirst();
        assertEquals(new Action(2, LOAD, "a", at(0), 64), refill);
        p.report(refill, DONE, 64);
        var retry = p.plan(at(0), 0, 0).actions().getFirst();
        assertEquals(new Action(2, DELIVER, "a", at(10), 128), retry);
        p.report(retry, NO_PROGRESS, 0);
        var stopped = p.plan(at(10), 0, 0);
        assertEquals(Status.NO_PROGRESS, stopped.status());
        assertTrue(stopped.actions().isEmpty());
        p.update(cargo("a", 128, 256, 15));
        assertEquals(at(15), p.plan(at(10), 0, 0).actions().getFirst().stand());
    }

    @Test
    void newCargoGetsItsOwnChanceAfterThePreviousBalanceWasDelivered() {
        var p = run(cargo("old", 64, 0, 10), cargo("new", 0, 128, 20));
        p.report(p.plan(at(9), 1, 1).actions().getFirst(), NO_PROGRESS, 0);
        var load = p.plan(at(10), 1, 1).actions().getFirst();
        assertEquals(new Action(2, LOAD, "new", at(0), 64), load);
        p.report(load, DONE, 64);
        var retry = p.plan(at(0), 0, 0).actions().getFirst();
        assertEquals("old", retry.id());
        p.report(retry, DONE, 64);
        var first = p.plan(at(10), 1, 1).actions().getFirst();
        assertEquals("new", first.id());
        p.report(first, NO_PROGRESS, 0);
        assertEquals(List.of(new Action(3, LOAD, "new", at(0), 64),
                new Action(3, DELIVER, "new", at(20), 128)), p.plan(at(20), 1, 1).actions());
    }

    @Test
    void aConfirmedSupplyIsNotBorrowedAgainAfterReplanning() {
        var p = run(new Cargo("a", 64, 64, Map.of(at(0), 64), at(10), at(8)));
        var supply = p.plan(at(6), 0, 1).actions().getFirst();
        assertEquals(SUPPLY, supply.kind());
        p.report(supply, DONE, 1);
        var send = p.plan(at(8), 0, 0).actions().getFirst();
        assertEquals(new Action(1, DELIVER, "a", at(10), 64), send);
        p.report(send, DONE, 32);
        assertEquals(new Action(1, DELIVER, "a", at(10), 32),
                p.plan(at(10), 0, 0).actions().getFirst());
    }

    @Test
    void oneFreeSlotIsEnoughForTwoHalfStacksAndNoneForAnotherItem() {
        var p = run(new Cargo("pearls", 16, 0, Map.of(at(1), 8, at(2), 8), at(3), null));
        var steps = p.plan(at(0), 1, 1).actions();
        assertEquals(List.of(8, 8, 16), steps.stream().map(Action::count).toList());
        assertEquals(1, steps.getLast().trip());
        assertEquals(Status.NO_SPACE, p.plan(at(0), 0, 0).status());
    }

    @Test
    void keepsSpaceForAnOperationAndRespectsAnExtraNonCargoSlot() {
        var p = run(new Cargo("a", 64, 0, Map.of(at(1), 128), at(4), at(3)));
        assertEquals(64, p.plan(at(0), 2, 2).actions().getFirst().count());
        assertEquals(128, p.plan(at(0), 2, 3).actions().getFirst().count());
        assertEquals(Status.NO_SPACE, p.plan(at(0), 1, 1).status());
        var steps = p.plan(at(0), 2, 2).actions();
        assertEquals(List.of(LOAD, SUPPLY, DELIVER, LOAD, SUPPLY, DELIVER),
                steps.stream().map(Action::kind).toList());
    }

    @Test
    void fillsACommonDestinationBeforeStartingAnotherArea() {
        var p = run(cargo("first", 0, 64, 10), cargo("far", 0, 64, 50),
                cargo("near", 0, 64, 11), cargo("same", 0, 64, 10));
        var steps = p.plan(at(0), 3, 3).actions();
        assertEquals(List.of("first", "same", "near"),
                steps.subList(0, 3).stream().map(Action::id).toList());
        assertEquals("far", steps.getLast().id());
        assertEquals(2, steps.getLast().trip());
    }

    @Test
    void failedPickupCannotUnlockAnotherAttemptAndOtherSourcesStillWork() {
        var p = run(new Cargo("a", 64, 64, Map.of(at(1), 16, at(2), 16), at(9), null));
        p.report(p.plan(at(8), 1, 1).actions().getFirst(), NO_PROGRESS, 0);
        var first = p.plan(at(9), 1, 1).actions().getFirst();
        p.report(first, NO_PROGRESS, 0);
        var next = p.plan(first.stand(), 1, 1).actions().getFirst();
        assertEquals(new Action(2, LOAD, "a", at(1), 16), next);
        p.report(next, NO_PROGRESS, 0);
        assertTrue(p.plan(at(1), 1, 1).actions().isEmpty());
    }

    @Test
    void uncertainPickupPausesUntilConfirmedAndNeverCreatesPhantomCargo() {
        var p = run(cargo("a", 0, 64, 10));
        var load = p.plan(at(1), 1, 1).actions().getFirst();
        p.report(load, UNCONFIRMED, 0);
        assertEquals(Status.UNCONFIRMED, p.plan(at(0), 0, 0).status());
        assertThrows(IllegalStateException.class, () -> p.update(cargo("a", 64, 0, 10)));
        assertThrows(IllegalArgumentException.class, () -> p.report(load, DONE, 65));
        p.report(load, DONE, 20);
        assertThrows(IllegalStateException.class, () -> p.report(load, DONE, 20));
        p.update(cargo("a", 20, 0, 10));
        assertEquals(List.of(new Action(1, DELIVER, "a", at(10), 20)),
                p.plan(at(0), 0, 0).actions());
    }

    @Test
    void previewIsBoundedForLargeStockAndNeverClaimsEarlyCompletion() {
        var p = run(cargo("a", 0, Integer.MAX_VALUE, 10));
        var preview = p.plan(at(0), 1, 1);
        assertEquals(Status.MORE, preview.status());
        assertFalse(preview.complete());
        assertEquals(64, preview.actions().getFirst().count());
    }

    @Test void comparesFinishingBothTripsInsteadOfTakingTheClosestLoadFirst() {
        // Far delivery first would force a long return. The last trip need not return.
        var near = new Cargo("near", 64, 0, Map.of(at(1), 64), at(15), null);
        var far = new Cargo("far", 64, 0, Map.of(at(0), 64), at(-10), null);
        var p = run(near, far);
        var work = new TransportPlanner.Handling(0, 0, 2, 1, List.of(at(-40)));
        var plan = p.plan(at(0), new TransportPlanner.Space(1, 0), Map.of("far", work));
        assertEquals("near", plan.actions().getFirst().id());
        assertEquals(2, plan.actions().getLast().trip());
        assertEquals(Status.FINISHED, plan.status());
    }

    @Test void mainStackSlackAndHotbarRecoveryAreIndependent() {
        var p = run(cargo("a", 8, 128, 20));
        var work = Map.of("a", new TransportPlanner.Handling(3, 1, 1, 1, List.of()));
        var tight = p.plan(at(0), new TransportPlanner.Space(1, 0), work);
        assertEquals(3, tight.actions().getFirst().count());
        var free = p.plan(at(0), new TransportPlanner.Space(1, 1), work);
        assertEquals(67, free.actions().getFirst().count());
        assertThrows(IllegalStateException.class, () -> p.report(tight.actions().getFirst(), DONE, 3));
        assertThrows(IllegalArgumentException.class, () -> new TransportPlanner.Space(28, 0));
        assertThrows(IllegalArgumentException.class, () -> new TransportPlanner.Space(1, 10));
    }

    @Test void changedReceiverReplansBeforeDedicatedSupplyAndRejectsOldStep() {
        var p = run(cargo("glass", 12, 0, 1), cargo("stone", 64, 0, 2));
        var space = new TransportPlanner.Space(0, 1);
        var stale = p.plan(at(1), space, Map.of()).actions().getFirst();
        p.update(new Cargo("glass", 64, 12, Map.of(), at(1), at(-30)));
        var updated = p.plan(at(1), space, Map.of());
        assertEquals(List.of(DELIVER, SUPPLY, DELIVER), updated.actions().stream().map(Action::kind).toList());
        assertEquals("stone", updated.actions().getFirst().id());
        assertThrows(IllegalStateException.class, () -> p.report(stale, DONE, 12));
    }

    @Test void choosesTheSupplyOnTheRemainingRouteAndNeverStartsAnUnplannedDetour() {
        var bins = List.of(at(-2), at(5));
        assertEquals(at(5), TransportPlanner.supplyStop(at(0), bins, x -> x, null, List.of(at(20)), 1));
        assertEquals(null, TransportPlanner.supplyStop(at(0), bins, x -> x, at(1), List.of(at(20)), 1));
        assertEquals(null, TransportPlanner.supplyStop(at(0), bins, x -> x, null, List.of(at(20)), 0));
    }
}
