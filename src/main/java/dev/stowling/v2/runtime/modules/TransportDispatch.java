package dev.stowling.v2.runtime.modules;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TransportPlanner.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

/** One order across observations. Inventory and legal operations stay with the caller. */
public final class TransportDispatch {
    private final TransportPlanner planner = GlobalRoutePlanner.transport(List.of());
    private final Set<String> deferred = new LinkedHashSet<>();
    private final Set<String> carriedOver = new HashSet<>();
    private boolean returning, refilled;
    private Space space;
    private Action offered;
    private Map<String, Integer> batch;

    public Action next(BlockPosition here, Space free, List<Cargo> available,
            Map<String, Handling> requirements, boolean comparable) {
        space = free;
        batch = null;
        planner.manifest(available, deferred);
        var plan = comparable ? planner.plan(here, free, requirements) : planner.rolling(here, free, requirements);
        offered = plan.actions().isEmpty() ? null : plan.actions().getFirst();
        return offered;
    }

    public Map<String, Integer> pickup(Map<String, Integer> stock) {
        batch = planner.batch(stock, space);
        return batch;
    }

    public void cargoReceived() {
        if (hasBalance()) refilled = true;
    }

    public void loaded(Map<String, Integer> received) {
        if (batch != null) planner.reportBatch(batch, received);
        else confirm(received.getOrDefault(offered.id(), 0));
        batch = null;
        offered = null;
        if (!received.isEmpty()) cargoReceived();
    }

    public void confirm(int count) {
        planner.report(offered, count > 0 ? GlobalRoutePlanner.Result.DONE
                : GlobalRoutePlanner.Result.NO_PROGRESS, count);
        offered = null;
    }

    public void uncertain() {
        if (offered != null) planner.report(offered, GlobalRoutePlanner.Result.UNCONFIRMED, 0);
    }

    public boolean returning() { return returning; }
    public boolean hasBalance() { return !carriedOver.isEmpty(); }
    public boolean comparingRefill() { return hasBalance() && !refilled; }
    public Set<String> deferred() { return Collections.unmodifiableSet(deferred); }

    public boolean defer(String id) {
        if (returning) return false;
        deferred.add(id);
        return true;
    }

    public void requireSettlement(String id) { carriedOver.add(id); }

    public void supplyChanged(String id, boolean moreAvailable) {
        if (moreAvailable && !carriedOver.contains(id)) returning = false;
    }

    public void clearPass() {
        deferred.clear();
        carriedOver.clear();
        returning = refilled = false;
    }

    public enum Continuation { SETTLE, REFILL, END }

    /** Only request a fresh rollout when there is a balance eligible for another load. */
    public Continuation afterDirect(Set<String> remaining, boolean stopping, boolean yielding,
            Supplier<Action> compare) {
        deferred.retainAll(remaining);
        if (!deferred.isEmpty() && (stopping || !returning && !yielding)) {
            boolean due = stopping || deferred.stream().anyMatch(carriedOver::contains);
            var choice = due ? null : compare.get();
            if (due || choice == null || choice.kind() != Kind.LOAD) {
                deferred.removeIf(id -> stopping || !due || carriedOver.contains(id));
                returning = true;
                return Continuation.SETTLE;
            }
        }
        returning = refilled = false;
        carriedOver.clear();
        carriedOver.addAll(remaining);
        if (deferred.isEmpty() || yielding) return Continuation.END;
        deferred.clear();
        return Continuation.REFILL;
    }

    /** A legal consolidation step supplied by the storage policy. */
    public record Packing(String id, int held, long available, int required, int capacity) {}

    public static String packing(List<Packing> choices) {
        return choices.stream().filter(p -> p.available() >= p.required() && p.capacity() >= p.required())
                .min(Comparator.comparingInt(p -> Math.max(0, p.required() - p.held())))
                .map(Packing::id).orElse(null);
    }

    public boolean continuePacking(BlockPosition here, List<BlockPosition> candidates,
            BlockPosition destination, int free) {
        return returning && free > 0 && firstBefore(here, candidates, Function.identity(), List.of(destination)) != null;
    }

    public static String pool(Map<String, Integer> donors, Map<String, Long> totals,
            Set<String> carried, int free) {
        return donors.keySet().stream().filter(k -> carried.contains(k) || donors.get(k) > 1 && free >= 2)
                .max(Comparator.comparing((String k) -> carried.contains(k))
                        .thenComparingLong(totals::get).thenComparing(Comparator.naturalOrder())).orElse(null);
    }

    /** A known stock limit or an unverified supply point. */
    public record Source<T>(T location, BlockPosition stand, int limit) {
        public Source {
            Objects.requireNonNull(location);
            Objects.requireNonNull(stand);
            if (limit <= 0) throw new IllegalArgumentException("补给数量必须为正数");
        }
    }

    public static <T> BlockPosition supplyStand(BlockPosition from, List<Source<T>> options,
            List<BlockPosition> destinations, int count) {
        var source = supply(from, options, null, destinations, count);
        return source == null ? null : source.stand();
    }

    public record Demand(int required, int held, Map<String, Integer> forecast,
            boolean inspectFirst, boolean usesSharedSupply, int workSlots) {
        public Demand {
            forecast = Collections.unmodifiableMap(new LinkedHashMap<>(forecast));
            if (required < 0 || held < 0 || workSlots < 0 || forecast.values().stream().anyMatch(n -> n <= 0))
                throw new IllegalArgumentException("补给需求无效");
        }
    }

    public record Visit<T>(T location, int count, int reserve, Set<String> forecasts) {
        public boolean inspection() { return count == 0; }
    }

    /** Select across permitted sources together. Prefer one complete opening on the route. */
    public static <T> Source<T> supply(BlockPosition from, List<Source<T>> options, BlockPosition direct,
            List<BlockPosition> destinations, int count) {
        var eligible = options.stream().filter(s -> direct == null || RouteOrder.onSegment(from, s.stand(), direct))
                .toList();
        int most = eligible.stream().mapToInt(s -> Math.min(count, s.limit())).max().orElse(0);
        return TransportPlanner.supplyStop(from, eligible.stream().filter(s -> s.limit() >= most).toList(),
                Source::stand, direct, destinations, count);
    }

    /** Resolve the next physical visit before releasing a delivery for execution. */
    public <T> Visit<T> beforeDelivery(BlockPosition from, List<Cargo> goods, Demand demand,
            List<Source<T>> sources, List<T> checks, Function<T, BlockPosition> stand) {
        if (offered == null || offered.kind() == Kind.LOAD) return null;
        boolean direct = offered.kind() == Kind.DELIVER;
        int free = space.main() + space.hotbar();
        int missing = Math.max(0, demand.required() - demand.held());
        int room = direct && !returning && demand.held() == 0 ? free - missing - 1 : 0;
        var forecasts = new LinkedHashMap<String, Integer>();
        for (var entry : demand.forecast().entrySet()) {
            if (room <= 0) break;
            int n = Math.min(room, entry.getValue());
            forecasts.put(entry.getKey(), n);
            room -= n;
        }
        boolean wait = direct && !returning && demand.inspectFirst() && !forecasts.containsKey(offered.id());
        int reserve = direct ? Math.max(demand.workSlots(), forecasts.isEmpty() ? 0 : 1) : 0;
        int wanted = Math.min(free - reserve, missing + forecasts.values().stream().mapToInt(Integer::intValue).sum());
        if (!wait && wanted > 0 && (direct || demand.usesSharedSupply())) {
            var destinations = goods.stream().map(Cargo::destination).toList();
            var source = supply(from, sources, direct ? offered.stand() : null, destinations, wanted);
            if (source != null) {
                int count = Math.min(wanted, source.limit());
                int extra = count - missing;
                var covered = new LinkedHashSet<String>();
                for (var entry : forecasts.entrySet()) {
                    if (extra <= 0) break;
                    covered.add(entry.getKey());
                    extra -= entry.getValue();
                }
                return new Visit<>(source.location(), count, reserve, Set.copyOf(covered));
            }
        }
        if (!direct || returning || checks.isEmpty()) return null;
        var deliveries = goods.stream().filter(c -> c.carried() > 0 && c.supply() == null)
                .map(Cargo::destination).distinct().toList();
        var check = firstBefore(from, checks, stand, deliveries);
        return check == null ? null : new Visit<>(check, 0, 0, Set.of());
    }

    public static <T> T firstBefore(BlockPosition here, List<T> targets, Function<T, BlockPosition> stand,
            List<BlockPosition> deliveries) {
        if (targets.isEmpty()) return null;
        var route = new GlobalRoutePlanner();
        for (var point : deliveries) {
            route.put(new GlobalRoutePlanner.Work("deliver/" + point, point,
                    GlobalRoutePlanner.Timing.DIRECT, -1, Set.of()));
        }
        for (int i = 0; i < targets.size(); i++) {
            route.put(new GlobalRoutePlanner.Work(Integer.toString(i), stand.apply(targets.get(i)),
                    GlobalRoutePlanner.Timing.DIRECT, 0, Set.of()));
        }
        var id = route.plan(here, 0).stops().getFirst().work().getFirst().id();
        return id.startsWith("deliver/") ? null : targets.get(Integer.parseInt(id));
    }
}
