package dev.stowling.v2.runtime.modules;

import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Planning never moves the player or confirms work. Each session stays in one dimension. */
public final class GlobalRoutePlanner {
    /** Deliver the sealed freight and loose stacks before opening the remaining supply boxes. */
    public record LoadPlan<T>(List<T> openAtSource, List<T> openAtDestination, int sealedBoxes) {}

    /**
     * Fit one independent delivery leg. Loose stacks require main slots. Unopened boxes
     * can use the hotbar too. Keep enough room to pick up each source box after drawing.
     * Maximise intact freight first, then minimise boxes that must travel back.
     */
    public static <T> java.util.Optional<LoadPlan<T>> load(int main, int hotbar, int looseStacks,
            List<T> supplies, java.util.function.ToIntFunction<T> stacks, int requestedBoxes) {
        if (main < 0 || hotbar < 0 || looseStacks < 0 || requestedBoxes < 0)
            throw new IllegalArgumentException("空位和载货量不能为负数");
        int slots = main + hotbar;
        if (looseStacks > main || main == 0 && !supplies.isEmpty()) return java.util.Optional.empty();
        var ordered = new ArrayList<>(supplies);
        ordered.sort(Comparator.comparingInt(stacks).reversed());
        int unpacked = looseStacks;
        for (T supply : ordered) {
            int count = stacks.applyAsInt(supply);
            if (count < 1) throw new IllegalArgumentException("拆盒需要正数格位");
            unpacked = Math.addExact(unpacked, count);
        }
        int best = -1, split = 0;
        // After direct deliveries, one slot must remain for drawing and recovering a donor.
        for (int carry = 0; carry <= ordered.size() && (carry == 0 || carry < slots); carry++) {
            if (unpacked <= main && (carry == ordered.size() || unpacked < slots)) {
                int sealed = Math.min(requestedBoxes, slots - unpacked - carry);
                if (sealed > best) {
                    best = sealed;
                    split = carry;
                    if (best == requestedBoxes) break;
                }
            }
            if (carry < ordered.size()) unpacked -= stacks.applyAsInt(ordered.get(carry));
        }
        if (best < 0) return java.util.Optional.empty();
        return java.util.Optional.of(new LoadPlan<>(List.copyOf(ordered.subList(split, ordered.size())),
                List.copyOf(ordered.subList(0, split)), best));
    }

    /** Start a transport run spanning multiple loads, including cargo already on hand. */
    public static TransportPlanner transport(List<TransportPlanner.Cargo> cargo) {
        return new TransportPlanner(cargo);
    }

    /** Use only spare capacity. A speculative stop must never start a separate trip. */
    public static boolean onWay(BlockPosition from, BlockPosition via, BlockPosition to,
            double budget) {
        return extra(from, via, to) <= budget + 1e-7;
    }

    private static double extra(BlockPosition from, BlockPosition via, BlockPosition to) {
        return Math.max(0, RouteOrder.distance(from, via) + RouteOrder.distance(via, to)
                - RouteOrder.distance(from, to));
    }

    /** Keep every required stop. Optional work shares a single detour budget for the route. */
    public static <T> List<T> withChecks(BlockPosition start, List<T> required,
            List<T> optional, java.util.function.Function<T, BlockPosition> stand,
            double budget) {
        if (required.isEmpty()) return List.of();
        var groups = new LinkedHashMap<BlockPosition, List<T>>();
        for (var visit : required) {
            groups.computeIfAbsent(stand.apply(visit), k -> new ArrayList<>()).add(visit);
        }
        var path = new ArrayList<>(RouteOrder.from(start, List.copyOf(groups.keySet())));
        var seen = new HashSet<>(required);
        for (var check : optional) {
            if (!seen.add(check)) continue;
            var point = stand.apply(check);
            if (!groups.containsKey(point)) {
                int best = -1;
                double cost = Double.POSITIVE_INFINITY;
                var previous = start;
                for (int i = 0; i < path.size(); i++) {
                    double added = extra(previous, point, path.get(i));
                    if (added < cost) {
                        best = i;
                        cost = added;
                    }
                    previous = path.get(i);
                }
                if (cost > budget + 1e-7) continue;
                budget = Math.max(0, budget - cost);
                path.add(best, point);
                groups.put(point, new ArrayList<>());
            }
            groups.get(point).add(check);
        }
        return path.stream().flatMap(p -> groups.get(p).stream()).toList();
    }

    public enum Timing {
        SAFETY, DIRECT, SUPPLY, FOLLOW_UP
    }

    public enum Result {
        DONE, NO_PROGRESS, UNCONFIRMED
    }

    public enum Reason {
        UNCONFIRMED, NO_PROGRESS, MISSING_DEPENDENCY, WAITING_FOR_DEPENDENCY,
        NO_SPACE, SAFETY_PENDING
    }

    /** Positive slots consume space, negative slots free it on success. */
    public record Work(String id, BlockPosition stand, Timing timing, int slots,
            Set<String> requires) {
        public Work {
            Objects.requireNonNull(stand);
            Objects.requireNonNull(timing);
            requires = Set.copyOf(requires);
            if (id.isBlank() || requires.contains(id)
                    || requires.stream().anyMatch(String::isBlank)) {
                throw new IllegalArgumentException("工作标识不能为空或依赖自身");
            }
        }
    }

    public record Stop(BlockPosition stand, List<Work> work) {
        public Stop {
            work = List.copyOf(work);
        }
    }

    public record Blocked(Work work, Reason reason) {}

    /** Only the first action is unconditional. Later stops assume earlier work succeeds. */
    public record Plan(List<Stop> stops, List<Blocked> blocked) {
        public Plan {
            stops = List.copyOf(stops);
            blocked = List.copyOf(blocked);
        }

        public boolean complete() {
            return stops.isEmpty() && blocked.isEmpty();
        }
    }

    private final Map<String, Work> pending = new LinkedHashMap<>();
    private final Set<String> done = new HashSet<>();
    private final Set<Work> stalled = new HashSet<>();
    private Work uncertain;

    /** Replacing an unfinished action preserves references to its logical id. */
    public void put(Work work) {
        if (done.contains(work.id()) || uncertain != null && uncertain.id().equals(work.id())) {
            throw new IllegalStateException("不能覆盖已完成或待核对的工作");
        }
        pending.put(work.id(), work);
    }

    public void remove(String id) {
        if (uncertain != null && uncertain.id().equals(id)) {
            throw new IllegalStateException("请先核对本次执行结果");
        }
        pending.remove(id);
    }

    /** Report the exact action that ran. Resolve an uncertain receipt before continuing. */
    public void report(Work work, Result result) {
        Objects.requireNonNull(result);
        if (!work.equals(pending.get(work.id())) || uncertain != null && !work.equals(uncertain)) {
            throw new IllegalStateException("执行结果与当前待核对或待办工作不符");
        }
        uncertain = null;
        switch (result) {
            case DONE -> {
                done.add(work.id());
                pending.remove(work.id());
            }
            case NO_PROGRESS -> stalled.add(work);
            case UNCONFIRMED -> uncertain = work;
        }
    }

    public Plan plan(BlockPosition start, int freeSlots) {
        Objects.requireNonNull(start);
        if (freeSlots < 0) {
            throw new IllegalArgumentException("可用空位不能为负数");
        }
        if (uncertain != null) {
            return new Plan(List.of(), List.of(new Blocked(uncertain, Reason.UNCONFIRMED)));
        }
        return new Preview(start, freeSlots).build();
    }

    private final class Preview {
        private final Map<String, Work> left = new LinkedHashMap<>(pending);
        private final Set<String> satisfied = new HashSet<>(done);
        private final List<Stop> stops = new ArrayList<>();
        private final List<Work> atStand = new ArrayList<>();
        private BlockPosition cursor;
        private long space;

        Preview(BlockPosition start, int freeSlots) {
            cursor = start;
            space = freeSlots;
        }

        Plan build() {
            while (!left.isEmpty()) {
                var ready = left.values().stream().filter(this::ready).toList();
                boolean safety = safetyPending();
                if (!safety && ready.stream().anyMatch(w -> localFinish(w, cursor))) {
                    visit(cursor, Timing.DIRECT);
                    continue;
                }
                var timing = ready.stream().filter(w -> fits(w)
                        && (!safety || w.timing() == Timing.SAFETY))
                        .map(Work::timing).min(Timing::compareTo).orElse(null);
                if (timing == null) {
                    break;
                }
                var points = ready.stream().filter(w -> w.timing() == timing && fits(w))
                        .map(Work::stand).distinct().toList();
                for (var point : RouteOrder.from(cursor, points)) {
                    if (left.values().stream().noneMatch(w -> w.timing() == timing
                            && w.stand().equals(point) && ready(w) && fits(w))) {
                        continue;
                    }
                    if (timing == Timing.DIRECT) {
                        collectOnWay(ready, point);
                    }
                    visit(point, timing);
                }
            }
            finishStand();
            var blocked = left.values().stream().map(w -> new Blocked(w, reason(w))).toList();
            return new Plan(stops, blocked);
        }

        private boolean safetyPending() {
            return left.values().stream().anyMatch(w -> w.timing() == Timing.SAFETY);
        }

        private Reason reason(Work work) {
            if (stalled.contains(work)) {
                return Reason.NO_PROGRESS;
            }
            if (work.requires().stream().anyMatch(id -> !done.contains(id)
                    && !pending.containsKey(id))) {
                return Reason.MISSING_DEPENDENCY;
            }
            if (!satisfied.containsAll(work.requires())) {
                return Reason.WAITING_FOR_DEPENDENCY;
            }
            if (!fits(work)) {
                return Reason.NO_SPACE;
            }
            return Reason.SAFETY_PENDING;
        }

        private boolean fits(Work work) {
            return work.slots() <= space;
        }

        private boolean ready(Work work) {
            return !stalled.contains(work) && satisfied.containsAll(work.requires());
        }

        private boolean localFinish(Work work, BlockPosition point) {
            return work.stand().equals(point) && work.timing() == Timing.FOLLOW_UP
                    && work.slots() <= 0;
        }

        private void collectOnWay(List<Work> ready, BlockPosition point) {
            // An incidental pickup must never take space needed by direct work.
            long reserved = ready.stream().filter(w -> w.timing() == Timing.DIRECT
                    && left.containsKey(w.id())).mapToLong(w -> Math.max(0, w.slots())).sum();
            var from = cursor;
            ready.stream().filter(w -> w.timing() == Timing.SUPPLY && left.containsKey(w.id()))
                    .filter(w -> RouteOrder.onSegment(from, w.stand(), point))
                    .sorted(Comparator.comparingDouble(w -> RouteOrder.distance(from, w.stand())))
                    .forEach(w -> {
                        if (space - w.slots() >= reserved) {
                            append(w);
                        }
                    });
        }

        private void visit(BlockPosition point, Timing timing) {
            // Recheck dependencies before leaving a stand. A pickup may unlock a local delivery.
            while (true) {
                var local = left.values().stream().filter(w -> w.stand().equals(point))
                        .filter(w -> w.timing() == timing
                                || timing != Timing.SAFETY && localFinish(w, point))
                        .filter(this::ready)
                        .sorted(Comparator.comparing((Work w) -> w.slots() > 0)
                                .thenComparing(Work::timing).thenComparingInt(Work::slots))
                        .toList();
                if (local.isEmpty() || !fits(local.getFirst())) {
                    return;
                }
                for (var work : local) {
                    if (fits(work)) {
                        append(work);
                    }
                }
            }
        }

        private void append(Work work) {
            left.remove(work.id());
            satisfied.add(work.id());
            space -= work.slots();
            if (!cursor.equals(work.stand())) {
                finishStand();
                cursor = work.stand();
            }
            atStand.add(work);
        }

        private void finishStand() {
            if (!atStand.isEmpty()) {
                stops.add(new Stop(cursor, atStand));
                atStand.clear();
            }
        }
    }
}
