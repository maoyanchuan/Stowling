package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TransportDispatch.*;
import dev.stowling.v2.runtime.modules.TransportPlanner.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class TransportDispatchTest {
    private static BlockPosition at(int x) { return new BlockPosition(x, 64, 0); }

    @Test void onePhysicalOpeningRespectsSlackAndRecoveryAndConfirmsEveryLine() {
        var route = new TransportDispatch();
        var goods = List.of(new Cargo("a", 64, 0, Map.of(at(0), 64), at(10), null),
                new Cargo("b", 64, 0, Map.of(at(0), 64), at(10), null));
        var work = new Handling(5, 1, 1, 0, List.of());
        var first = route.next(at(0), new Space(2, 0), goods, Map.of("a", work, "b", work), false);
        var batch = route.pickup(Map.of("a", 64, "b", 64));
        assertEquals(69, batch.values().stream().mapToInt(n -> n).sum());
        assertEquals(64, batch.get(first.id()));
        assertThrows(IllegalArgumentException.class, () -> route.loaded(Map.of("b", 65)));
        route.loaded(Map.of(first.id(), 64));
        assertThrows(IllegalStateException.class, () -> route.confirm(1));
        var other = first.id().equals("a") ? "b" : "a";
        assertNull(route.next(at(0), new Space(2, 0), goods.stream().filter(c -> c.id().equals(other))
                .toList(), Map.of(), true));
    }

    @Test void poolsOnlyOnRouteAndReservesRecoveryBeforeForecast() {
        var route = new TransportDispatch();
        var goods = List.of(new Cargo("a", 64, 5, Map.of(), at(10), null));
        var points = List.of(new Source<>("small", at(1), 1), new Source<>("full", at(6), 3),
                new Source<>("behind", at(-50), 5));
        for (int free : List.of(1, 2, 3)) {
            route.next(at(0), new Space(free, 0), goods, Map.of(), true);
            var visit = route.beforeDelivery(at(0), goods, new Demand(1, 0, Map.of("a", 2), false, false, 0),
                    points, List.of(), k -> at(0));
            assertEquals(free == 3 ? "full" : "small", visit.location());
            assertEquals(free == 3 ? 2 : 1, visit.count());
            assertEquals(free == 3, visit.forecasts().contains("a"));
        }
    }

    @Test void oneRefillOnlyAndStopNeverRequestsStock() {
        var route = new TransportDispatch();
        assertTrue(route.defer("a"));
        assertEquals(Continuation.REFILL, route.afterDirect(Set.of("a"), false, false,
                () -> new Action(2, Kind.LOAD, "b", at(1), 1)));
        assertTrue(route.defer("a"));
        assertEquals(Continuation.SETTLE, route.afterDirect(Set.of("a"), false, false, () -> fail()));
        assertFalse(route.defer("a"));
        route.clearPass();
        route.defer("b");
        assertEquals(Continuation.SETTLE, route.afterDirect(Set.of("b"), true, false, () -> fail()));
    }
}
