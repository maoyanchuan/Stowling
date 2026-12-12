package dev.stowling.client.automation;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.item.ItemStack;

/** Container-relative indices. Left-click the source, target and, if needed, source again. */
public record ContainerSlotMove(int from, int to) {
    public ContainerSlotMove {
        if (from < 0 || to < 0 || from == to) {
            throw new IllegalArgumentException("需要两个不同的箱内格子");
        }
    }

    List<ItemStack> apply(List<ItemStack> slots) {
        if (from >= slots.size() || to >= slots.size() || slots.get(from).isEmpty()) {
            throw new IllegalArgumentException("箱内格子越界或来源为空");
        }
        var result = new ArrayList<>(slots);
        var source = slots.get(from);
        var target = slots.get(to);
        if (!target.isEmpty() && ItemStack.isSameItemSameComponents(source, target)) {
            int moved = Math.min(source.getCount(), target.getMaxStackSize() - target.getCount());
            if (moved <= 0) throw new IllegalArgumentException("目标物品已满组");
            result.set(from, source.copyWithCount(source.getCount() - moved));
            result.set(to, target.copyWithCount(target.getCount() + moved));
        } else {
            result.set(from, target);
            result.set(to, source);
        }
        return List.copyOf(result);
    }

    static boolean matches(List<ItemStack> expected, List<ItemStack> actual) {
        if (expected.size() != actual.size()) return false;
        for (int i = 0; i < expected.size(); i++) {
            if (!ItemStack.matches(expected.get(i), actual.get(i))) return false;
        }
        return true;
    }
}
