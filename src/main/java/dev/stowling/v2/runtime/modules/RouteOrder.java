package dev.stowling.v2.runtime.modules;

import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Orders independent stands only. There is no implicit trip back to the start. */
final class RouteOrder {
    private static final double EPSILON = 1e-7;

    private RouteOrder() {}

    static List<BlockPosition> from(BlockPosition start, List<BlockPosition> points) {
        if (points.size() < 2) {
            return points;
        }
        var remaining = new ArrayList<>(points);
        var route = new ArrayList<BlockPosition>();
        while (!remaining.isEmpty()) {
            var here = route.isEmpty() ? start : route.getLast();
            var next = Collections.min(remaining,
                    Comparator.comparingDouble(p -> distance(here, p)));
            remaining.remove(next);
            route.add(next);
        }
        // Bounded open-path 2-opt. Equal-cost alternatives retain input order.
        for (int pass = 0; pass < 4; pass++) {
            boolean improved = false;
            for (int i = 0; i < route.size() - 1; i++) {
                var before = i == 0 ? start : route.get(i - 1);
                for (int j = i + 1; j < route.size(); j++) {
                    var first = route.get(i);
                    var last = route.get(j);
                    double saving = distance(before, first) - distance(before, last);
                    if (j + 1 < route.size()) {
                        var after = route.get(j + 1);
                        saving += distance(last, after) - distance(first, after);
                    }
                    if (saving > EPSILON) {
                        Collections.reverse(route.subList(i, j + 1));
                        improved = true;
                    }
                }
            }
            if (!improved) {
                break;
            }
        }
        return route;
    }

    static boolean onSegment(BlockPosition from, BlockPosition via, BlockPosition to) {
        return distance(from, via) + distance(via, to) <= distance(from, to) + EPSILON;
    }

    static double distance(BlockPosition a, BlockPosition b) {
        double x = (double) a.x() - b.x();
        double y = (double) a.y() - b.y();
        double z = (double) a.z() - b.z();
        return Math.sqrt(x * x + y * y + z * z);
    }
}
