package dev.stowling.v2.runtime.modules;

import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;

final class AutoEatRound extends GoalExecution {
    AutoEatRound(TaskExecutionContext context, TaskStep step) {
        super(new FoodConsumption(context, request(step)));
    }

    private static FoodConsumption.Request request(TaskStep step) {
        var settings = step.parameters();
        var source = settings.get(ConfigValidator.TARGET_REF);
        return new FoodConsumption.Request(settings.get(ConfigValidator.FOOD_ITEM_ID),
                Integer.parseInt(settings.get(ConfigValidator.FOOD_LEVEL_THRESHOLD)),
                source == null ? null : ResourceReference.parse(source),
                Integer.parseInt(settings.getOrDefault(ConfigValidator.REFILL_COUNT,
                        Integer.toString(AutoEatOptions.DEFAULT_REFILL_COUNT))), "自动进食");
    }
}
