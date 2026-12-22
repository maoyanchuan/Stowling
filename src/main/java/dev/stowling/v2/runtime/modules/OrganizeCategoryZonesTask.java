package dev.stowling.v2.runtime.modules;

import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;

final class OrganizeCategoryZonesTask extends GoalExecution {
    OrganizeCategoryZonesTask(TaskExecutionContext context, TaskStep step) {
        super(new WarehouseZoneOrganization(context, request(step)));
    }

    private static WarehouseZoneOrganization.Request request(TaskStep step) {
        var settings = step.parameters();
        return new WarehouseZoneOrganization.Request(ContainerCacheRefresh.readTargets(settings),
                Boolean.parseBoolean(settings.get("cachedOnly")), location(settings.get("emptyBoxRef")),
                location(settings.get("overflowRef")), Boolean.parseBoolean(settings.get("allowBorrowEmptyBoxes")), 2.0);
    }

    private static ResourceReference location(String value) {
        return value == null ? null : ResourceReference.parse(value);
    }
}
