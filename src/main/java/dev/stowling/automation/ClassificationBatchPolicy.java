package dev.stowling.automation;

import dev.stowling.v2.model.StoragePackingPlanner;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Follows recognized layout order while leaving room for packing resources. */
public final class ClassificationBatchPolicy {
    private final Set<String> fullBoxCategories;
    private final List<String> itemOrder;
    private final int stackLimit;
    private final boolean independentClassification;
    private final Map<String, Integer> stacksByCategory = new LinkedHashMap<>();
    private String dedicatedCategory;
    private int confirmedStacks;

    public ClassificationBatchPolicy(Set<String> fullBoxCategories) {
        this(fullBoxCategories, List.of());
    }

    public ClassificationBatchPolicy(Set<String> fullBoxCategories, List<String> itemOrder) {
        this(fullBoxCategories, itemOrder, StoragePackingPlanner.BOX_SLOTS);
    }

    public ClassificationBatchPolicy(Set<String> fullBoxCategories, List<String> itemOrder,
            int stackLimit) {
        this(fullBoxCategories, itemOrder, stackLimit, false);
    }

    public ClassificationBatchPolicy(Set<String> fullBoxCategories, List<String> itemOrder,
            int stackLimit, boolean independentClassification) {
        if (stackLimit < 0 || stackLimit > StoragePackingPlanner.BOX_SLOTS) {
            throw new IllegalArgumentException("invalid classification batch capacity");
        }
        this.fullBoxCategories = Set.copyOf(fullBoxCategories);
        this.itemOrder = List.copyOf(itemOrder);
        this.stackLimit = stackLimit;
        this.independentClassification = independentClassification;
    }

    public boolean hasCapacity() {
        return confirmedStacks < stackLimit;
    }

    public boolean matches(String key, Set<String> selectors) {
        return ItemIdentity.matches(key, selectors, independentClassification);
    }

    public boolean accepts(String key) {
        String category = ItemIdentity.classificationCategory(key, independentClassification);
        if (dedicatedCategory != null) {
            return dedicatedCategory.equals(category);
        }
        return confirmedStacks == 0 || ItemIdentity.isBox(key)
                || !fullBoxCategories.contains(category);
    }

    public int priority(String key) {
        if (!itemOrder.isEmpty()) {
            for (int index = 0; index < itemOrder.size(); index++) {
                if (matches(key, Set.of(itemOrder.get(index)))) return index;
            }
            return Integer.MAX_VALUE;
        }
        return stacksByCategory.getOrDefault(ItemIdentity.classificationCategory(key, independentClassification), 0);
    }

    public void recordConfirmed(String key) {
        String category = ItemIdentity.classificationCategory(key, independentClassification);
        if (confirmedStacks == 0 && !ItemIdentity.isBox(key)
                && fullBoxCategories.contains(category)) {
            dedicatedCategory = category;
        }
        stacksByCategory.merge(category, 1, Math::addExact);
        confirmedStacks++;
    }
}
