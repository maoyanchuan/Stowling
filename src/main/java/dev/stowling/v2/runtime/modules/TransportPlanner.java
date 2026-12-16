package dev.stowling.v2.runtime.modules;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Result;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Timing;
import dev.stowling.v2.runtime.modules.GlobalRoutePlanner.Work;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Rolling multi-trip preview. Balances are planning inputs, never warehouse records. */
public final class TransportPlanner {
    private static final int PREVIEW_LIMIT = 256;

    public enum Kind {
        LOAD, SUPPLY, DELIVER
    }

    public enum Status {
        FINISHED, MORE, NO_SPACE, NO_PROGRESS, UNCONFIRMED
    }

    /** One stack-compatible shipment. An optional supply occupies one slot until delivery. */
    public record Cargo(String id, int stackSize, int carried, Map<BlockPosition, Integer> sources,
            BlockPosition destination, BlockPosition supply) {
        public Cargo {
            Objects.requireNonNull(destination);
            if (id.isBlank() || stackSize < 1 || carried < 0) {
                throw new IllegalArgumentException("货物标识、堆叠上限或随身数量无效");
            }
            var stock = new LinkedHashMap<BlockPosition, Integer>();
            sources.forEach((stand, count) -> {
                if (count < 0) {
                    throw new IllegalArgumentException("待取数量不能为负数");
                }
                if (count > 0) {
                    stock.put(Objects.requireNonNull(stand), count);
                }
            });
            sources = Collections.unmodifiableMap(stock);
        }

        int slots() {
            return Math.ceilDiv(carried, stackSize);
        }

        Cargo moved(Action action, int count) {
            if (action.kind() == Kind.DELIVER) {
                return new Cargo(id, stackSize, carried - count, sources, destination, supply);
            }
            var stock = new LinkedHashMap<>(sources);
            stock.compute(action.stand(), (p, n) -> n - count);
            return new Cargo(id, stackSize, Math.addExact(carried, count), stock,
                    destination, supply);
        }
    }

    public record Action(int trip, Kind kind, String id, BlockPosition stand, int count) {}

    /** Status describes what follows the preview, assuming every action succeeds. */
    public record Plan(List<Action> actions, Status status) {
        public Plan {
            actions = List.copyOf(actions);
        }

        public boolean complete() {
            return actions.isEmpty() && status == Status.FINISHED;
        }
    }

    private record Attempt(Kind kind, String id, BlockPosition stand) {}

    private final State live = new State();
    private final Set<Attempt> failed = new HashSet<>();
    private Action offered;
    private boolean uncertain;

    TransportPlanner(List<Cargo> cargo) {
        for (var item : cargo) {
            if (live.goods.putIfAbsent(item.id(), item) != null) {
                throw new IllegalArgumentException("货物标识重复");
            }
        }
    }

    /** Replace an observed balance or change a destination/requirement discovered in transit. */
    public void update(Cargo item) {
        if (uncertain || live.supplied.contains(item.id())
                && (item.carried() == 0 || !Objects.equals(item.supply(),
                        live.goods.get(item.id()).supply()))) {
            throw new IllegalStateException("请先核对在途货物或已取的补给");
        }
        var old = live.goods.put(item.id(), item);
        if (item.carried() == 0) {
            live.combined.remove(item.id());
            live.remainder.remove(item.id());
        }
        if (old != null && (!Objects.equals(item.supply(), old.supply())
                || !item.destination().equals(old.destination()))) {
            live.postponed.removeIf(a -> a.id().equals(item.id()));
        }
        offered = null;
    }

    /** Both capacities exclude locked/reserved slots. Total includes cargo slots. */
    public Plan plan(BlockPosition start, int cargoFree, int totalFree) {
        Objects.requireNonNull(start);
        if (cargoFree < 0 || totalFree < cargoFree) {
            throw new IllegalArgumentException("普通货空位不能超过全部可用空位");
        }
        if (uncertain) {
            return new Plan(List.of(), Status.UNCONFIRMED);
        }
        var simulation = new State(live);
        var actions = new ArrayList<Action>();
        var position = start;
        var status = Status.MORE;
        while (actions.size() < PREVIEW_LIMIT) {
            var action = simulation.next(position, cargoFree, totalFree);
            if (action == null) {
                status = simulation.status();
                break;
            }
            actions.add(action);
            position = action.stand();
            int cargoChange = simulation.apply(action, action.count());
            cargoFree += cargoChange;
            totalFree += cargoChange;
            if (action.kind() == Kind.SUPPLY) {
                totalFree--;
            } else if (action.kind() == Kind.DELIVER
                    && simulation.goods.get(action.id()).supply() != null) {
                totalFree++;
            }
        }
        offered = actions.isEmpty() ? null : actions.getFirst();
        return new Plan(actions, status);
    }

    /** Only the first action of the latest preview may be acknowledged, exactly once. */
    public void report(Action action, Result result, int confirmed) {
        Objects.requireNonNull(result);
        if (action == null || action != offered) {
            throw new IllegalStateException("请核对本次运输安排");
        }
        if (confirmed < 0 || confirmed > action.count()
                || (result == Result.DONE) != (confirmed > 0)) {
            throw new IllegalArgumentException("实收数量与本次运输结果不符");
        }
        uncertain = result == Result.UNCONFIRMED;
        if (uncertain) {
            return;
        }
        if (result == Result.NO_PROGRESS) {
            var attempt = new Attempt(action.kind(), action.id(), action.stand());
            if (action.kind() == Kind.LOAD) {
                failed.add(attempt);
            } else {
                live.trip = action.trip();
                live.loading = false;
                if (live.combined.contains(action.id()) || live.supplied.contains(action.id())) {
                    failed.add(attempt);
                } else {
                    // A new trip starts only after an actual refill, never just by walking back.
                    live.postponed.add(attempt);
                }
            }
        } else {
            live.apply(action, confirmed);
        }
        offered = null;
    }

    private final class State {
        private final Map<String, Cargo> goods = new LinkedHashMap<>();
        private final Set<String> supplied = new HashSet<>();
        private final Set<String> remainder = new HashSet<>();
        private final Set<String> combined = new HashSet<>();
        private final Set<Attempt> postponed = new HashSet<>();
        private int trip;
        private boolean loading;

        State() {}

        State(State other) {
            goods.putAll(other.goods);
            supplied.addAll(other.supplied);
            remainder.addAll(other.remainder);
            postponed.addAll(other.postponed);
            trip = other.trip;
            loading = other.loading;
            combined.addAll(other.combined);
        }

        private boolean carrying() {
            return goods.values().stream().anyMatch(c -> c.carried() > 0);
        }

        private boolean needsSupply(Cargo c) {
            return c.supply() != null && !supplied.contains(c.id());
        }

        private boolean usable(Cargo c) {
            return !failed.contains(new Attempt(Kind.DELIVER, c.id(), c.destination()))
                    && !(needsSupply(c) && failed.contains(
                            new Attempt(Kind.SUPPLY, c.id(), c.supply())));
        }

        private boolean direct(Cargo c) {
            return c.carried() > 0 && usable(c) && c.supply() == null
                    && !remainder.contains(c.id()) && !waiting(c);
        }

        private boolean waiting(Cargo c) {
            return postponed.contains(new Attempt(Kind.DELIVER, c.id(), c.destination()))
                    || needsSupply(c) && postponed.contains(
                            new Attempt(Kind.SUPPLY, c.id(), c.supply()));
        }

        private Status status() {
            if (!carrying() && goods.values().stream().allMatch(c -> c.sources().isEmpty())) {
                return Status.FINISHED;
            }
            return failed.isEmpty() && postponed.isEmpty() ? Status.NO_SPACE : Status.NO_PROGRESS;
        }

        private Action next(BlockPosition from, int cargoFree, int totalFree) {
            boolean empty = !carrying();
            boolean atSource = trip == 0 && goods.values().stream()
                    .anyMatch(c -> c.sources().containsKey(from));
            boolean refill = !empty && !loading && !atSource;
            boolean direct = goods.values().stream().anyMatch(this::direct);
            if (!refill || !direct && combined.isEmpty() && supplied.isEmpty()) {
                var pickup = pickup(from, Math.min(cargoFree, totalFree), totalFree, refill);
                if (pickup != null) {
                    return pickup;
                }
            }
            return empty ? null : delivery(from, totalFree);
        }

        private record Choice(Action action, int priority, double distance) {}

        private Action pickup(BlockPosition from, int free, int total, boolean refill) {
            var options = new ArrayList<Choice>();
            boolean canUnload = goods.values().stream().anyMatch(this::direct);
            var held = goods.values().stream().filter(c -> c.carried() > 0).toList();
            int number = loading ? trip : trip + 1;
            if (refill && trip == 0) {
                number = 2;
            }
            for (var c : goods.values()) {
                if (!usable(c) || c.sources().isEmpty()) {
                    continue;
                }
                int reserve = needsSupply(c) && !canUnload ? 1 : 0;
                int slots = Math.min(free, total - reserve);
                long capacity = ((long) c.slots() + slots) * c.stackSize() - c.carried();
                capacity = Math.min(capacity, Integer.MAX_VALUE - c.carried());
                if (slots < 0 || capacity <= 0) {
                    continue;
                }
                double nearby = held.stream().mapToDouble(other ->
                        RouteOrder.distance(other.destination(), c.destination()))
                        .min().orElse(Double.POSITIVE_INFINITY);
                for (var source : c.sources().entrySet()) {
                    var stand = source.getKey();
                    if (failed.contains(new Attempt(Kind.LOAD, c.id(), stand))
                            || refill && !worthCombining(from, stand, c, held)) {
                        continue;
                    }
                    var action = new Action(number, Kind.LOAD, c.id(), stand,
                            (int) Math.min(capacity, source.getValue()));
                    int priority = c.carried() > 0 ? 0 : nearby == 0 ? 1 : 2;
                    double travel = RouteOrder.distance(from, stand);
                    options.add(new Choice(action, priority, travel + (Double.isFinite(nearby)
                            ? nearby : RouteOrder.distance(stand, c.destination()))));
                }
            }
            return options.stream().min(Comparator.comparingInt(Choice::priority)
                    .thenComparingDouble(Choice::distance)).map(Choice::action).orElse(null);
        }

        private boolean worthCombining(BlockPosition from, BlockPosition source, Cargo next,
                List<Cargo> carried) {
            for (var held : carried) {
                if (!usable(held)) {
                    continue;
                }
                if (waiting(held)) {
                    return true;
                }
                var target = held.destination();
                var via = needsSupply(held) ? held.supply() : target;
                if (needsSupply(held) && RouteOrder.onSegment(from, via, target)
                        && !RouteOrder.onSegment(from, source, via)) {
                    continue;
                }
                double separate = RouteOrder.distance(from, via)
                        + RouteOrder.distance(via, target) + RouteOrder.distance(target, source)
                        + RouteOrder.distance(source, next.destination());
                double together = RouteOrder.distance(from, source)
                        + RouteOrder.distance(source, via) + RouteOrder.distance(via, target)
                        + RouteOrder.distance(target, next.destination());
                if (together < separate || held.id().equals(next.id())
                        && Math.abs(together - separate) < 1e-7) {
                    return true;
                }
            }
            return false;
        }

        private Action delivery(BlockPosition from, int totalFree) {
            var route = new GlobalRoutePlanner();
            var work = new LinkedHashMap<String, Action>();
            int number = Math.max(1, trip);
            boolean hasDirect = goods.values().stream().anyMatch(this::direct);
            for (var c : goods.values()) {
                if (c.carried() == 0 || !usable(c) || waiting(c)
                        || hasDirect && remainder.contains(c.id())) {
                    continue;
                }
                String supply = "s/" + c.id();
                String send = "d/" + c.id();
                if (needsSupply(c)) {
                    route.put(new Work(supply, c.supply(), Timing.SUPPLY, 1, Set.of()));
                    work.put(supply, new Action(number, Kind.SUPPLY, c.id(), c.supply(), 1));
                }
                var timing = direct(c) ? Timing.DIRECT : Timing.FOLLOW_UP;
                int freed = c.slots() + (c.supply() == null ? 0 : 1);
                route.put(new Work(send, c.destination(), timing, -freed,
                        needsSupply(c) ? Set.of(supply) : Set.of()));
                work.put(send, new Action(number, Kind.DELIVER, c.id(), c.destination(),
                        c.carried()));
            }
            var stops = route.plan(from, totalFree).stops();
            return stops.isEmpty() ? null : work.get(stops.getFirst().work().getFirst().id());
        }

        /** Return the projected change in free cargo slots. */
        private int apply(Action action, int count) {
            var c = goods.get(action.id());
            if (action.kind() == Kind.LOAD && !loading) {
                if (action.trip() > 1) {
                    goods.values().stream().filter(g -> g.carried() > 0)
                            .map(Cargo::id).forEach(combined::add);
                }
                remainder.clear();
                postponed.clear();
            }
            trip = action.trip();
            loading = action.kind() == Kind.LOAD;
            if (action.kind() == Kind.SUPPLY) {
                supplied.add(c.id());
                return 0;
            }
            var updated = c.moved(action, count);
            goods.put(c.id(), updated);
            if (action.kind() == Kind.DELIVER) {
                if (updated.carried() == 0) {
                    supplied.remove(c.id());
                    remainder.remove(c.id());
                    combined.remove(c.id());
                } else {
                    remainder.add(c.id());
                }
            }
            return c.slots() - updated.slots();
        }
    }
}
