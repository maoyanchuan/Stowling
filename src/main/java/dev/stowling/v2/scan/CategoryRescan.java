package dev.stowling.v2.scan;

import dev.stowling.v2.model.CategoryBindingDefinition;
import java.util.List;
import java.util.stream.Collectors;

/** Match the old physical storage footprint before evaluating a newly inferred layout. */
public final class CategoryRescan {
    private CategoryRescan() {}

    /** Existing groups keep legacy fields. A fresh scan already carries the matched column's rules. */
    public static List<CategoryBindingDefinition> defaultsForSave(CategoryScanDefinition previous,
            CategoryScanDefinition requested) {
        var byId = previous.templates().stream().collect(Collectors.toMap(CategoryBindingDefinition::id, group -> group));
        return requested.templates().stream().map(group -> byId.getOrDefault(group.id(), group)).toList();
    }
}
