package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.ShulkerTransferPlanner;
import dev.stowling.client.automation.WarehouseDepositQuery.Form;
import dev.stowling.client.automation.WarehouseDepositQuery.Load;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.model.StoragePolicy;
import java.util.*;
import java.util.function.Function;

/** One disposable projection for all shipments. A slot or receiver belongs to one physical bin. */
final class WarehouseStoragePlan {
    enum Kind { CHECK, STORE, UNPACK, MERGE, SWAP, PACK, REMAINDER }

    // Units are surface items, except for incoming pure boxes whose quantities are in material units.
    record Request(String id, Load load, int units, List<ContainerTarget> targets,
            List<List<ContainerTarget>> following) {
        Request(String id, Load load, int units, List<ContainerTarget> targets) {
            this(id, load, units, targets, List.of());
        }

        Request {
            targets = ContainerTarget.distinct(targets);
            following = following.stream().map(ContainerTarget::distinct).toList();
            if (units <= 0 || load.limit() < 1) throw new IllegalArgumentException("货物数量或堆叠上限无效");
        }
    }

    record Step(Kind kind, ContainerTarget target, ContainerTarget pickup, String receiver, int units, int shells) {}
    record Allocation(List<Step> steps) {
        Allocation { steps = List.copyOf(steps); }
        Step first() { return steps.getFirst(); }
        int shells() { return steps.stream().mapToInt(Step::shells).sum(); }
        boolean requiresInspectionOrLoan() {
            return steps.stream().anyMatch(s -> s.kind() == Kind.CHECK || s.pickup() != null);
        }
    }

    private final WarehouseDepositQuery reads;
    private final Function<String, List<ContainerTarget>> external;

    WarehouseStoragePlan(WarehouseDepositQuery reads, Function<String, List<ContainerTarget>> external) {
        this.reads = reads;
        this.external = external;
    }

    Map<String, Allocation> plan(Collection<Request> requests) {
        var bins = new HashMap<BlockPosition, Bin>();
        var result = new LinkedHashMap<String, Allocation>();
        for (var request : requests) {
            if (result.putIfAbsent(request.id(), allocate(request, bins)) != null)
                throw new IllegalArgumentException("货物标识重复");
        }
        return Collections.unmodifiableMap(result);
    }

    /** Reserve intact freight and subsequent loose loads against the same physical slots. */
    final class Projection {
        private final Map<BlockPosition, Bin> bins = new HashMap<>();

        ContainerTarget intact(List<ContainerTarget> targets, Load load) {
            if (load.form() != Form.FULL_BOX && load.form() != Form.PARTIAL_BOX)
                throw new IllegalArgumentException("需要纯装潜影盒");
            for (var target : targets) {
                var policy = target.storagePolicy();
                if (policy.mode() == StorageMode.NORMAL || load.form() == Form.PARTIAL_BOX
                        && (!policy.allowPartialBoxes() || policy.partialBoxDestinationRef() != null)) continue;
                if (policy.mode() == StorageMode.PER_ITEM_MIXED
                        && deficit(targets, load.item(), load.limit(), bins) != 0) continue;
                var bin = bin(bins, target);
                if (bin == null || bin.boxSpace(policy) == 0) continue;
                bin.boxes++;
                return target;
            }
            return null;
        }

        Allocation allocate(Request request) {
            return WarehouseStoragePlan.this.allocate(request, bins);
        }
    }

    private Bin bin(Map<BlockPosition, Bin> bins, ContainerTarget target) {
        return bins.computeIfAbsent(target.physicalPosition(), ignored -> {
            var stock = reads.usable(target);
            return stock == null ? null : new Bin(stock, target.storagePolicy());
        });
    }

    private Allocation allocate(Request request, Map<BlockPosition, Bin> bins) {
        var steps = new ArrayList<Step>();
        int left = allocateGroup(request.targets(), request.load(), request.units(), bins, steps);
        for (var group : request.following()) {
            if (left == 0) break;
            left = allocateGroup(group, request.load(), left, bins, steps);
        }
        if (left > 0) steps.add(new Step(Kind.REMAINDER, null, null, null, left, 0));
        return new Allocation(steps);
    }

    // A quota applies to the current group only. Physical capacity remains shared across the order.
    private int allocateGroup(List<ContainerTarget> targets, Load load, int left,
            Map<BlockPosition, Bin> bins, List<Step> steps) {
        int size = load.limit();
        int full = size * StoragePackingPlanner.BOX_SLOTS;
        int deficit = deficit(targets, load.item(), size, bins);
        boolean loose = load.form() == Form.LOOSE;
        boolean whole = load.form() == Form.FULL_BOX;
        var split = new ArrayList<ContainerTarget>();
        for (var target : targets) {
            if (left == 0) break;
            var policy = target.storagePolicy();
            var bin = bin(bins, target);
            boolean quota = policy.mode() == StorageMode.PER_ITEM_MIXED;
            if (bin == null || quota && deficit < 0) {
                var check = bin == null ? target : targets.stream()
                        .filter(t -> t.storagePolicy().mode() == StorageMode.PER_ITEM_MIXED && reads.usable(t) == null)
                        .findFirst().orElse(target);
                steps.add(new Step(Kind.CHECK, check, null, null, left, 0));
                left = 0;
                break;
            }
            if (load.form() == Form.SEALED_BOX) {
                int count = Math.min(left, bin.boxSpace(policy));
                if (count > 0) {
                    bin.boxes += count;
                    steps.add(new Step(Kind.STORE, target, null, null, count, 0));
                    left -= count;
                }
                continue;
            }
            if (bin.overQuota(policy)) {
                int count = loose ? bin.takeLoose(policy, load, left) :
                        load.form() == Form.PARTIAL_BOX && policy.partialBoxDestinationRef() != null ? 0 :
                        Math.min(left, bin.boxSpace(policy) * full);
                if (count > 0) {
                    if (!loose) bin.boxes += Math.ceilDiv(count, full);
                    steps.add(new Step(Kind.STORE, target, null, null, count, 0));
                    left -= count;
                }
                continue;
            }
            if (loose || policy.mode() == StorageMode.NORMAL || quota && (whole || load.unpackPartial())) {
                int count = bin.takeLoose(policy, load, quota ? Math.min(deficit, left) : left);
                if (count > 0) {
                    steps.add(new Step(loose ? Kind.STORE : Kind.UNPACK, target, null, null, count, 0));
                    left -= count;
                    if (quota) deficit -= count;
                }
            }
            if (left == 0 || policy.mode() == StorageMode.NORMAL || quota && deficit > 0 && (loose || whole)) continue;
            if (whole && left >= full) {
                int count = Math.min(left / full, bin.boxSpace(policy));
                if (count > 0) {
                    bin.boxes += count;
                    steps.add(new Step(Kind.STORE, target, null, null, count * full, 0));
                    left -= count * full;
                }
                if (left >= full) {
                    left = bin.receive(target, target, load, left, full, steps, true, bin, policy);
                    if (policy.ordered()) split.add(target);
                }
                if (left == 0 || left >= full) continue;
            }

            left = bin.receive(target, target, load, left, full, steps, false, bin, policy);
            if (left == 0) break;
            if (load.form() == Form.PARTIAL_BOX && policy.mode() == StorageMode.MIXED && load.unpackPartial()) {
                int count = bin.takeLoose(policy, load, left);
                if (count > 0) {
                    steps.add(new Step(Kind.UNPACK, target, null, null, count, 0));
                    left -= count;
                }
                if (left == 0) break;
            }
            List<ContainerTarget> outside = policy.partialBoxDestinationRef() == null
                    ? List.of() : external.apply(policy.partialBoxDestinationRef());
            for (var point : outside) {
                if (left == 0) break;
                var receiver = bin(bins, point);
                if (receiver == null) {
                    steps.add(new Step(Kind.CHECK, point, null, null, left, 0));
                    left = 0;
                    break;
                }
                left = receiver.receive(target, point, load, left, full, steps, false, bin, policy);
            }
            if (left == 0) break;
            int count = bin.newBoxes(policy, left, full);
            if (count > 0) {
                int amount = (int) Math.min(left, (long) count * full);
                bin.boxes += count;
                steps.add(new Step(loose ? Kind.PACK : Kind.STORE, target, null, null, amount, loose ? count : 0));
                left -= amount;
            }
            if (left > 0 && left < full && policy.allowPartialBoxes()) {
                for (var point : outside) {
                    var receiver = bin(bins, point);
                    if (receiver == null || receiver.boxSpace(StoragePolicy.DEFAULT) == 0) continue;
                    receiver.boxes++;
                    steps.add(new Step(loose ? Kind.PACK : Kind.STORE, point, null, null, left, loose ? 1 : 0));
                    left = 0;
                    break;
                }
            }
        }
        for (var target : split) {
            if (left == 0) break;
            int count = bin(bins, target).takeLoose(target.storagePolicy(), load, left);
            if (count > 0) {
                steps.add(new Step(Kind.UNPACK, target, null, null, count, 0));
                left -= count;
            }
        }
        return left;
    }

    int deficit(List<ContainerTarget> targets, String item, int size) {
        return deficit(targets, item, size, Map.of());
    }

    private int deficit(List<ContainerTarget> targets, String item, int size, Map<BlockPosition, Bin> bins) {
        int quota = 0;
        long stored = 0;
        for (var target : targets) {
            if (target.storagePolicy().mode() != StorageMode.PER_ITEM_MIXED) continue;
            var stock = reads.usable(target);
            if (stock == null) return -1;
            quota = Math.max(quota, StoragePackingPlanner.looseLimit(target.storagePolicy(), stock.slots(), size));
            var projected = bins.get(target.physicalPosition());
            if (projected != null) stored += projected.added.getOrDefault(item, 0);
            stored += stock.counts().getOrDefault(item, 0);
        }
        return (int) Math.max(0, quota - stored);
    }

    static final class Bin {
        final Map<String, Integer> initial;
        final Map<String, Integer> added = new HashMap<>();
        final int slots;
        int looseSlots, boxes;
        final Map<String, Integer> slack = new HashMap<>();
        final List<Receiver> receivers = new ArrayList<>();

        Bin(CacheSnapshot stock, StoragePolicy policy) {
            slots = stock.slots();
            initial = stock.counts();
            var entries = ClassificationManifest.from(stock).stacks();
            for (var entry : entries) {
                if (!ItemIdentity.isBox(entry.key())) {
                    if (!policy.ordered()) {
                        looseSlots++;
                        slack.merge(entry.key(), entry.stackLimit() - entry.count(), Integer::sum);
                    }
                    continue;
                }
                boxes += entry.count();
                if (entry.kind() != ClassificationManifest.Kind.FULL_BOX) {
                    for (int i = 0; i < entry.count(); i++) receivers.add(new Receiver(entry));
                }
            }
            if (policy.ordered()) {
                // Ordered storage merges compatible incomplete stacks in the same opening.
                stock.counts().forEach((key, count) -> {
                    if (ItemIdentity.isBox(key)) return;
                    int size = stock.stackSizes().get(key);
                    int used = Math.ceilDiv(count, size);
                    looseSlots += used;
                    slack.put(key, used * size - count);
                });
            }
        }

        WarehouseQuota quota(StoragePolicy policy, String item, int size) {
            int reserved = StoragePackingPlanner.looseLimit(policy, slots, 1);
            return new WarehouseQuota(reserved, slots - reserved, looseSlots, boxes,
                    slack.getOrDefault(item, 0), size);
        }

        boolean overQuota(StoragePolicy policy) {
            return policy.ordered() && quota(policy, "", 1).needsRepair();
        }

        int boxSpace(StoragePolicy policy) {
            return policy.ordered() ? quota(policy, "", 1).boxSpace() : Math.max(0, slots - boxes - looseSlots);
        }

        int newBoxes(StoragePolicy policy, int left, int full) {
            int needed = policy.partialBoxDestinationRef() != null || !policy.allowPartialBoxes()
                    ? left / full : Math.ceilDiv(left, full);
            return Math.min(boxSpace(policy), needed);
        }

        int looseSpace(StoragePolicy policy, Load load, int wanted) {
            if (policy.ordered()) return Math.min(wanted, quota(policy, load.item(), load.limit()).looseSpace());
            int size = load.limit();
            if (load.preferFullBoxes() && policy.mode() == StorageMode.MIXED
                    && wanted >= StoragePackingPlanner.BOX_SLOTS * size) return 0;
            int spare = slack.getOrDefault(load.item(), 0);
            int same = initial.getOrDefault(load.item(), 0) + added.getOrDefault(load.item(), 0);
            int others = looseSlots - (same + spare) / size;
            return (int) Math.min(wanted, StoragePackingPlanner.looseSpace(policy, slots, size, same,
                    others, looseSlots + boxes, spare));
        }

        int takeLoose(StoragePolicy policy, Load load, int wanted) {
            int amount = looseSpace(policy, load, wanted);
            int spare = slack.getOrDefault(load.item(), 0);
            int used = Math.ceilDiv(Math.max(0, amount - spare), load.limit());
            looseSlots += used;
            added.merge(load.item(), amount, Integer::sum);
            slack.put(load.item(), spare + used * load.limit() - amount);
            return amount;
        }

        boolean hasReceiver(Load load) {
            return receivers.stream().anyMatch(r -> r.room(load) > 0);
        }

        Optional<ClassificationManifest.Entry> emptyBox() {
            return receivers.stream().map(r -> r.entry)
                    .filter(box -> box.kind() == ClassificationManifest.Kind.EMPTY_BOX).findFirst();
        }

        ClassificationManifest.Entry receiver(Load load, int wanted, boolean swap) {
            var choice = choose(receivers, load, wanted, swap);
            return choice == null ? null : choice.entry;
        }

        private static Receiver choose(List<Receiver> candidates, Load load, int wanted, boolean swap) {
            Comparator<Receiver> byRoom = Comparator.comparingInt(r -> r.room(load));
            var order = swap ? byRoom.reversed() : Comparator.<Receiver, Boolean>comparing(
                    r -> r.room(load) < wanted).thenComparing(byRoom);
            return candidates.stream().filter(r -> r.entry.kind() != ClassificationManifest.Kind.EMPTY_BOX
                    && r.room(load) > 0).min(order).orElse(null);
        }

        int receive(ContainerTarget target, ContainerTarget source, Load load, int left, int full,
                List<Step> steps, boolean swap, Bin formal, StoragePolicy policy) {
            var candidates = new ArrayList<>(receivers);
            while (left > 0 && (!swap || left >= full)) {
                var receiver = choose(candidates, load, left, swap);
                if (receiver == null) break;
                candidates.remove(receiver);
                int room = receiver.room(load);
                int amount = swap ? full : Math.min(room, left);
                boolean seal = !swap && amount == room && formal != this;
                if (seal && formal.boxSpace(policy) == 0) continue;
                if (seal) { formal.boxes++; boxes--; }
                receiver.used += swap ? room : amount;
                receiver.claim = load.item();
                steps.add(new Step(swap ? Kind.SWAP : Kind.MERGE,
                        seal || swap ? target : source, source, receiver.entry.key(), amount, 0));
                left -= amount;
            }
            return left;
        }
    }

    /** Reserve the actual slots of a single receiver once for all carried materials. */
    static Map<String, Integer> fittingBatch(CacheSnapshot origin, ClassificationManifest.Entry box,
            Map<String, Integer> offered, Map<String, Integer> limits) {
        var slots = new ArrayList<ShulkerTransferPlanner.Slot>();
        if (box.kind() != ClassificationManifest.Kind.EMPTY_BOX) {
            var stack = origin.stacks().stream().filter(s -> MinecraftItemIdentity.key(s).equals(box.key()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("待续装潜影盒已变化"));
            MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().forEach(item ->
                    slots.add(new ShulkerTransferPlanner.Slot(MinecraftItemIdentity.key(item),
                            item.getCount(), item.getMaxStackSize())));
        }
        return ShulkerTransferPlanner.fitting(slots, StoragePackingPlanner.BOX_SLOTS, offered, limits);
    }

    static int room(ClassificationManifest.Entry box, Load load) {
        if (box.kind() == ClassificationManifest.Kind.FULL_BOX) return 0;
        if (!load.mixedBoxes() && (box.kind() != ClassificationManifest.Kind.PARTIAL_BOX
                || !box.contents().containsKey(load.item()))) return 0;
        int slots = StoragePackingPlanner.BOX_SLOTS;
        for (var part : box.contents().entrySet()) {
            if (!part.getKey().equals(load.item())) {
                slots -= Math.ceilDiv(part.getValue(), box.contentLimits().get(part.getKey()));
            }
        }
        return Math.max(0, slots * load.limit() - box.contents().getOrDefault(load.item(), 0));
    }

    private static final class Receiver {
        final ClassificationManifest.Entry entry;
        int used;
        String claim;
        Receiver(ClassificationManifest.Entry entry) { this.entry = entry; }

        int room(Load load) {
            if (claim != null && !claim.equals(load.item())) return 0;
            return WarehouseStoragePlan.room(entry, load) - used;
        }
    }
}
