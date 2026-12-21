package dev.stowling.v2.runtime.modules;

import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Result.DONE;
import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Result.NO_PROGRESS;
import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Result.UNCONFIRMED;
import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Timing.DIRECT;
import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Timing.FOLLOW_UP;
import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Timing.SAFETY;
import static dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Timing.SUPPLY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Plan;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Reason;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Timing;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Work;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GlobalRoutePlannerTest {
    @Test void mixedLoadKeepsTheLargeSupplyBoxClosedUntilDirectFreightIsDelivered() {
        var plan = GlobalRoutePlanner.load(27, 7, 0, List.of(1, 2, 26), n -> n, 9).orElseThrow();
        assertEquals(9, plan.sealedBoxes());
        assertEquals(List.of(2, 1), plan.openAtSource());
        assertEquals(List.of(26), plan.openAtDestination());
    }

    @Test void mixedLoadLimitsSealedFreightAndProtectsLooseSlots() {
        var plan = GlobalRoutePlanner.load(3, 1, 1, List.of(5), n -> n, 9).orElseThrow();
        assertEquals(2, plan.sealedBoxes());
        assertEquals(List.of(5), plan.openAtDestination());
        assertTrue(GlobalRoutePlanner.load(1, 7, 2, List.<Integer>of(), n -> n, 2).isEmpty());
        assertEquals(List.of(2), GlobalRoutePlanner.load(4, 1, 1, List.of(2), n -> n, 2)
                .orElseThrow().openAtSource());
    }

    @Test void mixedLoadReservesSpaceForRecoveryAfterDirectDelivery() {
        assertTrue(GlobalRoutePlanner.load(1, 0, 0, List.of(2), n -> n, 0).isEmpty());
        assertTrue(GlobalRoutePlanner.load(2, 0, 0, List.of(3, 3), n -> n, 1).isEmpty());
        var plan = GlobalRoutePlanner.load(2, 0, 0, List.of(3), n -> n, 1).orElseThrow();
        assertEquals(1, plan.sealedBoxes());
        assertEquals(List.of(3), plan.openAtDestination());
    }

    @Test
    void optionalChecksShareOneBudgetAndNeverCauseAReturnTrip() {
        var near = new BlockPosition(5, 64, 1);
        var second = new BlockPosition(15, 64, 1);
        var required = List.of(at(20), at(10));
        assertEquals(List.of(near, at(10), at(20)), GlobalRoutePlanner.withChecks(at(0),
                required, List.of(near, second, at(50), at(20)), p -> p, 0.25));
        assertEquals(List.of(), GlobalRoutePlanner.withChecks(at(0), List.of(),
                List.of(near), p -> p, 10));
        assertEquals(true, GlobalRoutePlanner.onWay(at(0), at(3), at(9), 0));
        assertEquals(false, GlobalRoutePlanner.onWay(at(0), at(12), at(9), 1));
    }

    private final GlobalRoutePlanner planner = new GlobalRoutePlanner();

    private static BlockPosition at(int x) {
        return new BlockPosition(x, 64, 0);
    }

    private Work add(String id, int x, Timing timing, int slots, String... requires) {
        var work = new Work(id, at(x), timing, slots, Set.of(requires));
        planner.put(work);
        return work;
    }

    private List<String> order(Plan plan) {
        return plan.stops().stream().flatMap(s -> s.work().stream()).map(Work::id).toList();
    }

    @Test
    void discoveriesAtAAndBDoNotInterruptCOrSendUsBackForEachBox() {
        add("A", 10, DIRECT, -1);
        add("B", 20, DIRECT, -1);
        var c = add("C", 30, DIRECT, -1);
        assertEquals(List.of("A", "B", "C"), order(planner.plan(at(0), 0)));

        var empty = add("empty", -10, SUPPLY, 1);
        add("A", 10, FOLLOW_UP, -1, "empty");
        assertEquals("B", order(planner.plan(at(10), 0)).getFirst());

        var half = add("half", -5, SUPPLY, 1);
        add("B", 20, FOLLOW_UP, -1, "half");
        assertEquals(List.of("C", "half", "empty", "A", "B"),
                order(planner.plan(at(20), 1)));
        planner.report(c, DONE);
        planner.report(half, DONE);
        assertEquals(List.of("empty", "A", "B"), order(planner.plan(at(-5), 1)));
        planner.report(empty, DONE);
        assertEquals(List.of("A", "B"), order(planner.plan(at(-10), 0)));
    }

    @Test
    void knownPickupsShareOneStopOnTheWayAndPlanningHasNoSideEffects() {
        add("direct", 12, DIRECT, -1);
        add("one", 4, SUPPLY, 1);
        add("two", 4, SUPPLY, 1);
        add("finish", 12, FOLLOW_UP, -2, "one", "two");
        var plan = planner.plan(at(0), 2);
        assertEquals(List.of("one", "two", "direct", "finish"), order(plan));
        assertEquals(2, plan.stops().size());
        assertEquals(plan, planner.plan(at(0), 2));
        assertThrows(UnsupportedOperationException.class, plan.stops().getFirst().work()::clear);
    }

    @Test
    void newlyAvailableWorkAtTheSameStandDoesNotForceAnotherTrip() {
        var first = add("inspect", 2, DIRECT, 0);
        var next = add("take", 2, DIRECT, 1, "inspect");
        add("finish", 2, FOLLOW_UP, -1, "take");
        add("far", 9, DIRECT, -1);
        var plan = planner.plan(at(0), 1);
        assertEquals(List.of("inspect", "take", "finish", "far"), order(plan));
        assertEquals(2, plan.stops().size());
        planner.report(first, DONE);
        planner.report(next, DONE);
        assertEquals(List.of("finish", "far"), order(planner.plan(at(2), 0)));
    }

    @Test
    void revisedWorkRejectsTheOldReceiptAndReplansFromTheActualStand() {
        var old = add("task", 5, DIRECT, 0);
        var other = add("other", 9, DIRECT, 0);
        add("task", 20, DIRECT, 0);
        assertThrows(IllegalStateException.class, () -> planner.report(old, DONE));
        assertEquals(List.of(other), planner.plan(at(7), 1).stops().getFirst().work());
    }

    @Test
    void pickupDoesNotStealTheLastSlotNeededForDirectWork() {
        add("box", 3, SUPPLY, 1);
        add("take", 5, DIRECT, 1);
        add("unload", 8, DIRECT, -1, "take");
        assertEquals(List.of("take", "unload", "box"), order(planner.plan(at(0), 1)));
    }

    @Test
    void oneSlotAllowsTheFirstDeliveryToFreeSpaceForTheNextPickup() {
        add("p1", 1, SUPPLY, 1);
        add("p2", 2, SUPPLY, 1);
        add("d1", 4, FOLLOW_UP, -1, "p1");
        add("d2", 5, FOLLOW_UP, -1, "p2");
        assertEquals(List.of("p1", "d1", "p2", "d2"), order(planner.plan(at(0), 1)));
        var blocked = planner.plan(at(0), 0);
        assertTrue(blocked.stops().isEmpty());
        assertEquals(Reason.NO_SPACE, blocked.blocked().getFirst().reason());
    }

    @Test
    void urgentRecoveryTakesPriorityAndFailureHoldsOrdinaryWork() {
        add("delivery", 1, DIRECT, -1);
        var recover = add("recover", 8, SAFETY, 1);
        assertEquals(List.of("recover", "delivery"), order(planner.plan(at(0), 1)));
        assertTrue(planner.plan(at(0), 0).stops().isEmpty());
        planner.report(recover, NO_PROGRESS);
        assertTrue(planner.plan(at(0), 1).stops().isEmpty());
    }

    @Test
    void noProgressDoesNotLoopAcrossReplacementsOrBlockOtherWork() {
        var first = add("take", 1, SUPPLY, 1);
        add("make", 3, FOLLOW_UP, -1, "take");
        add("other", 10, DIRECT, -1);
        planner.report(first, NO_PROGRESS);
        var alternative = add("take", 2, SUPPLY, 1);
        assertEquals(List.of("take", "other", "make"), order(planner.plan(at(0), 1)));
        planner.report(alternative, NO_PROGRESS);
        planner.put(first);
        var plan = planner.plan(at(0), 1);
        assertEquals(List.of("other"), order(plan));
        assertEquals(Reason.NO_PROGRESS, plan.blocked().getFirst().reason());
    }

    @Test
    void uncertaintyRequiresExplicitResolutionAndDoneCannotReplay() {
        var take = add("take", 1, SUPPLY, 1);
        var send = add("send", 2, FOLLOW_UP, -1, "take");
        planner.report(take, UNCONFIRMED);
        var plan = planner.plan(at(1), 0);
        assertTrue(plan.stops().isEmpty());
        assertEquals(Reason.UNCONFIRMED, plan.blocked().getFirst().reason());
        assertThrows(IllegalStateException.class, () -> planner.remove("take"));
        assertThrows(IllegalStateException.class, () -> planner.report(send, DONE));
        planner.report(take, DONE);
        assertThrows(IllegalStateException.class, () -> planner.put(take));
        assertEquals(List.of("send"), order(planner.plan(at(1), 0)));
        planner.report(send, DONE);
        assertTrue(planner.plan(at(2), 1).complete());
    }

    @Test
    void cycleAndRemovedPrerequisiteNeverBecomeExecutable() {
        add("first", 1, DIRECT, 0, "second");
        add("second", 2, DIRECT, 0, "first");
        var cycle = planner.plan(at(0), 0);
        assertTrue(cycle.stops().isEmpty());
        assertEquals(2, cycle.blocked().size());
        planner.remove("second");
        assertEquals(Reason.MISSING_DEPENDENCY,
                planner.plan(at(0), 1).blocked().getFirst().reason());
    }

    @Test
    void avoidsGreedyBacktrackingAndUsesLatestPositionForRemainingWork() {
        add("near", 1, DIRECT, 0);
        add("far", 5, DIRECT, 0);
        add("left", -2, DIRECT, 0);
        assertEquals(List.of("left", "near", "far"), order(planner.plan(at(0), 0)));
        assertEquals(List.of("far", "near", "left"), order(planner.plan(at(6), 0)));
    }
}
