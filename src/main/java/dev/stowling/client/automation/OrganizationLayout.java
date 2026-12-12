package dev.stowling.client.automation;

import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePackingPlanner;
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
        if (policy.ordered()) {
            return ContainerLayout.next(slots, policy, java.util.Map.of(), java.util.Map.of());
        }
        var loose = new ArrayList<ItemStack>();
        var boxes = new ArrayList<ItemStack>();
        for (int i = 0; i < slots.size(); i++) {
            var stack = slots.get(i);
            if (stack.isEmpty()) continue;
            if (MinecraftItemIdentity.isBox(stack)) {
                boxes.add(stack);
                continue;
            }
            loose.add(stack);
            if (stack.getCount() >= stack.getMaxStackSize()) continue;
            for (int j = i + 1; j < slots.size(); j++) {
                var other = slots.get(j);
                if (!other.isEmpty() && other.getCount() < other.getMaxStackSize()
                        && ItemStack.isSameItemSameComponents(stack, other)) {
                    return Optional.of(new ContainerSlotMove(j, i));
                }
            }
        }
        loose.sort(Comparator.comparing((ItemStack s) -> s.getCount() < s.getMaxStackSize())
                .thenComparing(MinecraftItemIdentity::key));
        boxes.sort(Comparator.comparing((ItemStack s) -> !MinecraftItemIdentity.full(s))
                .thenComparing(MinecraftItemIdentity::boxCategory)
                .thenComparing(MinecraftItemIdentity::key));
        int reserved = switch (policy.mode()) {
            case NORMAL -> loose.size();
            case PER_ITEM_MIXED -> Math.multiplyExact(policy.looseSlots(), (int) loose.stream()
                    .map(MinecraftItemIdentity::key).distinct().count());
            default -> StoragePackingPlanner.looseLimit(policy, slots.size(), 1);
        };
        // When a zone is over capacity, preserve the extra stacks until a transfer is confirmed.
        int start = Math.max(loose.size(), Math.min(reserved, slots.size() - boxes.size()));
        var goal = new ArrayList<>(loose);
        goal.addAll(Collections.nCopies(start - loose.size(), ItemStack.EMPTY));
        goal.addAll(boxes);
        for (int i = 0; i < goal.size(); i++) {
            var wanted = goal.get(i);
            if (wanted.isEmpty() || ItemStack.matches(wanted, slots.get(i))) continue;
            for (int j = 0; j < slots.size(); j++) {
                if (j < i && !goal.get(j).isEmpty()) continue;
                if (ItemStack.matches(slots.get(j), wanted)) {
                    return Optional.of(new ContainerSlotMove(j, i));
                }
            }
            throw new IllegalStateException("整理目标与箱内物品不一致");
        }
        return Optional.empty();
    }
}
