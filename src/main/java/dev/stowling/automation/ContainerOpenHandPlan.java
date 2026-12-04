package dev.stowling.automation;

import java.util.List;
import java.util.function.IntPredicate;

/** Opening a blocked container must never fall through to using a carried building material. */
public final class ContainerOpenHandPlan {
    private ContainerOpenHandPlan() {
    }

    /** Called when the current hand is unsafe. Avoid swaps first, then prefer a stable pickaxe. */
    public static int selectForClassification(List<Boolean> safeSlots, IntPredicate pickaxe) {
        int hotbar = preferredSlot(safeSlots, pickaxe, 0, 9);
        return hotbar >= 0 ? hotbar : preferredSlot(safeSlots, pickaxe, 9, safeSlots.size());
    }

    private static int preferredSlot(List<Boolean> safeSlots, IntPredicate pickaxe, int start, int end) {
        int firstEmpty = -1;
        for (int index = start; index < end; index++) {
            if (!safeSlots.get(index)) continue;
            if (pickaxe.test(index)) return index;
            if (firstEmpty < 0) firstEmpty = index;
        }
        return firstEmpty;
    }

    public static int select(int selected, List<Boolean> safeSlots) {
        if (selected >= 0 && selected < safeSlots.size() && safeSlots.get(selected)) return selected;
        for (int index = 0; index < safeSlots.size(); index++) {
            if (safeSlots.get(index)) return index;
        }
        return -1;
    }
}
