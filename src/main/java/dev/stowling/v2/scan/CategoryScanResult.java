package dev.stowling.v2.scan;

import dev.stowling.v2.model.CategoryBindingDefinition;
import java.util.List;

public record CategoryScanResult(CategoryScanDefinition scan,
        List<CategoryBindingDefinition> bindings, java.util.UUID diagnosticId,
        List<String> detectedSupportBlockIds) {
    public CategoryScanResult(CategoryScanDefinition scan, List<CategoryBindingDefinition> bindings,
            java.util.UUID diagnosticId) {
        this(scan, bindings, diagnosticId, List.of());
    }

    public CategoryScanResult(CategoryScanDefinition scan, List<CategoryBindingDefinition> bindings) {
        this(scan, bindings, null);
    }

    public CategoryScanResult {
        bindings = List.copyOf(bindings);
        detectedSupportBlockIds = List.copyOf(detectedSupportBlockIds);
    }
}
