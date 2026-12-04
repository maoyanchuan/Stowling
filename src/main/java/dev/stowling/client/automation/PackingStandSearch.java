package dev.stowling.client.automation;

import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.TaskTrace;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Predicate;

/** Tries each site/stand pair once, before a box is registered or any placement is sent. */
final class PackingStandSearch implements TaskModuleExecutor {
    record Candidate(BlockPosition site, BlockPosition stand) {
        AreaBounds standingArea() {
            return bounds(stand, 0, 0);
        }
    }

    record Range(AreaBounds area, AreaBounds exclude) {}

    record Batch(int placeableSites, List<Candidate> candidates) {}

    interface Scanner {
        Batch scan(Range range);
    }

    private final Deque<Range> ranges;
    private final Scanner scanner;
    private final NavigationPort navigation;
    private final Predicate<Candidate> ready;
    private final Deque<Candidate> pending = new ArrayDeque<>();
    private int placeableSites;
    private int attemptTicks;
    private Candidate current;
    private Candidate lastAttempt;

    PackingStandSearch(List<Range> ranges, Scanner scanner, NavigationPort navigation,
            Predicate<Candidate> ready) {
        this.ranges = new ArrayDeque<>(ranges);
        this.scanner = scanner;
        this.navigation = navigation;
        this.ready = ready;
    }

    static List<Range> ranges(BlockPosition origin, AreaBounds allowed, BlockPosition fallback) {
        if (allowed != null) return List.of(new Range(allowed, null));
        var inner = bounds(origin, 2, 0);
        var outer = bounds(origin, 5, 1);
        List<Range> ranges = new ArrayList<>();
        ranges.add(new Range(inner, null));
        ranges.add(new Range(outer, inner));
        if (fallback != null && !outer.contains(fallback)) {
            ranges.add(new Range(bounds(fallback, 0, 0), null));
        }
        return ranges;
    }

    static AreaBounds bounds(BlockPosition center, int horizontal, int vertical) {
        return new AreaBounds(center.x() - horizontal, center.y() - vertical, center.z() - horizontal,
                center.x() + horizontal, center.y() + vertical, center.z() + horizontal);
    }

    Candidate selected() {
        return current;
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (current == null && pending.isEmpty()) {
            if (ranges.isEmpty()) {
                return TaskModuleResult.failed(placeableSites == 0 ? "搜索范围内没有合格放盒格"
                        : "有合格放盒格，但没有可到达的回收站位"
                                + (lastAttempt == null ? "" : "；最后尝试 " + lastAttempt));
            }
            Range next = ranges.removeFirst();
            Batch batch = scanner.scan(next);
            placeableSites += batch.placeableSites();
            pending.addAll(batch.candidates());
            TaskTrace.event("DECISION", "packing.scan", "range=" + next + "; sites="
                    + batch.placeableSites() + "; pairs=" + pending.size());
            if (pending.isEmpty()) return TaskModuleResult.waiting("正在检查下一打包范围");
        }
        NavigationStatus status;
        if (current == null) {
            current = pending.removeFirst();
            attemptTicks = 0;
            status = navigation.startInteraction(current.site(), current.standingArea(), true, true);
        } else {
            status = navigation.status(current.site());
        }
        if (status == NavigationStatus.ARRIVED && ready.test(current)) {
            TaskTrace.event("DECISION", "packing.stand.ready", current.toString());
            return TaskModuleResult.succeeded("已到达放盒及回收站位");
        }
        if (status == NavigationStatus.NAVIGATING && ++attemptTicks < 600) {
            return TaskModuleResult.waiting("正在前往回收站位 " + current);
        }
        rejectCurrent();
        return TaskModuleResult.waiting("正在尝试下一回收站位");
    }

    void rejectCurrent() {
        TaskTrace.event("DECISION", "packing.stand.rejected", current.toString());
        lastAttempt = current;
        current = null;
        navigation.cancel();
    }

    @Override
    public void cancel() {
        navigation.cancel();
    }
}
