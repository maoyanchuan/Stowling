package dev.stowling.v2.runtime.modules;

import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;
import java.time.Clock;
import java.time.Duration;

final class DroppedItemPickupRound extends GoalExecution {
    DroppedItemPickupRound(TaskExecutionContext context, TaskStep step) {
        this(context, step, Clock.systemUTC());
    }

    DroppedItemPickupRound(TaskExecutionContext context, TaskStep step, Clock clock) {
        super(new GroundCollection(context, request(step), clock));
    }

    private static GroundCollection.Request request(TaskStep step) {
        var settings = step.parameters();
        var radius = settings.get(ConfigValidator.PICKUP_RADIUS);
        return new GroundCollection.Request(ResourceReference.parse(settings.get(ConfigValidator.AREA_REF)),
                radius == null ? null : Integer.valueOf(radius),
                ResourceReference.parse(settings.get(ConfigValidator.CACHE_LOCATION_REF)),
                Duration.ofSeconds(120), 40, 3);
    }
}
