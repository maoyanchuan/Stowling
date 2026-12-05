package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PackingStandSearchTest {
    private final BlockPosition origin = new BlockPosition(10, 200, 20);
    private final BlockPosition fallback = origin.offset(8, 0, 0);

    @Test
    void automaticSearchExpandsAroundOriginalLayerOnceAndExplicitAreaStaysBounded() {
        var ranges = PackingStandSearch.ranges(origin, null, fallback);
        var inner = new AreaBounds(8, 200, 18, 12, 200, 22);
        var outer = new AreaBounds(5, 199, 15, 15, 201, 25);
        assertEquals(List.of(new PackingStandSearch.Range(inner, null),
                new PackingStandSearch.Range(outer, inner),
                new PackingStandSearch.Range(PackingStandSearch.bounds(fallback, 0, 0), null)), ranges);
        assertEquals(2, PackingStandSearch.ranges(origin, null, origin).size());
        assertEquals(List.of(new PackingStandSearch.Range(inner, null)),
                PackingStandSearch.ranges(origin, inner, fallback));
    }

    @Test
    void retriesOtherSidesThenOtherSitesAndOnlyExpandsAfterNearStandsFail() {
        var ranges = PackingStandSearch.ranges(origin, null, null);
        var near = origin.offset(1, 0, 0);
        var lower = origin.offset(2, -1, 1);
        var first = new PackingStandSearch.Candidate(near, origin);
        var second = new PackingStandSearch.Candidate(near, near.offset(0, 0, 1));
        var third = new PackingStandSearch.Candidate(origin.offset(-1, 0, 0), origin);
        var reachable = new PackingStandSearch.Candidate(lower, lower.offset(-1, 0, 0));
        var navigation = new Navigation();
        var scanned = new ArrayList<PackingStandSearch.Range>();
        var search = new PackingStandSearch(ranges, range -> {
            scanned.add(range);
            return range.equals(ranges.getFirst()) ? new PackingStandSearch.Batch(2, List.of(first, second, third))
                    : new PackingStandSearch.Batch(1, List.of(reachable));
        }, navigation, candidate -> candidate.equals(reachable));

        // First side cannot be reached; second and third fail the on-arrival world check.
        assertEquals(TaskModuleState.WAITING, search.tick().state());
        navigation.status = NavigationStatus.FAILED;
        assertEquals(TaskModuleState.WAITING, search.tick().state());
        navigation.status = NavigationStatus.ARRIVED;
        assertEquals(TaskModuleState.WAITING, search.tick().state());
        assertEquals(TaskModuleState.WAITING, search.tick().state());
        assertEquals(List.of(ranges.getFirst()), scanned);
        assertEquals(TaskModuleState.SUCCEEDED, search.tick().state());
        assertEquals(reachable, search.selected());
        assertEquals(List.of(first, second, third, reachable), navigation.started);
        assertEquals(ranges, scanned);
    }

    @Test
    void nearSuccessAvoidsExpansionAndCancellationStopsUnfinishedNavigation() {
        var ranges = PackingStandSearch.ranges(origin, null, null);
        var candidate = new PackingStandSearch.Candidate(origin.offset(1, 0, 0), origin);
        var navigation = new Navigation();
        var search = new PackingStandSearch(ranges, range -> {
            assertEquals(ranges.getFirst(), range);
            return new PackingStandSearch.Batch(1, List.of(candidate));
        }, navigation, selected -> true);
        assertEquals(TaskModuleState.WAITING, search.tick().state());
        search.requestStop();
        assertTrue(navigation.cancelled);
        assertTrue(search.safeToStop());

        navigation.status = NavigationStatus.ARRIVED;
        assertEquals(TaskModuleState.SUCCEEDED, search.start().state());
    }

    @Test
    void exhaustedSearchDistinguishesEmptySitesAndInaccessibleStands() {
        var only = PackingStandSearch.ranges(origin, PackingStandSearch.bounds(origin, 0, 0), null);
        for (int count : List.of(0, 1)) {
            var search = new PackingStandSearch(only,
                    range -> new PackingStandSearch.Batch(count, List.of()), new Navigation(), c -> false);
            search.start();
            var result = search.tick();
            assertEquals(TaskModuleState.FAILED, result.state());
            assertTrue(result.message().contains(count == 0 ? "没有合格放盒格" : "没有可到达的回收站位"));
        }
    }

    private static class Navigation implements NavigationPort {
        final List<PackingStandSearch.Candidate> started = new ArrayList<>();
        NavigationStatus status = NavigationStatus.NAVIGATING;
        boolean cancelled;

        public NavigationStatus startInteraction(BlockPosition target, AreaBounds area, boolean avoid, boolean classify) {
            assertTrue(avoid && classify);
            started.add(new PackingStandSearch.Candidate(target,
                    new BlockPosition(area.minX(), area.minY(), area.minZ())));
            return status;
        }

        public boolean isWithinInteractionRange(BlockPosition target, AreaBounds area, boolean avoid, boolean classify) {
            return status == NavigationStatus.ARRIVED;
        }

        public NavigationStatus start(BlockPosition target) { throw new AssertionError(); }
        public NavigationStatus status(BlockPosition target) { return status; }
        public void cancel() { cancelled = true; }
    }
}
