package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.model.StoragePolicy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.world.item.ItemStack;

/** Plan a single menu, using container-relative indices only. */
final class ContainerLayout {
    private ContainerLayout() {}

    static int quota(StoragePolicy policy, int length, boolean boxes) {
        int loose = StoragePackingPlanner.looseLimit(policy, length, 1);
        return boxes ? length - loose : loose;
    }

    static Optional<ContainerSlotMove> next(List<ItemStack> slots, StoragePolicy policy,
            Map<String, Integer> incoming, Map<String, Integer> limits) {
        var first = new ArrayList<ItemStack>();
        var second = new ArrayList<ItemStack>();
        boolean boxesFirst = policy.boxesFirst();
        for (int i = 0; i < slots.size(); i++) {
            var stack = slots.get(i);
            if (stack.isEmpty()) continue;
            boolean box = MinecraftItemIdentity.isBox(stack);
            (box == boxesFirst ? first : second).add(stack);
            if (box || stack.getCount() >= stack.getMaxStackSize()) continue;
            for (int j = i + 1; j < slots.size(); j++) {
                var other = slots.get(j);
                if (!other.isEmpty() && other.getCount() < other.getMaxStackSize()
                        && ItemStack.isSameItemSameComponents(stack, other)) {
                    return Optional.of(new ContainerSlotMove(j, i));
                }
            }
        }
        var rank = Comparator.comparing((ItemStack s) -> MinecraftItemIdentity.isBox(s)
                ? !MinecraftItemIdentity.full(s) : s.getCount() < s.getMaxStackSize())
                .thenComparing(MinecraftItemIdentity::key);
        first.sort(rank);
        second.sort(rank);
        int limit = quota(policy, slots.size(), boxesFirst);
        int reserve = limit;
        if (policy.compact()) {
            reserve = first.size();
            for (var entry : incoming.entrySet()) {
                if (ItemIdentity.isBox(entry.getKey()) != boxesFirst || entry.getValue() <= 0) continue;
                int left = entry.getValue();
                for (var stack : first) {
                    if (MinecraftItemIdentity.key(stack).equals(entry.getKey())) {
                        left -= stack.getMaxStackSize() - stack.getCount();
                    }
                }
                if (left > 0) reserve += Math.ceilDiv(left, limits.getOrDefault(entry.getKey(), 1));
            }
            reserve = Math.min(limit, reserve);
        }
        int start = Math.max(first.size(), Math.min(reserve, slots.size() - second.size()));
        var goal = new ArrayList<>(first);
        goal.addAll(Collections.nCopies(start - first.size(), ItemStack.EMPTY));
        goal.addAll(second);
        for (int i = 0; i < goal.size(); i++) {
            var wanted = goal.get(i);
            if (wanted.isEmpty() || ItemStack.matches(wanted, slots.get(i))) continue;
            for (int j = 0; j < slots.size(); j++) {
                if (j < i && !goal.get(j).isEmpty()) continue;
                if (ItemStack.matches(slots.get(j), wanted)) {
                    return Optional.of(new ContainerSlotMove(j, i));
                }
            }
            throw new IllegalStateException("箱内物品与排列计划不一致");
        }
        return Optional.empty();
    }

    static List<Integer> destinations(List<ItemStack> slots, StoragePolicy policy, ItemStack item) {
        boolean boxes = MinecraftItemIdentity.isBox(item);
        boolean first = boxes == policy.boxesFirst();
        int limit = quota(policy, slots.size(), boxes);
        var result = new ArrayList<Integer>();
        int used = 0;
        int other = 0;
        for (int i = 0; i < slots.size(); i++) {
            var stack = slots.get(i);
            if (stack.isEmpty()) continue;
            if (MinecraftItemIdentity.isBox(stack) != boxes) {
                other++;
                continue;
            }
            used++;
            if (stack.getCount() < stack.getMaxStackSize()
                    && ItemStack.isSameItemSameComponents(stack, item)) result.add(i);
        }
        if (used >= limit) return result;
        int start = first ? 0 : policy.compact() ? other : slots.size() - limit;
        for (int i = start; i < slots.size() && i < start + limit; i++) {
            var stack = slots.get(i);
            if (stack.isEmpty()) {
                result.add(i);
                break;
            }
            if (first && MinecraftItemIdentity.isBox(stack) != boxes) break;
        }
        return result;
    }
}
