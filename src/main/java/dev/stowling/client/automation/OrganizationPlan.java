package dev.stowling.client.automation;

import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.model.StoragePolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.world.item.ItemStack;

/** Recomputed after each confirmed transaction, never based on stale slot indices. */
final class OrganizationPlan {
    enum Kind { RETURN_EMPTY, MERGE, REFILL, OVERFLOW_BOX, OVERFLOW_LOOSE }
    record Job(Kind kind, String box, String receiver, String item, int count, int limit,
            boolean drainsBox) {
        boolean opensBox() { return kind == Kind.MERGE || kind == Kind.REFILL; }
        boolean needsEmptyStore() { return kind == Kind.RETURN_EMPTY || drainsBox; }
        boolean overflow() { return kind == Kind.OVERFLOW_BOX || kind == Kind.OVERFLOW_LOOSE; }
    }

    private record PureBox(String key, String item, int count, int limit, int space, boolean full) {
        static Optional<PureBox> read(ItemStack box) {
            var stacks = MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().toList();
            if (stacks.isEmpty()) return Optional.empty();
            var first = stacks.getFirst();
            if (MinecraftItemIdentity.isBox(first) || MinecraftItemIdentity.excludedByCustomName(first)
                    || stacks.stream().anyMatch(s -> !ItemStack.isSameItemSameComponents(first, s))) {
                return Optional.empty();
            }
            int count = stacks.stream().mapToInt(ItemStack::getCount).sum();
            int limit = first.getMaxStackSize();
            return Optional.of(new PureBox(MinecraftItemIdentity.key(box), MinecraftItemIdentity.key(first),
                    count, limit, 27 * limit - count, MinecraftItemIdentity.full(box)));
        }
    }

    /** Leave the newly freed loose slots available for the waiting delivery. */
    static List<Job> quotaJobs(List<Job> jobs, List<ItemStack> slots, StoragePolicy policy) {
        long boxes = slots.stream().filter(MinecraftItemIdentity::isBox).count();
        long excess = boxes - ContainerLayout.quota(policy, slots.size(), true);
        if (excess <= 0) {
            return jobs.stream().filter(Job::overflow).toList();
        }
        var repairs = new ArrayList<Job>();
        for (var job : jobs) {
            if (job.kind() == Kind.REFILL) continue;
            if (job.kind() == Kind.RETURN_EMPTY) {
                if (excess == 0) continue;
                excess--;
            }
            if (job.kind() == Kind.MERGE && !job.drainsBox()) continue;
            repairs.add(job);
        }
        return repairs;
    }

    static Map<String, Integer> batch(List<Job> jobs, Kind kind, int freeSlots) {
        var items = new LinkedHashMap<String, Integer>();
        for (var job : jobs) {
            if (job.kind() != kind) continue;
            if (freeSlots <= 0) break;
            freeSlots--;
            items.merge(job.box() == null ? job.item() : job.box(), job.count(), Math::addExact);
        }
        return Map.copyOf(items);
    }

    static List<Job> jobs(List<ItemStack> slots, StoragePolicy policy, int cargoSlots) {
        var result = new ArrayList<Job>();
        var loose = new ArrayList<ItemStack>();
        var boxes = new ArrayList<ItemStack>();
        var pure = new ArrayList<PureBox>();
        var counts = new LinkedHashMap<String, Integer>();
        for (var stack : slots) {
            if (stack.isEmpty()) continue;
            if (!MinecraftItemIdentity.isBox(stack)) {
                loose.add(stack);
                counts.merge(MinecraftItemIdentity.key(stack), stack.getCount(), Math::addExact);
                continue;
            }
            boxes.add(stack);
            if (MinecraftItemIdentity.contents(stack).nonEmptyItemCopyStream().findAny().isEmpty()) {
                result.add(new Job(Kind.RETURN_EMPTY, MinecraftItemIdentity.key(stack), null,
                        null, 1, 1, false));
            } else {
                PureBox.read(stack).ifPresent(pure::add);
            }
        }
        pure.sort(Comparator.comparingInt(PureBox::count));
        int empty = slots.size() - loose.size() - boxes.size();
        for (var donor : pure) {
            if (!StoragePackingPlanner.canUnpackBoxForRefill(policy, donor.full())) continue;
            int have = counts.getOrDefault(donor.item(), 0);
            int used = Math.ceilDiv(have, donor.limit());
            int slack = used * donor.limit() - have;
            int n = StoragePackingPlanner.physicalRefillCount(policy, slots.size(), donor.limit(),
                    have, loose.size() - used, empty, slack, donor.count(), true, false);
            n = Math.min(n, cargoSlots * donor.limit());
            // A partial withdrawal must leave a slot for the recovered box.
            if (n < donor.count()) n = Math.min(n, empty * donor.limit() + slack);
            if (n > 0) result.add(new Job(Kind.REFILL, donor.key(), null, donor.item(),
                    n, donor.limit(), n == donor.count()));
        }
        var partialMoves = new ArrayList<Job>();
        for (int i = 0; i < pure.size(); i++) {
            var donor = pure.get(i);
            if (donor.full()) continue;
            Job fallback = null;
            for (int j = pure.size() - 1; j > i; j--) {
                var receiver = pure.get(j);
                if (receiver.space() <= 0 || !receiver.item().equals(donor.item())) continue;
                int n = Math.min(Math.min(receiver.space(), donor.count()), cargoSlots * donor.limit());
                if (n <= 0) continue;
                var move = new Job(Kind.MERGE, donor.key(), receiver.key(),
                        donor.item(), n, donor.limit(), n == donor.count());
                if (move.drainsBox()) {
                    result.add(move);
                    fallback = null;
                    break;
                }
                if (fallback == null) fallback = move;
            }
            if (fallback != null) partialMoves.add(fallback);
        }
        result.addAll(partialMoves);
        int limit = StoragePackingPlanner.looseLimit(policy, slots.size(), 1);
        if (policy.mode() == StorageMode.MIXED) {
            int excess = boxes.size() - (slots.size() - limit);
            for (int i = boxes.size() - 1; i >= 0 && excess > 0; i--) {
                var box = boxes.get(i);
                if (MinecraftItemIdentity.contents(box).nonEmptyItemCopyStream().findAny().isPresent()) {
                    result.add(new Job(Kind.OVERFLOW_BOX, MinecraftItemIdentity.key(box),
                            null, null, 1, 1, false));
                    excess--;
                }
            }
        }
        for (int i = loose.size() - 1; i >= 0; i--) {
            var stack = loose.get(i);
            var key = MinecraftItemIdentity.key(stack);
            int excess = policy.mode() == StorageMode.PER_ITEM_MIXED
                    ? counts.get(key) - limit * stack.getMaxStackSize()
                    : i >= limit ? stack.getCount() : 0;
            if (excess > 0) {
                int amount = Math.min(excess, stack.getCount());
                result.add(new Job(Kind.OVERFLOW_LOOSE, null, null, key,
                        amount, stack.getMaxStackSize(), false));
                counts.merge(key, -amount, Integer::sum);
            }
        }
        return result;
    }
}
