package dev.stowling.client.automation;

import dev.stowling.automation.CategoryZoneResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.UnstackableCategoryRule;
import dev.stowling.v2.model.CategoryStandingSubregions;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.CacheLocations;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.util.*;
import java.util.function.ToIntFunction;
import java.util.function.Function;

/** Read-only planning for one dimension. Reassess shared bins before planning the next item. */
public final class RestockTargets {
    private RestockTargets() {}

    public static List<CategoryZoneResult> savedClaims(TaskExecutionContext context, List<CategoryZoneDefinition> zones) {
        var results = new ArrayList<CategoryZoneResult>();
        for (var zone : zones) {
            var markers = new LinkedHashMap<BlockPosition, Set<String>>();
            for (var segment : CategoryStandingSubregions.segments(zone, true)) {
                context.categoryMarkerCache().contents(segment.binding().id()).ifPresent(markers::putAll);
            }
            var result = context.categoryZonesPort().resolve(zone, TemporaryContainerResolver.TYPES,
                    1_000_000, markers, null, true);
            if (!result.succeeded()) throw new IllegalStateException(result.message());
            results.add(result);
        }
        return List.copyOf(results);
    }

    public record Candidate(String item, int limit, ContainerTarget target, boolean partialOnly,
            List<ContainerTarget> partialDestinations) {
        Candidate(String item, int limit, ContainerTarget target, boolean partialOnly) {
            this(item, limit, target, partialOnly, List.of());
        }
    }

    public static List<Candidate> shortlist(TaskExecutionContext context, List<CategoryZoneDefinition> zones,
            ToIntFunction<String> stackLimit) {
        var claims = savedClaims(context, zones);
        var partials = new HashMap<String, List<ContainerTarget>>();
        return shortlist(claims, context.workspace().warehouse(), stackLimit, ref -> partials.computeIfAbsent(ref, key -> {
            var scan = CacheLocations.scan(context, ResourceReference.parse(key), TemporaryContainerResolver.TYPES,
                    1_000_000, true);
            if (!scan.succeeded()) throw new IllegalStateException(scan.message());
            return scan.containers();
        }));
    }

    static List<Candidate> shortlist(List<CategoryZoneResult> zones, WarehouseStock history,
            ToIntFunction<String> stackLimit, Function<String, List<ContainerTarget>> partials) {
        var local = new ArrayList<Candidate>();
        var external = new ArrayList<Candidate>();
        var seen = new HashMap<String, Set<BlockPosition>>();
        for (var zone : zones) {
            if (!zone.succeeded()) throw new IllegalArgumentException(zone.message());
            for (var claim : zone.layout()) {
                if (UnstackableCategoryRule.isLayoutCategory(claim.itemId())) continue;
                int limit = stackLimit.applyAsInt(claim.itemId());
                for (var target : claim.containers()) {
                    var storage = target.standingArea() == null ? target : target.forClassificationStanding();
                    var policy = target.storagePolicy();
                    var destinations = policy.mode() != StorageMode.NORMAL && policy.partialBoxDestinationRef() != null
                            ? partials.apply(policy.partialBoxDestinationRef()) : List.<ContainerTarget>of();
                    local.add(new Candidate(claim.itemId(), limit, storage, false, destinations));
                    for (var t : destinations) external.add(new Candidate(claim.itemId(), limit, t, true));
                }
            }
        }
        local.addAll(external);
        return local.stream().filter(c -> seen.computeIfAbsent(c.item(), k -> new HashSet<>())
                        .add(history.position(c.target())))
                .toList();
    }

    public record TopUp(String boxKey, int capacity) {}
    public record Room(ContainerTarget target, int loose, List<TopUp> topUps, int fullBoxes,
            ContainerTarget partialDestination) {
        Room(ContainerTarget target, int loose, List<TopUp> topUps, int fullBoxes) {
            this(target, loose, topUps, fullBoxes, target.storagePolicy().allowPartialBoxes()
                    && target.storagePolicy().partialBoxDestinationRef() == null ? target : null);
        }
        long unpackedSpace() {
            return loose + topUps.stream().mapToLong(TopUp::capacity).sum();
        }
        long capacity(int limit) {
            return unpackedSpace() + (long) fullBoxes * boxSize(limit);
        }
    }

    private static int boxSize(int limit) {
        if (limit < 1) throw new IllegalArgumentException("缺少物品堆叠上限");
        return Math.multiplyExact(StoragePackingPlanner.BOX_SLOTS, limit);
    }

    private static Room room(Candidate c, RestockStock read, Map<BlockPosition, RestockStock> fresh) {
        var policy = c.target().storagePolicy();
        int loose = 0, slack = 0, other = 0;
        var topUps = new ArrayList<TopUp>();
        int boxSize = boxSize(c.limit());
        for (var s : read.stacks()) {
            if (ItemIdentity.isBox(s.key())) {
                if ((c.partialOnly() || policy.mode() != StorageMode.NORMAL)
                        && s.inside().size() == 1 && s.inside().containsKey(c.item())) {
                    int space = boxSize - s.inside().get(c.item());
                    for (int i = 0; space > 0 && i < s.count(); i++) topUps.add(new TopUp(s.key(), space));
                }
            } else if (s.key().equals(c.item())) {
                loose += s.count();
                slack += s.limit() - s.count();
            } else other++;
        }
        topUps.sort(Comparator.comparingInt(TopUp::capacity));
        if (c.partialOnly()) return new Room(c.target(), 0, List.copyOf(topUps), 0);
        int empty = read.slots() - read.stacks().size();
        int looseRoom = (int) StoragePackingPlanner.looseSpace(policy, read.slots(), c.limit(), loose,
                other, read.stacks().size(), slack);
        int boxSlots = policy.mode() == StorageMode.NORMAL ? 0
                : empty - Math.ceilDiv(Math.max(0, looseRoom - slack), c.limit());
        if (policy.allowPartialBoxes() && policy.partialBoxDestinationRef() != null) {
            var destination = c.partialDestinations().stream().filter(t -> {
                var stock = fresh.get(t.physicalPosition());
                return stock != null && stock.occupiedSlots() < stock.slots();
            }).findFirst().orElse(null);
            return new Room(c.target(), looseRoom, List.copyOf(topUps), boxSlots, destination);
        }
        return new Room(c.target(), looseRoom, List.copyOf(topUps), boxSlots);
    }

    public record Gap(String item, int stackLimit, long capacity, int wantedItems, String reason,
            List<Room> rooms, List<ContainerTarget> unknown, ContainerTarget tailDestination) {
        public Gap(String item, int stackLimit, long capacity, int wantedItems, String reason,
                List<Room> rooms, List<ContainerTarget> unknown) {
            this(item, stackLimit, capacity, wantedItems, reason, rooms, unknown, null);
        }
        Gap withItemLimit(int limit) {
            return new Gap(item, stackLimit, capacity, Math.min(wantedItems, limit), reason, rooms, unknown, tailDestination);
        }
        Gap withoutTail() { return new Gap(item, stackLimit, capacity, wantedItems, reason, rooms, unknown); }
    }

    /** Keep the current shelf first, then use other verified loose slots and existing partial boxes.
     * The production request may exceed the amount these destinations can actually accept. */
    static Gap unpackedBatch(Gap selected, List<Room> verified, int carryBoxes, int allowance, long boxRoom) {
        var first = selected.rooms().getFirst();
        var rooms = new ArrayList<Room>();
        rooms.add(first);
        for (var room : verified)
            if (!room.target().equals(first.target()) && room.unpackedSpace() > 0) rooms.add(room);
        long loose = rooms.stream().mapToLong(Room::loose).sum();
        long unpacked = rooms.stream().mapToLong(Room::unpackedSpace).sum();
        long capacity = Math.min(allowance, Math.min(unpacked, loose + boxRoom));
        int size = boxSize(selected.stackLimit());
        int tripLimit = Math.min(allowance, carryBoxes * size);
        // Reserve every shelf before filling partial boxes, so a first chest cannot spend
        // another shelf's space on boxed inventory beyond the current stage.
        var destinations = new ArrayList<Room>();
        for (var r : rooms) if (r.loose() > 0)
            destinations.add(new Room(r.target(), r.loose(), List.of(), 0, null));
        if (boxRoom > 0) for (var r : rooms) if (!r.topUps().isEmpty())
            destinations.add(new Room(r.target(), 0, r.topUps(), 0, null));
        // Reserve sealed shipments after loose items and top-ups. A last partial box
        // needs its own remaining slot and must stay within the current stage.
        long limit = Math.min(tripLimit, loose + boxRoom);
        ContainerTarget tail = null;
        for (var r : verified) {
            if (r.fullBoxes() <= 0) continue;
            int boxes = (int) Math.min(r.fullBoxes(), Math.max(0, limit - capacity) / size);
            if (boxes > 0) {
                destinations.add(new Room(r.target(), 0, List.of(), boxes, null));
                capacity += (long) boxes * size;
            }
            if (boxes < r.fullBoxes() && tail == null) tail = r.partialDestination();
        }
        int request = (int) Math.min(tripLimit, Math.max(size, capacity));
        if (tail != null && limit > capacity) request = Math.max(request, (int) limit);
        if (request <= capacity || request > limit) tail = null;
        return new Gap(selected.item(), selected.stackLimit(), capacity, request, "",
                List.copyOf(destinations), selected.unknown(), tail);
    }

    /** fresh contains only successful reads from this visit, keyed by physical position. */
    public static Gap assess(String item, int limit, List<Candidate> candidates, int itemAllowance,
            Map<BlockPosition, RestockStock> fresh) {
        var rooms = new ArrayList<Room>();
        var unknown = new LinkedHashMap<BlockPosition, ContainerTarget>();
        var visited = new HashSet<BlockPosition>();
        for (var c : candidates) {
            if (!item.equals(c.item()) || !visited.add(c.target().physicalPosition())) continue;
            var read = fresh.get(c.target().physicalPosition());
            if (read == null) {
                unknown.put(c.target().physicalPosition(), c.target());
                continue;
            }
            rooms.add(room(c, read, fresh));
        }
        long capacity = rooms.stream().mapToLong(r -> r.capacity(limit)).sum();
        int wanted = (int) Math.min(itemAllowance, capacity);
        String reason = rooms.isEmpty() && !unknown.isEmpty() ? "库存未知"
                : capacity == 0 ? "目标箱已满" : wanted == 0 ? "本轮剩余额度不足一件" : "";
        return new Gap(item, limit, capacity, wanted, reason, List.copyOf(rooms), List.copyOf(unknown.values()));
    }

    public record Allocation(ContainerTarget target, int loose, List<TopUp> topUps, int fullBoxes, int partialBoxItems,
            ContainerTarget partialDestination) {}
    public record Delivery(List<Allocation> allocations, Map<String, Long> remainder) {}

    /** Inputs are distinct confirmed quantities: product, unused intermediate output and unused returns. */
    public static Delivery deliver(Gap gap, long confirmed, Map<String, Long> spare, Map<String, Long> returns) {
        var moves = new ArrayList<Allocation>();
        long left = Math.min(confirmed, gap.capacity());
        long overflow = confirmed - left;
        long unpackedSpace = gap.rooms().stream().mapToLong(Room::unpackedSpace).sum();
        int size = boxSize(gap.stackLimit());
        int tail = (int) (left % size);
        Room partialRoom = tail > unpackedSpace ? gap.rooms().stream()
                .filter(r -> r.fullBoxes() > 0 && r.partialDestination() != null)
                .findFirst().orElse(null) : null;
        if (partialRoom != null) left -= tail;
        for (var room : gap.rooms()) {
            int partial = room == partialRoom ? tail : 0;
            int boxSlots = room.fullBoxes() - (partial > 0 ? 1 : 0);
            int boxes = room.target().storagePolicy().mode() == StorageMode.BOX_ONLY
                    ? (int) Math.min(left / size, boxSlots) : 0;
            left -= (long) boxes * size;
            // Top up loose quotas first, keeping whole boxes intact when their remainder
            // would have nowhere to go after unpacking.
            long keepWhole = Math.min(left / size, Math.ceilDiv(Math.max(0, left - unpackedSpace), size));
            long unpack = Math.min(room.unpackedSpace(), left - keepWhole * size);
            int loose = (int) Math.min(unpack, room.loose());
            left -= loose;
            unpack -= loose;
            var fills = new ArrayList<TopUp>();
            for (var box : room.topUps()) {
                if (unpack == 0) break;
                int n = (int) Math.min(unpack, box.capacity());
                fills.add(new TopUp(box.boxKey(), n));
                left -= n;
                unpack -= n;
            }
            int additional = (int) Math.min(left / size, boxSlots - boxes);
            boxes += additional;
            left -= (long) additional * size;
            unpackedSpace -= room.unpackedSpace();
            if (loose + boxes > 0 || !fills.isEmpty() || partial > 0) {
                moves.add(new Allocation(room.target(), loose, List.copyOf(fills), boxes, partial, room.partialDestination()));
            }
        }
        var remainder = new LinkedHashMap<>(spare);
        returns.forEach((k, n) -> remainder.merge(k, n, Math::addExact));
        if (overflow + left > 0) remainder.merge(gap.item(), overflow + left, Math::addExact);
        return new Delivery(List.copyOf(moves), Map.copyOf(remainder));
    }
}

