package dev.stowling.v2.control;

import java.util.List;

public record CategoryZoneUpdateRequest(
        String revision,
        String name,
        List<CategoryBindingRequest> bindings,
        CategoryZoneExpansionRequest expansion,
        dev.stowling.v2.model.CategoryZoneOptions categoryOptions,
        dev.stowling.v2.model.AreaBounds overallArea,
        dev.stowling.v2.scan.CategoryScanDefinition scan,
        Boolean reverifyScanOnSave,
        List<dev.stowling.v2.model.SupportBlockAssignment> supportBlockAssignments
) {
    public CategoryZoneUpdateRequest(
        String revision,
        String name,
        List<CategoryBindingRequest> bindings,
        CategoryZoneExpansionRequest expansion,
        dev.stowling.v2.model.CategoryZoneOptions categoryOptions,
        dev.stowling.v2.model.AreaBounds overallArea,
        dev.stowling.v2.scan.CategoryScanDefinition scan,
        Boolean reverifyScanOnSave
    ) {
        this(revision, name, bindings, expansion, categoryOptions, overallArea, scan, reverifyScanOnSave, null);
    }

    public CategoryZoneUpdateRequest(String revision, String name,
            List<CategoryBindingRequest> bindings, CategoryZoneExpansionRequest expansion,
            dev.stowling.v2.model.CategoryZoneOptions categoryOptions,
            dev.stowling.v2.model.AreaBounds overallArea, dev.stowling.v2.scan.CategoryScanDefinition scan) {
        this(revision, name, bindings, expansion, categoryOptions, overallArea, scan, false);
    }

    public CategoryZoneUpdateRequest(String revision, String name,
            List<CategoryBindingRequest> bindings, CategoryZoneExpansionRequest expansion,
            dev.stowling.v2.model.CategoryZoneOptions categoryOptions,
            dev.stowling.v2.model.AreaBounds overallArea) {
        this(revision, name, bindings, expansion, categoryOptions, overallArea, null);
    }

    public CategoryZoneUpdateRequest(String revision, String name,
            List<CategoryBindingRequest> bindings, CategoryZoneExpansionRequest expansion,
            dev.stowling.v2.model.CategoryZoneOptions categoryOptions) {
        this(revision, name, bindings, expansion, categoryOptions, null);
    }

    public CategoryZoneUpdateRequest(String revision, String name,
            List<CategoryBindingRequest> bindings, CategoryZoneExpansionRequest expansion) {
        this(revision, name, bindings, expansion, null);
    }

    public CategoryZoneUpdateRequest(
            String revision,
            String name,
            List<CategoryBindingRequest> bindings
    ) {
        this(revision, name, bindings, null);
    }
}
