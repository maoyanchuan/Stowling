package dev.stowling.v2.control;

import dev.stowling.v2.config.V2ValidationException;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.scan.CategoryScanDefinition;

public record CategoryScanRequest(AreaBounds area, CategoryScanDefinition scan,
        CategoryZoneOptions categoryOptions, Boolean refreshMarkers, CategoryScanDefinition previousScan) {
    public CategoryScanRequest {
        if (scan != null && previousScan != null) {
            throw new V2ValidationException("scan 与 previousScan 不能同时提交");
        }
    }
}
