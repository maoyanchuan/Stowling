package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.StoragePackingPlanner;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.util.ArrayList;
import java.util.Collections;
import net.minecraft.world.item.ItemStack;

/** Read-only selection for the organize-zones task. Never infer positions from compacted stacks. */
public enum CategoryOrganizationCheck {
    UNKNOWN, NORMAL, NEEDS_WORK;

    public static CategoryOrganizationCheck inspect(WarehouseStock stock, ContainerTarget target) {
        if (!(stock.lastSlotRead(target).orElse(null) instanceof CacheSnapshot snapshot)) return UNKNOWN;
        // A quantity-only transfer can retain the previous slot read while invalidating capacity.
        var capacity = stock.capacity(target).orElse(null);
        int slots = snapshot.slots();
        int expected = target.partner() == null ? 27 : 54;
        if (capacity == null || slots != expected || capacity.slots() != slots
                || capacity.occupied() != snapshot.occupiedSlots() || snapshot.occupiedSlots() > slots
                || !snapshot.counts().equals(stock.contents(target).orElse(null))) return UNKNOWN;
        if (snapshot.stacks().isEmpty()) return NORMAL;
        if (OrganizationLayout.merge(snapshot.stacks()).isPresent()) return NEEDS_WORK;

        // The existing planner needs the actual capacity, but does not require original slot indices.
        var contents = new ArrayList<>(snapshot.stacks());
        contents.addAll(Collections.nCopies(slots - contents.size(), ItemStack.EMPTY));
        var policy = target.storagePolicy();
        var goal = OrganizationLayout.goal(contents, policy);
        return OrganizationPlan.jobs(goal, policy, StoragePackingPlanner.BOX_SLOTS).isEmpty() ? NORMAL : NEEDS_WORK;
    }
}
