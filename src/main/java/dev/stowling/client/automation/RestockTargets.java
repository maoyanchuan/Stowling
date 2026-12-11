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

    public record Candidate(String item, int limit, ContainerTarget target, boolean partialOnly) {}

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
                    local.add(new Candidate(claim.itemId(), limit, storage, false));
                    var policy = target.storagePolicy();
                    if (policy.mode() != StorageMode.NORMAL && policy.partialBoxDestinationRef() != null) {
                        for (var t : partials.apply(policy.partialBoxDestinationRef()))
                            external.add(new Candidate(claim.itemId(), limit, t, true));
                    }
                }
            }
        }
        local.addAll(external);
        return local.stream().filter(c -> seen.computeIfAbsent(c.item(), k -> new HashSet<>())
                        .add(history.position(c.target())))
                .filter(c -> !knownFull(c, history)).toList();
    }

    private static boolean knownFull(Candidate c, WarehouseStock history) {
        var read = RestockStock.recorded(history, c.target());
        if (read.isPresent()) return room(c, read.get()).capacity(c.limit()) == 0;
        var counts = history.contents(c.target());
        if (c.partialOnly()) return counts.isPresent() && counts.get().keySet().stream().noneMatch(ItemIdentity::isBox);
        var size = history.capacity(c.target());
        if (size.isEmpty() || size.get().slots() != size.get().occupied()) return false;
        var mode = c.target().storagePolicy().mode();
        // Slot occupancy alone cannot rule out a matching short stack or a refillable box.
        return counts.isPresent() && (mode == StorageMode.BOX_ONLY || !counts.get().containsKey(c.item()))
                && (mode == StorageMode.NORMAL || counts.get().keySet().stream().noneMatch(ItemIdentity::isBox));
    }

    public record TopUp(String boxKey, int capacity) {}
    public record Room(ContainerTarget target, int loose, List<TopUp> topUps, int fullBoxes) {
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

    private static Room room(Candidate c, RestockStock read) {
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
        if (c.partialOnly()) return new Room(c.target(), 0, List.copyOf(topUps), 0);
        int empty = read.slots() - read.stacks().size();
        int looseRoom = (int) StoragePackingPlanner.looseSpace(policy, read.slots(), c.limit(), loose,
                other, read.stacks().size(), slack);
        int boxSlots = policy.mode() == StorageMode.NORMAL ? 0
                : empty - Math.ceilDiv(Math.max(0, looseRoom - slack), c.limit());
        return new Room(c.target(), looseRoom, List.copyOf(topUps), boxSlots);
    }

    public record Gap(String item, int stackLimit, long capacity, int boxes, String reason,
            List<Room> rooms, List<ContainerTarget> unknown) {}

    /** fresh contains only successful reads from this visit, keyed by physical position. */
    public static Gap assess(String item, int limit, List<Candidate> candidates, int allowance,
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
            rooms.add(room(c, read));
        }
        long capacity = rooms.stream().mapToLong(r -> r.capacity(limit)).sum();
        int boxes = (int) Math.min(Math.max(0, allowance), capacity / boxSize(limit));
        String reason = boxes > 0 ? "" : rooms.isEmpty() && !unknown.isEmpty() ? "库存未知"
                : capacity < boxSize(limit) ? "缺口不足 1 盒" : "本轮盒数额度已用完";
        return new Gap(item, limit, capacity, boxes, reason, List.copyOf(rooms), List.copyOf(unknown.values()));
    }

    public record Allocation(ContainerTarget target, int loose, List<TopUp> topUps, int fullBoxes) {}
    public record Delivery(List<Allocation> allocations, Map<String, Long> remainder) {}

    /** Inputs are distinct confirmed quantities: product, unused intermediate output and unused returns. */
    public static Delivery deliver(Gap gap, long confirmed, Map<String, Long> spare, Map<String, Long> returns) {
        var moves = new ArrayList<Allocation>();
        long left = Math.min(confirmed, gap.capacity());
        long overflow = confirmed - left;
        long unpackedSpace = gap.rooms().stream().mapToLong(Room::unpackedSpace).sum();
        int size = boxSize(gap.stackLimit());
        for (var room : gap.rooms()) {
            int boxes = room.target().storagePolicy().mode() == StorageMode.BOX_ONLY
                    ? (int) Math.min(left / size, room.fullBoxes()) : 0;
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
            int additional = (int) Math.min(left / size, room.fullBoxes() - boxes);
            boxes += additional;
            left -= (long) additional * size;
            unpackedSpace -= room.unpackedSpace();
            if (loose + boxes > 0 || !fills.isEmpty()) {
                moves.add(new Allocation(room.target(), loose, List.copyOf(fills), boxes));
            }
        }
        var remainder = new LinkedHashMap<>(spare);
        returns.forEach((k, n) -> remainder.merge(k, n, Math::addExact));
        if (overflow + left > 0) remainder.merge(gap.item(), overflow + left, Math::addExact);
        return new Delivery(List.copyOf(moves), Map.copyOf(remainder));
    }
}

