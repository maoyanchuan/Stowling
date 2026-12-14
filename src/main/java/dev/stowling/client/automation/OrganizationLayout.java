package dev.stowling.client.automation;

import dev.stowling.v2.model.StoragePolicy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import net.minecraft.world.item.ItemStack;

/** Pure policy. Index zero is the top left of the current container. */
final class OrganizationLayout {
    private OrganizationLayout() {}

    static Optional<ContainerSlotMove> next(List<ItemStack> slots, StoragePolicy policy) {
        var merge = merge(slots);
        return merge.isPresent() ? merge : arrange(slots, goal(slots, policy));
    }

    static Optional<ContainerSlotMove> merge(List<ItemStack> slots) {
        for (int i = 0; i < slots.size(); i++) {
            var stack = slots.get(i);
            if (stack.isEmpty() || stack.getCount() >= stack.getMaxStackSize()
                    || MinecraftItemIdentity.isBox(stack)) continue;
            for (int j = slots.size() - 1; j > i; j--) {
                var other = slots.get(j);
                if (!other.isEmpty() && other.getCount() < other.getMaxStackSize()
                        && ItemStack.isSameItemSameComponents(stack, other)) {
                    return Optional.of(new ContainerSlotMove(j, i));
                }
            }
        }
        return Optional.empty();
    }

    // Plan on a sorted view. Moving the actual stacks can wait until transfers finish.
    static List<ItemStack> goal(List<ItemStack> slots, StoragePolicy policy) {
        var loose = new ArrayList<ItemStack>();
        var boxes = new ArrayList<ItemStack>();
        for (var stack : slots) {
            if (!stack.isEmpty()) (MinecraftItemIdentity.isBox(stack) ? boxes : loose).add(stack);
        }
        loose.sort(Comparator.comparing((ItemStack s) -> s.getCount() < s.getMaxStackSize())
                .thenComparing(MinecraftItemIdentity::key));
        var rank = Comparator.comparing((ItemStack s) -> !MinecraftItemIdentity.full(s));
        if (!policy.ordered()) rank = rank.thenComparing(MinecraftItemIdentity::boxCategory);
        boxes.sort(rank.thenComparing(MinecraftItemIdentity::key));
        boolean boxesFirst = policy.ordered() && policy.boxesFirst();
        var first = boxesFirst ? boxes : loose;
        var second = boxesFirst ? loose : boxes;
        int reserved = switch (policy.mode()) {
            case NORMAL -> loose.size();
            case PER_ITEM_MIXED -> Math.multiplyExact(policy.looseSlots(), (int) loose.stream()
                    .map(MinecraftItemIdentity::key).distinct().count());
            case MIXED -> policy.compact() ? first.size()
                    : ContainerLayout.quota(policy, slots.size(), policy.boxesFirst());
            case BOX_ONLY -> 0;
        };
        // When a zone is over capacity, preserve the extra stacks until a transfer is confirmed.
        int start = Math.max(first.size(), Math.min(reserved, slots.size() - second.size()));
        var goal = new ArrayList<>(first);
        goal.addAll(Collections.nCopies(start - first.size(), ItemStack.EMPTY));
        goal.addAll(second);
        goal.addAll(Collections.nCopies(slots.size() - goal.size(), ItemStack.EMPTY));
        return goal;
    }

    static Optional<ContainerSlotMove> arrange(List<ItemStack> slots, List<ItemStack> goal) {
        for (int i = 0; i < goal.size(); i++) {
            var wanted = goal.get(i);
            if (wanted.isEmpty() || ItemStack.matches(wanted, slots.get(i))) continue;
            int from = -1;
            for (int j = slots.size() - 1; j >= 0; j--) {
                if (!ItemStack.matches(slots.get(j), wanted)
                        || ItemStack.matches(goal.get(j), slots.get(j))) continue;
                if (from < 0) from = j;
                // A tail gap or a reciprocal swap fixes two slots in one move.
                if (ItemStack.matches(goal.get(j), slots.get(i))) {
                    from = j;
                    break;
                }
            }
            if (from >= 0) return Optional.of(new ContainerSlotMove(from, i));
            throw new IllegalStateException("整理目标与箱内物品不一致");
        }
        return Optional.empty();
    }
}
