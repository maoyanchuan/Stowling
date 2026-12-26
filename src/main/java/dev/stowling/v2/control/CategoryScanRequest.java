package dev.stowling.v2.control;

import dev.stowling.v2.config.V2ValidationException;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.scan.CategoryScanDefinition;
import dev.stowling.v2.model.SupportBlockAssignment;
import java.util.List;

public record CategoryScanRequest(AreaBounds area, CategoryScanDefinition scan,
        CategoryZoneOptions categoryOptions, Boolean refreshMarkers,
        CategoryScanDefinition previousScan,
        List<SupportBlockAssignment> supportBlockAssignments, List<String> supportBlockIds,
        boolean supportSelectionOnly, Boolean autoStandingEnabled, Boolean boxPlacementEnabled) {
    public CategoryScanRequest(AreaBounds area, CategoryScanDefinition scan,
            CategoryZoneOptions categoryOptions, Boolean refreshMarkers,
            CategoryScanDefinition previousScan) {
        this(area, scan, categoryOptions, refreshMarkers, previousScan, List.of(), List.of(),
                false, null, null);
    }

    public CategoryScanRequest(AreaBounds area, CategoryScanDefinition scan,
            CategoryZoneOptions categoryOptions, Boolean refreshMarkers,
            CategoryScanDefinition previousScan,
            List<SupportBlockAssignment> supportBlockAssignments,
            List<String> supportBlockIds, boolean supportSelectionOnly) {
        this(area, scan, categoryOptions, refreshMarkers, previousScan, supportBlockAssignments,
                supportBlockIds, supportSelectionOnly, null, null);
    }

    public CategoryScanRequest {
        supportBlockAssignments = SupportBlockAssignment.normalize(supportBlockAssignments);
        supportBlockIds = supportBlockIds == null ? List.of() : List.copyOf(supportBlockIds);
        if (supportSelectionOnly && (scan == null || Boolean.TRUE.equals(refreshMarkers))) {
            throw new V2ValidationException("查询支撑方块需要当前扫描布局，不能同时更新展示物");
        }
        if (scan != null && previousScan != null) {
            throw new V2ValidationException("scan 与 previousScan 不能同时提交");
        }
    }
}
