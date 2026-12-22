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

    /** Unlocked empty slots, after any reservations for work outside this plan. */
    public record Space(int main, int hotbar) {
        public Space {
            if (main < 0 || main > 27 || hotbar < 0 || hotbar > 9)
                throw new IllegalArgumentException("背包空位超出范围");
        }
    }

    /** Slack belongs to main-inventory stacks only. Visits after the first are conditional estimates. */
    public record Handling(int slack, int workSlots, int openings, int boxCycles, List<BlockPosition> visits) {
        public Handling {
            visits = List.copyOf(visits);
            if (slack < 0 || workSlots < 0 || openings < 0 || boxCycles < 0)
                throw new IllegalArgumentException("搬运需求不能为负数");
        }
    }

    /** Choose a single permitted supply source. Compare the onward route, not just distance to stock.
     * With direct work pending only an incidental visit is allowed. */
    public static <T> T supplyStop(BlockPosition from, List<T> candidates,
            java.util.function.Function<T, BlockPosition> stand, BlockPosition direct,
            List<BlockPosition> remaining, int available) {
        if (available <= 0) return null;
        T best = null;
        double shortest = Double.POSITIVE_INFINITY;
        var stops = remaining.stream().distinct().toList();
        for (T candidate : candidates) {
            var point = stand.apply(candidate);
            if (direct != null && !RouteOrder.onSegment(from, point, direct)) continue;
            double cost = RouteOrder.distance(from, point);
            if (direct == null) {
                for (var stop : RouteOrder.from(point, stops)) {
                    cost += RouteOrder.distance(point, stop);
                    point = stop;
                }
            }
            if (cost < shortest) {
                shortest = cost;
                best = candidate;
            }
        }
        return best;
    }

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
    private Map<String, Handling> handling = Map.of();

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

    // A temporary constraint can hide an in-flight balance without cancelling its receipts.
    void manifest(List<Cargo> available, Set<String> suspended) {
        var ids = new HashSet<String>();
        for (var item : available) {
            ids.add(item.id());
            update(item);
        }
        live.goods.keySet().retainAll(ids);
        ids.addAll(suspended);
        live.combined.retainAll(ids);
        live.remainder.retainAll(ids);
        live.postponed.removeIf(a -> !ids.contains(a.id()));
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
        handling = Map.of();
        return offer(preview(start, cargoFree, totalFree, null, null));
    }

    /** Compare complete rollouts from alternative first loads. Never compare different truncated horizons. */
    public Plan plan(BlockPosition start, Space space, Map<String, Handling> requirements) {
        Objects.requireNonNull(start);
        if (uncertain) return new Plan(List.of(), Status.UNCONFIRMED);
        handling = Map.copyOf(requirements);
        int total = space.main() + space.hotbar();
        var choices = new ArrayList<Action>();
        var best = preview(start, space.main(), total, null, choices);
        if (!best.actions().isEmpty() && best.status() != Status.MORE) {
            double cost = seconds(start, best);
            // Bound the extra work on the game thread for large manifests.
            int trials = Math.min(8, 256 / Math.max(1, best.actions().size() * live.goods.size()));
            for (var alternative : choices.stream().distinct().filter(a -> !a.equals(choices.getFirst()))
                    .limit(trials).toList()) {
                var plan = preview(start, space.main(), total, alternative, null);
                if (plan.status() != Status.FINISHED) continue;
                double time = seconds(start, plan);
                if (best.status() != Status.FINISHED || time + 1e-7 < cost) {
                    best = plan;
                    cost = time;
                }
            }
        }
        return offer(best);
    }

    // Unknown destinations still require real stack slack and work space, but
    // cannot be scored as completed journeys before their first observation.
    Plan rolling(BlockPosition start, Space space, Map<String, Handling> requirements) {
        if (uncertain) return new Plan(List.of(), Status.UNCONFIRMED);
        handling = Map.copyOf(requirements);
        return offer(preview(start, space.main(), space.main() + space.hotbar(), null, null));
    }

    private Plan offer(Plan plan) {
        offered = plan.actions().isEmpty() ? null : plan.actions().getFirst();
        return plan;
    }

    // Relative estimates in seconds. Changing the number of visits or box operations changes the score.
    private double seconds(BlockPosition from, Plan plan) {
        double seconds = 0;
        Action previous = null;
        for (var action : plan.actions()) {
            seconds += RouteOrder.distance(from, action.stand()) / 4.3;
            boolean shared = previous != null && previous.kind() == action.kind() && from.equals(action.stand());
            if (!shared) seconds += 0.45;
            from = action.stand();
            var work = handling.get(action.id());
            if (action.kind() == Kind.DELIVER && work != null) {
                seconds += Math.max(0, work.openings() - 1) * 0.45 + work.boxCycles() * 2.5;
                for (var visit : work.visits()) {
                    seconds += RouteOrder.distance(from, visit) / 4.3;
                    from = visit;
                }
            }
            previous = action;
        }
        return seconds;
    }

    private Plan preview(BlockPosition start, int cargoFree, int totalFree, Action first, List<Action> choices) {
        var simulation = new State(live);
        handling.forEach((id, work) -> simulation.slack.put(id, work.slack()));
        var actions = new ArrayList<Action>();
        var position = start;
        var status = Status.MORE;
        while (actions.size() < PREVIEW_LIMIT) {
            simulation.choices = actions.isEmpty() ? choices : null;
            var action = actions.isEmpty() && first != null ? first : simulation.next(position, cargoFree, totalFree);
            if (action == null) {
                status = simulation.status();
                break;
            }
            actions.add(action);
            position = action.stand();
            var work = handling.get(action.id());
            if (work != null && action.kind() == Kind.DELIVER && !work.visits().isEmpty())
                position = work.visits().getLast();
            int change = simulation.apply(action, action.count());
            cargoFree += change;
            totalFree += change;
            if (action.kind() == Kind.SUPPLY) {
                if (totalFree == cargoFree) {
                    simulation.mainLoans.add(action.id());
                    cargoFree--;
                }
                totalFree--;
            } else if (action.kind() == Kind.DELIVER && simulation.goods.get(action.id()).supply() != null) {
                if (simulation.mainLoans.remove(action.id())) cargoFree++;
                totalFree++;
            }
        }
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

    /** One physical opening. Never borrow a line from a later simulated trip. */
    Map<String, Integer> batch(Map<String, Integer> stock, Space space) {
        if (offered == null || offered.kind() != Kind.LOAD || uncertain)
            throw new IllegalStateException("没有待执行的取货安排");
        var request = new LinkedHashMap<String, Integer>();
        var order = new java.util.LinkedHashSet<String>();
        order.add(offered.id());
        order.addAll(stock.keySet());
        int free = space.main();
        int reserve = live.goods.values().stream().filter(c -> c.carried() > 0)
                .map(c -> handling.get(c.id())).filter(Objects::nonNull)
                .mapToInt(Handling::workSlots).max().orElse(0);
        for (var id : order) {
            var c = live.goods.get(id);
            if (c == null || !live.usable(c) || failed.contains(new Attempt(Kind.LOAD, id, offered.stand()))) continue;
            int count = Math.min(stock.getOrDefault(id, 0), c.sources().getOrDefault(offered.stand(), 0));
            if (id.equals(offered.id())) count = Math.min(count, offered.count());
            var work = handling.get(id);
            int keep = Math.max(reserve, work == null ? 0 : work.workSlots());
            int slots = Math.min(free, free + space.hotbar() - keep);
            if (slots < 0) continue;
            int slack = work == null ? c.slots() * c.stackSize() - c.carried() : work.slack();
            int amount = (int) Math.min(count, slack + (long) slots * c.stackSize());
            if (amount <= 0) continue;
            request.put(id, amount);
            free -= Math.ceilDiv(Math.max(0, amount - slack), c.stackSize());
            reserve = keep;
        }
        return Collections.unmodifiableMap(request);
    }

    void reportBatch(Map<String, Integer> request, Map<String, Integer> received) {
        if (offered == null || offered.kind() != Kind.LOAD || uncertain || !request.containsKey(offered.id()))
            throw new IllegalStateException("请核对本次取货清单");
        received.forEach((id, n) -> {
            if (n < 0 || n > request.getOrDefault(id, -1))
                throw new IllegalArgumentException("实收超出本次取货清单");
        });
        var first = offered;
        request.forEach((id, count) -> {
            offered = new Action(first.trip(), Kind.LOAD, id, first.stand(), count);
            int n = received.getOrDefault(id, 0);
            report(offered, n > 0 ? Result.DONE : Result.NO_PROGRESS, n);
        });
    }

    private final class State {
        private final Map<String, Cargo> goods = new LinkedHashMap<>();
        private final Set<String> supplied = new HashSet<>();
        private final Set<String> remainder = new HashSet<>();
        private final Set<String> combined = new HashSet<>();
        private final Set<Attempt> postponed = new HashSet<>();
        private final Map<String, Integer> slack = new LinkedHashMap<>();
        private final Set<String> mainLoans = new HashSet<>();
        private List<Action> choices;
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
            if (goods.values().stream().noneMatch(c -> !c.sources().isEmpty())) return null;
            var options = new ArrayList<Choice>();
            boolean canUnload = goods.values().stream().anyMatch(this::direct);
            var held = goods.values().stream().filter(c -> c.carried() > 0).toList();
            int reserveHeld = held.stream().map(holding -> handling.get(holding.id()))
                    .filter(Objects::nonNull).mapToInt(Handling::workSlots).max().orElse(0);
            var pending = refill ? held.stream().filter(this::usable).toList() : List.<Cargo>of();
            if (refill && pending.isEmpty()) return null;
            // Preview one common finish for all candidate pickups, not one return per item.
            boolean compare = refill && pending.stream().noneMatch(this::waiting);
            var finish = compare ? estimate(from, total, pending, null) : null;
            int number = loading ? trip : trip + 1;
            if (refill && trip == 0) {
                number = 2;
            }
            for (var c : goods.values()) {
                if (!usable(c) || c.sources().isEmpty()) {
                    continue;
                }
                int reserve = needsSupply(c) && !canUnload ? 1 : 0;
                var work = handling.get(c.id());
                reserve = Math.max(reserve, Math.max(reserveHeld, work == null ? 0 : work.workSlots()));
                int slots = Math.min(free, total - reserve);
                long capacity = (long) slots * c.stackSize()
                        + slack.getOrDefault(c.id(), c.slots() * c.stackSize() - c.carried());
                capacity = Math.min(capacity, Integer.MAX_VALUE - c.carried());
                if (slots < 0 || capacity <= 0) {
                    continue;
                }
                double nearby = held.stream().mapToDouble(other ->
                        RouteOrder.distance(other.destination(), c.destination()))
                        .min().orElse(Double.POSITIVE_INFINITY);
                for (var source : c.sources().entrySet()) {
                    var stand = source.getKey();
                    if (failed.contains(new Attempt(Kind.LOAD, c.id(), stand))) {
                        continue;
                    }
                    var action = new Action(number, Kind.LOAD, c.id(), stand,
                            (int) Math.min(capacity, source.getValue()));
                    int priority = c.carried() > 0 ? 0 : nearby == 0 ? 1 : 2;
                    double travel = RouteOrder.distance(from, stand);
                    double cost = travel + (Double.isFinite(nearby) ? nearby : onward(stand, c));
                    if (compare) {
                        if (pending.stream().anyMatch(item -> needsSupply(item)
                                && RouteOrder.onSegment(from, item.supply(), item.destination())
                                && !RouteOrder.onSegment(from, stand, item.supply()))) continue;
                        var loaded = new Cargo(c.id(), c.stackSize(), c.carried() + action.count(),
                                Map.of(), c.destination(), c.supply());
                        int space = total - (slack.containsKey(c.id()) ? Math.ceilDiv(
                                Math.max(0, action.count() - slack.get(c.id())), c.stackSize()) : loaded.slots() - c.slots());
                        var combined = estimate(stand, space, pending, loaded);
                        cost = travel + combined.distance();
                        double separate = finish.distance() + RouteOrder.distance(finish.end(), stand)
                                + onward(stand, c);
                        if (!Double.isFinite(cost) || cost > separate + 1e-7
                                || c.carried() == 0 && cost >= separate - 1e-7) continue;
                    }
                    options.add(new Choice(action, priority, cost));
                }
            }
            var rank = Comparator.comparingInt(Choice::priority).thenComparingDouble(Choice::distance);
            if (choices != null) {
                options.stream().sorted(rank).map(Choice::action).forEach(choices::add);
                if (!choices.isEmpty() && refill) {
                    var finishFirst = delivery(from, total);
                    if (finishFirst != null) choices.add(finishFirst);
                }
            }
            return options.stream().min(rank).map(Choice::action).orElse(null);
        }

        private double onward(BlockPosition source, Cargo c) {
            var via = needsSupply(c) ? c.supply() : c.destination();
            return RouteOrder.distance(source, via) + RouteOrder.distance(via, c.destination());
        }

        private record Journey(BlockPosition end, double distance) {}

        // Refill starts a new trip and releases prior partial balances. Run the
        // same stop planner as execution without changing stock or retry state.
        private Journey estimate(BlockPosition start, int space, List<Cargo> pending, Cargo loaded) {
            var route = new GlobalRoutePlanner();
            for (var c : pending) {
                if (loaded == null || !c.id().equals(loaded.id())) {
                    addStops(route, c, loaded == null ? direct(c) : c.supply() == null);
                }
            }
            if (loaded != null) addStops(route, loaded, loaded.supply() == null);
            var plan = route.plan(start, space);
            if (!plan.blocked().isEmpty()) return new Journey(start, Double.POSITIVE_INFINITY);
            double distance = 0;
            var cursor = start;
            for (var stop : plan.stops()) {
                distance += RouteOrder.distance(cursor, stop.stand());
                cursor = stop.stand();
            }
            return new Journey(cursor, distance);
        }

        private void addStops(GlobalRoutePlanner route, Cargo c, boolean direct) {
            String supply = "s/" + c.id();
            if (needsSupply(c)) {
                route.put(new Work(supply, c.supply(), Timing.SUPPLY, 1, Set.of()));
            }
            int freed = c.slots() + (c.supply() == null ? 0 : 1);
            route.put(new Work("d/" + c.id(), c.destination(), direct ? Timing.DIRECT : Timing.FOLLOW_UP,
                    -freed, needsSupply(c) ? Set.of(supply) : Set.of()));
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
                addStops(route, c, direct(c));
                if (needsSupply(c)) {
                    work.put("s/" + c.id(), new Action(number, Kind.SUPPLY, c.id(), c.supply(), 1));
                }
                work.put("d/" + c.id(), new Action(number, Kind.DELIVER, c.id(), c.destination(),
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
            if (slack.containsKey(c.id())) {
                if (action.kind() == Kind.LOAD) {
                    int spare = slack.get(c.id());
                    int slots = Math.ceilDiv(Math.max(0, count - spare), c.stackSize());
                    slack.put(c.id(), spare + slots * c.stackSize() - count);
                    return -slots;
                }
                slack.put(c.id(), 0);
            }
            return c.slots() - updated.slots();
        }
    }
}
