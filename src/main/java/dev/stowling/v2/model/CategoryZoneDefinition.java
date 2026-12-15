package dev.stowling.v2.model;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record CategoryZoneDefinition(
        UUID id,
        String name,
        List<CategoryBindingDefinition> bindings,
        CategoryZoneExpansionDefinition expansion,
        CategoryZoneOptions categoryOptions,
        AreaBounds overallArea,
        dev.stowling.v2.scan.CategoryScanDefinition scan,
        List<SupportBlockAssignment> supportBlockAssignments
) {
    public CategoryZoneDefinition(UUID id, String name, List<CategoryBindingDefinition> bindings,
            CategoryZoneExpansionDefinition expansion, CategoryZoneOptions categoryOptions,
            AreaBounds overallArea, dev.stowling.v2.scan.CategoryScanDefinition scan) {
        this(id, name, bindings, expansion, categoryOptions, overallArea, scan, List.of());
    }

    public CategoryZoneDefinition {
        id = Objects.requireNonNull(id, "id");
        name = requireName(name);
        supportBlockAssignments = SupportBlockAssignment.normalize(supportBlockAssignments);
        if (scan == null && !supportBlockAssignments.isEmpty()) {
            throw new IllegalArgumentException("支撑方块指定位置仅适用于扫描生成的分类区");
        }
        bindings = List.copyOf(
                Objects.requireNonNull(bindings, "bindings")
        );
        if (bindings.isEmpty()) {
            throw new IllegalArgumentException(
                    "category zone must contain at least one binding"
            );
        }
        CategoryZoneOptions globalOptions = categoryOptions;
        bindings = bindings.stream()
                .map(binding -> withEffectiveSettings(binding, globalOptions))
                .toList();
    }

    public CategoryZoneDefinition(UUID id, String name, List<CategoryBindingDefinition> bindings,
            CategoryZoneExpansionDefinition expansion, CategoryZoneOptions categoryOptions,
            AreaBounds overallArea) {
        this(id, name, bindings, expansion, categoryOptions, overallArea, null);
    }

    public CategoryZoneDefinition(UUID id, String name, List<CategoryBindingDefinition> bindings,
            CategoryZoneExpansionDefinition expansion, CategoryZoneOptions categoryOptions) {
        this(id, name, bindings, expansion, categoryOptions, null);
    }

    public CategoryZoneDefinition(
            UUID id, String name, List<CategoryBindingDefinition> bindings,
            CategoryZoneExpansionDefinition expansion
    ) {
        this(id, name, bindings, expansion, null);
    }

    public CategoryZoneDefinition(
            UUID id,
            String name,
            List<CategoryBindingDefinition> bindings
    ) {
        this(id, name, bindings, null);
    }

    private static CategoryBindingDefinition withEffectiveSettings(
            CategoryBindingDefinition binding, CategoryZoneOptions globalOptions
    ) {
        CategoryZoneOptions effective = binding.optionsEnabled()
                ? binding.categoryOptions() : globalOptions;
        if (effective == null) return binding;
        StoragePolicy policy = binding.storagePolicy();
        if ("per-item".equals(effective.storageMethod())
                || ("mixed".equals(effective.storageMethod())
                        && (effective.bulkStacks() != null || effective.bulkPercent() != null
                                || !effective.arrangement().equals("none") || effective.refillLoose() != null
                                || effective.refillLooseFullBoxes() != null))) {
            // Apply saved UI allocation on load, including alpha.282's full-box-only policies.
            policy = effective.storagePolicy(policy);
        }
        if (policy.equals(binding.storagePolicy())) return binding;
        return new CategoryBindingDefinition(binding.id(), binding.markerArea(),
                binding.storageArea(), binding.ruleId(), binding.ignoredMarkerBlockIds(),
                binding.containerOverrides(), binding.standingArea(), policy,
                binding.wholeStorage(), binding.name(), binding.optionsEnabled(),
                binding.categoryOptions(), binding.standingPlan());
    }

    private static String requireName(String value) {
        Objects.requireNonNull(value, "name");
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > 80) {
            throw new IllegalArgumentException(
                    "name must contain 1 to 80 characters"
            );
        }
        return trimmed;
    }
}
