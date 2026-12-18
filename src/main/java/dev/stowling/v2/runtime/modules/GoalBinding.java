package dev.stowling.v2.runtime.modules;

import dev.stowling.v2.model.CraftRestockConfig;
import dev.stowling.v2.model.CraftRestockResult;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.tasks.TaskGoal;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Every player goal submits one request. The scheduler owns the returned executor's lifecycle. */
record GoalBinding(TaskGoal goal, BiConsumer<UUID, CraftRestockResult> save) implements TaskModuleRuntimeFactory {
    public String moduleId() { return goal.name(); }

    public TaskModuleExecutor create(TaskStep step, TaskExecutionContext context) {
        if (!moduleId().equals(step.moduleId())) throw new IllegalArgumentException("任务目标不匹配");
        TaskModuleExecutor execution = switch (goal) {
            case MOVE_TO_COORDINATE -> new MoveToCoordinateModule(context, step);
            case AUTO_EAT -> new AutoEatRound(context, step);
            case DROPPED_ITEM_PICKUP -> new DroppedItemPickupRound(context, step);
            case CLASSIFY_ITEMS -> context.storageAutomation().classifyItems(context, step);
            case ORGANIZE_CATEGORY_ZONES -> new OrganizeCategoryZonesTask(context, step);
            case REFRESH_CONTAINER_CACHE -> context.storageAutomation().refreshContainerCache(context, step);
            case COLLECT_SCHEMATIC_MATERIALS -> context.storageAutomation().collectMaterials(context, step);
            case AUTO_CRAFT_RESTOCK -> context.storageAutomation().craftRestock(context,
                    CraftRestockConfig.from(step.parameters()), result -> report(context, result));
        };
        if (execution == null) throw new IllegalStateException("模块未提供任务执行能力 " + goal);
        return execution;
    }

    private void report(TaskExecutionContext context, CraftRestockResult result) {
        var diagnostics = context.workspace().diagnostics();
        if (diagnostics != null) diagnostics.recordRestockResult(result);
        save.accept(context.workspace().taskId(), result);
    }
}
