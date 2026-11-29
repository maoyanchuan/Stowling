package dev.stowling.v2.model;

/** Count planning uses the actual stack limit (64, 16, or 1), never a fixed item count. */
public final class StoragePackingPlanner {
    public static final int BOX_SLOTS = 27;

    private StoragePackingPlanner() {
    }

    public static boolean unpackIncomingBox(boolean mixed, boolean full, StoragePolicy policy) {
        return mixed || !full && (policy.mode() != StorageMode.MIXED || policy.refillLoose());
    }

    public static int looseLimit(StoragePolicy policy, int containerSlots, int stackSize) {
        if (containerSlots < 1 || stackSize < 1) {
            throw new IllegalArgumentException("invalid container or stack capacity");
        }
        return switch (policy.mode()) {
            case NORMAL -> Math.multiplyExact(containerSlots, stackSize);
            case BOX_ONLY -> 0;
            case PER_ITEM_MIXED -> Math.multiplyExact(policy.looseSlots(), stackSize);
            case MIXED -> Math.multiplyExact(
                    policy.looseSlots() == null ? containerSlots * policy.loosePercent() / 100
                            : Math.min(containerSlots, policy.looseSlots()), stackSize);
        };
    }

    public static boolean canPack(boolean allowPartial, int available, int inside, int stackSize) {
        int needed = Math.multiplyExact(BOX_SLOTS, stackSize) - inside;
        return available > 0 && (allowPartial || available >= needed);
    }

    public static int refillCount(StoragePolicy policy, int slots, int stackSize, int loose,
            int otherLooseSlots, int available) {
        if (!policy.refillLoose() || policy.mode() != StorageMode.MIXED) {
            return 0;
        }
        int limit = Math.max(0, looseLimit(policy, slots, stackSize)
                - otherLooseSlots * stackSize);
        return Math.min(Math.max(0, available), Math.max(0, limit - loose));
    }

    public static boolean canUnpackBoxForRefill(StoragePolicy policy, boolean fullBox) {
        if (policy.mode() != StorageMode.MIXED || !policy.refillLoose()) {
            return false;
        }
        return !fullBox || policy.refillLooseFullBoxes();
    }

    public static int physicalRefillCount(StoragePolicy policy, int containerSlots, int stackSize,
            int loose, int otherLooseSlots, int emptySlots, int matchingSlack, int availableInBox,
            boolean fromTargetContainer, boolean hasExternalPartialDestination) {
        int deficit = refillCount(policy, containerSlots, stackSize, loose, otherLooseSlots,
                Integer.MAX_VALUE);
        if (deficit == 0 || availableInBox <= 0) {
            return 0;
        }
        int openSlots = Math.max(0, emptySlots) + (fromTargetContainer ? 1 : 0);
        long slack = Math.max(0, matchingSlack);
        long maxWithoutRemainder = (long) openSlots * stackSize + slack;
        if (availableInBox <= deficit && availableInBox <= maxWithoutRemainder) {
            return availableInBox;
        }
        int usableSlots = fromTargetContainer && !hasExternalPartialDestination
                ? Math.max(0, openSlots - 1) : openSlots;
        long maxWithRemainder = (long) usableSlots * stackSize + slack;
        return (int) Math.min(Math.min(deficit, availableInBox), maxWithRemainder);
    }

    public static long looseSpace(StoragePolicy policy, int slots, int stackSize,
            long sameCategoryLoose, long otherLooseSlots, int occupiedSlots, long matchingSlack) {
        long policySpace = looseLimit(policy, slots, stackSize) - sameCategoryLoose;
        if (policy.mode() != StorageMode.PER_ITEM_MIXED) {
            policySpace -= otherLooseSlots * stackSize;
        }
        long openSlots = Math.max(0, slots - occupiedSlots);
        return Math.max(0, Math.min(policySpace, openSlots * stackSize + matchingSlack));
    }

    public static boolean shouldBringBox(StoragePolicy policy, int incoming, long looseSpace,
            int stackSize, long excessAtTarget) {
        return shouldBringBox(policy, incoming, looseSpace, stackSize, excessAtTarget, 0);
    }

    public static boolean shouldBringBox(StoragePolicy policy, int incoming, long looseSpace,
            int stackSize, long excessAtTarget, long existingBoxSpace) {
        return shouldBringBox(policy, incoming, looseSpace, stackSize, excessAtTarget,
                existingBoxSpace, 0);
    }

    public static boolean shouldBringBox(StoragePolicy policy, int incoming, long looseSpace,
            int stackSize, long excessAtTarget, long existingBoxSpace, long targetLoose) {
        if (policy.mode() == StorageMode.NORMAL) {
            return false;
        }
        long remaining = Math.max(0, incoming + excessAtTarget - existingBoxSpace);
        if (!policy.allowPartialBoxes()) {
            long available = incoming + Math.max(excessAtTarget, targetLoose) - existingBoxSpace;
            return remaining > looseSpace && available >= (long) BOX_SLOTS * stackSize;
        }
        return remaining > looseSpace;
    }

    public static int targetItemsForPacking(StoragePolicy policy, int carried, int targetLoose,
            int looseLimit, int inside, int stackSize) {
        int excess = Math.max(0, targetLoose - looseLimit);
        int needed = Math.max(0, BOX_SLOTS * stackSize - inside - carried);
        if (!policy.allowPartialBoxes() && carried > 0 && needed <= targetLoose) {
            return Math.max(excess, needed);
        }
        return excess;
    }

    public static int perItemPackingAmount(int carried, int targetLoose, int looseLimit) {
        return Math.max(0, carried + targetLoose - looseLimit);
    }

}
