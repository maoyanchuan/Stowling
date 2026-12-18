package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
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
    record Request(String id, Load load, int units, List<ContainerTarget> targets) {
        Request {
            targets = ContainerTarget.distinct(targets);
            if (units <= 0 || load.limit() < 1) throw new IllegalArgumentException("货物数量或堆叠上限无效");
        }
    }

    record Step(Kind kind, ContainerTarget target, ContainerTarget pickup, String receiver, int units, int shells) {}
    record Allocation(List<Step> steps) {
        Allocation { steps = List.copyOf(steps); }
        Step first() { return steps.getFirst(); }
        int shells() { return steps.stream().mapToInt(Step::shells).sum(); }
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

    private Bin bin(Map<BlockPosition, Bin> bins, ContainerTarget target) {
        return bins.computeIfAbsent(target.physicalPosition(), ignored -> {
            var stock = reads.usable(target);
            return stock == null ? null : new Bin(stock);
        });
    }

    private Allocation allocate(Request request, Map<BlockPosition, Bin> bins) {
        var load = request.load();
        var steps = new ArrayList<Step>();
        int left = request.units();
        int size = load.limit();
        int full = size * StoragePackingPlanner.BOX_SLOTS;
        int deficit = deficit(request.targets(), load.item(), size);
        boolean loose = load.form() == Form.LOOSE;
        boolean whole = load.form() == Form.FULL_BOX;
        var split = new ArrayList<ContainerTarget>();
        for (var target : request.targets()) {
            if (left == 0) break;
            var policy = target.storagePolicy();
            var bin = bin(bins, target);
            boolean quota = policy.mode() == StorageMode.PER_ITEM_MIXED;
            if (bin == null || quota && deficit < 0) {
                steps.add(new Step(Kind.CHECK, target, null, null, left, 0));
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
            if (loose || policy.mode() == StorageMode.NORMAL || quota && load.unpackPartial()) {
                int count = bin.takeLoose(policy, load, quota ? Math.min(deficit, left) : left);
                if (count > 0) {
                    steps.add(new Step(loose ? Kind.STORE : Kind.UNPACK, target, null, null, count, 0));
                    left -= count;
                    if (quota) deficit -= count;
                }
            }
            if (left == 0 || policy.mode() == StorageMode.NORMAL || quota && deficit > 0) continue;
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
            if (bin.overQuota(policy)) continue;
            left = bin.receive(target, target, load, left, full, steps, false, bin, policy);
            if (left == 0) break;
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
            int count = Math.min(bin.boxSpace(policy), !outside.isEmpty() || !policy.allowPartialBoxes()
                    ? left / full : Math.ceilDiv(left, full));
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
        if (left > 0) steps.add(new Step(Kind.REMAINDER, null, null, null, left, 0));
        return new Allocation(steps);
    }

    int deficit(List<ContainerTarget> targets, String item, int size) {
        int quota = 0;
        long stored = 0;
        for (var target : targets) {
            if (target.storagePolicy().mode() != StorageMode.PER_ITEM_MIXED) continue;
            var stock = reads.usable(target);
            if (stock == null) return -1;
            quota = Math.max(quota, StoragePackingPlanner.looseLimit(target.storagePolicy(), stock.slots(), size));
            stored += stock.counts().getOrDefault(item, 0);
        }
        return (int) Math.max(0, quota - stored);
    }

    private static final class Bin {
        final int slots;
        int looseSlots, boxes;
        final Map<String, Integer> slack = new HashMap<>();
        final List<Receiver> receivers = new ArrayList<>();

        Bin(CacheSnapshot stock) {
            slots = stock.slots();
            for (var stack : stock.stacks()) {
                String key = MinecraftItemIdentity.key(stack);
                if (!ItemIdentity.isBox(key)) {
                    looseSlots++;
                    slack.merge(key, stack.getMaxStackSize() - stack.getCount(), Integer::sum);
                    continue;
                }
                boxes++;
                if (stock.fullBoxKeys().contains(key)) continue;
                var contents = MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().toList();
                receivers.add(new Receiver(key, contents));
            }
        }

        boolean overQuota(StoragePolicy policy) {
            int reserved = StoragePackingPlanner.looseLimit(policy, slots, 1);
            return policy.ordered() && (looseSlots > reserved || boxes > slots - reserved);
        }

        int boxSpace(StoragePolicy policy) {
            int reserved = policy.ordered() ? StoragePackingPlanner.looseLimit(policy, slots, 1) : 0;
            return Math.max(0, slots - boxes - Math.max(looseSlots, reserved));
        }

        int takeLoose(StoragePolicy policy, Load load, int wanted) {
            int cap = policy.mode() == StorageMode.PER_ITEM_MIXED ? slots :
                    StoragePackingPlanner.looseLimit(policy, slots, 1);
            if (looseSlots > cap || cap == 0) return 0;
            int spare = slack.getOrDefault(load.item(), 0);
            int room = Math.max(0, Math.min(cap, slots - boxes) - looseSlots);
            int amount = Math.min(wanted, spare + room * load.limit());
            int used = Math.ceilDiv(Math.max(0, amount - spare), load.limit());
            looseSlots += used;
            slack.put(load.item(), spare + used * load.limit() - amount);
            return amount;
        }

        int receive(ContainerTarget target, ContainerTarget source, Load load, int left, int full,
                List<Step> steps, boolean swap, Bin formal, StoragePolicy policy) {
            for (var receiver : receivers) {
                if (left <= 0 || swap && left < full) break;
                int room = receiver.room(load);
                if (room <= 0) continue;
                int amount = swap ? full : Math.min(room, left);
                boolean seal = !swap && amount == room && formal != this;
                if (seal && formal.boxSpace(policy) == 0) continue;
                if (seal) { formal.boxes++; boxes--; }
                receiver.used += swap ? room : amount;
                receiver.claim = load.item();
                steps.add(new Step(swap ? Kind.SWAP : Kind.MERGE,
                        seal || swap ? target : source, source, receiver.key, amount, 0));
                left -= amount;
            }
            return left;
        }
    }

    private static final class Receiver {
        final String key;
        final List<net.minecraft.world.item.ItemStack> contents;
        int used;
        String claim;
        Receiver(String key, List<net.minecraft.world.item.ItemStack> contents) {
            this.key = key;
            this.contents = contents;
        }

        int room(Load load) {
            if (claim != null && !claim.equals(load.item()) || contents.isEmpty() && !load.mixedBoxes()) return 0;
            int room = (StoragePackingPlanner.BOX_SLOTS - contents.size()) * load.limit();
            for (var stack : contents) {
                if (load.item().equals(MinecraftItemIdentity.key(stack))) room += stack.getMaxStackSize() - stack.getCount();
                else if (!load.mixedBoxes()) return 0;
            }
            return room - used;
        }
    }
}
