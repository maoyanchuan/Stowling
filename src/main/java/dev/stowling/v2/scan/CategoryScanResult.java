package dev.stowling.v2.scan;

import dev.stowling.v2.model.CategoryBindingDefinition;
import java.util.List;

public record CategoryScanResult(CategoryScanDefinition scan,
        List<CategoryBindingDefinition> bindings, java.util.UUID diagnosticId,
        List<String> detectedSupportBlockIds,
        RefreshSummary refreshSummary,
        StationPreservation stationPreservation, SupportBlockSelection supportBlockSelection,
        String boxPlacementWarning) {
    public CategoryScanResult(CategoryScanDefinition scan, List<CategoryBindingDefinition> bindings,
            java.util.UUID diagnosticId, List<String> detectedSupportBlockIds,
            RefreshSummary refreshSummary,
            StationPreservation stationPreservation) {
        this(scan, bindings, diagnosticId, detectedSupportBlockIds, refreshSummary,
                stationPreservation, null, null);
    }

    public CategoryScanResult(CategoryScanDefinition scan, List<CategoryBindingDefinition> bindings,
            java.util.UUID diagnosticId, List<String> detectedSupportBlockIds,
            RefreshSummary refreshSummary, StationPreservation stationPreservation,
            SupportBlockSelection supportBlockSelection) {
        this(scan, bindings, diagnosticId, detectedSupportBlockIds, refreshSummary,
                stationPreservation, supportBlockSelection, null);
    }

    public record RefreshSummary(int validSlices, int totalSlices, int recoveredGroups,
            int skippedGroups, int updatedDisplayBlocks) {}

    public record StationPreservation(int matchedGroups, int preservedStations,
            int unassignedStations, String skippedReason) {}

    public CategoryScanResult(CategoryScanDefinition scan, List<CategoryBindingDefinition> bindings,
            java.util.UUID diagnosticId, List<String> detectedSupportBlockIds) {
        this(scan, bindings, diagnosticId, detectedSupportBlockIds, null, null, null, null);
    }

    public CategoryScanResult(CategoryScanDefinition scan, List<CategoryBindingDefinition> bindings,
            java.util.UUID diagnosticId) {
        this(scan, bindings, diagnosticId, List.of());
    }

    public CategoryScanResult(CategoryScanDefinition scan,
            List<CategoryBindingDefinition> bindings) {
        this(scan, bindings, null);
    }

    public CategoryScanResult {
        bindings = List.copyOf(bindings);
        detectedSupportBlockIds = List.copyOf(detectedSupportBlockIds);
    }
}
